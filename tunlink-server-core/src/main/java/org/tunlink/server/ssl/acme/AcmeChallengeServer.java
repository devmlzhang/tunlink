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

package org.tunlink.server.ssl.acme;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;

/**
 * ACME http-01 挑战服务器：申请证书期间临时监听（默认 80 端口，可配），
 * 只响应 {@code /.well-known/acme-challenge/<token>}（返回 key authorization），
 * 其余路径 404。签发流程结束后立即关闭，不长期占用端口。
 *
 */
public class AcmeChallengeServer {

    private static final Logger LOG = LoggerFactory.getLogger(AcmeChallengeServer.class);
    public static final String CHALLENGE_PREFIX = "/.well-known/acme-challenge/";

    /** token -> key authorization（签发流程写入） */
    private final Map<String, String> tokens = new ConcurrentHashMap<>();

    private final NioEventLoopGroup group = new NioEventLoopGroup(1, r -> {
        Thread t = new Thread(r, "acme-challenge");
        t.setDaemon(true);
        return t;
    });
    private final int port;

    private Channel channel;

    public AcmeChallengeServer(int port) {
        this.port = port;
    }

    /** 注册挑战响应（key authorization） */
    public void putToken(String token, String keyAuthorization) {
        tokens.put(token, keyAuthorization);
    }

    /** 绑定端口，返回实际端口（传入 0 时由系统分配，测试用） */
    public synchronized int start() {
        if (channel != null) {
            return actualPort();
        }
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new HttpServerCodec());
                        ch.pipeline().addLast(new HttpObjectAggregator(64 * 1024));
                        ch.pipeline().addLast(new io.netty.channel.SimpleChannelInboundHandler<FullHttpRequest>() {
                            @Override
                            protected void channelRead0(io.netty.channel.ChannelHandlerContext ctx,
                                    FullHttpRequest request) {
                                ctx.writeAndFlush(response(request), ctx.voidPromise());
                                if (!HttpUtil.isKeepAlive(request)) {
                                    ctx.close();
                                }
                            }
                        });
                    }
                });
        try {
            channel = bootstrap.bind(port).sync().channel();
            LOG.info("acme challenge server start on port {}", actualPort());
            return actualPort();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("绑定 ACME 挑战端口失败 " + port, e);
        } catch (Exception e) {
            throw new IllegalStateException("绑定 ACME 挑战端口失败 " + port
                    + "（80 端口被占用时可在 config.properties 配置 acme.http.port 换端口，"
                    + "并在前置代理把 /.well-known/acme-challenge/ 转发到该端口）", e);
        }
    }

    public synchronized void stop() {
        if (channel != null) {
            channel.close();
            channel = null;
            tokens.clear();
            LOG.info("acme challenge server stopped");
        }
    }

    /** 是否正在监听 */
    public synchronized boolean running() {
        return channel != null;
    }

    /** 实际监听端口（未启动返回 -1） */
    public synchronized int actualPort() {
        return channel == null ? -1 : port == 0 ? ((java.net.InetSocketAddress) channel.localAddress()).getPort()
                : port;
    }

    private FullHttpResponse response(FullHttpRequest request) {
        String uri = request.uri();
        String token = uri.startsWith(CHALLENGE_PREFIX)
                ? uri.substring(CHALLENGE_PREFIX.length()).split("\\?")[0]
                : null;
        String keyAuthorization = token == null ? null : tokens.get(token);
        if (keyAuthorization == null) {
            return textResponse(HttpResponseStatus.NOT_FOUND, "challenge not found");
        }
        return textResponse(HttpResponseStatus.OK, keyAuthorization);
    }

    private static FullHttpResponse textResponse(HttpResponseStatus status, String text) {
        byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                io.netty.buffer.Unpooled.wrappedBuffer(bytes));
        resp.headers().set(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_TYPE, "text/plain; charset=utf-8");
        resp.headers().setInt(io.netty.handler.codec.http.HttpHeaderNames.CONTENT_LENGTH, bytes.length);
        return resp;
    }
}
