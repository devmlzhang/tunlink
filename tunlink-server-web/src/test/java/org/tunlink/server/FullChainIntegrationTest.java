/*
 * Copyright 2026 Tunlink Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.tunlink.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.tunlink.client.ProxyClientContainer;
import org.tunlink.server.metrics.LatencyProbe;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.channel.Channel;

/**
 * 全链路集成测试（Phase 5）：同 JVM 内启动真实服务端容器 + 真实 agent 容器，
 * 打通「用户流量 -> 外网端口(vhost/udp/tcp) -> 指令/数据通道 -> agent -> 内网假后端」
 * 与「管理 API / 事件记录」两条主线。
 *
 * <p>环境隔离策略：
 * <ul>
 *   <li>本类的 static 初始化块在测试类加载时最先执行，此时任何生产类尚未加载——
 *       先生成独立 app.home 并把 {@code user.home} 指向它，再写服务端映射配置
 *       {@code ~/.tunlink/config.json}。ProxyConfig / SqliteStore / ClientStateManager
 *       的配置路径均在类加载时固化 {@code user.home}，顺序不能颠倒；</li>
 *   <li>端口全部由 {@code ServerSocket(0)} 预先探测随机空闲端口，避免与其他测试/进程冲突；</li>
 *   <li>服务端与 agent 的全部参数走 {@code -D} 系统属性（AppProperties 动态读取且系统属性优先），
 *       两个容器在同一 JVM 各取所需（server.port 等共享 key 语义一致）。</li>
 * </ul>
 *
 * <p>等待一律采用轮询（200ms 间隔 + 上限超时），不依赖固定 sleep 保证正确性。
 *
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class FullChainIntegrationTest {

    private static final String CLIENT_KEY = "itclient";
    /** vhost 域名映射使用的域名（Host 头） */
    private static final String DOMAIN = "it.example.com";
    /** vhost WebSocket 域名映射使用的域名（Host 头） */
    private static final String WS_DOMAIN = "ws.it.example.com";
    /** WebSocket 假后端升级响应 */
    private static final String WS_UPGRADE_RESPONSE =
            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n";
    private static final String ADMIN_USER = "admin";
    private static final String ADMIN_PASSWORD = "it-pass-123";
    /** TCP 假后端回写的固定字节 */
    private static final String TCP_REPLY = "IT-TCP-BACKEND-OK";
    /** TCP 第二个假后端回写的固定字节 */
    private static final String TCP_REPLY2 = "IT-TCP-BACKEND2-OK";
    /** HTTP 假后端响应体 */
    private static final String HTTP_REPLY_BODY = "IT-HTTP-BACKEND-OK";
    /** UDP 假后端回显前缀 */
    private static final String UDP_REPLY_PREFIX = "IT-UDP-BACKEND:";

    /** 隔离的伪用户主目录（app.home）：承载 .tunlink/config.json、tunlink.db、client-state.json */
    private static final Path FAKE_HOME;
    /** server 指令端口（server.port） */
    private static final int CMD_PORT;
    /** WEB 管理台端口（config.server.port） */
    private static final int WEB_PORT;
    /** vhost 域名映射共享端口（vhost.http.port） */
    private static final int VHOST_PORT;
    /** TCP 映射外网端口 */
    private static final int TCP_INET_PORT;
    /** UDP 映射外网端口 */
    private static final int UDP_INET_PORT;
    /** 假 TCP 后端（内网真实服务）端口 */
    private static final int LAN_TCP_PORT;
    /** 假 UDP 后端端口 */
    private static final int LAN_UDP_PORT;
    /** 假 HTTP 后端（域名映射的真实服务）端口 */
    private static final int LAN_HTTP_PORT;
    /** 假 WebSocket 后端端口 */
    private static final int LAN_WS_PORT;

    /** static_file 映射的服务端目录（static 块写入测试文件） */
    private static final Path SF_ROOT;
    private static final int SF_INET_PORT;

    /** STCP 映射的访问密钥 */
    private static final String STCP_SECRET = "it-stcp-secret";
    /** STCP 访客容器本地监听端口 */
    private static final int VISITOR_PORT;

    /** TCP 第二个假后端端口（多后端负载均衡用例） */
    private static final int LAN_TCP2_PORT;
    /** 故障后端端口（监听后立即关闭，模拟不可达） */
    private static final int LAN_DEAD_PORT;

    // ==================== 环境准备（必须先于一切生产类加载） ====================

    static {
        try {
            FAKE_HOME = Files.createTempDirectory("tunlink-it-");
            // ProxyConfig.CONFIG_FILE / SqliteStore.DB_FILE / ClientStateManager.STATE_FILE
            // 都是类加载时按 user.home 固化的静态常量，必须在触发这些类加载前设置
            System.setProperty("user.home", FAKE_HOME.toString());

            // 一次性探测 13 个随机空闲端口（同时打开保证互不重复），取完统一关闭
            String[] keys = {"CMD_PORT", "WEB_PORT", "VHOST_PORT", "TCP_INET_PORT",
                    "UDP_INET_PORT", "LAN_TCP_PORT", "LAN_UDP_PORT", "LAN_HTTP_PORT", "LAN_WS_PORT",
                    "SF_INET_PORT", "VISITOR_PORT", "LAN_TCP2_PORT", "LAN_DEAD_PORT"};
            ServerSocket[] probes = new ServerSocket[keys.length];
            int[] ports = new int[keys.length];
            for (int i = 0; i < probes.length; i++) {
                probes[i] = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
                ports[i] = probes[i].getLocalPort();
            }
            for (ServerSocket probe : probes) {
                probe.close();
            }
            CMD_PORT = ports[0];
            WEB_PORT = ports[1];
            VHOST_PORT = ports[2];
            TCP_INET_PORT = ports[3];
            UDP_INET_PORT = ports[4];
            LAN_TCP_PORT = ports[5];
            LAN_UDP_PORT = ports[6];
            LAN_HTTP_PORT = ports[7];
            LAN_WS_PORT = ports[8];
            SF_INET_PORT = ports[9];
            VISITOR_PORT = ports[10];
            LAN_TCP2_PORT = ports[11];
            LAN_DEAD_PORT = ports[12];

            // static_file 映射目录与测试文件
            SF_ROOT = FAKE_HOME.resolve("static-files");
            Files.createDirectories(SF_ROOT);
            Files.writeString(SF_ROOT.resolve("hello.txt"), "IT-STATIC-FILE-OK", StandardCharsets.UTF_8);

            // 服务端代理映射配置（生产格式最小集：ClientDef/MappingDef 字段）
            Path confDir = FAKE_HOME.resolve(".tunlink");
            Files.createDirectories(confDir);
            JsonArray mappings = new JsonArray();
            // TCP 映射带 1MB 日配额：流量配额用例（Order 9）写入 2MB 触发超限断开
            JsonObject tcpMapping = mapping("tcp", TCP_INET_PORT, LAN_TCP_PORT, null);
            tcpMapping.addProperty("quotaDailyMb", 1);
            mappings.add(tcpMapping);
            mappings.add(mapping("udp", UDP_INET_PORT, LAN_UDP_PORT, null));
            mappings.add(mapping("http", null, LAN_HTTP_PORT, DOMAIN));
            mappings.add(mapping("http", null, LAN_WS_PORT, WS_DOMAIN));
            JsonObject sfMapping = mapping("static_file", SF_INET_PORT, 0, null);
            sfMapping.addProperty("lan", SF_ROOT.toString());
            mappings.add(sfMapping);
            // STCP 映射：lan 指向 TCP 假后端（回写 TCP_REPLY），访客凭 secretKey 配对
            JsonObject stcpMapping = mapping("stcp", null, LAN_TCP_PORT, null);
            stcpMapping.addProperty("secretKey", STCP_SECRET);
            mappings.add(stcpMapping);
            JsonObject client = new JsonObject();
            client.addProperty("name", "IT 集成客户端");
            client.addProperty("clientKey", CLIENT_KEY);
            // 分组标签（含重复/空白项，验证服务端归一化）
            JsonArray tags = new JsonArray();
            tags.add("prod");
            tags.add("edge");
            tags.add(" prod ");
            tags.add("");
            client.add("tags", tags);
            client.add("proxyMappings", mappings);
            JsonArray root = new JsonArray();
            root.add(client);
            Files.writeString(confDir.resolve("config.json"), root.toString(), StandardCharsets.UTF_8);

            // 服务端进程参数（AppProperties：系统属性优先于 config.properties）
            System.setProperty("server.bind", "127.0.0.1");
            System.setProperty("server.port", String.valueOf(CMD_PORT));
            System.setProperty("server.ssl.enable", "false");
            System.setProperty("config.server.bind", "127.0.0.1");
            System.setProperty("config.server.port", String.valueOf(WEB_PORT));
            System.setProperty("config.admin.username", ADMIN_USER);
            System.setProperty("config.admin.password", ADMIN_PASSWORD);
            System.setProperty("vhost.http.port", String.valueOf(VHOST_PORT));
            System.setProperty("vhost.http.bind", "127.0.0.1");
            // 关闭 HTTPS 统一入口（默认 443 特权端口，测试无需）
            System.setProperty("vhost.https.port", "-1");

            // agent 进程参数（同 JVM 内 ProxyClientContainer/AppProperties 读取）
            System.setProperty("client.key", CLIENT_KEY);
            System.setProperty("server.host", "127.0.0.1");
            System.setProperty("ssl.enable", "false");
        } catch (IOException e) {
            throw new IllegalStateException("集成测试环境准备失败", e);
        }
    }

    /** 构建一条映射 JSON（与生产 config.json 字段一致） */
    private static JsonObject mapping(String type, Integer inetPort, int lanPort, String host) {
        JsonObject o = new JsonObject();
        if (inetPort != null) {
            o.addProperty("inetPort", inetPort);
        }
        o.addProperty("lan", "127.0.0.1:" + lanPort);
        o.addProperty("name", type + " 集成映射");
        o.addProperty("type", type);
        if (host != null) {
            o.addProperty("host", host);
        }
        o.addProperty("enabled", true);
        return o;
    }

    private static ProxyServerContainer server;
    private static ProxyClientContainer agent;
    private static ServerSocket tcpBackend;
    private static ServerSocket tcpBackend2;
    private static ServerSocket httpBackend;
    private static ServerSocket wsBackend;
    private static DatagramSocket udpBackend;
    /** /login 取得的会话 token（流水式用例间复用） */
    private static String token;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    // ==================== 启动与收尾 ====================

    @BeforeAll
    @DisplayName("启动假后端 + 服务端容器 + agent 容器，等待客户端 AUTH 上线")
    static void startFullStack() throws Exception {
        startFakeBackends();

        server = new ProxyServerContainer();
        server.start();

        agent = new ProxyClientContainer();
        agent.start();

        // 轮询等待 agent 指令通道完成 AUTH（AUTH 成功即绑定映射端口并下发配置）
        await("agent 指令通道 AUTH 上线", 15_000, () -> {
            Channel ch = AppContext.get().channels().getCmdChannel(CLIENT_KEY);
            return ch != null && ch.isActive();
        });
        // 确认 TCP/UDP 映射端口已被服务端绑定（vhost 端口在 start() 内同步绑定）
        await("TCP/UDP 映射端口绑定完成", 5_000, () ->
                AppContext.get().boundUserPorts().containsAll(Set.of(TCP_INET_PORT, UDP_INET_PORT)));
    }

    /** 启动三个内网假后端：TCP 回写固定字节 / HTTP 回固定响应 / UDP 回显 */
    private static void startFakeBackends() throws IOException {
        // 三个假后端绑定 static 块探测并写入 config.json lan 字段的端口，
        // 确保穿透链路指向的就是本测试内的假后端
        tcpBackend = new ServerSocket(LAN_TCP_PORT, 50, InetAddress.getByName("127.0.0.1"));
        tcpBackend2 = new ServerSocket(LAN_TCP2_PORT, 50, InetAddress.getByName("127.0.0.1"));
        httpBackend = new ServerSocket(LAN_HTTP_PORT, 50, InetAddress.getByName("127.0.0.1"));
        wsBackend = new ServerSocket(LAN_WS_PORT, 50, InetAddress.getByName("127.0.0.1"));
        udpBackend = new DatagramSocket(new InetSocketAddress("127.0.0.1", LAN_UDP_PORT));

        byte[] tcpReply = TCP_REPLY.getBytes(StandardCharsets.UTF_8);
        Thread.ofVirtual().name("fake-tcp-backend").start(() -> {
            while (!tcpBackend.isClosed()) {
                try {
                    Socket socket = tcpBackend.accept();
                    Thread.ofVirtual().start(() -> {
                        try (socket) {
                            // 收到任意首字节即回写固定字节并关闭写方向；
                            // 再排干剩余输入直到 EOF，确保对端收到 FIN 而非 RST
                            if (socket.getInputStream().readNBytes(1).length == 0) {
                                return;
                            }
                            socket.getOutputStream().write(tcpReply);
                            socket.getOutputStream().flush();
                            socket.shutdownOutput();
                            socket.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
                        } catch (IOException ignored) {
                            // 对端断开等 IO 异常按连接结束处理
                        }
                    });
                } catch (IOException e) {
                    return; // 假后端已关闭
                }
            }
        });

        byte[] tcpReply2 = TCP_REPLY2.getBytes(StandardCharsets.UTF_8);
        Thread.ofVirtual().name("fake-tcp-backend2").start(() -> {
            while (!tcpBackend2.isClosed()) {
                try {
                    Socket socket = tcpBackend2.accept();
                    Thread.ofVirtual().start(() -> {
                        try (socket) {
                            if (socket.getInputStream().readNBytes(1).length == 0) {
                                return;
                            }
                            socket.getOutputStream().write(tcpReply2);
                            socket.getOutputStream().flush();
                            socket.shutdownOutput();
                            socket.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
                        } catch (IOException ignored) {
                            // 对端断开等 IO 异常按连接结束处理
                        }
                    });
                } catch (IOException e) {
                    return;
                }
            }
        });

        Thread.ofVirtual().name("fake-http-backend").start(() -> {
            while (!httpBackend.isClosed()) {
                try {
                    Socket socket = httpBackend.accept();
                    Thread.ofVirtual().start(() -> {
                        try (socket) {
                            // 收到的请求头回显进响应体（供断言代理信息头注入结果）
                            String receivedHead = readUntilHeaderEnd(socket.getInputStream());
                            byte[] body = (HTTP_REPLY_BODY + "\n" + receivedHead)
                                    .getBytes(StandardCharsets.UTF_8);
                            String head = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: "
                                    + body.length + "\r\nConnection: close\r\n\r\n";
                            socket.getOutputStream().write(head.getBytes(StandardCharsets.UTF_8));
                            socket.getOutputStream().write(body);
                            socket.getOutputStream().flush();
                            socket.shutdownOutput();
                        } catch (IOException ignored) {
                            // 对端断开等 IO 异常按连接结束处理
                        }
                    });
                } catch (IOException e) {
                    return;
                }
            }
        });

        Thread.ofVirtual().name("fake-ws-backend").start(() -> {
            while (!wsBackend.isClosed()) {
                try {
                    Socket socket = wsBackend.accept();
                    Thread.ofVirtual().start(() -> {
                        try (socket) {
                            readUntilHeaderEnd(socket.getInputStream());
                            socket.getOutputStream().write(WS_UPGRADE_RESPONSE.getBytes(StandardCharsets.UTF_8));
                            socket.getOutputStream().flush();
                            // 升级完成后逐块原样回显后续 WS 帧字节，直到对端关闭
                            java.io.InputStream in = socket.getInputStream();
                            byte[] echo = new byte[2048];
                            int n;
                            while ((n = in.read(echo)) != -1) {
                                socket.getOutputStream().write(echo, 0, n);
                                socket.getOutputStream().flush();
                            }
                        } catch (IOException ignored) {
                            // 对端断开等 IO 异常按连接结束处理
                        }
                    });
                } catch (IOException e) {
                    return;
                }
            }
        });

        Thread.ofVirtual().name("fake-udp-backend").start(() -> {
            byte[] buf = new byte[2048];
            DatagramPacket packet = new DatagramPacket(buf, buf.length);
            while (!udpBackend.isClosed()) {
                try {
                    udpBackend.receive(packet);
                    String received = new String(packet.getData(), packet.getOffset(),
                            packet.getLength(), StandardCharsets.UTF_8);
                    byte[] reply = (UDP_REPLY_PREFIX + received).getBytes(StandardCharsets.UTF_8);
                    udpBackend.send(new DatagramPacket(reply, reply.length, packet.getSocketAddress()));
                } catch (IOException e) {
                    return;
                }
            }
        });
    }

    /** 读 HTTP 请求头直到 \r\n\r\n 或流结束，返回收到的头部原文（请求体很小，逐字节读取即可） */
    private static String readUntilHeaderEnd(InputStream in) throws IOException {
        final String delimiter = "\r\n\r\n";
        StringBuilder head = new StringBuilder();
        int matched = 0;
        int c;
        while ((c = in.read()) != -1) {
            head.append((char) c);
            matched = (c == delimiter.charAt(matched)) ? matched + 1
                    : (c == '\r' ? 1 : 0);
            if (matched == delimiter.length()) {
                return head.toString();
            }
        }
        return head.toString();
    }

    @AfterAll
    @DisplayName("停掉 agent/服务端/假后端并清理临时目录")
    static void tearDown() {
        if (agent != null) {
            agent.stop();
        }
        if (server != null) {
            server.stop();
        }
        shutdownLatencyProbeQuietly();
        closeQuietly(tcpBackend);
        closeQuietly(tcpBackend2);
        closeQuietly(httpBackend);
        closeQuietly(wsBackend);
        closeQuietly(udpBackend);
        deleteRecursivelyQuietly(FAKE_HOME);
    }

    /**
     * 反射关闭 LatencyProbe 的调度线程池：该线程为非 daemon 且 ProxyServerContainer.stop()
     * 不会关闭它，若不处理会残留到 surefire fork 退出为止。
     */
    private static void shutdownLatencyProbeQuietly() {
        try {
            Field field = LatencyProbe.class.getDeclaredField("SCHEDULER");
            field.setAccessible(true);
            Object scheduler = field.get(AppContext.get().latencyProbe());
            ((ScheduledExecutorService) scheduler).shutdownNow();
        } catch (Throwable ignored) {
            // 清理失败不影响测试结论
        }
    }

    private static void closeQuietly(ServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 收尾失败忽略
            }
        }
    }

    private static void closeQuietly(DatagramSocket socket) {
        if (socket != null && !socket.isClosed()) {
            socket.close();
        }
    }

    private static void deleteRecursivelyQuietly(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // SQLite 连接可能仍持有 db 文件句柄，删除失败留给系统临时目录清理
        }
    }

    // ==================== 全链路断言用例 ====================

    @Test
    @Order(1)
    @DisplayName("TCP 映射全链路：用户 -> 外网端口 -> 服务端/agent 协议通道 -> 假后端回写")
    void tcpMappingFullChain() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", TCP_INET_PORT), 5_000);
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("ping-it".getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            byte[] reply = socket.getInputStream()
                    .readNBytes(TCP_REPLY.getBytes(StandardCharsets.UTF_8).length);
            assertThat(new String(reply, StandardCharsets.UTF_8))
                    .as("应收到假 TCP 后端回写的固定字节")
                    .isEqualTo(TCP_REPLY);
        }
    }

    @Test
    @Order(2)
    @DisplayName("vhost HTTP 全链路：Host 路由 -> 代理信息头注入 -> 假后端响应原路返回")
    void vhostHttpFullChain() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", VHOST_PORT), 5_000);
            socket.setSoTimeout(10_000);
            // 请求自带 XFF（模拟前置代理），服务端应追加而非覆盖
            String request = "GET / HTTP/1.1\r\nHost: " + DOMAIN + "\r\n"
                    + "X-Forwarded-For: 203.0.113.7\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            // Connection: close + 假后端 shutdownOutput，读至 EOF 即完整响应
            byte[] all = socket.getInputStream().readAllBytes();
            assertThat(new String(all, StandardCharsets.UTF_8))
                    .as("vhost 响应应包含假后端的状态行与响应体")
                    .contains("HTTP/1.1 200")
                    .contains(HTTP_REPLY_BODY)
                    // 代理信息头注入：XFF 追加合并、真实来源 IP、入口协议 http
                    .contains("X-Forwarded-For: 203.0.113.7, 127.0.0.1\r\n")
                    .contains("X-Real-IP: 127.0.0.1\r\n")
                    .contains("X-Forwarded-Proto: http\r\n");
        }
    }

    @Test
    @Order(6)
    @DisplayName("vhost WebSocket 全链路：升级请求透传 -> 101 响应 -> WS 帧字节透传回显")
    void vhostWebSocketFullChain() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", VHOST_PORT), 5_000);
            socket.setSoTimeout(10_000);
            String request = "GET /chat HTTP/1.1\r\nHost: " + WS_DOMAIN + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: aXR1bmxpbms=\r\nSec-WebSocket-Version: 13\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            // 升级响应头部应原样透传（含 101 状态行）
            String respHead = readUntilHeaderEnd(socket.getInputStream());
            assertThat(respHead)
                    .as("WebSocket 升级响应应原样透传")
                    .contains("HTTP/1.1 101 Switching Protocols")
                    .contains("Upgrade: websocket");
            // 升级后发送 WS 帧原始字节（透传不解析协议），断言假后端逐字节回显
            byte[] frame = "IT-WS-FRAME-PAYLOAD".getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(frame);
            socket.getOutputStream().flush();
            byte[] echo = socket.getInputStream().readNBytes(frame.length);
            assertThat(echo).as("WS 帧应经隧道原样回显").isEqualTo(frame);
        }
    }

    @Test
    @Order(3)
    @DisplayName("管理 API 全链路：/login 换 token -> /config/detail -> /metrics/get")
    void managementApiFlow() throws Exception {
        // 1) 登录
        JsonObject login = post("/login", "{\"username\":\"" + ADMIN_USER
                + "\",\"password\":\"" + ADMIN_PASSWORD + "\"}", null);
        assertThat(login.get("code").getAsInt()).isEqualTo(20000);
        token = login.get("data").getAsString();
        assertThat(token).isNotBlank();

        // 2) 配置详情：包含测试 clientKey、在线状态与三条映射
        JsonObject detail = post("/config/detail", "{}", cookie());
        assertThat(detail.get("code").getAsInt()).isEqualTo(20000);
        JsonObject mine = findClientByKey(detail.getAsJsonArray("data"), CLIENT_KEY);
        assertThat(mine).as("config/detail 应包含测试客户端 " + CLIENT_KEY).isNotNull();
        assertThat(mine.get("status").getAsInt()).as("客户端应处于在线状态").isEqualTo(1);
        JsonArray mappings = mine.getAsJsonArray("proxyMappings");
        assertThat(mappings).hasSize(6);
        // 分组标签：服务端归一化（去空白/去重/去空项）
        assertThat(mine.getAsJsonArray("tags")).as("tags 应归一化为 [prod, edge]")
                .containsExactly(new com.google.gson.JsonPrimitive("prod"), new com.google.gson.JsonPrimitive("edge"));
        JsonObject tcp = findMapping(mappings, "tcp");
        assertThat(tcp.get("inetPort").getAsInt()).isEqualTo(TCP_INET_PORT);
        assertThat(tcp.get("lan").getAsString()).isEqualTo("127.0.0.1:" + LAN_TCP_PORT);
        JsonObject udp = findMapping(mappings, "udp");
        assertThat(udp.get("inetPort").getAsInt()).isEqualTo(UDP_INET_PORT);
        assertThat(udp.get("lan").getAsString()).isEqualTo("127.0.0.1:" + LAN_UDP_PORT);
        JsonObject http = findMapping(mappings, "http");
        assertThat(http.get("host").getAsString()).isEqualTo(DOMAIN);
        assertThat(http.get("lan").getAsString()).isEqualTo("127.0.0.1:" + LAN_HTTP_PORT);

        // 3) 流量指标：TCP/vhost 链路已产生流量，按端口聚合的数据必须出现
        JsonObject metricsResp = post("/metrics/get", "{}", cookie());
        assertThat(metricsResp.get("code").getAsInt()).isEqualTo(20000);
        JsonArray metrics = metricsResp.getAsJsonArray("data");
        JsonObject tcpMetric = findMetric(metrics, TCP_INET_PORT);
        assertThat(tcpMetric).as("metrics 应包含 TCP 映射端口条目").isNotNull();
        assertThat(tcpMetric.get("readBytes").getAsLong())
                .as("TCP 端口应统计到用户上行流量").isGreaterThan(0);
        assertThat(findMetric(metrics, VHOST_PORT))
                .as("metrics 应包含 vhost 端口条目").isNotNull();
    }

    @Test
    @Order(4)
    @DisplayName("事件记录：/events/list 出现「客户端上线」且含协议版本 v1 协商文案")
    void eventsListContainsClientOnline() throws Exception {
        // 事件经异步线程持久化到 SQLite，/events/list 以库为准，故轮询直至可查询
        final JsonObject[] found = new JsonObject[1];
        await("事件列表出现客户端上线记录", 15_000, () -> {
            try {
                JsonObject resp = post("/events/list", "{\"limit\":200}", cookie());
                if (resp.get("code") == null || resp.get("code").getAsInt() != 20000) {
                    return false;
                }
                for (JsonElement element : resp.getAsJsonArray("data")) {
                    JsonObject event = element.getAsJsonObject();
                    if (CLIENT_KEY.equals(event.get("clientKey").getAsString())
                            && event.get("message").getAsString().contains("客户端上线")) {
                        found[0] = event;
                        return true;
                    }
                }
                return false;
            } catch (Exception e) {
                return false; // 轮询期间的瞬时异常按未命中处理
            }
        });

        assertThat(found[0]).as("应存在 clientKey=" + CLIENT_KEY + " 的客户端上线事件").isNotNull();
        assertThat(found[0].get("type").getAsString()).isEqualTo("客户端");
        assertThat(found[0].get("level").getAsString()).isEqualTo("info");
        // 版本协商：AUTH data 携带 {"clientVersion":"0.2.0","protocolVersion":1}
        assertThat(found[0].get("message").getAsString()).contains("协议 v1");
    }

    @Test
    @Order(5)
    @DisplayName("UDP 映射全链路：DatagramSocket -> 外网端口(udp) -> agent 中继 -> 假 UDP 后端回显")
    void udpMappingEchoFullChain() throws Exception {
        String payload = "udp-echo-" + UUID.randomUUID();
        byte[] send = payload.getBytes(StandardCharsets.UTF_8);
        byte[] expect = (UDP_REPLY_PREFIX + payload).getBytes(StandardCharsets.UTF_8);

        try (DatagramSocket socket = new DatagramSocket(0)) {
            socket.setSoTimeout(2_000);
            DatagramPacket out = new DatagramPacket(send, send.length,
                    InetAddress.getByName("127.0.0.1"), UDP_INET_PORT);
            byte[] buf = new byte[2048];
            DatagramPacket in = new DatagramPacket(buf, buf.length);
            // UDP 会话建立存在异步窗口（CONNECT -> agent 中继 -> 数据通道绑定），
            // 以带超时 receive 的有限重试替代固定 sleep
            for (int attempt = 0; attempt < 10; attempt++) {
                socket.send(out);
                try {
                    socket.receive(in);
                    assertThat(Arrays.copyOf(in.getData(), in.getLength()))
                            .as("应收到假 UDP 后端的回显")
                            .containsExactly(expect);
                    return;
                } catch (SocketTimeoutException e) {
                    // 本轮未收到回显，继续重试
                }
            }
            throw new AssertionError("UDP 回显在重试窗口内未到达: " + payload);
        }
    }

    // ==================== 工具方法 ====================

    /** POST JSON 到管理台并解析响应（可选携带 cookie token） */
    private static JsonObject post(String path, String json, String cookie) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + WEB_PORT + path))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        HttpResponse<String> resp = HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(resp.statusCode()).as("HTTP 状态码应与 code/100 一致: " + path).isEqualTo(200);
        return JsonParser.parseString(resp.body()).getAsJsonObject();
    }

    private static String cookie() {
        assertThat(token).as("前置用例 /login 应已取得 token").isNotBlank();
        return "token=" + token;
    }

    /** POST JSON 到管理台（不校验状态码，供错误路径用例使用） */
    private static HttpResponse<String> postRaw(String path, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + WEB_PORT + path))
                .header("Content-Type", "application/json")
                .header("Cookie", cookie())
                .timeout(Duration.ofSeconds(15))
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** 轮询等待条件成立：200ms 间隔，超时即断言失败 */
    @Test
    @Order(7)
    @DisplayName("WebSocket 实时推送：握手鉴权 -> 5s 内收到客户端/连接快照")
    void realtimeWebSocketPush() throws Exception {
        // token 由 @Order(3) 的登录用例流水复用
        assertThat(token).as("依赖管理 API 用例已登录").isNotBlank();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", WEB_PORT), 5_000);
            socket.setSoTimeout(15_000);
            String upgrade = "GET /ws/realtime HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + WEB_PORT + "\r\n"
                    + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: aXR1bmxpbmstd3M=\r\nSec-WebSocket-Version: 13\r\n"
                    + "Cookie: token=" + token + "\r\n\r\n";
            socket.getOutputStream().write(upgrade.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            // 握手响应：101 Switching Protocols
            String head = readUntilHeaderEnd(socket.getInputStream());
            assertThat(head).as("WebSocket 握手应成功").contains("101 Switching Protocols");
            // 快照周期 5s：轮询读取文本帧直到出现 snapshot
            long deadline = System.currentTimeMillis() + 12_000;
            boolean gotSnapshot = false;
            while (System.currentTimeMillis() < deadline) {
                String frame = readWsTextFrame(socket.getInputStream());
                if (frame != null && frame.contains("snapshot") && frame.contains("clients")) {
                    gotSnapshot = true;
                    break;
                }
            }
            assertThat(gotSnapshot).as("应在快照周期内收到 clients 快照").isTrue();
        }
    }

    /** 读一个服务端文本帧（server->client 不掩码），非文本帧跳过，EOF 返回 null */
    private static String readWsTextFrame(java.io.InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 == -1) {
            return null;
        }
        int b1 = in.read();
        long length = b1 & 0x7F;
        if (length == 126) {
            length = (in.read() & 0xFF) << 8 | (in.read() & 0xFF);
        } else if (length == 127) {
            for (int i = 0; i < 8; i++) {
                length = length << 8 | (in.read() & 0xFF);
            }
        }
        byte[] payload = new byte[(int) length];
        int off = 0;
        while (off < payload.length) {
            int n = in.read(payload, off, payload.length - off);
            if (n == -1) {
                return null;
            }
            off += n;
        }
        // opcode 0x1 为文本帧，其余（pong/close 等）跳过内容继续等
        return (b0 & 0x0F) == 0x1 ? new String(payload, StandardCharsets.UTF_8) : "";
    }

    @Test
    @Order(8)
    @DisplayName("访问日志：TCP 连接关闭后落库，/accesslog/list 可查询到记录")
    void accessLogRecorded() throws Exception {
        // 访问日志异步落库，轮询直至出现 TCP 映射端口的记录
        final JsonObject[] found = new JsonObject[1];
        await("访问日志出现 TCP 端口记录", 15_000, () -> {
            try {
                JsonObject resp = post("/accesslog/list", "{\"limit\":200}", cookie());
                if (resp.get("code") == null || resp.get("code").getAsInt() != 20000) {
                    return false;
                }
                for (JsonElement element : resp.getAsJsonArray("data")) {
                    JsonObject row = element.getAsJsonObject();
                    if (row.get("port").getAsInt() == TCP_INET_PORT
                            && "127.0.0.1".equals(row.get("sourceIp").getAsString())
                            && row.get("readBytes").getAsLong() > 0) {
                        found[0] = row;
                        return true;
                    }
                }
                return false;
            } catch (Exception e) {
                return false;
            }
        });
        assertThat(found[0]).as("应记录到 TCP 映射的访问日志").isNotNull();
        assertThat(found[0].get("clientKey").getAsString()).isEqualTo(CLIENT_KEY);
        assertThat(found[0].get("lan").getAsString()).isEqualTo("127.0.0.1:" + LAN_TCP_PORT);
        assertThat(found[0].get("duration").getAsLong()).isGreaterThanOrEqualTo(0);
    }

    @Test
    @Order(9)
    @DisplayName("流量配额：写入超过日配额后连接被断开，新连接被 429 拒绝")
    void quotaExceededKillsConnection() throws Exception {
        byte[] chunk = new byte[64 * 1024];
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", TCP_INET_PORT), 5_000);
            socket.setSoTimeout(15_000);
            try {
                // 写入 2MB（配额 1MB），服务端在超限后断开该映射的用户连接。
                // 后端回包可能先于断开到达，排干输入直到 EOF 才算断开生效（窗口内未 EOF 即失败）
                for (int i = 0; i < 32; i++) {
                    socket.getOutputStream().write(chunk);
                    socket.getOutputStream().flush();
                }
                java.io.InputStream in = socket.getInputStream();
                long eofDeadline = System.currentTimeMillis() + 10_000;
                boolean eof = false;
                while (true) {
                    if (in.readNBytes(1).length == 0) {
                        eof = true;
                        break;
                    }
                    if (System.currentTimeMillis() > eofDeadline) {
                        break;
                    }
                }
                assertThat(eof).as("超限后服务端应在窗口内断开连接（读到 EOF）").isTrue();
            } catch (java.net.SocketTimeoutException e) {
                throw new AssertionError("等待服务端断开超时，配额断开未生效", e);
            } catch (IOException expected) {
                // 连接被强制断开时写/读抛 IOException，同样视为断开生效
            }
        }
        // 新连接被拒绝：HTTP 形式首包应收到 429 错误页
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", TCP_INET_PORT), 5_000);
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: quota-test\r\n\r\n"
                    .getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            byte[] resp = socket.getInputStream().readAllBytes();
            assertThat(new String(resp, StandardCharsets.UTF_8))
                    .as("新连接应被配额拒绝（HTTP 429）")
                    .contains("429");
        }
    }

    @Test
    @Order(10)
    @DisplayName("Prometheus /metrics：默认可读，配置 metrics.token 后需携带 token")
    void prometheusMetricsEndpoint() throws Exception {
        // 默认（未设置 metrics.token）允许匿名抓取
        HttpResponse<String> anonymous = httpGet("/metrics", null);
        assertThat(anonymous.statusCode()).isEqualTo(200);
        assertThat(anonymous.headers().firstValue("Content-Type").orElse(""))
                .contains("text/plain");
        assertThat(anonymous.body()).contains("tunlink_up 1");
        assertThat(anonymous.body()).contains("tunlink_clients_online");
        assertThat(anonymous.body()).contains("tunlink_port_bytes_total");

        // 设置 token 后：无 token 401；?token= 与 Authorization: Bearer 均可通过
        post("/settings/update", "{\"key\":\"metrics.token\",\"value\":\"it-metrics-secret\"}", cookie());
        assertThat(httpGet("/metrics", null).statusCode()).as("未携带 token 应 401").isEqualTo(401);
        assertThat(httpGet("/metrics?token=it-metrics-secret", null))
                .matches(r -> r.statusCode() == 200 && r.body().contains("tunlink_up 1"));
        assertThat(httpGet("/metrics", "Bearer it-metrics-secret"))
                .matches(r -> r.statusCode() == 200 && r.body().contains("tunlink_up 1"));

        // 还原为匿名可读，避免影响其他用例
        post("/settings/update", "{\"key\":\"metrics.token\",\"value\":\"\"}", cookie());
        assertThat(httpGet("/metrics", null).statusCode()).isEqualTo(200);
    }

    @Test
    @Order(11)
    @DisplayName("static_file 映射：服务端目录直接对外服务，目录穿越被 403 拒绝")
    void staticFileMappingServesDirectory() throws Exception {
        // 已存在文件：200 + 内容一致
        HttpResponse<String> ok = HTTP.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + SF_INET_PORT + "/hello.txt"))
                .timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(ok.statusCode()).as("static_file 应返回文件内容").isEqualTo(200);
        assertThat(ok.body()).isEqualTo("IT-STATIC-FILE-OK");

        // 无 index.html 的目录请求 → 404（与 frp static_file 行为一致）
        HttpResponse<String> dir = HTTP.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + SF_INET_PORT + "/"))
                .timeout(Duration.ofSeconds(15)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(dir.statusCode()).as("无 index.html 的目录应 404").isEqualTo(404);

        // 路径穿越被拒绝（HTTP 客户端会规范化 ../，故用原始 Socket 发送）
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", SF_INET_PORT), 5_000);
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("GET /../.tunlink/config.json HTTP/1.1\r\nHost: sf\r\nConnection: close\r\n\r\n"
                    .getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            String resp = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(resp).as("路径穿越应被 403 拒绝").contains("403");
            assertThat(resp).as("配置内容不得泄漏").doesNotContain("clientKey");
        }
    }

    @Test
    @Order(12)
    @DisplayName("STCP 加密映射：访客凭 secretKey 配对访问，错误密钥被拒绝")
    void stcpVisitorPairsViaSecretKey() throws Exception {
        // 正确密钥：本地连接 visitor 端口 → 服务端配对 → 提供方连 LAN TCP 假后端回写
        try (org.tunlink.client.VisitorContainer visitor =
                new org.tunlink.client.VisitorContainer("127.0.0.1", CMD_PORT, CLIENT_KEY, STCP_SECRET, VISITOR_PORT)) {
            visitor.start();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", VISITOR_PORT), 5_000);
                socket.setSoTimeout(15_000);
                socket.getOutputStream().write("IT-STCP-PING".getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().flush();
                byte[] resp = socket.getInputStream().readAllBytes();
                assertThat(new String(resp, StandardCharsets.UTF_8))
                        .as("STCP 访客应收到提供方内网服务的回包")
                        .contains(TCP_REPLY);
            }
        }

        // 错误密钥：服务端拒绝配对，本地连接被关闭且不泄漏后端数据
        try (org.tunlink.client.VisitorContainer badVisitor =
                new org.tunlink.client.VisitorContainer("127.0.0.1", CMD_PORT, CLIENT_KEY, "wrong-sk", VISITOR_PORT)) {
            badVisitor.start();
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress("127.0.0.1", VISITOR_PORT), 5_000);
                socket.setSoTimeout(10_000);
                try {
                    socket.getOutputStream().write("PING".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                } catch (IOException ignored) {
                    // 服务端拒绝很快，写入可能直接失败
                }
                byte[] resp = socket.getInputStream().readAllBytes();
                assertThat(resp).as("错误 secretKey 应被服务端拒绝（无后端数据）").isEmpty();
            }
        }
    }

    @Test
    @Order(14)
    @DisplayName("连接级审计：vhost 拒绝、登录失败、IP 封禁操作均落 audit_log 并可筛选查询")
    void auditRecordsConnectionsAndOps() throws Exception {
        // 1) vhost 无映射连接拒绝（conn.vhost / deny）
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", VHOST_PORT), 3000);
            socket.setSoTimeout(3000);
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: nosuch.example.com\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            byte[] resp = socket.getInputStream().readAllBytes();
            assertThat(resp).as("无映射域名应返回 404 错误页").isNotEmpty();
        }

        // 2) 登录失败（auth.login / deny）
        postRaw("/login", "{\"username\":\"admin\",\"password\":\"wrong-pass\"}");

        // 3) 手动封禁 + 解封（op.security / accept）
        assertThat(post("/ipblock/add", "{\"ip\":\"192.0.2.9\",\"note\":\"it-audit\"}", cookie())
                .get("code").getAsInt()).isEqualTo(20000);
        assertThat(post("/ipblock/remove", "{\"ip\":\"192.0.2.9\"}", cookie())
                .get("code").getAsInt()).isEqualTo(20000);

        // 4) audit_log 异步落库：轮询直至三类记录可见
        await("审计记录落库", 10_000, () -> {
            try {
                JsonObject all = post("/audit/list", "{\"limit\":200}", cookie());
                return all.getAsJsonArray("data").size() >= 3
                        && countAudit(all, "conn.vhost", "deny") >= 1
                        && countAudit(all, "auth.login", "deny") >= 1
                        && countAudit(all, "op.security", "accept") >= 2;
            } catch (Exception e) {
                return false;
            }
        });

        // 5) 筛选查询：action 前缀 + result 过滤
        JsonObject connDenies = post("/audit/list", "{\"limit\":50,\"action\":\"conn.\",\"result\":\"deny\"}", cookie());
        JsonObject vhost = findAudit(connDenies, "conn.vhost", "deny", "nosuch.example.com");
        assertThat(vhost).as("vhost 拒绝审计应含目标域名与来源 IP").isNotNull();
        assertThat(vhost.get("sourceIp").getAsString()).isEqualTo("127.0.0.1");
        assertThat(vhost.get("detail").getAsString()).contains("无映射");

        JsonObject loginDeny = post("/audit/list", "{\"limit\":50,\"action\":\"auth.login\",\"result\":\"deny\"}", cookie());
        JsonObject login = loginDeny.getAsJsonArray("data").get(0).getAsJsonObject();
        assertThat(login.get("actor").getAsString()).isEqualTo("admin");
        assertThat(login.get("sourceIp").getAsString()).isEqualTo("127.0.0.1");

        JsonObject opAccepts = post("/audit/list", "{\"limit\":50,\"action\":\"op.security\",\"result\":\"accept\"}", cookie());
        assertThat(findAudit(opAccepts, "op.security", "accept", "192.0.2.9"))
                .as("封禁/解封操作审计存在").isNotNull();
    }

    @Test
    @Order(15)
    @DisplayName("多后端负载均衡：双后端轮询分摊，故障后端自动剔除，恢复配置后单后端直通")
    void multiBackendLoadBalanceAndFailover() throws Exception {
        // 1) 更新配置：TCP 映射双后端（不带配额，避免 Order 9 已触发的配额拦截）
        JsonArray clients = new JsonArray();
        JsonObject client = new JsonObject();
        client.addProperty("name", "IT 集成客户端");
        client.addProperty("clientKey", CLIENT_KEY);
        JsonArray mappings = new JsonArray();
        JsonObject tcpMapping = mapping("tcp", TCP_INET_PORT, 0, null);
        tcpMapping.addProperty("lan", "127.0.0.1:" + LAN_TCP_PORT + ",127.0.0.1:" + LAN_TCP2_PORT);
        mappings.add(tcpMapping);
        mappings.add(mapping("udp", UDP_INET_PORT, LAN_UDP_PORT, null));
        mappings.add(mapping("http", null, LAN_HTTP_PORT, DOMAIN));
        mappings.add(mapping("http", null, LAN_WS_PORT, WS_DOMAIN));
        JsonObject sfMapping = mapping("static_file", SF_INET_PORT, 0, null);
        sfMapping.addProperty("lan", SF_ROOT.toString());
        mappings.add(sfMapping);
        JsonObject stcpMapping = mapping("stcp", null, LAN_TCP_PORT, null);
        stcpMapping.addProperty("secretKey", STCP_SECRET);
        mappings.add(stcpMapping);
        client.add("proxyMappings", mappings);
        clients.add(client);
        assertThat(post("/config/update", clients.toString(), cookie()).get("code").getAsInt())
                .as("多后端配置更新应成功").isEqualTo(20000);

        // 2) 轮询分摊：多次连接应命中两个后端（round-robin + 故障剔除均为健康池轮询）
        Set<String> replies = new java.util.HashSet<>();
        for (int i = 0; i < 4; i++) {
            String reply = tcpEcho();
            assertThat(reply).as("健康双后端下应收到回包").isIn(TCP_REPLY, TCP_REPLY2);
            replies.add(reply);
        }
        assertThat(replies).as("双后端轮询应覆盖两个假后端")
                .containsExactlyInAnyOrder(TCP_REPLY, TCP_REPLY2);

        // 3) 故障剔除：第二后端改为不可达端口；不可达后端被标记后自动跳过
        JsonArray failoverClients = clients.deepCopy();
        JsonObject failoverTcp = failoverClients.get(0).getAsJsonObject()
                .getAsJsonArray("proxyMappings").get(0).getAsJsonObject();
        failoverTcp.addProperty("lan", "127.0.0.1:" + LAN_TCP_PORT + ",127.0.0.1:" + LAN_DEAD_PORT);
        assertThat(post("/config/update", failoverClients.toString(), cookie()).get("code").getAsInt())
                .isEqualTo(20000);
        // 轮询至命中健康后端（首次可能选中故障后端被断开）；故障标记冷却期内后续全部走健康后端
        await("故障后端剔除", 15_000, () -> {
            try {
                String first = tcpEchoQuietly();
                return TCP_REPLY.equals(first) && TCP_REPLY.equals(tcpEchoQuietly())
                        && TCP_REPLY.equals(tcpEchoQuietly());
            } catch (Exception e) {
                return false;
            }
        });

        // 4) 恢复单后端配置。不带日配额：Order 9 已把当日用量打到超限（按天持久化），
        //    重新带 quotaDailyMb=1 会让后续连接全部被 429 拒绝；本用例是最后一个测试，无需还原配额
        JsonArray restored = new JsonArray();
        JsonObject restoredClient = new JsonObject();
        restoredClient.addProperty("name", "IT 集成客户端");
        restoredClient.addProperty("clientKey", CLIENT_KEY);
        JsonArray restoredMappings = new JsonArray();
        JsonObject restoredTcp = mapping("tcp", TCP_INET_PORT, LAN_TCP_PORT, null);
        restoredMappings.add(restoredTcp);
        restoredMappings.add(mapping("udp", UDP_INET_PORT, LAN_UDP_PORT, null));
        restoredMappings.add(mapping("http", null, LAN_HTTP_PORT, DOMAIN));
        restoredMappings.add(mapping("http", null, LAN_WS_PORT, WS_DOMAIN));
        JsonObject restoredSf = mapping("static_file", SF_INET_PORT, 0, null);
        restoredSf.addProperty("lan", SF_ROOT.toString());
        restoredMappings.add(restoredSf);
        JsonObject restoredStcp = mapping("stcp", null, LAN_TCP_PORT, null);
        restoredStcp.addProperty("secretKey", STCP_SECRET);
        restoredMappings.add(restoredStcp);
        restoredClient.add("proxyMappings", restoredMappings);
        restored.add(restoredClient);
        assertThat(post("/config/update", restored.toString(), cookie()).get("code").getAsInt())
                .isEqualTo(20000);
        await("恢复后单后端直通", 15_000, () -> {
            try {
                return TCP_REPLY.equals(tcpEchoQuietly());
            } catch (Exception e) {
                return false;
            }
        });
    }

    /** 连接 TCP 映射并返回后端回包（断链/失败返回空串） */
    private static String tcpEcho() throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", TCP_INET_PORT), 5_000);
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write("ping-it".getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            byte[] reply = socket.getInputStream()
                    .readNBytes(Math.max(TCP_REPLY.length(), TCP_REPLY2.length()));
            return new String(reply, StandardCharsets.UTF_8).trim();
        }
    }

    /** 连接 TCP 映射，失败/断开返回空串（故障剔除轮询用） */
    private static String tcpEchoQuietly() {
        try {
            return tcpEcho();
        } catch (Exception e) {
            return "";
        }
    }

    /** 统计审计结果中满足 action+result 的记录数 */
    private static int countAudit(JsonObject resp, String action, String result) {
        int count = 0;
        for (var e : resp.getAsJsonArray("data")) {
            JsonObject row = e.getAsJsonObject();
            if (action.equals(row.get("action").getAsString())
                    && result.equals(row.get("result").getAsString())) {
                count++;
            }
        }
        return count;
    }

    /** 找到 target 匹配的审计记录 */
    private static JsonObject findAudit(JsonObject resp, String action, String result, String target) {
        for (var e : resp.getAsJsonArray("data")) {
            JsonObject row = e.getAsJsonObject();
            if (action.equals(row.get("action").getAsString())
                    && result.equals(row.get("result").getAsString())
                    && target.equals(row.get("target").getAsString())) {
                return row;
            }
        }
        return null;
    }

    @Test
    @Order(13)
    @DisplayName("ACME 自动证书：默认未配置，保存接口校验邮箱，状态接口返回配置")
    void acmeStatusAndSaveValidation() throws Exception {
        // 默认未配置：enabled=false，state=IDLE
        JsonObject status = post("/acme/status", "{}", cookie());
        assertThat(status.get("code").getAsInt()).isEqualTo(20000);
        assertThat(status.getAsJsonObject("data").get("enabled").getAsBoolean()).isFalse();
        assertThat(status.getAsJsonObject("data").get("state").getAsString()).isEqualTo("IDLE");

        // 未配置域名时不允许触发签发（400 参数错误）
        HttpResponse<String> issue = postRaw("/acme/issue", "{}");
        assertThat(issue.statusCode()).as("未配置时触发应 400").isEqualTo(400);
        assertThat(JsonParser.parseString(issue.body()).getAsJsonObject().get("message").getAsString())
                .contains("请先配置");

        // 配置了域名但缺邮箱 → 校验拒绝（400）
        HttpResponse<String> noEmail = postRaw("/acme/save",
                "{\"email\":\"\",\"domains\":\"acme.example.com\",\"staging\":true}");
        assertThat(noEmail.statusCode()).as("缺邮箱应 400").isEqualTo(400);
        assertThat(JsonParser.parseString(noEmail.body()).getAsJsonObject().get("message").getAsString())
                .contains("邮箱");

        // 保存合法配置：域名归一化（小写/去空），enabled=true
        assertThat(post("/acme/save", "{\"email\":\"it@example.com\",\"domains\":\"ACME.Example.com, acme.example.com\",\"staging\":true}", cookie())
                .get("code").getAsInt()).isEqualTo(20000);
        JsonObject updated = post("/acme/status", "{}", cookie()).getAsJsonObject("data");
        assertThat(updated.get("enabled").getAsBoolean()).isTrue();
        assertThat(updated.get("domains").getAsString()).isEqualTo("acme.example.com");
        assertThat(updated.get("staging").getAsBoolean()).isTrue();

        // 清理配置，恢复默认（不触发真实 Let's Encrypt 交互）
        post("/acme/save", "{\"email\":\"\",\"domains\":\"\",\"staging\":false}", cookie());
        assertThat(post("/acme/status", "{}", cookie()).getAsJsonObject("data")
                .get("enabled").getAsBoolean()).isFalse();
    }

    /** GET 管理台（Prometheus 端点用） */
    private static HttpResponse<String> httpGet(String pathAndQuery, String bearer) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + WEB_PORT + pathAndQuery))
                .timeout(Duration.ofSeconds(15))
                .GET();
        if (bearer != null) {
            builder.header("Authorization", bearer);
        }
        return HTTP.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void await(String what, long timeoutMillis, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertThat(condition.getAsBoolean()).as("等待超时: " + what).isTrue();
    }

    private static JsonObject findClientByKey(JsonArray clients, String clientKey) {
        for (JsonElement element : clients) {
            JsonObject client = element.getAsJsonObject();
            if (clientKey.equals(client.get("clientKey").getAsString())) {
                return client;
            }
        }
        return null;
    }

    private static JsonObject findMapping(JsonArray mappings, String type) {
        for (JsonElement element : mappings) {
            JsonObject mapping = element.getAsJsonObject();
            if (type.equals(mapping.get("type").getAsString())) {
                return mapping;
            }
        }
        return null;
    }

    private static JsonObject findMetric(JsonArray metrics, int port) {
        for (JsonElement element : metrics) {
            JsonObject metric = element.getAsJsonObject();
            if (metric.get("port") != null && !metric.get("port").isJsonNull()
                    && metric.get("port").getAsInt() == port) {
                return metric;
            }
        }
        return null;
    }
}
