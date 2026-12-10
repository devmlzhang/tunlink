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

package org.tunlink.client;

import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.protocol.MessageType;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.protocol.ProxyMessageDecoder;
import org.tunlink.protocol.ProxyMessageEncoder;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;

/**
 * STCP 访客容器（frp stcp visitor 语义）：本地监听一个端口，访客流量经
 * 指令端口的三段 CONNECT（userId@serverKey@secretKey）由服务端校验密钥后
 * 与提供方隧道配对转发；服务端不开任何公网端口。
 *
 * <p>每个本地连接独占一条到服务端的数据连接（不与提供方数据通道池混用），
 * 协议与普通数据通道一致（TRANSFER/DISCONNECT），仅 CONNECT 为三段格式。
 *
 */
public class VisitorContainer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(VisitorContainer.class);

    private final NioEventLoopGroup group = new NioEventLoopGroup(1);
    private final String serverHost;
    private final int serverPort;
    /** 提供方 clientKey */
    private final String serverKey;
    /** stcp 映射的访问密钥 */
    private final String secretKey;
    /** 本地监听端口 */
    private final int bindPort;

    private final AtomicLong SEQ = new AtomicLong(0);

    public VisitorContainer(String serverHost, int serverPort, String serverKey, String secretKey, int bindPort) {
        this.serverHost = serverHost;
        this.serverPort = serverPort;
        this.serverKey = serverKey;
        this.secretKey = secretKey;
        this.bindPort = bindPort;
    }

    public void start() {
        // 到服务端的访客数据连接（免 AUTH，三段 CONNECT 完成配对）
        Bootstrap connectBootstrap = new Bootstrap()
                .group(group)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new ProxyMessageDecoder(ProxyConstants.MAX_FRAME_LENGTH));
                        ch.pipeline().addLast(new ProxyMessageEncoder());
                        ch.pipeline().addLast(new VisitorDataHandler());
                    }
                });

        ServerBootstrap serverBootstrap = new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new VisitorLocalHandler(connectBootstrap));
                    }
                });
        serverBootstrap.bind(bindPort).awaitUninterruptibly();
        LOG.info("stcp visitor start, listen 127.0.0.1:{} -> serverKey {} (server {}:{})",
                bindPort, serverKey, serverHost, serverPort);
    }

    public void stop() {
        group.shutdownGracefully();
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * 本地连接处理器：accept 后连接服务端并发三段 CONNECT，双向搬运字节。
     */
    private class VisitorLocalHandler extends io.netty.channel.SimpleChannelInboundHandler<ByteBuf> {

        private final Bootstrap connectBootstrap;

        VisitorLocalHandler(Bootstrap connectBootstrap) {
            this.connectBootstrap = connectBootstrap;
        }

        @Override
        public void channelActive(io.netty.channel.ChannelHandlerContext ctx) {
            String userId = "visitor-" + SEQ.incrementAndGet();
            ctx.channel().attr(ProxyConstants.USER_ID).set(userId);
            ctx.channel().config().setOption(ChannelOption.AUTO_READ, false);
            connectBootstrap.connect(serverHost, serverPort).addListener(future -> {
                if (!future.isSuccess()) {
                    LOG.warn("stcp visitor connect server {}:{} failed", serverHost, serverPort, future.cause());
                    ctx.channel().close();
                    return;
                }
                Channel serverChannel = ((io.netty.channel.ChannelFuture) future).channel();
                serverChannel.attr(ProxyConstants.NEXT_CHANNEL).set(ctx.channel());
                ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).set(serverChannel);
                serverChannel.writeAndFlush(ProxyMessage.connect(0,
                        userId + ProxyConstants.CONNECT_URI_SEPARATOR + serverKey
                                + ProxyConstants.CONNECT_URI_SEPARATOR + secretKey));
                ctx.channel().config().setOption(ChannelOption.AUTO_READ, true);
            });
        }

        @Override
        protected void channelRead0(io.netty.channel.ChannelHandlerContext ctx, ByteBuf msg) {
            Channel serverChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
            if (serverChannel == null) {
                ctx.channel().close();
                return;
            }
            byte[] bytes = new byte[msg.readableBytes()];
            msg.readBytes(bytes);
            serverChannel.writeAndFlush(ProxyMessage.transfer(0,
                    ctx.channel().attr(ProxyConstants.USER_ID).get(), bytes));
        }

        @Override
        public void channelInactive(io.netty.channel.ChannelHandlerContext ctx) {
            Channel serverChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
            if (serverChannel != null) {
                serverChannel.writeAndFlush(ProxyMessage.disconnect(0,
                        ctx.channel().attr(ProxyConstants.USER_ID).get()));
                serverChannel.close();
            }
        }

        @Override
        public void exceptionCaught(io.netty.channel.ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }

    /**
     * 服务端数据连接处理器：TRANSFER 写回本地连接；DISCONNECT/断开联动关闭本地连接。
     */
    private class VisitorDataHandler extends io.netty.channel.SimpleChannelInboundHandler<ProxyMessage> {

        @Override
        protected void channelRead0(io.netty.channel.ChannelHandlerContext ctx, ProxyMessage message) {
            MessageType type = MessageType.of(message.type());
            Channel localChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
            if (type == MessageType.TRANSFER) {
                if (localChannel != null) {
                    ByteBuf buf = ctx.alloc().buffer(message.data().length);
                    buf.writeBytes(message.data());
                    localChannel.writeAndFlush(buf);
                }
            } else if (type == MessageType.DISCONNECT) {
                if (localChannel != null) {
                    localChannel.writeAndFlush(io.netty.buffer.Unpooled.EMPTY_BUFFER)
                            .addListener(io.netty.channel.ChannelFutureListener.CLOSE);
                }
                ctx.close();
            }
            // CONNECT/HEARTBEAT 等对访客无意义，忽略
        }

        @Override
        public void channelInactive(io.netty.channel.ChannelHandlerContext ctx) {
            Channel localChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
            if (localChannel != null) {
                localChannel.close();
            }
        }

        @Override
        public void exceptionCaught(io.netty.channel.ChannelHandlerContext ctx, Throwable cause) {
            ctx.close();
        }
    }
}
