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

import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.tunlink.server.AppContext;
import org.tunlink.server.metrics.PrometheusTextRenderer;
import org.tunlink.server.store.SqliteStore;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

/**
 * GET /metrics：Prometheus 抓取端点（text/plain; version=0.0.4）。
 *
 * <p>鉴权：设置项 {@code metrics.token} 为空时允许匿名抓取（内网部署场景）；
 * 配置后必须以 {@code ?token=xxx} 查询参数或 {@code Authorization: Bearer xxx}
 * 携带正确 token，否则 401（公网部署建议配置 token）。
 *
 */
public final class PrometheusHandler {

    /** 鉴权 token 设置键（SettingsController 白名单内） */
    public static final String KEY_TOKEN = "metrics.token";

    private static final String SERVER_VS = "tunlink/0.2.0";

    /** 查询参数名 */
    private static final String QUERY_PARAM = "token";

    private PrometheusHandler() {
    }

    public static void serve(ChannelHandlerContext ctx, FullHttpRequest request, AppContext app) {
        String token = metricsToken(app);
        boolean authorized = token.isEmpty() || token.equals(queryToken(request))
                || token.equals(bearerToken(request));

        FullHttpResponse response;
        if (!authorized) {
            response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.UNAUTHORIZED,
                    Unpooled.wrappedBuffer("unauthorized".getBytes(StandardCharsets.UTF_8)));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain;charset=utf-8");
        } else {
            byte[] body = PrometheusTextRenderer.render(app).getBytes(StandardCharsets.UTF_8);
            response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                    Unpooled.wrappedBuffer(body));
            response.headers().set(HttpHeaderNames.CONTENT_TYPE,
                    "text/plain; version=0.0.4; charset=utf-8");
        }
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
        response.headers().set(HttpHeaderNames.SERVER, SERVER_VS);
        response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        StaticFileHandler.addSecurityHeaders(response.headers());

        ChannelFuture future = ctx.writeAndFlush(response);
        if (!io.netty.handler.codec.http.HttpUtil.isKeepAlive(request)) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    /** 设置中的鉴权 token（存储不可用视为空） */
    private static String metricsToken(AppContext app) {
        SqliteStore store = app.store();
        if (store == null) {
            return "";
        }
        String value = store.getSettings().get(KEY_TOKEN);
        return value == null ? "" : value.trim();
    }

    /** 查询参数 ?token=xxx（无该参数返回 null） */
    private static String queryToken(FullHttpRequest request) {
        String query = URI.create(request.uri()).getRawQuery();
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && QUERY_PARAM.equals(pair.substring(0, eq))) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    /** Authorization: Bearer xxx（非 Bearer 格式返回 null） */
    private static String bearerToken(FullHttpRequest request) {
        String auth = request.headers().get(HttpHeaderNames.AUTHORIZATION);
        if (auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return auth.substring(7).trim();
        }
        return null;
    }
}
