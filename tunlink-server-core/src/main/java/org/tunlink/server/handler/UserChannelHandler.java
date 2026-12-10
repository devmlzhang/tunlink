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
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.IpAllowlist;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.EventRecorder;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * 用户请求连接处理器（对外网端口上的真实用户流量进行封装转发）。
 *
 * <p>用户连接建立时按端口找到对应指令通道，发送 CONNECT(uri=userId, data=lanInfo)
 * 通知代理客户端连接真实服务器；客户端真实连接成功后发回数据通道 CONNECT 绑定。
 *
 */
public class UserChannelHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger LOG = LoggerFactory.getLogger(UserChannelHandler.class);

    private static final AtomicLong USER_ID_PRODUCER = new AtomicLong(0);

    private final AppContext app;

    public UserChannelHandler(AppContext app) {
        this.app = app;
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("user channel exception, close {}", ctx.channel(), cause);
        ctx.close();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
        Channel userChannel = ctx.channel();
        Channel proxyChannel = userChannel.attr(ProxyConstants.NEXT_CHANNEL).get();
        if (proxyChannel == null) {
            // 该端口还没有可用的数据通道
            ctx.channel().close();
        } else {
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            app.channels().countUserRead(userChannel, bytes.length);
            String userId = app.channels().getUserChannelUserId(userChannel);
            proxyChannel.writeAndFlush(ProxyMessage.transfer(0, userId, bytes));
        }
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        Channel userChannel = ctx.channel();
        InetSocketAddress sa = (InetSocketAddress) userChannel.localAddress();
        Channel cmdChannel = app.channels().getCmdChannel(sa.getPort());

        if (cmdChannel == null) {
            // 该端口还没有代理客户端，或映射已停用
            app.audit().record("conn.tcp", "", remoteIp(userChannel), String.valueOf(sa.getPort()),
                    "客户端离线，无法转发", AuditRecorder.RESULT_DENY);
            app.events().warn(EventRecorder.TYPE_TUNNEL, "",
                    "端口 " + sa.getPort() + " 无在线客户端，用户请求被断开（来源 " + remoteIp(userChannel) + "）");
            VisitorErrorPageHandler.backendFail(userChannel,
                    "该端口对应的代理客户端离线，无法转发请求");
        } else {
            // 访问白名单校验
            ProxyConfig.PortEntry entry = app.config().getPortEntry(sa.getPort());
            if (entry != null && !IpAllowlist.allowed(remoteIp(userChannel), entry.allowIps())) {
                LOG.warn("user channel rejected by allowlist, port {}, ip {}, rules {}",
                        sa.getPort(), remoteIp(userChannel), entry.allowIps());
                app.audit().record("conn.tcp", entry.clientKey(), remoteIp(userChannel),
                        String.valueOf(sa.getPort()), "白名单拒绝（规则 " + entry.allowIps() + "）",
                        AuditRecorder.RESULT_DENY);
                app.events().warn(EventRecorder.TYPE_SECURITY, "",
                        "端口 " + sa.getPort() + " 访问被白名单拒绝（来源 " + remoteIp(userChannel) + "）");
                ctx.channel().close();
                return;
            }
            String userId = newUserId();
            String lanInfo = app.config().getLanInfo(sa.getPort());
            if (lanInfo == null) {
                app.audit().record("conn.tcp", entry == null ? "" : entry.clientKey(),
                        remoteIp(userChannel), String.valueOf(sa.getPort()), "映射不存在或已停用",
                        AuditRecorder.RESULT_DENY);
                VisitorErrorPageHandler.backendFail(userChannel,
                        "映射不存在或已停用");
                return;
            }
            // 多后端负载均衡：逗号分隔列表轮询选择一个（单后端直通）
            lanInfo = app.backendSelector().select(lanInfo);
            // 流量配额：超限映射拒绝新连接（窗口重置前持续拒绝）
            if (!app.quota().allowed(app.quota().keyOf(userChannel))) {
                app.audit().record("conn.tcp", entry == null ? "" : entry.clientKey(),
                        remoteIp(userChannel), String.valueOf(sa.getPort()), "流量配额超限",
                        AuditRecorder.RESULT_DENY);
                app.events().warn(EventRecorder.TYPE_ALARM, "",
                        "端口 " + sa.getPort() + " 流量配额已超限，新连接被拒绝（来源 " + remoteIp(userChannel) + "）");
                VisitorErrorPageHandler.writeAndClose(userChannel, 429, "流量配额已超限",
                        "该端口映射的流量配额已用尽，窗口重置前暂时不可用");
                return;
            }
            // 用户连接不可读，等待代理客户端真实服务器连接成功后再恢复
            userChannel.config().setOption(ChannelOption.AUTO_READ, false);
            // 每映射限速（KB/s，0 不限）
            app.speedLimit().apply(userChannel, sa.getPort(), null);
            app.channels().addUserChannelToCmdChannel(cmdChannel, userId, userChannel, lanInfo);
            // CONNECT(uri=userId, data=lanInfo)：通知客户端连接真实服务器
            cmdChannel.writeAndFlush(new ProxyMessage(ProxyMessage.TYPE_CONNECT, 0, userId, lanInfo.getBytes()));
            app.audit().record("conn.tcp", app.channels().channelClientKey(cmdChannel),
                    remoteIp(userChannel), String.valueOf(sa.getPort()), "转发到 " + lanInfo,
                    AuditRecorder.RESULT_ACCEPT);
            LOG.debug("user channel active {}, userId {}, lanInfo {}", userChannel, userId, lanInfo);
        }
        super.channelActive(ctx);
    }

    private static String remoteIp(Channel userChannel) {
        InetSocketAddress remote = (InetSocketAddress) userChannel.remoteAddress();
        return remote == null || remote.getAddress() == null ? "" : remote.getAddress().getHostAddress();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Channel userChannel = ctx.channel();
        InetSocketAddress sa = (InetSocketAddress) userChannel.localAddress();
        Channel cmdChannel = app.channels().getCmdChannel(sa.getPort());
        if (cmdChannel == null) {
            ctx.channel().close();
        } else {
            String userId = app.channels().getUserChannelUserId(userChannel);
            app.channels().removeUserChannelFromCmdChannel(cmdChannel, userId);
            Channel proxyChannel = userChannel.attr(ProxyConstants.NEXT_CHANNEL).get();
            if (proxyChannel != null && proxyChannel.isActive()) {
                proxyChannel.attr(ProxyConstants.NEXT_CHANNEL).remove();
                proxyChannel.attr(ProxyConstants.CLIENT_KEY).remove();
                proxyChannel.attr(ProxyConstants.USER_ID).remove();
                proxyChannel.config().setOption(ChannelOption.AUTO_READ, true);
                // 通知代理客户端，用户连接已断开
                proxyChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        Channel userChannel = ctx.channel();
        InetSocketAddress sa = (InetSocketAddress) userChannel.localAddress();
        Channel cmdChannel = app.channels().getCmdChannel(sa.getPort());
        if (cmdChannel == null) {
            ctx.channel().close();
        } else {
            Channel proxyChannel = userChannel.attr(ProxyConstants.NEXT_CHANNEL).get();
            if (proxyChannel != null) {
                proxyChannel.config().setOption(ChannelOption.AUTO_READ, userChannel.isWritable());
            }
        }
        super.channelWritabilityChanged(ctx);
    }

    private static String newUserId() {
        return String.valueOf(USER_ID_PRODUCER.incrementAndGet());
    }
}
