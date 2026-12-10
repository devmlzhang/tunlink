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
 * 事件记录 controller：事件列表查询与清空。
 *
 * <p>路由：/events/list、/events/clear。
 *
 */
public class EventsController {

    private final AppContext app;

    public EventsController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        registry.register("/events/list", this::handleEventsList);
        registry.register("/events/clear", req -> {
            app.events().clear();
            return ApiResponse.okMessage("success");
        });
    }

    /**
     * 事件列表：body 可空或 {"limit":N}，默认 200 条，新事件在前。
     */
    private ApiResponse handleEventsList(FullHttpRequest request) {
        int limit = 200;
        String level = "";
        String keyword = "";
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params != null) {
            if (params.get("limit") instanceof Number n && n.intValue() > 0) {
                limit = n.intValue();
            }
            if (params.get("level") instanceof String s) {
                level = s;
            }
            if (params.get("keyword") instanceof String s) {
                keyword = s;
            }
        }
        return ApiResponse.okData(app.events().list(limit, level, keyword));
    }
}
