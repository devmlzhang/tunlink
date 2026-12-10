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

package org.tunlink.server;

import java.net.BindException;
import java.util.List;
import java.util.concurrent.ExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.AppProperties;
import org.tunlink.common.Version;
import org.tunlink.protocol.IdleCheckHandler;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessageDecoder;
import org.tunlink.protocol.ProxyMessageEncoder;
import org.tunlink.server.config.MappingDef;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.handler.CmdChannelHandler;
import org.tunlink.server.handler.UdpUpstreamHandler;
import org.tunlink.server.handler.UserChannelHandler;
import org.tunlink.server.handler.VhostHandler;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.metrics.TrafficMetricsHandler;
import org.tunlink.server.ssl.DynamicSniHandler;
import org.tunlink.server.web.ApiDispatcher;
import org.tunlink.server.web.RealtimeBroadcaster;
import org.tunlink.server.web.RealtimeSocketHandler;
import org.tunlink.server.web.StaticFileMappingHandler;
import org.tunlink.server.web.WebFrontController;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.WebSocketServerProtocolHandler;
import io.netty.handler.stream.ChunkedWriteHandler;
import io.netty.handler.ssl.SslHandler;
import javax.net.ssl.SSLContext;

/**
 * 服务端启动容器（组合根）：构建 {@link AppContext} 并装配全部 Netty 监听。
 * <ul>
 *   <li>指令/数据端口（默认 4900）+ 可选 SSL 端口（默认 4993），与代理客户端交互</li>
 *   <li>用户外网端口集合（config.json 映射），承载真实用户流量</li>
 *   <li>WEB 控制台端口（默认 8090），REST API + 前端静态资源</li>
 * </ul>
 *
 * <p>代理映射配置热更新时自动补绑新增端口（BindException 视为已绑定，忽略）。
 * 运行时状态（已绑定端口/UDP 通道/vhost HTTPS/管理台 SSL）由 AppContext 持有。
 *
 */
public class ProxyServerContainer {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyServerContainer.class);

    private final NioEventLoopGroup bossGroup = new NioEventLoopGroup();
    private final NioEventLoopGroup workerGroup = new NioEventLoopGroup();
    /** WEB 控制台并发很小，使用单线程组 */
    private final NioEventLoopGroup webBossGroup = new NioEventLoopGroup(1);
    private final NioEventLoopGroup webWorkerGroup = new NioEventLoopGroup(1);

    /** JKS 回退上下文缓存（避免每连接重复加载 keystore） */
    private volatile SSLContext webFallbackSslContext;

    public void start() {
        AppContext app = new AppContext();
        AppContext.init(app);

        AppProperties props = AppProperties.getInstance();
        ProxyConfig config = app.config();

        startProxyPorts(props, config, app);
        bindUserPorts(app);
        bindUdpPorts(app);
        startVhostPort(props, app);
        startVhostHttpsPort(props, app);
        startWebServer(config, app);

        // 流量采样、证书加载、告警配置、延迟探测、ACME 续期检查
        app.trafficSampler().start();
        app.certs().load();
        app.alarms().reload();
        app.latencyProbe().start();
        app.acme().start();

        config.addConfigChangedListener(() -> {
            bindUserPorts(app);
            bindUdpPorts(app);
            // 限速配置热更新
            app.speedLimit().refreshAll();
            // 配置在线下发：向全部在线客户端推送最新生效映射
            for (String clientKey : config.getClientKeySet()) {
                app.configPush().pushTo(clientKey);
            }
        });
    }

    /**
     * 指令/数据端口 + 可选 SSL 端口（与代理客户端交互，协议见 tunlink-protocol）。
     */
    private void startProxyPorts(AppProperties props, ProxyConfig config, AppContext app) {
        ServerBootstrap cmdBootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ChannelPipeline pipeline = ch.pipeline();
                        pipeline.addLast(new ProxyMessageDecoder(ProxyConstants.MAX_FRAME_LENGTH));
                        pipeline.addLast(new ProxyMessageEncoder());
                        pipeline.addLast(new IdleCheckHandler(IdleCheckHandler.READ_IDLE_TIME,
                                IdleCheckHandler.WRITE_IDLE_TIME, 0));
                        pipeline.addLast(new CmdChannelHandler(app));
                    }
                });
        try {
            cmdBootstrap.bind(config.getServerBind(), config.getServerPort()).get();
            LOG.info("proxy server start on port {}", config.getServerPort());
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException("绑定代理端口失败 " + config.getServerPort(), e);
        }

        if (props.getBooleanValue("server.ssl.enable", false)) {
            String host = props.getStringValue("server.ssl.bind", "0.0.0.0");
            int port = props.getIntValue("server.ssl.port", 4993);
            boolean needsClientAuth = props.getBooleanValue("server.ssl.needsClientAuth", false);
            SSLContext sslContext = SslContextFactory.createServerContext();
            if (sslContext != null) {
                ServerBootstrap sslBootstrap = new ServerBootstrap()
                        .group(bossGroup, workerGroup)
                        .channel(NioServerSocketChannel.class)
                        .childOption(ChannelOption.TCP_NODELAY, true)
                        .childHandler(new ChannelInitializer<SocketChannel>() {
                            @Override
                            public void initChannel(SocketChannel ch) {
                                ChannelPipeline pipeline = ch.pipeline();
                                pipeline.addLast("ssl",
                                        new SslHandler(SslContextFactory.createServerEngine(sslContext, needsClientAuth)));
                                pipeline.addLast(new ProxyMessageDecoder(ProxyConstants.MAX_FRAME_LENGTH));
                                pipeline.addLast(new ProxyMessageEncoder());
                                pipeline.addLast(new IdleCheckHandler(IdleCheckHandler.READ_IDLE_TIME,
                                        IdleCheckHandler.WRITE_IDLE_TIME, 0));
                                pipeline.addLast(new CmdChannelHandler(app));
                            }
                        });
                try {
                    sslBootstrap.bind(host, port).get();
                    LOG.info("proxy ssl server start on port {}", port);
                } catch (InterruptedException | ExecutionException e) {
                    throw new IllegalStateException("绑定 SSL 端口失败 " + port, e);
                }
            }
        }
    }

    /**
     * 绑定所有用户外网端口；已被绑定的端口（BindException）跳过。
     */
    private void bindUserPorts(AppContext app) {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addFirst(new TrafficMetricsHandler(app));
                        ch.pipeline().addLast(new UserChannelHandler(app));
                    }
                });

        List<Integer> ports = app.config().getUserPorts();
        for (int port : ports) {
            ProxyConfig.PortEntry entry = app.config().getPortEntry(port);
            if (entry != null && MappingDef.TYPE_UDP.equals(entry.type())) {
                continue; // UDP 端口由 bindUdpPorts 以数据报方式绑定
            }
            if (entry != null && MappingDef.TYPE_STATIC_FILE.equals(entry.type())) {
                bindStaticFilePort(app, port, entry);
                continue; // 静态文件映射由服务端直接服务，不经过代理客户端
            }
            try {
                bootstrap.bind(port).get();
                app.addBoundUserPort(port);
                LOG.info("bind user port {}", port);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("绑定用户端口失败 " + port, e);
            } catch (ExecutionException e) {
                if (e.getCause() instanceof BindException) {
                    LOG.warn("user port {} already bound, skip", port);
                } else {
                    throw new IllegalStateException("绑定用户端口失败 " + port, e);
                }
            }
        }
    }

    /**
     * 绑定 static_file 映射端口：HTTP 管道直接服务服务端本机目录（lan 字段）。
     */
    private void bindStaticFilePort(AppContext app, int port, ProxyConfig.PortEntry entry) {
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ChannelPipeline pipeline = ch.pipeline();
                        pipeline.addFirst(new TrafficMetricsHandler(app));
                        pipeline.addLast(new HttpServerCodec());
                        pipeline.addLast(new HttpObjectAggregator(8 * 1024 * 1024));
                        pipeline.addLast(new StaticFileMappingHandler(entry.lan()));
                    }
                });
        try {
            bootstrap.bind(port).get();
            app.addBoundUserPort(port);
            LOG.info("bind static file port {} (root {})", port, entry.lan());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("绑定静态文件端口失败 " + port, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BindException) {
                LOG.warn("static file port {} already bound, skip", port);
            } else {
                throw new IllegalStateException("绑定静态文件端口失败 " + port, e);
            }
        }
    }

    /**
     * 绑定所有启用的 UDP 映射端口；停用/移除的端口关闭监听并清理会话。
     */
    private void bindUdpPorts(AppContext app) {
        java.util.Set<Integer> wanted = new java.util.HashSet<>();
        for (int port : app.config().getUserPorts()) {
            ProxyConfig.PortEntry entry = app.config().getPortEntry(port);
            if (entry != null && MappingDef.TYPE_UDP.equals(entry.type())) {
                wanted.add(port);
            }
        }

        var udpChannels = app.udpChannels();
        // 关闭不再需要的 UDP 监听
        for (Integer bound : java.util.List.copyOf(udpChannels.keySet())) {
            if (!wanted.contains(bound)) {
                io.netty.channel.Channel ch = udpChannels.remove(bound);
                if (ch != null) {
                    ch.close();
                    LOG.info("unbind udp user port {}", bound);
                }
                app.removeBoundUserPort(bound);
                app.udp().closeSessions(bound);
            }
        }

        Bootstrap udpBootstrap = new Bootstrap()
                .group(workerGroup)
                .channel(NioDatagramChannel.class)
                .handler(new io.netty.channel.ChannelInitializer<io.netty.channel.Channel>() {
                    @Override
                    public void initChannel(io.netty.channel.Channel ch) {
                        ch.pipeline().addLast(new TrafficMetricsHandler(app));
                        ch.pipeline().addLast(app.udp());
                    }
                });

        // 会话通道工厂：每个 UDP 会话连接到来源地址（仅注入一次）
        if (app.udp().getSessionBootstrap() == null) {
            Bootstrap sessionBootstrap = new Bootstrap()
                    .group(workerGroup)
                    .channel(NioDatagramChannel.class)
                    .handler(new io.netty.channel.ChannelInitializer<io.netty.channel.Channel>() {
                        @Override
                        public void initChannel(io.netty.channel.Channel ch) {
                            ch.pipeline().addLast(new UdpUpstreamHandler.SessionRelayHandler(app.udp()));
                        }
                    });
            app.udp().setSessionBootstrap(sessionBootstrap);
        }

        for (int port : wanted) {
            if (udpChannels.containsKey(port)) {
                continue;
            }
            io.netty.channel.ChannelFuture cf = udpBootstrap.bind(port).awaitUninterruptibly();
            if (cf.isSuccess()) {
                udpChannels.put(port, cf.channel());
                app.addBoundUserPort(port);
                LOG.info("bind udp user port {}", port);
            } else {
                LOG.warn("bind udp user port {} failed, {}", port,
                        cf.cause() == null ? "unknown" : cf.cause().toString());
            }
        }
    }

    /**
     * 绑定域名映射共享端口（HTTP Host 路由）；vhost.http.port <= 0 表示关闭。
     */
    private void startVhostPort(AppProperties props, AppContext app) {
        int port = props.getIntValue("vhost.http.port", 8080);
        if (port <= 0) {
            return;
        }
        String bind = props.getStringValue("vhost.http.bind", "0.0.0.0");
        ServerBootstrap vhostBootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addFirst(new TrafficMetricsHandler(app));
                        ch.pipeline().addLast(new VhostHandler(app));
                    }
                });
        try {
            vhostBootstrap.bind(bind, port).get();
            LOG.info("vhost http server start on port {} (域名映射按 Host 路由)", port);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("绑定 vhost 端口失败 " + port, e);
        } catch (ExecutionException e) {
            LOG.warn("bind vhost port {} failed, {}", port, e.getCause() == null ? e : e.getCause().toString());
        }
    }

    /**
     * 绑定 HTTPS 域名映射端口（TLS/SNI 按证书域名路由，握手后仍按 Host 头转发）；
     * vhost.https.port <= 0 表示关闭。
     */
    private void startVhostHttpsPort(AppProperties props, AppContext app) {
        int port = props.getIntValue("vhost.https.port", 443);
        if (port <= 0) {
            return;
        }
        app.setVhostHttpsPort(port);
        String bind = props.getStringValue("vhost.https.bind", "0.0.0.0");
        ServerBootstrap httpsBootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ch.pipeline().addFirst(new TrafficMetricsHandler(app));
                        ch.pipeline().addLast(new DynamicSniHandler(app));
                        ch.pipeline().addLast(new VhostHandler(app));
                    }
                });
        try {
            httpsBootstrap.bind(bind, port).get();
            app.setVhostHttpsPort(port);
            app.setVhostHttpsBound(true);
            LOG.info("vhost https server start on port {} (SNI 证书路由)", port);
            app.events().info(
                    EventRecorder.TYPE_SYSTEM, "",
                    "HTTPS 统一入口已开启：端口 " + port + "（SNI 分流）");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("绑定 vhost https 端口失败 " + port, e);
        } catch (ExecutionException e) {
            LOG.warn("bind vhost https port {} failed, {}", port,
                    e.getCause() == null ? e : e.getCause().toString());
            app.events().error(
                    EventRecorder.TYPE_SYSTEM, "",
                    "HTTPS 统一入口绑定失败：端口 " + port + " 可能被其他程序占用（如 nginx），对应域名映射不可用");
        }
    }

    /**
     * WEB 控制台：REST API（POST）+ 前端静态资源（GET）。
     * web.ssl.enable=true 时对控制台端口启用 HTTPS：
     * 配置 web.ssl.domain 则按域名复用「HTTPS 证书」页上传的证书（热更新即时生效），
     * 未配置或无匹配证书时回退 server.ssl.jksPath 指定的 JKS。
     */
    private void startWebServer(ProxyConfig config, AppContext app) {
        AppProperties props = AppProperties.getInstance();
        boolean webSslEnabled = props.getBooleanValue("web.ssl.enable", false);
        String webSslDomain = props.getStringValue("web.ssl.domain", "").trim().toLowerCase();
        app.setWebSslEnabled(webSslEnabled);
        app.setWebSslDomain(webSslDomain);
        ApiDispatcher apiDispatcher = new ApiDispatcher(app);
        RealtimeBroadcaster realtimeBroadcaster = new RealtimeBroadcaster(app);
        this.realtimeBroadcaster = realtimeBroadcaster;
        ServerBootstrap webBootstrap = new ServerBootstrap()
                .group(webBossGroup, webWorkerGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    public void initChannel(SocketChannel ch) {
                        ChannelPipeline pipeline = ch.pipeline();
                        if (webSslEnabled) {
                            SslHandler ssl = createWebSslHandler(app);
                            if (ssl != null) {
                                pipeline.addLast("ssl", ssl);
                            }
                        }
                        pipeline.addLast(new HttpServerCodec());
                        pipeline.addLast(new HttpObjectAggregator(8 * 1024 * 1024));
                        pipeline.addLast(new ChunkedWriteHandler());
                        // /ws/realtime 实时推送：握手自动升级，会话鉴权后加入广播组
                        pipeline.addLast(new WebSocketServerProtocolHandler("/ws/realtime"));
                        pipeline.addLast(new RealtimeSocketHandler(realtimeBroadcaster, apiDispatcher.sessions()));
                        pipeline.addLast(new WebFrontController(apiDispatcher));
                    }
                });
        try {
            webBootstrap.bind(config.getConfigServerBind(), config.getConfigServerPort()).get();
            LOG.info("web server start on port {}{}", config.getConfigServerPort(),
                    webSslEnabled ? " (HTTPS)" : " (HTTP)");
        } catch (InterruptedException | ExecutionException e) {
            throw new IllegalStateException("绑定 WEB 端口失败 " + config.getConfigServerPort(), e);
        }
    }

    /**
     * 按连接构建管理台 SslHandler：优先按 web.ssl.domain 匹配已上传证书（热更新即时生效），
     * 无匹配或未配置域名时回退 server.ssl.jksPath 的 JKS（演示证书）。
     */
    private SslHandler createWebSslHandler(AppContext app) {
        try {
            String webSslDomain = app.webSslDomain();
            if (!webSslDomain.isEmpty()) {
                javax.net.ssl.SSLContext matched = app.certs().lookup(webSslDomain);
                if (matched != null) {
                    return new SslHandler(SslContextFactory.createServerEngine(matched, false));
                }
            }
            SSLContext fallback = webFallbackSslContext;
            if (fallback == null) {
                synchronized (this) {
                    if (webFallbackSslContext == null) {
                        webFallbackSslContext = SslContextFactory.createServerContext();
                    }
                    fallback = webFallbackSslContext;
                }
            }
            return fallback == null ? null : new SslHandler(SslContextFactory.createServerEngine(fallback, false));
        } catch (Exception e) {
            LOG.error("create web ssl handler failed", e);
            return null;
        }
    }

    /** 控制台实时推送广播器（stop 时关闭广播线程） */
    private volatile RealtimeBroadcaster realtimeBroadcaster;

    public void stop() {
        if (realtimeBroadcaster != null) {
            realtimeBroadcaster.stop();
        }
        bossGroup.shutdownGracefully();
        workerGroup.shutdownGracefully();
        webBossGroup.shutdownGracefully();
        webWorkerGroup.shutdownGracefully();
    }

    public static void main(String[] args) {
        ProxyServerContainer server = new ProxyServerContainer();
        server.start();
        LOG.info("tunlink server {} started", Version.VERSION);
        Runtime.getRuntime().addShutdownHook(new Thread(server::stop, "shutdown-hook"));
    }
}
