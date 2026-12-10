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

package org.tunlink.server.web.controller;

import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.ClientDef;
import org.tunlink.server.config.MappingDef;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.BackendHealth;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.store.SqliteStore;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 代理配置 controller：客户端列表/配置更新/快照回滚/导出/密钥在线轮换。
 *
 * <p>路由：/config/detail、/config/update、/config/snapshots、/config/rollback、
 * /config/export、/client/rotateKey。
 *
 */
public class ConfigController {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigController.class);

    private final AppContext app;

    public ConfigController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        registry.register("/config/detail", this::handleConfigDetail);
        registry.register("/config/update", this::handleConfigUpdate);
        // 客户端配置在线下发：密钥在线轮换
        registry.register("/client/rotateKey", this::handleRotateKey);
        // 配置快照/回滚/导出
        registry.register("/config/snapshots", req -> {
            SqliteStore store = app.store();
            return ApiResponse.okData(store == null ? List.of() : store.listSnapshots());
        });
        registry.register("/config/rollback", this::handleConfigRollback);
        registry.register("/config/export", req -> {
            try {
                return ApiResponse.okData(java.nio.file.Files.readString(ProxyConfig.CONFIG_FILE));
            } catch (Exception e) {
                return ApiResponse.systemError("读取配置失败: " + e.getMessage());
            }
        });
    }

    /**
     * 客户端列表；status/clientIp/clientVersion/protocolVersion/onlineTime（1 在线 / 0 离线）为响应时动态字段，不持久化。
     * 供 /config/detail 与实时推送快照共用。
     */
    public List<Map<String, Object>> clientDetail() {
        List<ClientDef> clients = app.config().getClients();
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (ClientDef client : clients) {
            Channel channel = app.channels().getCmdChannel(client.clientKey());
            boolean online = channel != null;
            List<Map<String, Object>> mappings = new java.util.ArrayList<>();
            for (MappingDef m : client.proxyMappings()) {
                Map<String, Object> mm = new java.util.LinkedHashMap<>();
                mm.put("inetPort", m.inetPort());
                mm.put("lan", m.lan());
                mm.put("name", m.name() == null ? "" : m.name());
                mm.put("type", m.typeOrDefault());
                mm.put("portTo", m.portTo());
                mm.put("allowIps", m.allowIps());
                mm.put("enabled", m.enabledOrTrue());
                mm.put("host", m.host());
                mm.put("secretKey", m.secretKey() == null ? "" : m.secretKey());
                mm.put("health", aggregateHealth(m)[0]);
                mm.put("healthError", aggregateHealth(m)[1]);
                // 流量配额：配置上限 + 当前窗口用量（键与 QuotaManager 一致）
                mm.put("quotaDailyMb", m.quotaDailyMbOrZero());
                mm.put("quotaMonthlyMb", m.quotaMonthlyMbOrZero());
                mm.put("quotaUsage", app.quota().usageOf(
                        org.tunlink.server.config.MappingDef.TYPE_HTTP.equals(m.typeOrDefault()) && m.host() != null
                                ? "h:" + m.host() : "p:" + m.inetPort()));
                mappings.add(mm);
            }
            Map<String, Object> cm = new java.util.LinkedHashMap<>();
            cm.put("name", client.name() == null ? "" : client.name());
            cm.put("clientKey", client.clientKey());
            cm.put("proxyMappings", mappings);
            cm.put("tags", client.tagsOrEmpty());
            cm.put("status", online ? 1 : 0);
            cm.put("clientIp", online ? app.channels().channelRemoteIp(channel) : "");
            cm.put("clientVersion", online ? app.channels().channelClientVersion(channel) : "");
            cm.put("protocolVersion", online ? app.channels().channelProtocolVersion(channel) : 0);
            cm.put("onlineTime", online ? app.channels().channelOnlineTime(channel) : 0L);
            cm.put("latency", online ? app.latencyProbe().rttOf(client.clientKey()) : -1L);
            cm.put("lastRtt", online ? app.latencyProbe().lastRttOf(client.clientKey()) : -1L);
            result.add(cm);
        }
        return result;
    }

    /** 客户端列表（REST 入口） */
    private ApiResponse handleConfigDetail(FullHttpRequest request) {
        return ApiResponse.okData(clientDetail());
    }

    /**
     * 密钥在线轮换：body {"clientKey":"..."}。
     * 新密钥在线下发到客户端并等其持久化确认，成功返回新密钥（data 为新 key）。
     */
    private ApiResponse handleRotateKey(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("clientKey") instanceof String clientKey) || clientKey.isBlank()) {
            return ApiResponse.invalidParams("缺少 clientKey");
        }
        if (app.channels().getCmdChannel(clientKey) == null) {
            return ApiResponse.invalidParams("客户端离线，无法在线下发新密钥；请修改客户端配置文件后重启客户端");
        }
        String newKey = app.configPush().rotateKey(clientKey);
        if (newKey == null) {
            return ApiResponse.invalidParams("轮换失败：客户端未确认新密钥（超时）或配置提交失败，原密钥仍然有效");
        }
        app.audit().record("op.config", "admin", ApiRequests.currentIp(), clientKey,
                "密钥在线轮换", AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okData(Map.of("clientKey", newKey));
    }

    /** 回滚配置：body {"id":N} */
    private ApiResponse handleConfigRollback(FullHttpRequest request) {
        Long id = ApiRequests.parseLongParam(request);
        if (id == null) {
            return ApiResponse.invalidParams("缺少 id");
        }
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.systemError("存储不可用");
        }
        String content = store.getSnapshotContent(id);
        if (content == null) {
            return ApiResponse.invalidParams("快照不存在");
        }
        try {
            app.config().update(content);
        } catch (Exception ex) {
            return ApiResponse.invalidParams("回滚失败: " + ex.getMessage());
        }
        app.events().info(EventRecorder.TYPE_SYSTEM, "", "配置已回滚到快照 #" + id);
        app.audit().record("op.config", "admin", ApiRequests.currentIp(), "snapshot#" + id,
                "配置回滚", AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("已回滚");
    }

    private ApiResponse handleConfigUpdate(FullHttpRequest request) {
        String config = ApiRequests.body(request);
        Type type = new TypeToken<List<ClientDef>>() { }.getType();
        List<ClientDef> clients = Json.fromJson(config, type);
        if (clients == null) {
            return ApiResponse.invalidParams("Error json config");
        }
        try {
            // 保存前自动快照（保留最近 20 份，可回滚）
            SqliteStore store = app.store();
            if (store != null) {
                try {
                    if (java.nio.file.Files.exists(ProxyConfig.CONFIG_FILE)) {
                        store.saveSnapshot(System.currentTimeMillis(), "保存前自动快照",
                                java.nio.file.Files.readString(ProxyConfig.CONFIG_FILE));
                    }
                } catch (Exception snapshotEx) {
                    LOG.warn("config snapshot failed: {}", snapshotEx.getMessage());
                }
            }
            app.config().update(config);
        } catch (Exception ex) {
            LOG.error("config update error", ex);
            return ApiResponse.invalidParams(ex.getMessage());
        }
        // 端口绑定冲突提示：配置合法但部分端口被其他程序占用，对应映射暂不可用
        java.util.TreeSet<Integer> unbound = new java.util.TreeSet<>(app.config().getUserPorts());
        unbound.removeAll(app.boundUserPorts());
        app.audit().record("op.config", "admin", ApiRequests.currentIp(),
                clients.size() + " 个客户端", "配置更新（" + clients.size() + " 个客户端）",
                AuditRecorder.RESULT_ACCEPT);
        if (!unbound.isEmpty()) {
            return ApiResponse.okWithWarning(null, "以下公网端口绑定失败（可能被其他程序占用），对应映射暂不可用: " + unbound);
        }
        return ApiResponse.okMessage("success");
    }

    /** 聚合单条映射（含端口段）的后端健康状态：[status, error] */
    private String[] aggregateHealth(MappingDef m) {
        if (!m.enabledOrTrue()) {
            return new String[] {"off", null};
        }
        if (m.inetPort() == null) {
            // http 域名映射无独立端口，健康状态暂不追踪
            return new String[] {"unknown", null};
        }
        long okAt = 0;
        long failAt = 0;
        String error = null;
        for (int i = 0; i < m.rangeSize(); i++) {
            BackendHealth.State st = app.backendHealth().get(m.inetPort() + i);
            okAt = Math.max(okAt, st.okAt());
            if (st.failAt() > failAt) {
                failAt = st.failAt();
                error = st.error();
            }
        }
        if (failAt > okAt) {
            return new String[] {"fail", error};
        }
        return new String[] {okAt > 0 ? "ok" : "unknown", null};
    }
}
