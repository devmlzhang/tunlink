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

package org.tunlink.server.handler;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.server.ProxyChannelManager;
import org.tunlink.server.config.IpAllowlist;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.metrics.EventRecorder;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * UDP 映射处理器：服务端 UDP 端口 <-> 客户端真实 UDP 服务。
 *
 * <p>设计（复用现有协议，不改动线缆格式）：
 * <ul>
 *   <li>每个 UDP 会话（端口+来源地址）是一个「连接到来源地址」的 DatagramChannel，
 *       回程写 ByteBuf 直达来源；入站数据报经会话管道统一处理</li>
 *   <li>CONNECT 的 lanInfo 带 {@code udp://} 前缀，新客户端据此走 UDP 中继，
 *       旧客户端会连接失败（预期行为：UDP 需要新版客户端）</li>
 *   <li>首个数据报在数据通道绑定完成前缓冲（同 VhostHandler 模式），
 *       绑定事件触发后转 TRANSFER，避免客户端因通道未绑定而丢包</li>
 *   <li>会话空闲 60 秒自动清理并通知客户端断开</li>
 * </ul>
 *
 */
@Sharable
public class UdpUpstreamHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final Logger LOG = LoggerFactory.getLogger(UdpUpstreamHandler.class);

    private static final long SESSION_IDLE_MILLIS = 60_000;
    /** 会话缓冲上限：数据通道未绑定期间缓存的上行数据报总字节 */
    private static final int MAX_PENDING_BYTES = 64 * 1024;
    private static final AtomicLong USER_ID_PRODUCER = new AtomicLong(0);

    /** (端口, 来源地址) -> 会话通道（连接到来源的 DatagramChannel） */
    private final Map<String, Channel> SESSIONS = new ConcurrentHashMap<>();
    private final Map<String, Long> LAST_ACTIVE = new ConcurrentHashMap<>();
    private final ScheduledExecutorService SWEEPER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "udp-session-sweeper");
                t.setDaemon(true);
                return t;
            });

    /** 会话通道工厂：由容器注入（与监听端口共用 workerGroup） */
    private volatile Bootstrap sessionBootstrap;

    private final ProxyChannelManager channels;
    private final ProxyConfig config;
    private final EventRecorder events;
    /** 流量配额（AppContext 装配时补环注入） */
    private volatile org.tunlink.server.metrics.QuotaManager quota;
    /** 多后端负载均衡选择器（AppContext 装配时补环注入） */
    private volatile BackendSelector backendSelector;

    /**
     * 会话注册表随实例共享：全部 UDP 监听端口共用同一实例（AppContext 装配），
     * handler 无 per-channel 状态，可安全 @Sharable。
     */
    public UdpUpstreamHandler(ProxyChannelManager channels, ProxyConfig config, EventRecorder events) {
        this.channels = channels;
        this.config = config;
        this.events = events;
        SWEEPER.scheduleWithFixedDelay(this::sweepExpired, 30, 30, TimeUnit.SECONDS);
    }

    /** 注入流量配额管理器（AppContext 装配时补环调用） */
    public void initQuota(org.tunlink.server.metrics.QuotaManager quota) {
        this.quota = quota;
    }

    /** 注入多后端负载均衡选择器（AppContext 装配时补环调用） */
    public void initBackendSelector(BackendSelector backendSelector) {
        this.backendSelector = backendSelector;
    }

    public void setSessionBootstrap(Bootstrap bootstrap) {
        sessionBootstrap = bootstrap;
    }

    public Bootstrap getSessionBootstrap() {
        return sessionBootstrap;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        Channel udpChannel = ctx.channel();
        InetSocketAddress local = (InetSocketAddress) udpChannel.localAddress();
        int port = local.getPort();
        InetSocketAddress sender = packet.sender();

        ProxyConfig.PortEntry entry = config.getPortEntry(port);
        if (entry == null) {
            LOG.debug("udp packet dropped, no port entry, port {}", port);
            return;
        }
        if (!IpAllowlist.allowed(sender.getAddress().getHostAddress(), entry.allowIps())) {
            LOG.warn("udp packet rejected by allowlist, port {}, ip {}", port, sender.getAddress().getHostAddress());
            events.warn(EventRecorder.TYPE_SECURITY, "",
                    "UDP 端口 " + port + " 访问被白名单拒绝（来源 " + sender.getAddress().getHostAddress() + "）");
            return;
        }

        Channel cmdChannel = channels.getCmdChannel(port);
        if (cmdChannel == null || !cmdChannel.isActive()) {
            LOG.debug("udp packet dropped, no active proxy client, port {}", port);
            events.warn(EventRecorder.TYPE_TUNNEL, "",
                    "UDP 端口 " + port + " 无在线客户端，数据报被丢弃（来源 " + sender.getAddress().getHostAddress() + "）");
            return;
        }

        // 流量配额：超限映射丢弃新会话数据报（窗口重置前持续拒绝）
        if (quota != null && !quota.allowed("p:" + port)) {
            events.warn(EventRecorder.TYPE_ALARM, "",
                    "UDP 端口 " + port + " 流量配额已超限，数据报被丢弃（来源 " + sender.getAddress().getHostAddress() + "）");
            return;
        }

        String sessionKey = port + "|" + sender.getAddress().getHostAddress() + ":" + sender.getPort();
        Channel session = SESSIONS.get(sessionKey);
        if (session == null) {
            // 多后端负载均衡：每个新 UDP 会话轮询选择一个后端
            session = createSession(cmdChannel, port, sender, sessionKey,
                    backendSelector == null ? entry.lan() : backendSelector.select(entry.lan()));
            if (session == null) {
                return;
            }
        }
        LAST_ACTIVE.put(sessionKey, System.currentTimeMillis());

        // 首包经会话通道入站统一处理：未绑定前缓冲，绑定事件后转 TRANSFER
        // retainedDuplicate 必须在调度前完成（SimpleChannelInboundHandler 返回后释放原包）
        final InetSocketAddress peer = sender;
        final DatagramPacket forwarded = new DatagramPacket(packet.content().retainedDuplicate(),
                (InetSocketAddress) session.localAddress(), peer);
        final Channel sessionChannel = session;
        if (sessionChannel.eventLoop().inEventLoop()) {
            sessionChannel.pipeline().fireChannelRead(forwarded);
        } else {
            sessionChannel.eventLoop().execute(
                    () -> sessionChannel.pipeline().fireChannelRead(forwarded));
        }
    }

    /**
     * 创建 UDP 会话：连接到来源地址的 DatagramChannel，登记到指令通道，
     * 向客户端发 CONNECT(lanInfo=udp://ip:port) 触发 UDP 中继。
     */
    private Channel createSession(Channel cmdChannel, int port,
            InetSocketAddress sender, String sessionKey, String lan) {
        Bootstrap bootstrap = sessionBootstrap;
        if (bootstrap == null) {
            LOG.warn("udp session bootstrap not initialized, drop packet from {}", sender);
            return null;
        }
        // UDP connect 无握手，仅本线程内系统调用，短暂阻塞可接受
        ChannelFuture cf = bootstrap.connect(sender).awaitUninterruptibly();
        if (!cf.isSuccess()) {
            LOG.warn("udp session connect {} failed, {}", sender,
                    cf.cause() == null ? "unknown" : cf.cause().toString());
            return null;
        }
        Channel session = cf.channel();
        String userId = "udp-" + USER_ID_PRODUCER.incrementAndGet();
        session.attr(ProxyConstants.USER_ID).set(userId);
        session.attr(ProxyConstants.USER_PORT).set(port);
        channels.addUserChannelToCmdChannel(cmdChannel, userId, session);
        SESSIONS.put(sessionKey, session);
        LAST_ACTIVE.put(sessionKey, System.currentTimeMillis());
        // CONNECT(lanInfo=udp://ip:port)：客户端据此建立 UDP 中继
        cmdChannel.writeAndFlush(new ProxyMessage(
                ProxyMessage.TYPE_CONNECT, 0, userId, (ProxyConstants.LAN_INFO_UDP_PREFIX + lan).getBytes()));
        LOG.info("udp session created, port {}, sender {}, userId {}", port, sender, userId);
        return session;
    }

    /**
     * 会话中继处理器：来源地址 -> 数据通道 TRANSFER（绑定前缓冲），下行由服务端
     * 数据通道处理器直接写本连接态通道送达来源。
     * 持有外部 UdpUpstreamHandler 实例引用（共享其会话注册表与通道管理）。
     */
    public static class SessionRelayHandler extends SimpleChannelInboundHandler<DatagramPacket> {

        private final UdpUpstreamHandler owner;

        public SessionRelayHandler(UdpUpstreamHandler owner) {
            this.owner = owner;
        }

        private ByteBuf pending = Unpooled.buffer();

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
            Channel session = ctx.channel();
            Integer port = session.attr(ProxyConstants.USER_PORT).get();
            if (port != null) {
                String key = sessionKey(port, packet.sender());
                owner.LAST_ACTIVE.put(key, System.currentTimeMillis());
            }
            Channel dataChannel = session.attr(ProxyConstants.NEXT_CHANNEL).get();
            if (dataChannel == null || !dataChannel.isActive()) {
                if (pending.readableBytes() + packet.content().readableBytes() > MAX_PENDING_BYTES) {
                    LOG.warn("udp session pending overflow, close {}", session);
                    session.close();
                    return;
                }
                pending.writeBytes(packet.content());
                return;
            }
            flushPending(session, dataChannel);
            byte[] bytes = new byte[packet.content().readableBytes()];
            packet.content().readBytes(bytes);
            owner.channels.countUserRead(session, bytes.length);
            dataChannel.writeAndFlush(ProxyMessage.transfer(0,
                    session.attr(ProxyConstants.USER_ID).get(), bytes));
        }

        /** 数据通道绑定完成：冲刷缓冲的首包 */
        @Override
        public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
            if (evt == ProxyConstants.NEXT_CHANNEL_BOUND_EVENT) {
                Channel dataChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
                flushPending(ctx.channel(), dataChannel);
            }
            ctx.fireUserEventTriggered(evt);
        }

        private void flushPending(Channel session, Channel dataChannel) {
            if (dataChannel == null || pending.readableBytes() == 0) {
                return;
            }
            byte[] bytes = new byte[pending.readableBytes()];
            pending.readBytes(bytes);
            pending.release();
            pending = Unpooled.buffer();
            owner.channels.countUserRead(session, bytes.length);
            dataChannel.writeAndFlush(ProxyMessage.transfer(0,
                    session.attr(ProxyConstants.USER_ID).get(), bytes));
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (pending != Unpooled.EMPTY_BUFFER && pending.refCnt() > 0) {
                pending.release();
                pending = Unpooled.EMPTY_BUFFER;
            }
            ctx.fireChannelInactive();
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.warn("udp session exception, close {}", ctx.channel(), cause);
            ctx.close();
        }
    }

    private static String sessionKey(int port, InetSocketAddress sender) {
        return port + "|" + sender.getAddress().getHostAddress() + ":" + sender.getPort();
    }

    /** 清理空闲会话并通知客户端断开 */
    private void sweepExpired() {
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Channel> entry : SESSIONS.entrySet()) {
            Long active = LAST_ACTIVE.get(entry.getKey());
            if (active != null && now - active > SESSION_IDLE_MILLIS) {
                Channel session = SESSIONS.remove(entry.getKey());
                LAST_ACTIVE.remove(entry.getKey());
                if (session == null) {
                    continue;
                }
                String userId = session.attr(ProxyConstants.USER_ID).get();
                Channel dataChannel = session.attr(ProxyConstants.NEXT_CHANNEL).get();
                LOG.info("udp session expired, userId {}", userId);
                if (dataChannel != null && dataChannel.isActive()) {
                    dataChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
                }
                session.close();
            }
        }
    }

    /**
     * 按 userId 手动断开 UDP 会话（连接管理页踢连接）：移除会话并通知客户端。
     */
    public boolean closeSessionByUserId(String userId) {
        for (Map.Entry<String, Channel> entry : SESSIONS.entrySet()) {
            Channel session = entry.getValue();
            if (!userId.equals(session.attr(ProxyConstants.USER_ID).get())) {
                continue;
            }
            SESSIONS.remove(entry.getKey());
            LAST_ACTIVE.remove(entry.getKey());
            Channel dataChannel = session.attr(ProxyConstants.NEXT_CHANNEL).get();
            if (dataChannel != null && dataChannel.isActive()) {
                dataChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
            }
            session.close();
            LOG.info("udp session kicked, userId {}", userId);
            return true;
        }
        return false;
    }

    /** 关闭指定端口上的全部会话（配置变化/端口停用时调用） */
    public void closeSessions(int port) {        String prefix = port + "|";
        for (Map.Entry<String, Channel> entry : SESSIONS.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                Channel session = SESSIONS.remove(entry.getKey());
                LAST_ACTIVE.remove(entry.getKey());
                if (session != null) {
                    String userId = session.attr(ProxyConstants.USER_ID).get();
                    Channel dataChannel = session.attr(ProxyConstants.NEXT_CHANNEL).get();
                    if (dataChannel != null && dataChannel.isActive()) {
                        dataChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
                    }
                    session.close();
                }
            }
        }
    }
}
