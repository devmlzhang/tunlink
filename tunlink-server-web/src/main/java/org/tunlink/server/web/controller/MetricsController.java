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

import java.util.List;
import java.util.Map;

import org.tunlink.common.Json;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.ClientDef;
import org.tunlink.server.config.MappingDef;
import org.tunlink.server.metrics.SystemInfoCollector;
import org.tunlink.server.store.SqliteStore;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.LoginGuard;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 指标与诊断 controller：流量指标/流量历史/内网探测/系统信息/一键诊断。
 *
 * <p>路由：/metrics/get、/metrics/getandreset、/traffic/history、/probe/lan、
 * /system/info、/diagnose。
 *
 */
public class MetricsController {

    private final AppContext app;
    private final LoginGuard loginGuard;

    public MetricsController(AppContext app, LoginGuard loginGuard) {
        this.app = app;
        this.loginGuard = loginGuard;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        registry.register("/metrics/get", req -> ApiResponse.okData(app.metrics().getAllMetrics()));
        registry.register("/metrics/getandreset", req -> ApiResponse.okData(app.metrics().getAndResetAllMetrics()));
        registry.register("/system/info", req -> ApiResponse.okData(SystemInfoCollector.collect()));
        // 延迟探测：按需探测客户端内网服务连通性与耗时
        registry.register("/probe/lan", this::handleProbeLan);
        // 流量历史图表
        registry.register("/traffic/history", this::handleTrafficHistory);
        registry.register("/diagnose", req -> ApiResponse.okData(org.tunlink.server.metrics.DiagnosticService.run(loginGuard)));
    }

    /**
     * 内网探测：body {"clientKey":"..."}。
     * 向客户端下发其全部映射的 lan 目标，客户端逐个 TCP 连接计时后回传。
     */
    private ApiResponse handleProbeLan(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("clientKey") instanceof String clientKey) || clientKey.isBlank()) {
            return ApiResponse.invalidParams("缺少 clientKey");
        }
        java.util.LinkedHashSet<String> targets = new java.util.LinkedHashSet<>();
        for (ClientDef client : app.config().getClients()) {
            if (!client.clientKey().equals(clientKey)) {
                continue;
            }
            for (MappingDef m : client.proxyMappings()) {
                if (m.enabledOrTrue() && m.lan() != null && !m.lan().isBlank()) {
                    targets.add(m.lan().trim());
                }
            }
        }
        if (targets.isEmpty()) {
            return ApiResponse.okData(List.of());
        }
        List<Map<String, Object>> results = app.latencyProbe().probeLan(
                clientKey, List.copyOf(targets));
        if (results == null) {
            return ApiResponse.invalidParams("客户端离线，无法探测");
        }
        return ApiResponse.okData(results);
    }

    /** 流量历史：body {"minutes":60,"port":null} */
    private ApiResponse handleTrafficHistory(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        long minutes = 60;
        Integer port = null;
        if (params != null) {
            if (params.get("minutes") instanceof Number n && n.intValue() > 0) {
                minutes = n.intValue();
            }
            if (params.get("port") instanceof Number n) {
                port = n.intValue();
            }
        }
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.okData(List.of());
        }
        long fromTime = System.currentTimeMillis() - minutes * 60_000;
        return ApiResponse.okData(store.queryTraffic(fromTime, port));
    }
}
