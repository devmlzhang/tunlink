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
import org.tunlink.server.metrics.AlarmNotifier;
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.store.SqliteStore;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 系统设置与告警 controller：设置读写与 Webhook 推送测试。
 *
 * <p>路由：/settings/get、/settings/update、/alarm/test。
 *
 */
public class SettingsController {

    private final AppContext app;

    public SettingsController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        // 系统设置与告警通知
        registry.register("/settings/get", req -> {
            SqliteStore store = app.store();
            return ApiResponse.okData(store == null ? Map.of() : store.getSettings());
        });
        registry.register("/settings/update", this::handleSettingsUpdate);
        registry.register("/alarm/test", this::handleAlarmTest);
    }

    /** 系统设置更新：body {"key":"...","value":"..."}，白名单键 */
    private ApiResponse handleSettingsUpdate(FullHttpRequest request) {
        Map<String, String> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, String>>() { }.getType());
        if (params == null || params.get("key") == null) {
            return ApiResponse.invalidParams("缺少 key");
        }
        String key = params.get("key");
        java.util.Set<String> allowed = java.util.Set.of(
                AlarmNotifier.KEY_ENABLED, AlarmNotifier.KEY_URL,
                AlarmNotifier.KEY_MIN_LEVEL, AlarmNotifier.KEY_CHANNEL,
                org.tunlink.server.web.PrometheusHandler.KEY_TOKEN);
        if (!allowed.contains(key)) {
            return ApiResponse.invalidParams("不支持的设置项: " + key);
        }
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.systemError("存储不可用");
        }
        store.setSetting(key, params.get("value") == null ? "" : params.get("value"));
        app.alarms().reload();
        app.events().info(EventRecorder.TYPE_SYSTEM, "",
                "设置更新：" + key + " = " + ("alarm.url".equals(key) ? "******" : params.get("value")));
        app.audit().record("op.settings", "admin", ApiRequests.currentIp(), key,
                "设置更新" + ("alarm.url".equals(key) ? "（值已脱敏）"
                        : "：" + params.get("value")), AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("success");
    }

    /** Webhook 推送测试（body 可带自定义 url，不落库） */
    private ApiResponse handleAlarmTest(FullHttpRequest request) {
        Map<String, String> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, String>>() { }.getType());
        String url = params != null ? params.get("url") : null;
        AlarmNotifier.TestResult result = app.alarms().sendTest(url);
        if (result.ok()) {
            return ApiResponse.okMessage("推送成功");
        }
        return ApiResponse.invalidParams("推送失败: " + result.error());
    }
}
