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
    private static final String ADMIN_USER = "admin";
    private static final String ADMIN_PASSWORD = "it-pass-123";
    /** TCP 假后端回写的固定字节 */
    private static final String TCP_REPLY = "IT-TCP-BACKEND-OK";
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

    // ==================== 环境准备（必须先于一切生产类加载） ====================

    static {
        try {
            FAKE_HOME = Files.createTempDirectory("tunlink-it-");
            // ProxyConfig.CONFIG_FILE / SqliteStore.DB_FILE / ClientStateManager.STATE_FILE
            // 都是类加载时按 user.home 固化的静态常量，必须在触发这些类加载前设置
            System.setProperty("user.home", FAKE_HOME.toString());

            // 一次性探测 7 个随机空闲端口（同时打开保证互不重复），取完统一关闭
            String[] keys = {"CMD_PORT", "WEB_PORT", "VHOST_PORT", "TCP_INET_PORT",
                    "UDP_INET_PORT", "LAN_TCP_PORT", "LAN_UDP_PORT", "LAN_HTTP_PORT"};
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

            // 服务端代理映射配置（生产格式最小集：ClientDef/MappingDef 字段）
            Path confDir = FAKE_HOME.resolve(".tunlink");
            Files.createDirectories(confDir);
            JsonArray mappings = new JsonArray();
            mappings.add(mapping("tcp", TCP_INET_PORT, LAN_TCP_PORT, null));
            mappings.add(mapping("udp", UDP_INET_PORT, LAN_UDP_PORT, null));
            mappings.add(mapping("http", null, LAN_HTTP_PORT, DOMAIN));
            JsonObject client = new JsonObject();
            client.addProperty("name", "IT 集成客户端");
            client.addProperty("clientKey", CLIENT_KEY);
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
    private static ServerSocket httpBackend;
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
        httpBackend = new ServerSocket(LAN_HTTP_PORT, 50, InetAddress.getByName("127.0.0.1"));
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

        Thread.ofVirtual().name("fake-http-backend").start(() -> {
            while (!httpBackend.isClosed()) {
                try {
                    Socket socket = httpBackend.accept();
                    Thread.ofVirtual().start(() -> {
                        try (socket) {
                            readUntilHeaderEnd(socket.getInputStream());
                            byte[] body = HTTP_REPLY_BODY.getBytes(StandardCharsets.UTF_8);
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

    /** 读 HTTP 请求头直到 \r\n\r\n 或流结束（请求体很小，逐字节读取即可） */
    private static void readUntilHeaderEnd(InputStream in) throws IOException {
        final String delimiter = "\r\n\r\n";
        int matched = 0;
        int c;
        while ((c = in.read()) != -1) {
            matched = (c == delimiter.charAt(matched)) ? matched + 1
                    : (c == '\r' ? 1 : 0);
            if (matched == delimiter.length()) {
                return;
            }
        }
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
        closeQuietly(httpBackend);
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
    @DisplayName("vhost HTTP 全链路：Host 路由 -> 假后端响应原路返回")
    void vhostHttpFullChain() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", VHOST_PORT), 5_000);
            socket.setSoTimeout(10_000);
            String request = "GET / HTTP/1.1\r\nHost: " + DOMAIN + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
            // Connection: close + 假后端 shutdownOutput，读至 EOF 即完整响应
            byte[] all = socket.getInputStream().readAllBytes();
            assertThat(new String(all, StandardCharsets.UTF_8))
                    .as("vhost 响应应包含假后端的状态行与响应体")
                    .contains("HTTP/1.1 200")
                    .contains(HTTP_REPLY_BODY);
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
        assertThat(mappings).hasSize(3);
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

    /** 轮询等待条件成立：200ms 间隔，超时即断言失败 */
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
