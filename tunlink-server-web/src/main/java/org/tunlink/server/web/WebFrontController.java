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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

/**
 * WEB 控制台请求入口：GET 走静态文件，POST 走 API 分发。
 *
 * <p>兼容契约：接口 POST-only；HTTP 状态码 = code/100。
 *
 */
public class WebFrontController extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final Logger LOG = LoggerFactory.getLogger(WebFrontController.class);

    private final ApiDispatcher dispatcher;

    public WebFrontController(ApiDispatcher dispatcher) {
        this.dispatcher = dispatcher;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        if (request.method() != HttpMethod.POST) {
            // GET /metrics 为 Prometheus 抓取端点，其余 GET 走静态文件
            if ("/metrics".equals(java.net.URI.create(request.uri()).getPath())) {
                PrometheusHandler.serve(ctx, request, dispatcher.app());
                return;
            }
            StaticFileHandler.serve(ctx, request);
            return;
        }

        // 记录请求来源 IP（登录封禁 / 会话管理用）
        dispatcher.setRequestIp(ctx.channel().remoteAddress() instanceof java.net.InetSocketAddress sa
                && sa.getAddress() != null ? sa.getAddress().getHostAddress() : "");
        ApiResponse response = dispatcher.dispatch(request);
        int httpStatus = response.code() / 100;
        byte[] content = Json.toJson(response).getBytes(java.nio.charset.StandardCharsets.UTF_8);

        FullHttpResponse httpResponse = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(httpStatus), Unpooled.wrappedBuffer(content));
        httpResponse.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json;charset=utf-8");
        httpResponse.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.length);
        httpResponse.headers().set(HttpHeaderNames.SERVER, "tunlink/0.2.0");
        httpResponse.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
        StaticFileHandler.addSecurityHeaders(httpResponse.headers());

        ChannelFuture future = ctx.writeAndFlush(httpResponse);
        if (!HttpUtil.isKeepAlive(request)) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        LOG.error("web server exception, close {}", ctx.channel(), cause);
        ctx.close();
    }
}
