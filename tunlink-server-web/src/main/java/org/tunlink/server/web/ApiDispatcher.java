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

package org.tunlink.server.web;

import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.web.controller.AcmeController;
import org.tunlink.server.web.controller.AuthController;
import org.tunlink.server.web.controller.CertController;
import org.tunlink.server.web.controller.ConfigController;
import org.tunlink.server.web.controller.ConnectionsController;
import org.tunlink.server.web.controller.EventsController;
import org.tunlink.server.web.controller.MetricsController;
import org.tunlink.server.web.controller.SecurityController;
import org.tunlink.server.web.controller.SettingsController;
import org.tunlink.server.web.controller.SystemController;

import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;

/**
 * API 分发器：装配 {@link RouteRegistry} 与各领域 controller，并执行鉴权 → 路由 → 异常兜底。
 *
 * <p>实例由组合根（ProxyServerContainer）构造并注入 {@link WebFrontController}；
 * 会话管理与登录防爆破的可变状态挂在本实例持有的 {@link SessionManager}/{@link LoginGuard} 上。
 *
 * <p>兼容契约：全部接口 POST-only；响应 {@code {code,message,data}}；
 * 登录返回 token 由前端写 cookie（服务端不 Set-Cookie）；token 全局单会话；
 * 兼容旧版 Authorization 明文头（格式 "username password"）。
 *
 * <p>具体业务 handler 位于 {@link org.tunlink.server.web.controller} 包的领域 controller，
 * 本类不再承载任何业务逻辑。
 *
 */
public class ApiDispatcher {

    private static final Logger LOG = LoggerFactory.getLogger(ApiDispatcher.class);

    private final RouteRegistry registry;
    private final SessionManager sessionManager;
    private final LoginGuard loginGuard;
    private final AppContext app;

    /** 请求来源 IP 存取见 ApiRequests（WebFrontController 在 dispatch 前设置） */
    /**
     * 装配：构造会话管理/登录防爆破与各领域 controller 并注册路由。
     */
    public ApiDispatcher(AppContext app) {
        this.app = app;
        this.sessionManager = new SessionManager();
        this.loginGuard = new LoginGuard(app);
        RouteRegistry reg = new RouteRegistry();
        new AuthController(app, sessionManager, loginGuard, this).register(reg);
        new ConfigController(app).register(reg);
        new MetricsController(app, loginGuard).register(reg);
        new EventsController(app).register(reg);
        new ConnectionsController(app).register(reg);
        new SettingsController(app).register(reg);
        new SecurityController(app).register(reg);
        new CertController(app).register(reg);
        new AcmeController(app).register(reg);
        new SystemController(app).register(reg);
        this.registry = reg;
    }

    /** 记录请求来源 IP（登录封禁判定与审计埋点用，WebFrontController 调用） */
    public void setRequestIp(String ip) {
        ApiRequests.setCurrentIp(ip);
    }

    /** 读取并清除请求来源 IP（登录接口 IP 封禁判定用，AuthController 调用） */
    public String requestIp() {
        return ApiRequests.takeCurrentIp();
    }

    /** 会话管理器（WebSocket 握手鉴权复用） */
    public SessionManager sessions() {
        return sessionManager;
    }

    /** 应用上下文（GET /metrics 等 POST 之外的端点复用） */
    public AppContext app() {
        return app;
    }

    /**
     * 执行请求：鉴权 → 路由 → 兜底 50000（旧版返回 null 导致上层 NPE 断连，此处修复）。
     */
    public ApiResponse dispatch(FullHttpRequest request) {
        try {
            authenticate(request);
            String path = java.net.URI.create(request.uri()).getPath();
            Function<FullHttpRequest, ApiResponse> handler = registry.handlerFor(path);
            if (handler == null) {
                return ApiResponse.apiNotFound();
            }
            LOG.info("handle request for api {}", path);
            return handler.apply(request);
        } catch (ApiException e) {
            return new ApiResponse(e.getCode(), e.getMessage(), null);
        } catch (Exception e) {
            LOG.error("request error", e);
            return ApiResponse.systemError("system error: " + e.getMessage());
        }
    }

    /**
     * /login 免鉴权，其余接口需要 cookie token（会话管理）或 Authorization 明文头。
     */
    private void authenticate(FullHttpRequest request) {
        if ("/login".equals(java.net.URI.create(request.uri()).getPath())) {
            return;
        }

        boolean authenticated = false;
        String token = sessionManager.tokenOf(request);
        if (token != null && sessionManager.validate(token)) {
            authenticated = true;
        }

        if (!authenticated) {
            // 兼容脚本调用：Authorization 明文头（格式 "username password"）
            String auth = request.headers().get(HttpHeaderNames.AUTHORIZATION);
            if (auth != null) {
                String[] authArr = auth.split(" ");
                ProxyConfig config = ProxyConfig.getInstance();
                if (authArr.length == 2 && authArr[0].equals(config.getConfigAdminUsername())
                        && authArr[1].equals(loginGuard.currentPassword())) {
                    authenticated = true;
                }
            }
        }

        if (!authenticated) {
            throw new ApiException(ApiResponse.CODE_UNAUTHORIZED);
        }
    }
}
