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
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.store.SqliteStore;
import org.tunlink.server.web.ApiDispatcher;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.LoginGuard;
import org.tunlink.server.web.RouteRegistry;
import org.tunlink.server.web.SessionManager;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 认证与会话 controller：登录/登出/改密/会话查看/强制下线。
 *
 * <p>路由：/login、/logout、/password/change、/sessions/list、/sessions/kick。
 *
 */
public class AuthController {

    private final AppContext app;
    private final SessionManager sessions;
    private final LoginGuard loginGuard;
    private final ApiDispatcher dispatcher;

    public AuthController(AppContext app, SessionManager sessions, LoginGuard loginGuard,
            ApiDispatcher dispatcher) {
        this.app = app;
        this.sessions = sessions;
        this.loginGuard = loginGuard;
        this.dispatcher = dispatcher;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        registry.register("/login", this::handleLogin);
        registry.register("/logout", req -> {
            sessions.remove(sessions.tokenOf(req));
            return ApiResponse.okMessage("success");
        });
        // 账号安全：修改密码 / 登录会话
        registry.register("/password/change", this::handlePasswordChange);
        registry.register("/sessions/list", req -> ApiResponse.okData(sessions.list()));
        registry.register("/sessions/kick", this::handleSessionKick);
    }

    private ApiResponse handleLogin(FullHttpRequest request) {
        String ip = dispatcher.requestIp();
        if (app.ipBlocker().blocked(ip)) {
            app.events().warn(EventRecorder.TYPE_SECURITY, ip, "IP 已被封禁，拒绝登录尝试");
            return ApiResponse.invalidParams("当前 IP 已被封禁，请 " + Math.max(app.ipBlocker().remainSeconds(ip), 0) + " 秒后再试");
        }
        Map<String, String> loginParams = Json.fromJson(
                ApiRequests.body(request), new TypeToken<Map<String, String>>() { }.getType());
        if (loginParams == null) {
            return ApiResponse.invalidParams("Error login info");
        }
        String username = loginParams.get("username");
        String password = loginParams.get("password");
        if (username == null || password == null) {
            return ApiResponse.invalidParams("Error username or password");
        }

        long locked = loginGuard.lockedSeconds(username);
        if (locked >= 0) {
            return ApiResponse.invalidParams("尝试次数过多，账号已临时锁定，请 " + locked + " 秒后再试");
        }

        if (loginGuard.check(username, password, ip)) {
            app.audit().record("auth.login", username, ip, "", "登录成功",
                    AuditRecorder.RESULT_ACCEPT);
            return ApiResponse.okData(sessions.create(ip));
        }
        app.audit().record("auth.login", username, ip, "", "密码错误或账号不存在",
                AuditRecorder.RESULT_DENY);
        return ApiResponse.invalidParams("Error username or password");
    }

    /** 修改管理密码：body {"oldPassword":"...","newPassword":"..."}，持久化到 settings */
    private ApiResponse handlePasswordChange(FullHttpRequest request) {
        Map<String, String> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, String>>() { }.getType());
        if (params == null || params.get("oldPassword") == null || params.get("newPassword") == null) {
            return ApiResponse.invalidParams("缺少参数");
        }
        String oldPassword = params.get("oldPassword");
        String newPassword = params.get("newPassword");
        if (!oldPassword.equals(loginGuard.currentPassword())) {
            return ApiResponse.invalidParams("原密码错误");
        }
        if (newPassword.length() < 6) {
            return ApiResponse.invalidParams("新密码至少 6 位");
        }
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.systemError("存储不可用");
        }
        store.setSetting(LoginGuard.KEY_PASSWORD, newPassword);
        app.events().info(EventRecorder.TYPE_SYSTEM, "", "管理密码已修改");
        app.audit().record("op.settings", "admin", ApiRequests.currentIp(), "password",
                "管理密码修改", AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("密码已修改，下次登录生效");
    }

    /** 强制下线：body {"token":"..."} */
    private ApiResponse handleSessionKick(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("token") instanceof String token)) {
            return ApiResponse.invalidParams("缺少 token");
        }
        String current = sessions.tokenOf(request);
        if (token.equals(current)) {
            return ApiResponse.invalidParams("不能强制下线当前会话，请使用退出登录");
        }
        boolean kicked = sessions.kick(token);
        app.events().info(EventRecorder.TYPE_SYSTEM, "",
                kicked ? "管理员强制下线了一个登录会话" : "强制下线失败：会话不存在");
        app.audit().record("op.security", "admin", ApiRequests.currentIp(), "session",
                kicked ? "强制下线会话 " + token : "强制下线失败（会话不存在）",
                kicked ? AuditRecorder.RESULT_ACCEPT : AuditRecorder.RESULT_DENY);
        return kicked ? ApiResponse.okMessage("已下线") : ApiResponse.invalidParams("会话不存在");
    }
}
