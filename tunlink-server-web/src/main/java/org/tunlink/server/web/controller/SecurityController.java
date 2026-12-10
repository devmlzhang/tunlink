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
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 安全管理 controller：IP 封禁列表/手动封禁/解封，连接级审计查询。
 *
 * <p>路由：/ipblock/list、/ipblock/add、/ipblock/remove、/audit/list。
 *
 */
public class SecurityController {

    private final AppContext app;

    public SecurityController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        // IP 封禁管理
        registry.register("/ipblock/list", req -> ApiResponse.okData(app.ipBlocker().list()));
        registry.register("/ipblock/add", this::handleIpBlockAdd);
        registry.register("/ipblock/remove", this::handleIpBlockRemove);
        // 连接级审计查询
        registry.register("/audit/list", this::handleAuditList);
    }

    /** 审计查询：body {limit, action(前缀), result} */
    private ApiResponse handleAuditList(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        int limit = params != null && params.get("limit") instanceof Number n ? n.intValue() : 100;
        String action = params != null && params.get("action") instanceof String s ? s : "";
        String result = params != null && params.get("result") instanceof String s ? s : "";
        return ApiResponse.okData(app.audit().list(limit, action, result));
    }

    /** 手动封禁 IP：body {"ip":"...","note":"..."} */
    private ApiResponse handleIpBlockAdd(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("ip") instanceof String ip) || ip.isBlank()) {
            return ApiResponse.invalidParams("缺少 IP");
        }
        String note = params.get("note") instanceof String s ? s : "";
        app.ipBlocker().addManual(ip.trim(), note);
        app.audit().record("op.security", "admin", ApiRequests.currentIp(), ip.trim(),
                "手动封禁" + (note.isEmpty() ? "" : "：" + note), AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("已封禁");
    }

    /** 解封 IP：body {"ip":"..."} */
    private ApiResponse handleIpBlockRemove(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("ip") instanceof String ip) || ip.isBlank()) {
            return ApiResponse.invalidParams("缺少 IP");
        }
        app.ipBlocker().remove(ip.trim());
        app.audit().record("op.security", "admin", ApiRequests.currentIp(), ip.trim(),
                "解封", AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("已解封");
    }
}
