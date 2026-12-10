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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.AppProperties;
import org.tunlink.common.Version;
import org.tunlink.client.handlers.RealServerChannelHandler;
import org.tunlink.protocol.IdleCheckHandler;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessageDecoder;
import org.tunlink.protocol.ProxyMessageEncoder;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.ssl.SslHandler;
import javax.net.ssl.SSLContext;

/**
 * 客户端启动容器：指令连接（AUTH + 指数退避重连）+ 数据通道池 + 真实服务器连接。
 *
 */
public class ProxyClientContainer {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyClientContainer.class);

    private final NioEventLoopGroup workerGroup = new NioEventLoopGroup();

    private final Bootstrap proxyBootstrap = new Bootstrap();
    private final Bootstrap realServerBootstrap = new Bootstrap();
    private final Bootstrap udpServerBootstrap = new Bootstrap();

    private volatile SSLContext sslContext;

    public void start() {
        AppProperties props = AppProperties.getInstance();

        realServerBootstrap.group(workerGroup)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new RealServerChannelHandler());
                    }
                });

        // UDP 中继通道：连接真实 UDP 服务后由 ClientProtocolHandler 动态挂载 UdpRelayHandler
        udpServerBootstrap.group(workerGroup)
                .channel(io.netty.channel.socket.nio.NioDatagramChannel.class)
                .handler(new io.netty.channel.ChannelInitializer<io.netty.channel.socket.nio.NioDatagramChannel>() {
                    @Override
                    public void initChannel(io.netty.channel.socket.nio.NioDatagramChannel ch) {
                        // UdpRelayHandler 在 CONNECT 时按会话动态添加
                    }
                });

        proxyBootstrap.group(workerGroup)
                .channel(NioSocketChannel.class)
                .option(ChannelOption.TCP_NODELAY, true)
                .handler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ChannelPipeline pipeline = ch.pipeline();
                        if (props.getBooleanValue("ssl.enable", false)) {
                            if (sslContext == null) {
                                sslContext = SslContextFactory.createClientContext();
                            }
                            if (sslContext != null) {
                                pipeline.addLast("ssl",
                                        new SslHandler(SslContextFactory.createClientEngine(sslContext)));
                            }
                        }
                        // 帧上限 2M（旧版 1M，放宽以支持更大传输块，线缆格式不变）
                        pipeline.addLast(new ProxyMessageDecoder(ProxyConstants.MAX_FRAME_LENGTH));
                        pipeline.addLast(new ProxyMessageEncoder());
                        pipeline.addLast(new IdleCheckHandler(IdleCheckHandler.READ_IDLE_TIME,
                                IdleCheckHandler.WRITE_IDLE_TIME - 10, 0));
                        pipeline.addLast(new ClientProtocolHandler(
                                realServerBootstrap, udpServerBootstrap, proxyBootstrap, cmdConnection));
                    }
                });

        // 指令连接：AUTH 认证 + 断开后指数退避重连（多服务端地址轮换故障切换）
        cmdConnection = new CmdConnection(proxyBootstrap,
                props.getStringValue("client.key"),
                CmdConnection.parseServers(props.getStringValue("server.host", "127.0.0.1"),
                        props.getIntValue("server.port", 4900)));
        cmdConnection.connect();

        startVisitor(props);
    }

    /**
     * STCP 访客模式（可选）：visitor.bindPort + visitor.serverKey 同时配置时启动，
     * 访客本地监听经服务端密钥校验后与提供方隧道配对。
     */
    private void startVisitor(AppProperties props) {
        int bindPort = props.getIntValue("visitor.bindPort", 0);
        String serverKey = props.getStringValue("visitor.serverKey", "").trim();
        if (bindPort <= 0 || serverKey.isEmpty()) {
            return;
        }
        String[][] servers = CmdConnection.parseServers(props.getStringValue("server.host", "127.0.0.1"),
                props.getIntValue("server.port", 4900));
        String[] first = servers[0];
        VisitorContainer visitor = new VisitorContainer(first[0], Integer.parseInt(first[1]), serverKey,
                props.getStringValue("visitor.secretKey", ""), bindPort);
        visitor.start();
    }

    private volatile CmdConnection cmdConnection;

    public void stop() {
        workerGroup.shutdownGracefully();
    }

    public static void main(String[] args) {
        ProxyClientContainer client = new ProxyClientContainer();
        client.start();
        LOG.info("tunlink client {} started", Version.VERSION);
        Runtime.getRuntime().addShutdownHook(new Thread(client::stop, "shutdown-hook"));
    }
}
