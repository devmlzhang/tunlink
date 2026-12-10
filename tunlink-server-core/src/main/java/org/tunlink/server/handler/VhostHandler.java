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

import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.IpAllowlist;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.metrics.EventRecorder;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * 域名映射（HTTP Host 路由）处理器。
 *
 * <p>多个域名映射共享一个 vhost 端口（默认 8080，可配 vhost.http.port）：
 * 收到用户连接后缓冲至 HTTP 头部结束（\r\n\r\n），解析 Host 头，
 * 按域名找到映射条目 -> 校验白名单 -> 向所属客户端发 CONNECT(lanInfo)
 * -> 数据通道绑定后透传缓冲与后续原始字节。
 *
 * <p>HTTP/1.1 keep-alive 的同一连接始终路由到同一后端（与 frp vhost 行为一致）。
 *
 */
public class VhostHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger LOG = LoggerFactory.getLogger(VhostHandler.class);

    private static final AtomicLong USER_ID_PRODUCER = new AtomicLong(0);

    /** 头部缓冲上限（请求头不可能超过 16K，超出直接断开防滥用） */
    private static final int MAX_HEADER_SIZE = 16 * 1024;

    private enum State { WAIT_HEADERS, FORWARDING }

    private State state = State.WAIT_HEADERS;
    private ByteBuf buffered = Unpooled.EMPTY_BUFFER;

    private final AppContext app;

    public VhostHandler(AppContext app) {
        this.app = app;
    }

    @Override
    public void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
        if (state == State.FORWARDING) {
            forward(ctx, msg);
            return;
        }

        // WAIT_HEADERS：累积直到请求头结束
        // 注意：SimpleChannelInboundHandler 在 channelRead0 返回后自动释放 msg，勿手动 release
        if (buffered.readableBytes() + msg.readableBytes() > MAX_HEADER_SIZE) {
            LOG.warn("vhost request header too large, close {}", ctx.channel());
            app.events().warn(EventRecorder.TYPE_SECURITY, "",
                    "vhost 请求头超限断开（来源 " + remoteIp(ctx.channel()) + "）");
            ctx.close();
            return;
        }
        // 注意：wrappedBuffer(new byte[n]) 语义是"已写满"（writerIndex=length），
        // 后续 writeBytes 会越界；必须用可写缓冲
        ByteBuf cumulation = Unpooled.buffer(buffered.readableBytes() + msg.readableBytes());
        cumulation.writeBytes(buffered).writeBytes(msg);
        if (buffered != Unpooled.EMPTY_BUFFER) {
            buffered.release(); // EmptyByteBuf 禁止 release，会抛 IllegalReferenceCountException
        }
        buffered = cumulation;

        int headerEnd = indexOfHeaderEnd(buffered);
        if (headerEnd < 0) {
            return;
        }

        String host = parseHost(buffered, headerEnd);
        if (host == null) {
            LOG.warn("vhost request without Host header, close {}", ctx.channel());
            app.events().warn(EventRecorder.TYPE_TUNNEL, "",
                    "vhost 请求缺少 Host 头被断开（来源 " + remoteIp(ctx.channel()) + "）");
            ctx.close();
            return;
        }

        ProxyConfig.PortEntry entry = app.config().getHostEntry(host);
        if (entry == null) {
            LOG.warn("vhost no mapping for host {}, close {}", host, ctx.channel());
            app.events().warn(EventRecorder.TYPE_TUNNEL, "",
                    "域名映射失败：域名 " + host + " 无映射（来源 " + remoteIp(ctx.channel()) + "）");
            VisitorErrorPageHandler.writeAndClose(ctx.channel(), 404, "域名未配置映射",
                    "域名 " + host + " 未配置映射或已停用");
            return;
        }
        if (!IpAllowlist.allowed(remoteIp(ctx.channel()), entry.allowIps())) {
            LOG.warn("vhost rejected by allowlist, host {}, ip {}", host, remoteIp(ctx.channel()));
            app.events().warn(EventRecorder.TYPE_SECURITY, entry.clientKey(),
                    "域名 " + host + " 访问被白名单拒绝（来源 " + remoteIp(ctx.channel()) + "）");
            ctx.close();
            return;
        }

        Channel cmdChannel = app.channels().getCmdChannel(entry.clientKey());
        if (cmdChannel == null) {
            LOG.warn("vhost client offline, host {}, close {}", host, ctx.channel());
            app.events().error(EventRecorder.TYPE_TUNNEL, entry.clientKey(),
                    "域名 " + host + " 穿透失败：客户端离线");
            VisitorErrorPageHandler.writeAndClose(ctx.channel(), 502, "穿透服务暂时不可用",
                    "域名 " + host + " 对应的代理客户端离线，无法转发请求");
            return;
        }

        String userId = "vh-" + USER_ID_PRODUCER.incrementAndGet();
        ctx.channel().config().setOption(ChannelOption.AUTO_READ, false);
        // 记录路由域名 + 每映射限速（热更新时按域名反查）
        ctx.channel().attr(SpeedLimitManager.USER_HOST).set(host);
        app.speedLimit().apply(ctx.channel(), -1, host);
        app.channels().addUserChannelToCmdChannel(cmdChannel, userId, ctx.channel(), entry.lan());
        cmdChannel.writeAndFlush(new ProxyMessage(ProxyMessage.TYPE_CONNECT, 0, userId, entry.lan().getBytes()));
        state = State.FORWARDING;
        LOG.debug("vhost routed, host {}, userId {}, lan {}", host, userId, entry.lan());
        // buffered 在 NEXT_CHANNEL_BOUND 事件中冲刷，避免请求体先于 CONNECT 到达客户端
    }

    /**
     * 数据通道绑定完成：恢复读取并透传缓冲的请求头/体。
     */
    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) {
        if (evt == ProxyConstants.NEXT_CHANNEL_BOUND_EVENT && state == State.FORWARDING) {
            ctx.channel().config().setOption(ChannelOption.AUTO_READ, true);
            Channel proxyChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
            if (proxyChannel != null && buffered.readableBytes() > 0) {
                byte[] bytes = new byte[buffered.readableBytes()];
                buffered.readBytes(bytes);
                app.channels().countUserRead(ctx.channel(), bytes.length);
                proxyChannel.writeAndFlush(ProxyMessage.transfer(0, userId(ctx.channel()), bytes));
            }
            buffered.release();
            buffered = Unpooled.EMPTY_BUFFER;
        }
        ctx.fireUserEventTriggered(evt);
    }

    private void forward(ChannelHandlerContext ctx, ByteBuf msg) {
        Channel proxyChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (proxyChannel == null) {
            ctx.channel().close();
        } else {
            byte[] bytes = new byte[msg.readableBytes()];
            msg.readBytes(bytes);
            app.channels().countUserRead(ctx.channel(), bytes.length);
            proxyChannel.writeAndFlush(ProxyMessage.transfer(0, userId(ctx.channel()), bytes));
        }
        // msg 由 SimpleChannelInboundHandler 自动释放
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) {
        if (buffered != Unpooled.EMPTY_BUFFER && buffered.refCnt() > 0) {
            buffered.release();
            buffered = Unpooled.EMPTY_BUFFER;
        }
        Channel cmdChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        String userId = app.channels().getUserChannelUserId(ctx.channel());
        if (cmdChannel != null && userId != null) {
            app.channels().removeUserChannelFromCmdChannel(cmdChannel, userId);
            if (cmdChannel.isActive()) {
                // 用户断开传播，客户端关闭后端连接并归还数据通道
                cmdChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
            }
        }
        ctx.fireChannelInactive();
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("vhost channel exception, close {}", ctx.channel(), cause);
        ctx.close();
    }

    private String userId(Channel userChannel) {
        return app.channels().getUserChannelUserId(userChannel);
    }

    /**
     * 在 [0, headerEnd) 内查找 Host 头，去掉 :port 后返回小写域名。
     */
    private static String parseHost(ByteBuf buf, int headerEnd) {
        byte[] head = new byte[headerEnd];
        buf.getBytes(0, head);
        String text = new String(head, java.nio.charset.StandardCharsets.US_ASCII);
        int lineStart = 0;
        while (lineStart < text.length()) {
            int lineEnd = text.indexOf("\r\n", lineStart);
            if (lineEnd < 0) {
                break;
            }
            String line = text.substring(lineStart, lineEnd);
            lineStart = lineEnd + 2;
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            if ("host".equalsIgnoreCase(line.substring(0, colon).trim())) {
                return line.substring(colon + 1).trim().toLowerCase();
            }
        }
        return null;
    }

    private static int indexOfHeaderEnd(ByteBuf buf) {
        byte[] array = new byte[buf.readableBytes()];
        buf.getBytes(0, array);
        for (int i = 0; i < array.length - 3; i++) {
            if (array[i] == '\r' && array[i + 1] == '\n' && array[i + 2] == '\r' && array[i + 3] == '\n') {
                return i + 4;
            }
        }
        return -1;
    }

    private static String remoteIp(Channel ch) {
        java.net.InetSocketAddress remote = (java.net.InetSocketAddress) ch.remoteAddress();
        return remote == null || remote.getAddress() == null ? "" : remote.getAddress().getHostAddress();
    }
}
