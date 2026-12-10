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
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 日志 controller：服务端日志在线查看。
 *
 * <p>路由：/logs/tail。
 *
 */
public class SystemController {

    private final AppContext app;

    public SystemController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        // 一键诊断 / 日志在线查看
        registry.register("/logs/tail", this::handleLogTail);
    }

    /** 日志尾部：body {"lines":200,"keyword":"","level":""} */
    private ApiResponse handleLogTail(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        int lines = 200;
        String keyword = "";
        String level = "";
        if (params != null) {
            if (params.get("lines") instanceof Number n && n.intValue() > 0) {
                lines = n.intValue();
            }
            if (params.get("keyword") instanceof String s) {
                keyword = s;
            }
            if (params.get("level") instanceof String s) {
                level = s.toUpperCase();
            }
        }
        return ApiResponse.okData(app.logTail().tail(lines, keyword, level));
    }
}
