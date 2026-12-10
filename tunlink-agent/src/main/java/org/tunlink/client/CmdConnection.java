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

package org.tunlink.client;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;
import org.tunlink.common.Version;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;

/**
 * 指令连接管理：连接代理服务器 → 发送 AUTH 认证 → 指数退避重连。
 *
 * <p>重连策略与旧版一致：失败后 1s 起步 ×2 递增，封顶 60s 后回落到 1s。
 * 支持多服务端故障切换：server.host 配置逗号分隔的多个地址（host 或 host:port），
 * 每次重连轮换到下一台，主服务端不可达时自动切到备用服务端。
 *
 */
public class CmdConnection implements ChannelStatusListener {

    private static final Logger LOG = LoggerFactory.getLogger(CmdConnection.class);

    private static final long BACKOFF_INIT_MILLIS = 1000;
    private static final long BACKOFF_MAX_MILLIS = 60_000;

    private final Bootstrap bootstrap;
    /** 当前认证密钥（密钥在线轮换时可变，重连即用新密钥） */
    private volatile String clientKey;
    /** 可用服务端列表（元素 [host, port]），重连按序轮换实现故障切换 */
    private final String[][] servers;
    /** 当前使用的服务端下标 */
    private volatile int serverIndex;

    private long backoffMillis = BACKOFF_INIT_MILLIS;
    /** 防止 channelInactive 与连接失败同时触发双重重连 */
    private volatile boolean reconnecting;

    public CmdConnection(Bootstrap bootstrap, String clientKey, String[][] servers) {
        this.bootstrap = bootstrap;
        this.clientKey = clientKey;
        this.servers = servers.length == 0
                ? new String[][] {{"127.0.0.1", "4900"}} : servers;
    }

    /** 在线轮换更新认证密钥（当前连接不断开，重连时生效） */
    public void updateClientKey(String newKey) {
        this.clientKey = newKey;
    }

    public void connect() {
        String key = clientKey;
        String[] server = servers[serverIndex];
        String host = server[0];
        int port = Integer.parseInt(server[1]);
        bootstrap.connect(host, port).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                Channel channel = future.channel();
                // 数据通道必须连接到指令通道所在服务端，记录当前服务端地址
                DataChannelPool.setCmdChannel(channel, host, port);
                // 连接成功后发送 AUTH 认证（uri=clientKey，data 携带版本信息供服务端协商）
                channel.writeAndFlush(ProxyMessage.auth(0, key, versionInfo()));
                backoffMillis = BACKOFF_INIT_MILLIS;
                reconnecting = false;
                LOG.info("connect proxy server success, {} (server {}/{})",
                        channel, serverIndex + 1, servers.length);
            } else {
                LOG.warn("connect proxy server {}:{} failed (server {}/{})",
                        host, port, serverIndex + 1, servers.length, future.cause());
                advanceServer();
                scheduleReconnect();
            }
        });
    }

    /** 重连目标轮换到下一台服务端（单服务端配置时恒为首台） */
    private void advanceServer() {
        if (servers.length > 1) {
            serverIndex = (serverIndex + 1) % servers.length;
        }
    }

    /**
     * 解析 server.host 逗号分隔的多服务端地址，条目可为 host 或 host:port（省略端口用默认值）。
     */
    static String[][] parseServers(String hostsCsv, int defaultPort) {
        java.util.List<String[]> list = new java.util.ArrayList<>();
        for (String entry : hostsCsv.split(",")) {
            String s = entry.trim();
            if (s.isEmpty()) {
                continue;
            }
            int colon = s.lastIndexOf(':');
            // 仅单个冒号按 host:port 拆分（多个冒号视为 IPv6 裸地址，整段作 host）
            if (colon > 0 && s.indexOf(':') == colon) {
                list.add(new String[] {s.substring(0, colon), s.substring(colon + 1)});
            } else {
                list.add(new String[] {s, String.valueOf(defaultPort)});
            }
        }
        return list.toArray(new String[0][]);
    }

    /** AUTH 版本信息：{"clientVersion":"x.y.z","protocolVersion":1}（旧服务端忽略 data，兼容） */
    private static byte[] versionInfo() {
        Map<String, Object> info = new LinkedHashMap<>();
        info.put("clientVersion", Version.VERSION);
        info.put("protocolVersion", ProxyConstants.PROTOCOL_VERSION);
        return Json.toJson(info).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 指令通道断开回调：清场后轮换服务端重连。
     */
    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        advanceServer();
        scheduleReconnect();
    }

    private void scheduleReconnect() {
        synchronized (this) {
            if (reconnecting) {
                return;
            }
            reconnecting = true;
        }
        try {
            Thread.sleep(backoffMillis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        backoffMillis = Math.min(backoffMillis * 2, BACKOFF_MAX_MILLIS);
        reconnecting = false;
        connect();
    }
}
