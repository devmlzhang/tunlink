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

import java.util.LinkedHashMap;
import java.util.Map;

import org.tunlink.common.Json;
import org.tunlink.server.AppContext;
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.ssl.acme.AcmeCertificateManager;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * ACME 自动证书 controller：配置保存、状态查询与手动触发签发。
 *
 * <p>路由：/acme/status、/acme/save、/acme/issue。
 *
 */
public class AcmeController {

    private final AppContext app;

    public AcmeController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        registry.register("/acme/status", this::handleStatus);
        registry.register("/acme/save", this::handleSave);
        registry.register("/acme/issue", this::handleIssue);
    }

    /** ACME 配置与签发状态 */
    private ApiResponse handleStatus(FullHttpRequest request) {
        AcmeCertificateManager acme = app.acme();
        SqliteStoreSafe store = new SqliteStoreSafe(app);
        Map<String, String> settings = store.settings();
        AcmeCertificateManager.Status status = acme.status();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("email", settings.getOrDefault(AcmeCertificateManager.KEY_EMAIL, ""));
        m.put("domains", settings.getOrDefault(AcmeCertificateManager.KEY_DOMAINS, ""));
        m.put("staging", acme.staging());
        m.put("enabled", acme.enabled());
        m.put("issuing", acme.issuing());
        m.put("state", status.state().name());
        m.put("message", status.message());
        m.put("lastIssueTime", status.lastIssueTime());
        m.put("expiresAt", status.expiresAt());
        m.put("certId", status.certId());
        return ApiResponse.okData(m);
    }

    /** 保存 ACME 配置：body {email, domains, staging} */
    private ApiResponse handleSave(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null) {
            return ApiResponse.invalidParams("参数为空");
        }
        String email = params.get("email") instanceof String s ? s.trim() : "";
        String domains = params.get("domains") instanceof String s ? s : "";
        boolean staging = Boolean.TRUE.equals(params.get("staging"));
        if (!email.isBlank() && !email.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            return ApiResponse.invalidParams("邮箱格式不正确");
        }
        if (!org.tunlink.server.ssl.acme.AcmeCertificateManager.normalizeDomains(domains).isEmpty()
                && email.isBlank()) {
            return ApiResponse.invalidParams("配置了域名时必须填写邮箱（Let's Encrypt 账号用）");
        }
        try {
            app.acme().saveConfig(email, domains, staging);
        } catch (Exception e) {
            return ApiResponse.systemError("保存失败: " + e.getMessage());
        }
        app.events().info(EventRecorder.TYPE_SYSTEM, "",
                "ACME 配置更新：域名 [" + domains + "]" + (staging ? "（Let's Encrypt 测试环境）" : ""));
        app.audit().record("op.acme", "admin", ApiRequests.currentIp(), domains,
                "ACME 配置更新" + (staging ? "（staging）" : ""), AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("success");
    }

    /** 手动触发签发/续期（异步执行，进度看 /acme/status） */
    private ApiResponse handleIssue(FullHttpRequest request) {
        if (!app.acme().enabled()) {
            return ApiResponse.invalidParams("请先配置邮箱与域名");
        }
        if (app.acme().issuing()) {
            return ApiResponse.invalidParams("已有签发任务进行中");
        }
        boolean started = app.acme().issueAsync();
        if (!started) {
            return ApiResponse.invalidParams("触发失败，请稍后重试");
        }
        app.audit().record("op.acme", "admin", ApiRequests.currentIp(), "",
                "手动触发证书签发", AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("已开始申请，请稍后刷新状态查看进度");
    }

    /** settings 读取的安全封装（存储不可用时空表） */
    private record SqliteStoreSafe(AppContext app) {
        Map<String, String> settings() {
            return app.store() == null ? Map.of() : app.store().getSettings();
        }
    }
}
