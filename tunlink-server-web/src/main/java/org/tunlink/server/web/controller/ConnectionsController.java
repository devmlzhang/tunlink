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

import java.util.Map;

import org.tunlink.common.Json;
import org.tunlink.server.AppContext;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 连接查看 controller：在线连接列表与手动断开。
 *
 * <p>路由：/connections/list、/connections/kick。
 *
 */
public class ConnectionsController {

    private final AppContext app;

    public ConnectionsController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        // 连接查看器
        registry.register("/connections/list", req -> ApiResponse.okData(app.channels().listConnections()));
        registry.register("/connections/kick", this::handleConnectionKick);
        // 访问日志：body {"limit":200,"clientKey":"","port":null}
        registry.register("/accesslog/list", this::handleAccessLogList);
    }

    /** 访问日志查询：clientKey/port 可选过滤 */
    private ApiResponse handleAccessLogList(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        int limit = params != null && params.get("limit") instanceof Number n ? n.intValue() : 200;
        String clientKey = params != null && params.get("clientKey") instanceof String s
                && !s.isBlank() ? s.trim() : null;
        Integer port = params != null && params.get("port") instanceof Number n ? n.intValue() : null;
        return ApiResponse.okData(app.accessLog().list(limit, clientKey, port));
    }

    /** 踢掉连接：body {"clientKey":"...","userId":"..."} */
    private ApiResponse handleConnectionKick(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("clientKey") instanceof String clientKey)
                || !(params.get("userId") instanceof String userId)) {
            return ApiResponse.invalidParams("缺少 clientKey 或 userId");
        }
        boolean kicked = app.channels().kickConnection(clientKey, userId);
        if (kicked) {
            app.events().info(EventRecorder.TYPE_CLIENT, clientKey,
                    "管理员手动断开连接 userId=" + userId);
            return ApiResponse.okMessage("已断开");
        }
        return ApiResponse.invalidParams("连接不存在或客户端已离线");
    }
}
