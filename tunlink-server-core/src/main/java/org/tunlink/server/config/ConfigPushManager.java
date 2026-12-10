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

package org.tunlink.server.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.server.ProxyChannelManager;
import org.tunlink.server.metrics.EventRecorder;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import io.netty.channel.Channel;

/**
 * 客户端配置在线下发：
 * <ul>
 *   <li>客户端上线 / 代理配置热更新时，向在线客户端推送生效映射清单（CONFIG_PUSH）；</li>
 *   <li>密钥在线轮换：向客户端推送新密钥，客户端持久化后回 ACK，服务端才提交配置变更；
 *       客户端重连即用新密钥，无 ACK 则自动放弃，避免客户端失联。</li>
 * </ul>
 *
 * <p>兼容性：旧版客户端收到未知类型消息按忽略处理，不受影响。
 *
 */
public class ConfigPushManager {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigPushManager.class);

    /** 轮换 ACK 等待上限 */
    private static final long ROTATE_ACK_TIMEOUT_SECONDS = 15;

    private final Map<String, CountDownLatch> PENDING_ACK = new ConcurrentHashMap<>();

    private final ProxyChannelManager channels;
    private final ProxyConfig config;
    private final EventRecorder events;

    public ConfigPushManager(ProxyChannelManager channels, ProxyConfig config, EventRecorder events) {
        this.channels = channels;
        this.config = config;
        this.events = events;
    }

    /**
     * 构建下发到客户端的配置 JSON：{clientKey, mappings:[{name,type,inetPort,portTo,host,lan,enabled,allowIps}]}。
     */
    public String buildConfigJson(String clientKey) {
        JsonObject root = new JsonObject();
        root.addProperty("clientKey", clientKey);
        JsonArray mappings = new JsonArray();
        for (ClientDef client : config.getClients()) {
            if (!client.clientKey().equals(clientKey)) {
                continue;
            }
            for (MappingDef m : client.proxyMappings()) {
                JsonObject o = new JsonObject();
                o.addProperty("name", m.name() == null ? "" : m.name());
                o.addProperty("type", m.typeOrDefault());
                if (m.inetPort() != null) {
                    o.addProperty("inetPort", m.inetPort());
                }
                if (m.portTo() != null) {
                    o.addProperty("portTo", m.portTo());
                }
                if (m.host() != null) {
                    o.addProperty("host", m.host());
                }
                o.addProperty("lan", m.lan() == null ? "" : m.lan());
                o.addProperty("enabled", m.enabledOrTrue());
                o.addProperty("allowIps", m.allowIps() == null ? "" : m.allowIps());
                mappings.add(o);
            }
        }
        root.add("mappings", mappings);
        return Json.toJson(root);
    }

    /**
     * 向在线客户端推送当前生效配置（上线与配置热更新时调用）。
     */
    public void pushTo(String clientKey) {
        Channel channel = channels.getCmdChannel(clientKey);
        if (channel == null || !channel.isActive()) {
            return;
        }
        channel.writeAndFlush(new ProxyMessage(ProxyMessage.TYPE_CONFIG_PUSH, 0,
                "config", buildConfigJson(clientKey).getBytes(StandardCharsets.UTF_8)));
        LOG.info("config pushed to client {}", clientKey);
    }

    /**
     * 客户端 ACK 回调：释放等待中的轮换流程。
     */
    public void onAck(String clientKey, Channel channel) {
        CountDownLatch latch = PENDING_ACK.remove(clientKey);
        if (latch != null) {
            latch.countDown();
        }
        LOG.info("config ack from client {}, {}", clientKey, channel);
    }

    /**
     * 密钥在线轮换：新密钥下发 → 客户端持久化回 ACK → 提交配置（原子写盘）→
     * 旧通道按热更新规则断开，客户端用新密钥重连。
     *
     * @return 成功返回新密钥；失败返回 null 并记录事件
     */
    public synchronized String rotateKey(String oldKey) {
        Channel channel = channels.getCmdChannel(oldKey);
        if (channel == null || !channel.isActive()) {
            return null;
        }
        String newKey = "wq-" + UUID.randomUUID().toString().replace("-", "");
        if (config.getClientKeySet().contains(newKey)) {
            return null; // 理论上不可能（随机 UUID），防御性保护
        }

        JsonObject push = new JsonObject();
        push.addProperty("clientKey", newKey);
        JsonElement parsed = JsonParser.parseString(buildConfigJson(oldKey));
        push.add("mappings", parsed.getAsJsonObject().get("mappings"));

        CountDownLatch latch = new CountDownLatch(1);
        PENDING_ACK.put(oldKey, latch);
        try {
            channel.writeAndFlush(new ProxyMessage(ProxyMessage.TYPE_CONFIG_PUSH, 0,
                    "config", Json.toJson(push).getBytes(StandardCharsets.UTF_8))).syncUninterruptibly();
            if (!latch.await(ROTATE_ACK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                events.error(EventRecorder.TYPE_CLIENT, oldKey,
                        "密钥在线轮换失败：客户端未确认新密钥（超时），已放弃本次轮换");
                return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            PENDING_ACK.remove(oldKey);
            return null;
        } finally {
            PENDING_ACK.remove(oldKey);
        }

        // 客户端已确认持久化：提交配置变更
        if (!commitKeyChange(oldKey, newKey)) {
            events.error(EventRecorder.TYPE_CLIENT, oldKey, "密钥在线轮换失败：配置提交失败，已放弃本次轮换");
            return null;
        }
        events.info(EventRecorder.TYPE_CLIENT, newKey, "密钥在线轮换成功：客户端已持久化新密钥并自动重连");
        return newKey;
    }

    /**
     * 原子提交密钥变更：基于 Gson 树改写 config.json 中的 clientKey 后走 ProxyConfig.update
     * （校验 + 原子写盘 + 热更新联动断开旧通道）。
     */
    private boolean commitKeyChange(String oldKey, String newKey) {
        try {
            String json = Files.readString(ProxyConfig.CONFIG_FILE, StandardCharsets.UTF_8);
            JsonElement root = JsonParser.parseString(json);
            boolean found = false;
            for (JsonElement element : root.getAsJsonArray()) {
                JsonObject client = element.getAsJsonObject();
                if (oldKey.equals(client.get("clientKey").getAsString())) {
                    client.addProperty("clientKey", newKey);
                    found = true;
                }
            }
            if (!found) {
                return false;
            }
            config.update(root.toString());
            return true;
        } catch (Exception e) {
            LOG.error("commit key change failed, {} -> {}", oldKey, newKey, e);
            return false;
        }
    }

    /**
     * 推送给前端展示的客户端生效映射摘要（可选，供后续扩展）。
     */
    public List<Map<String, Object>> mappingsOf(String clientKey) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (ClientDef client : config.getClients()) {
            if (!client.clientKey().equals(clientKey)) {
                continue;
            }
            for (MappingDef m : client.proxyMappings()) {
                result.add(Map.of("type", m.typeOrDefault(), "lan", m.lan() == null ? "" : m.lan()));
            }
        }
        return result;
    }
}
