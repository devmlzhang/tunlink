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

import java.util.List;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.protocol.MessageType;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;
import org.tunlink.server.metrics.EventRecorder;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * 指令/数据通道消息处理器（与服务端 4900 端口的代理客户端连接交互）。
 *
 * <p>指令通道：AUTH 认证绑定外网端口；心跳必须应答。
 * 数据通道（免认证）：CONNECT(uri=userId@clientKey) 绑定用户连接；
 * TRANSFER 双向搬运；DISCONNECT 传播断开。
 *
 */
public class CmdChannelHandler extends SimpleChannelInboundHandler<ProxyMessage> {

    private static final Logger LOG = LoggerFactory.getLogger(CmdChannelHandler.class);

    private final org.tunlink.server.AppContext app;

    public CmdChannelHandler(org.tunlink.server.AppContext app) {
        this.app = app;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ProxyMessage proxyMessage) throws Exception {
        MessageType type = MessageType.of(proxyMessage.type());
        if (type == MessageType.HEARTBEAT) {
            handleHeartbeatMessage(ctx);
        } else if (type == MessageType.AUTH) {
            handleAuthMessage(ctx, proxyMessage);
        } else if (type == MessageType.CONNECT) {
            handleConnectMessage(ctx, proxyMessage);
        } else if (type == MessageType.DISCONNECT) {
            handleDisconnectMessage(ctx, proxyMessage);
        } else if (type == MessageType.TRANSFER) {
            handleTransferMessage(ctx, proxyMessage);
        } else if (type == MessageType.CONFIG_ACK) {
            handleConfigAck(ctx, proxyMessage);
        } else {
            LOG.debug("ignore message type {}", proxyMessage.type());
        }
    }

    /**
     * 配置下发确认路由：以 uri 区分用途——
     * pong=延迟探测回包；lanprobe=内网探测结果；config-ack=密钥轮换确认
     * （以指令通道绑定的 clientKey（轮换前旧密钥）为锁键，data 为客户端已持久化的新密钥）。
     */
    private void handleConfigAck(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        String uri = proxyMessage.uri();
        String data = proxyMessage.dataAsText();
        if ("pong".equals(uri)) {
            String key = app.channels().channelClientKey(ctx.channel());
            if (key != null) {
                app.latencyProbe().onPong(key, data == null ? "" : data);
            }
        } else if ("lanprobe".equals(uri)) {
            String key = app.channels().channelClientKey(ctx.channel());
            if (key != null && data != null) {
                app.latencyProbe().onLanProbeResult(key, data);
            }
        } else {
            String key = app.channels().channelClientKey(ctx.channel());
            if (key == null) {
                key = data;
            }
            if (key != null) {
                app.configPush().onAck(key, ctx.channel());
            }
        }
    }

    private void handleTransferMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        Channel userChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (userChannel != null) {
            ByteBuf buf = ctx.alloc().buffer(proxyMessage.data().length);
            buf.writeBytes(proxyMessage.data());
            app.channels().countUserWrite(userChannel, proxyMessage.data().length);
            userChannel.writeAndFlush(buf);
        }
    }

    private void handleDisconnectMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        String clientKey = ctx.channel().attr(ProxyConstants.CLIENT_KEY).get();

        // 指令通道：客户端后端连接失败/借不到数据通道时，由指令通道回传用户端断开消息
        if (clientKey == null) {
            String userId = proxyMessage.uri();
            Channel userChannel = app.channels().removeUserChannelFromCmdChannel(ctx.channel(), userId);
            if (userChannel != null) {
                String ownKey = app.channels().channelClientKey(ctx.channel());
                // 标记后端不可达（此路径仅来自后端连接失败，正常断开走数据通道）
                int port = app.channels().userChannelPort(userChannel);
                if (port > 0) {
                    app.backendHealth().markFail(port, "客户端连接真实服务器失败");
                }
                String lan = app.channels().getUserChannelRequestLanInfo(userChannel);
                String target = lan == null || lan.isEmpty() ? targetLan(port) : lan;
                app.events().error(EventRecorder.TYPE_TUNNEL, ownKey,
                        "穿透失败：客户端连接内网真实服务器 " + (target.isEmpty() ? "未知目标" : target) + " 失败");
                // 后端不可达：访客首包为 HTTP 请求时返回友好错误页（不暴露内网目标），否则关闭
                VisitorErrorPageHandler.backendFail(userChannel,
                        "客户端连接内网服务失败（服务可能未启动或地址不可达）");
            }
            return;
        }

        // 数据通道：通知真实连接断开
        Channel cmdChannel = app.channels().getCmdChannel(clientKey);
        if (cmdChannel == null) {
            LOG.warn("DisconnectMessage: error cmd channel key {}", clientKey);
            return;
        }
        Channel userChannel = app.channels().removeUserChannelFromCmdChannel(
                cmdChannel, ctx.channel().attr(ProxyConstants.USER_ID).get());
        if (userChannel != null) {
            userChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).remove();
            ctx.channel().attr(ProxyConstants.CLIENT_KEY).remove();
            ctx.channel().attr(ProxyConstants.USER_ID).remove();
        }
    }

    /**
     * 数据通道建连：uri 格式 userId@clientKey，与用户连接互相绑定。
     */
    /** 端口对应映射的内网目标描述（如 127.0.0.1:8080） */
    private String targetLan(int port) {
        String lan = app.config().getLanInfo(port);
        return lan == null ? "" : lan;
    }

    private void handleConnectMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        String uri = proxyMessage.uri();
        if (uri == null || uri.isEmpty()) {
            LOG.warn("ConnectMessage: null uri, close {}", ctx.channel());
            ctx.channel().close();
            return;
        }

        String[] tokens = uri.split(ProxyConstants.CONNECT_URI_SEPARATOR);
        if (tokens.length != 2) {
            LOG.warn("ConnectMessage: error uri {}, close {}", uri, ctx.channel());
            ctx.channel().close();
            return;
        }

        Channel cmdChannel = app.channels().getCmdChannel(tokens[1]);
        if (cmdChannel == null) {
            LOG.warn("ConnectMessage: error cmd channel key {}, close {}", tokens[1], ctx.channel());
            app.events().warn(EventRecorder.TYPE_TUNNEL, tokens[1],
                    "数据通道建连失败：客户端 " + tokens[1] + " 已离线");
            ctx.channel().close();
            return;
        }

        Channel userChannel = app.channels().getUserChannel(cmdChannel, tokens[0]);
        if (userChannel != null) {
            ctx.channel().attr(ProxyConstants.USER_ID).set(tokens[0]);
            ctx.channel().attr(ProxyConstants.CLIENT_KEY).set(tokens[1]);
            ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).set(userChannel);
            userChannel.attr(ProxyConstants.NEXT_CHANNEL).set(ctx.channel());
            // 代理客户端与后端服务器连接成功，恢复用户连接可读，并标记后端健康
            userChannel.config().setOption(ChannelOption.AUTO_READ, true);
            int port = app.channels().userChannelPort(userChannel);
            if (port > 0) {
                app.backendHealth().markOk(port);
            }
            // 通知用户侧处理器数据通道已绑定（VhostHandler 依赖此事件冲刷缓冲）
            userChannel.pipeline().fireUserEventTriggered(ProxyConstants.NEXT_CHANNEL_BOUND_EVENT);
        } else {
            LOG.warn("ConnectMessage: user channel not found {}, {}", tokens[0], tokens[1]);
            app.events().warn(EventRecorder.TYPE_TUNNEL, tokens[1],
                    "数据通道建连失败：用户连接 " + tokens[0] + " 不存在（可能已断开）");
        }
    }

    /**
     * 心跳必须应答，否则旧客户端会因读空闲断连。
     */
    private void handleHeartbeatMessage(ChannelHandlerContext ctx) {
        ctx.channel().writeAndFlush(ProxyMessage.heartbeat());
        LOG.debug("response heartbeat message {}", ctx.channel());
    }

    private void handleAuthMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        String clientKey = proxyMessage.uri();
        String remoteIp = app.channels().channelRemoteIp(ctx.channel());
        if (app.ipBlocker().blocked(remoteIp)) {
            LOG.warn("auth rejected, ip {} blocked, key {}", remoteIp, clientKey);
            app.events().warn(EventRecorder.TYPE_SECURITY, clientKey,
                    "客户端认证被拒绝：IP " + remoteIp + " 已被封禁");
            ctx.channel().close();
            return;
        }
        // 协议版本协商：data 携带 {"clientVersion":"x.y.z","protocolVersion":N}；
        // 旧客户端 data 为空按 v1 兼容，低于最低支持版本拒绝接入
        String clientVersion;
        int protocolVersion;
        String data = proxyMessage.dataAsText();
        if (data == null || data.isEmpty()) {
            clientVersion = "未知（旧版本客户端）";
            protocolVersion = 1;
        } else {
            try {
                JsonObject info = JsonParser.parseString(data).getAsJsonObject();
                clientVersion = info.has("clientVersion") && !info.get("clientVersion").isJsonNull()
                        ? info.get("clientVersion").getAsString() : "未知";
                protocolVersion = info.has("protocolVersion") && !info.get("protocolVersion").isJsonNull()
                        ? info.get("protocolVersion").getAsInt() : 1;
            } catch (Exception e) {
                LOG.warn("auth version info parse failed, key {}, data {}", clientKey, data, e);
                clientVersion = "未知";
                protocolVersion = 1;
            }
        }
        if (protocolVersion < ProxyConstants.MIN_PROTOCOL_VERSION) {
            LOG.warn("auth rejected, protocol version {} too low, key {}, {}",
                    protocolVersion, clientKey, ctx.channel());
            app.events().warn(EventRecorder.TYPE_CLIENT, clientKey,
                    "客户端认证被拒绝：协议版本 v" + protocolVersion
                            + " 过低（服务端最低支持 v" + ProxyConstants.MIN_PROTOCOL_VERSION + "，来自 " + remoteIp + "）");
            ctx.channel().close();
            return;
        }
        ctx.channel().attr(ProxyConstants.CLIENT_VERSION).set(clientVersion);
        ctx.channel().attr(ProxyConstants.CLIENT_PROTOCOL_VERSION).set(protocolVersion);

        List<Integer> ports = app.config().getClientInetPorts(clientKey);
        if (ports == null) {
            LOG.info("error clientKey {}, {}", clientKey, ctx.channel());
            app.events().warn(EventRecorder.TYPE_CLIENT, clientKey,
                    "客户端认证失败：clientKey 不存在（来自 " + remoteIp + "）");
            app.ipBlocker().recordFail(remoteIp);
            ctx.channel().close();
            return;
        }

        Channel channel = app.channels().getCmdChannel(clientKey);
        if (channel != null) {
            LOG.warn("exist channel for key {}, reject {}", clientKey, ctx.channel());
            app.events().warn(EventRecorder.TYPE_CLIENT, clientKey,
                    "客户端重复认证被拒绝：该密钥已有在线连接（来自 " + remoteIp + "）");
            ctx.channel().close();
            return;
        }

        LOG.info("set port => channel, {}, {}, {} (client {} protocol v{})",
                clientKey, ports, ctx.channel(), clientVersion, protocolVersion);
        app.channels().addCmdChannel(ports, clientKey, ctx.channel());
        app.ipBlocker().clearFails(remoteIp);
        app.events().info(EventRecorder.TYPE_CLIENT, clientKey,
                "客户端上线：" + remoteIp + "，绑定 " + ports.size() + " 个端口（版本 " + clientVersion
                        + "，协议 v" + protocolVersion + "）");
        // 在线下发：向刚上线的客户端推送生效映射清单
        app.configPush().pushTo(clientKey);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        Channel userChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (userChannel != null) {
            userChannel.config().setOption(ChannelOption.AUTO_READ, ctx.channel().isWritable());
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Channel userChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (userChannel != null && userChannel.isActive()) {
            // 数据通道断开：清理映射并关闭用户连接
            String clientKey = ctx.channel().attr(ProxyConstants.CLIENT_KEY).get();
            String userId = ctx.channel().attr(ProxyConstants.USER_ID).get();
            Channel cmdChannel = app.channels().getCmdChannel(clientKey);
            if (cmdChannel != null) {
                app.channels().removeUserChannelFromCmdChannel(cmdChannel, userId);
            } else {
                LOG.warn("null cmdChannel, clientKey is {}", clientKey);
            }
            userChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            userChannel.close();
        } else {
            String offlineKey = app.channels().channelClientKey(ctx.channel());
            if (offlineKey != null) {
                app.events().warn(EventRecorder.TYPE_CLIENT, offlineKey, "客户端下线");
            }
            app.channels().removeCmdChannel(ctx.channel());
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        LOG.error("exception caught, close channel {}", ctx.channel(), cause);
        ctx.close();
    }
}
