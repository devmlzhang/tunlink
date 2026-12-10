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

package org.tunlink.server.metrics;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.server.ProxyChannelManager;
import org.tunlink.server.config.ProxyConfig;

import com.google.gson.JsonParser;
import com.google.gson.reflect.TypeToken;

import io.netty.channel.Channel;

/**
 * 延迟探测：
 * <ul>
 *   <li>服务端 ↔ 客户端 RTT：每 10 秒经协议通道发 ping，客户端原样回 pong，
 *       指数平滑后按 clientKey 记录，随 /config/detail 下发展示；</li>
 *   <li>服务端 ↔ 内网服务 RTT（按需）：经协议通道下发探测目标列表，客户端
 *       逐个 TCP 连接计时后回传结果，供诊断定位"慢在哪一段"。</li>
 * </ul>
 *
 * <p>复用 CONFIG_PUSH / CONFIG_ACK 消息类型，以 uri 区分（ping / pong / lanprobe），
 * 旧版客户端收到未知 uri 按忽略处理，完全兼容。
 *
 */
public class LatencyProbe {

    private static final Logger LOG = LoggerFactory.getLogger(LatencyProbe.class);

    /** RTT 探测周期 */
    private static final long PROBE_INTERVAL_SECONDS = 10;
    /** 内网探测单目标超时（客户端侧） */
    private static final long LAN_PROBE_TIMEOUT_SECONDS = 8;

    /** clientKey -> 平滑 RTT（毫秒） */
    private final Map<String, Long> RTT = new ConcurrentHashMap<>();
    /** clientKey -> 最近一次 RTT（毫秒，0 表示尚未测得） */
    private final Map<String, Long> LAST_RTT = new ConcurrentHashMap<>();
    /** 等待 pong 的时间戳：clientKey -> 发送.nanoTime（毫秒） */
    private final Map<String, Long> PENDING_PING = new ConcurrentHashMap<>();
    /** 等待内网探测结果：clientKey -> latch */
    private final Map<String, CountDownLatch> PENDING_LAN_PROBE = new ConcurrentHashMap<>();
    /** clientKey -> 最近一次内网探测结果 */
    private final Map<String, List<Map<String, Object>>> LAN_PROBE_RESULTS = new ConcurrentHashMap<>();

    private final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "latency-probe"));

    private final ProxyChannelManager channels;
    private final ProxyConfig config;

    public LatencyProbe(ProxyChannelManager channels, ProxyConfig config) {
        this.channels = channels;
        this.config = config;
    }

    /** 启动周期探测 */
    public void start() {
        SCHEDULER.scheduleWithFixedDelay(this::probeAll,
                PROBE_INTERVAL_SECONDS, PROBE_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    private void probeAll() {
        for (Map.Entry<String, Channel> entry : Map.copyOf(onlineChannels()).entrySet()) {
            String clientKey = entry.getKey();
            long now = System.currentTimeMillis();
            PENDING_PING.put(clientKey, now);
            entry.getValue().writeAndFlush(new ProxyMessage(
                    ProxyMessage.TYPE_CONFIG_PUSH, 0, "ping",
                    String.valueOf(now).getBytes(StandardCharsets.UTF_8)));
        }
    }

    private Map<String, Channel> onlineChannels() {
        Map<String, Channel> result = new ConcurrentHashMap<>();
        for (String clientKey : config.getClientKeySet()) {
            Channel ch = channels.getCmdChannel(clientKey);
            if (ch != null && ch.isActive()) {
                result.put(clientKey, ch);
            }
        }
        return result;
    }

    /**
     * 客户端 pong 回调：计算 RTT 并做指数平滑。
     */
    public void onPong(String clientKey, String sentAtText) {
        Long sentAt = PENDING_PING.remove(clientKey);
        if (sentAt == null) {
            return;
        }
        long rtt = Math.max(0, System.currentTimeMillis() - parseLong(sentAtText, sentAt));
        LAST_RTT.put(clientKey, rtt);
        RTT.merge(clientKey, rtt, (prev, cur) -> Math.round(prev * 0.7 + cur * 0.3));
    }

    /**
     * 发起内网探测（按需）：下发目标列表并等待客户端回传结果。
     * @return 各目标探测结果 [{lan, ok, costMs, error}]
     */
    public List<Map<String, Object>> probeLan(String clientKey, List<String> targets) {
        Channel channel = channels.getCmdChannel(clientKey);
        if (channel == null || !channel.isActive()) {
            return null;
        }
        if (targets.isEmpty()) {
            return List.of();
        }
        StringBuilder json = new StringBuilder("{\"targets\":[");
        for (int i = 0; i < targets.size(); i++) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(targets.get(i).replace("\"", "")).append('"');
        }
        json.append("]}");

        CountDownLatch latch = new CountDownLatch(1);
        PENDING_LAN_PROBE.put(clientKey, latch);
        try {
            channel.writeAndFlush(new ProxyMessage(ProxyMessage.TYPE_CONFIG_PUSH, 0,
                    "lanprobe", json.toString().getBytes(StandardCharsets.UTF_8))).syncUninterruptibly();
            if (!latch.await(LAN_PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return List.of(Map.of("lan", "", "ok", false, "costMs", 0L, "error", "客户端探测超时"));
            }
            List<Map<String, Object>> results = LAN_PROBE_RESULTS.get(clientKey);
            return results == null ? List.of() : results;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            PENDING_LAN_PROBE.remove(clientKey);
        }
    }

    /**
     * 客户端内网探测结果回调。
     */
    public void onLanProbeResult(String clientKey, String data) {
        try {
            var root = JsonParser.parseString(data).getAsJsonObject();
            List<Map<String, Object>> results = Json.fromJson(
                    root.get("results").toString(), new TypeToken<List<Map<String, Object>>>() { }.getType());
            if (results != null) {
                LAN_PROBE_RESULTS.put(clientKey, results);
            }
        } catch (Exception e) {
            LOG.warn("parse lan probe result failed, {}", clientKey, e);
        }
        CountDownLatch latch = PENDING_LAN_PROBE.remove(clientKey);
        if (latch != null) {
            latch.countDown();
        }
    }

    /** 客户端当前平滑 RTT（毫秒），未测得返回 -1 */
    public long rttOf(String clientKey) {
        Long rtt = RTT.get(clientKey);
        return rtt == null ? -1 : rtt;
    }

    /** 客户端最近一次 RTT（毫秒），未测得返回 -1 */
    public long lastRttOf(String clientKey) {
        Long rtt = LAST_RTT.get(clientKey);
        return rtt == null ? -1 : rtt;
    }

    private long parseLong(String text, long fallback) {
        try {
            return Long.parseLong(text.trim());
        } catch (Exception e) {
            return fallback;
        }
    }
}
