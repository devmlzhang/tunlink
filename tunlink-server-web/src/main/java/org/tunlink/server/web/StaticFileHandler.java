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

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;

/**
 * 静态文件服务：从 ${app.home}/web 目录输出前端构建产物。
 *
 */
public class StaticFileHandler {

    private static final Logger LOG = LoggerFactory.getLogger(StaticFileHandler.class);

    private static final String WEB_ROOT = System.getProperty("app.home", System.getProperty("user.dir")) + "/web";
    private static final String SERVER_VS = "tunlink/0.2.0";

    private StaticFileHandler() {
    }

    public static void serve(ChannelHandlerContext ctx, FullHttpRequest request) throws IOException {
        serveDirectory(ctx, request, new File(WEB_ROOT));
    }

    /**
     * 从指定根目录服务静态文件（static_file 映射复用）。
     *
     * <p>安全约束：仅 GET/HEAD；URI 禁止 "../"；canonical path 必须落在根目录内（防符号链接穿越）；
     * 目录请求回退 index.html，无 index.html 按 404 处理（与 frp static_file 行为一致，不做目录列表）。
     */
    public static void serveDirectory(ChannelHandlerContext ctx, FullHttpRequest request, File root)
            throws IOException {
        HttpResponseStatus status = HttpResponseStatus.OK;
        String uriPath = URI.create(request.uri()).getPath();
        if (uriPath.contains("../") || !canonicalInside(root, uriPath)) {
            outputContent(ctx, request, HttpResponseStatus.FORBIDDEN.code(), "Forbidden", "text/html;charset=utf-8");
            return;
        }
        if (request.method() != HttpMethod.GET && request.method() != HttpMethod.HEAD) {
            outputContent(ctx, request, HttpResponseStatus.METHOD_NOT_ALLOWED.code(),
                    "Method Not Allowed", "text/html;charset=utf-8");
            return;
        }
        uriPath = uriPath.equals("/") ? "/index.html" : uriPath;
        File file = new File(root, uriPath);
        if (file.isDirectory()) {
            file = new File(file, "index.html");
        }

        if (!file.exists() || !file.isFile() || !file.getCanonicalPath().startsWith(root.getCanonicalPath())) {
            outputNotFound(ctx, request, root);
            return;
        }

        if (HttpUtil.is100ContinueExpected(request)) {
            ctx.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE));
        }

        String mimeType = MimeTypes.of(file.getName());
        long length = file.length();
        HttpResponse response = new DefaultHttpResponse(request.protocolVersion(), status);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, mimeType);

        boolean keepAlive = HttpUtil.isKeepAlive(request);
        if (keepAlive) {
            response.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.KEEP_ALIVE);
            response.headers().set(HttpHeaderNames.CONTENT_LENGTH, length);
        }
        response.headers().set(HttpHeaderNames.SERVER, SERVER_VS);
        addSecurityHeaders(response.headers());

        ctx.write(response);
        // 前端静态资源均较小（≤2MB），一次性读入内存发送；
        // 不使用零拷贝 FileRegion——文件句柄会在异步传输完成前被关闭，
        // 导致公网传输（socket 缓冲区装不下整个文件）中途断连
        byte[] fileBytes = java.nio.file.Files.readAllBytes(file.toPath());
        ctx.write(Unpooled.wrappedBuffer(fileBytes));
        ChannelFuture future = ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
        if (!keepAlive) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    /** canonical path 边界校验：解析后的路径必须仍在根目录内 */
    private static boolean canonicalInside(File root, String uriPath) {
        try {
            File resolved = new File(root, uriPath.equals("/") ? "/index.html" : uriPath).getCanonicalFile();
            return resolved.getPath().startsWith(root.getCanonicalPath() + File.separator)
                    || resolved.getPath().equals(root.getCanonicalPath());
        } catch (IOException e) {
            return false;
        }
    }

    private static void outputNotFound(ChannelHandlerContext ctx, FullHttpRequest request, File root) {
        File notFoundFile = new File(root, "404.html");
        byte[] content;
        if (notFoundFile.exists()) {
            try {
                content = java.nio.file.Files.readAllBytes(notFoundFile.toPath());
            } catch (IOException e) {
                content = "404 Not Found".getBytes(StandardCharsets.UTF_8);
            }
        } else {
            content = "404 Not Found".getBytes(StandardCharsets.UTF_8);
        }

        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NOT_FOUND,
                Unpooled.wrappedBuffer(content));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/html;charset=utf-8");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.length);
        response.headers().set(HttpHeaderNames.SERVER, SERVER_VS);
        addSecurityHeaders(response.headers());
        ChannelFuture future = ctx.writeAndFlush(response);
        if (!HttpUtil.isKeepAlive(request)) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
        LOG.debug("static file not found: {}", request.uri());
    }

    private static void outputContent(ChannelHandlerContext ctx, FullHttpRequest request, int code, String content,
            String mimeType) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                HttpResponseStatus.valueOf(code), Unpooled.wrappedBuffer(content.getBytes(StandardCharsets.UTF_8)));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, mimeType);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, response.content().readableBytes());
        response.headers().set(HttpHeaderNames.SERVER, SERVER_VS);
        addSecurityHeaders(response.headers());
        ChannelFuture future = ctx.writeAndFlush(response);
        if (!HttpUtil.isKeepAlive(request)) {
            future.addListener(ChannelFutureListener.CLOSE);
        }
    }

    public static void addSecurityHeaders(io.netty.handler.codec.http.HttpHeaders headers) {
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("X-Frame-Options", "SAMEORIGIN");
        headers.set("X-XSS-Protection", "1; mode=block");
        headers.set("Referrer-Policy", "no-referrer");
    }
}
