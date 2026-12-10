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

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.FullHttpRequest;

/**
 * static_file 映射端口处理器：把服务端本机目录以静态文件方式直接对外服务，
 * 流量不经过代理客户端（lan 字段为目录路径）。
 *
 * <p>目录穿越防护与安全响应头由 {@link StaticFileHandler#serveDirectory} 统一保证。
 *
 */
public class StaticFileMappingHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private final File root;

    public StaticFileMappingHandler(String rootPath) {
        this.root = new File(rootPath);
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) throws Exception {
        StaticFileHandler.serveDirectory(ctx, request, root);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ctx.close();
    }
}
