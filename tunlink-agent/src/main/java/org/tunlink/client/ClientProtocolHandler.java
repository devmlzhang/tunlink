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

import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.AppProperties;
import org.tunlink.protocol.MessageType;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;
import org.tunlink.client.handlers.UdpRelayHandler;

/**
 * 代理客户端协议处理器（指令通道 + 数据通道共用）。
 *
 * <p>行为契约：收到的心跳消息必须忽略（服务端会应答自己发出的心跳）；
 * CONNECT(data=lanInfo) 触发连接真实服务器并借用数据通道发送 CONNECT(uri=userId@clientKey)；
 * DISCONNECT 失败信息回传并归还数据通道。
 *
 */
public class ClientProtocolHandler extends SimpleChannelInboundHandler<ProxyMessage> {

    private static final Logger LOG = LoggerFactory.getLogger(ClientProtocolHandler.class);

    private final Bootstrap realServerBootstrap;
    private final Bootstrap udpServerBootstrap;
    private final Bootstrap proxyBootstrap;
    private final ChannelStatusListener channelStatusListener;

    public ClientProtocolHandler(Bootstrap realServerBootstrap, Bootstrap udpServerBootstrap,
            Bootstrap proxyBootstrap, ChannelStatusListener channelStatusListener) {
        this.realServerBootstrap = realServerBootstrap;
        this.udpServerBootstrap = udpServerBootstrap;
        this.proxyBootstrap = proxyBootstrap;
        this.channelStatusListener = channelStatusListener;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ProxyMessage proxyMessage) throws Exception {
        MessageType type = MessageType.of(proxyMessage.type());
        if (type == MessageType.HEARTBEAT) {
            // 心跳必须忽略，仅服务端需要应答心跳
            LOG.debug("heartbeat ignored, {}", ctx.channel());
        } else if (type == MessageType.CONNECT) {
            handleConnectMessage(ctx, proxyMessage);
        } else if (type == MessageType.DISCONNECT) {
            handleDisconnectMessage(ctx, proxyMessage);
        } else if (type == MessageType.TRANSFER) {
            handleTransferMessage(ctx, proxyMessage);
        } else if (type == MessageType.CONFIG_PUSH) {
            handleConfigPush(ctx, proxyMessage);
        } else {
            LOG.debug("ignore message type {}", proxyMessage.type());
        }
    }

    /**
     * 配置在线下发（0x08）：uri 区分用途——
     * ping=延迟探测（原样回 pong）；lanprobe=内网服务 TCP 连接计时；
     * config=生效映射清单落地 + 可选密钥轮换（写盘失败不确认，服务端超时放弃轮换）。
     */
    private void handleConfigPush(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        String uri = proxyMessage.uri();
        if ("ping".equals(uri)) {
            ctx.channel().writeAndFlush(new ProxyMessage(MessageType.CONFIG_ACK.code(), 0,
                    "pong", proxyMessage.data()));
            return;
        }
        if ("lanprobe".equals(uri)) {
            handleLanProbe(ctx, proxyMessage.dataAsText());
            return;
        }

        String configJson = proxyMessage.dataAsText();
        LOG.info("config push received: {}", ClientStateManager.pretty(configJson));
        if (configJson == null) {
            return;
        }

        com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(configJson)
                .getAsJsonObject();
        String newKey = root.has("clientKey") && !root.get("clientKey").isJsonNull()
                ? root.get("clientKey").getAsString() : null;

        // 状态文件始终记录服务端下发的最新生效配置
        ClientStateManager.writeState(configJson);

        if (newKey == null || newKey.isBlank()) {
            return;
        }

        String currentKey = AppProperties.getInstance().getStringValue("client.key");
        if (newKey.equals(currentKey)) {
            return;
        }

        // 密钥轮换：先持久化再更新内存，最后确认；任一步失败都不确认，服务端超时放弃
        if (!ClientStateManager.persistClientKey(newKey)) {
            LOG.error("persist rotated client key failed, keep old key {}", currentKey);
            return;
        }
        if (channelStatusListener instanceof CmdConnection conn) {
            conn.updateClientKey(newKey);
        }
        ctx.channel().writeAndFlush(new ProxyMessage(MessageType.CONFIG_ACK.code(), 0, "config-ack",
                newKey.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        LOG.info("client key rotated: {} -> {}, will use new key on reconnect", currentKey, newKey);
    }

    /**
     * 内网探测：逐目标做 TCP 连接计时（3s 超时），UDP 目标不支持连接级探测，
     * 结果回传 CONFIG_ACK(uri=lanprobe)。阻塞操作在独立线程执行，不阻塞事件循环。
     */
    private void handleLanProbe(ChannelHandlerContext ctx, String json) {
        if (json == null || json.isBlank()) {
            return;
        }
        ctx.executor().execute(() -> {
            StringBuilder results = new StringBuilder("[");
            try {
                com.google.gson.JsonArray targets = com.google.gson.JsonParser.parseString(json)
                        .getAsJsonObject().get("targets").getAsJsonArray();
                boolean first = true;
                for (com.google.gson.JsonElement element : targets) {
                    String target = element.getAsString();
                    if (!first) {
                        results.append(',');
                    }
                    first = false;
                    results.append(probeOne(target));
                }
            } catch (Exception e) {
                LOG.warn("lan probe failed", e);
            }
            results.append(']');
            ctx.channel().writeAndFlush(new ProxyMessage(MessageType.CONFIG_ACK.code(), 0,
                    "lanprobe", ("{\"results\":" + results + "}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        });
    }

    /** 单目标探测：剥掉 udp:// 前缀后 TCP 连接计时；udp 目标返回不支持提示 */
    private static String probeOne(String target) {
        String lan = target;
        boolean udp = lan.startsWith(ProxyConstants.LAN_INFO_UDP_PREFIX);
        if (udp) {
            lan = lan.substring(ProxyConstants.LAN_INFO_UDP_PREFIX.length());
        }
        StringBuilder sb = new StringBuilder("{\"lan\":\"").append(lan).append("\",");
        if (udp) {
            sb.append("\"ok\":false,\"costMs\":0,\"error\":\"UDP 暂不支持连接级探测\"}");
            return sb.toString();
        }
        String[] parts = lan.split(":");
        long start = System.currentTimeMillis();
        try (java.net.Socket socket = new java.net.Socket()) {
            socket.connect(new java.net.InetSocketAddress(parts[0], Integer.parseInt(parts[1])), 3000);
            sb.append("\"ok\":true,\"costMs\":").append(System.currentTimeMillis() - start)
                    .append(",\"error\":\"\"}");
        } catch (Exception e) {
            sb.append("\"ok\":false,\"costMs\":").append(System.currentTimeMillis() - start)
                    .append(",\"error\":\"").append(
                            String.valueOf(e.getMessage()).replace("\"", "'")).append("\"}");
        }
        return sb.toString();
    }

    private void handleTransferMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        Channel realServerChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (realServerChannel != null) {
            ByteBuf buf = ctx.alloc().buffer(proxyMessage.data().length);
            buf.writeBytes(proxyMessage.data());
            realServerChannel.writeAndFlush(buf);
        }
    }

    /**
     * 用户连接断开传播：归还数据通道并关闭真实服务器连接。
     */
    private void handleDisconnectMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        Channel realServerChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (realServerChannel != null) {
            ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).remove();
            DataChannelPool.ret(ctx.channel());
            realServerChannel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
        }
    }

    /**
     * 建连请求：lanInfo 带 udp:// 前缀走 UDP 中继，否则 TCP 连接真实服务器；
     * 借用数据通道并向服务端发送 CONNECT(uri=userId@clientKey)。
     */
    private void handleConnectMessage(ChannelHandlerContext ctx, ProxyMessage proxyMessage) {
        Channel cmdChannel = ctx.channel();
        String userId = proxyMessage.uri();
        String lanInfo = proxyMessage.dataAsText();

        if (lanInfo.startsWith(ProxyConstants.LAN_INFO_UDP_PREFIX)) {
            handleUdpConnect(cmdChannel, userId, lanInfo.substring(ProxyConstants.LAN_INFO_UDP_PREFIX.length()));
            return;
        }

        String[] serverInfo = lanInfo.split(":");
        String ip = serverInfo[0];
        int port = Integer.parseInt(serverInfo[1]);

        realServerBootstrap.connect(ip, port).addListener((io.netty.util.concurrent.GenericFutureListener<io.netty.channel.ChannelFuture>) future -> {
            if (!future.isSuccess()) {
                LOG.warn("connect realserver {}:{} failed", ip, port, future.cause());
                cmdChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
                return;
            }

            Channel realServerChannel = future.channel();
            realServerChannel.config().setOption(ChannelOption.AUTO_READ, false);

            DataChannelPool.borrow(proxyBootstrap, new DataChannelPool.BorrowListener() {
                @Override
                public void success(Channel channel) {
                    channel.attr(ProxyConstants.NEXT_CHANNEL).set(realServerChannel);
                    realServerChannel.attr(ProxyConstants.NEXT_CHANNEL).set(channel);

                    // 数据通道免 AUTH，直接发 CONNECT 完成远程绑定
                    String clientKey = AppProperties.getInstance().getStringValue("client.key");
                    channel.writeAndFlush(ProxyMessage.connect(0, userId + ProxyConstants.CONNECT_URI_SEPARATOR + clientKey));

                    realServerChannel.config().setOption(ChannelOption.AUTO_READ, true);
                    RealServerRegistry.add(userId, realServerChannel);
                    RealServerRegistry.setUserId(realServerChannel, userId);
                }

                @Override
                public void error(Throwable cause) {
                    LOG.warn("borrow data channel failed, notify disconnect, userId {}", userId, cause);
                    cmdChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
                }
            });
        });
    }

    /**
     * UDP 建连：连接态 DatagramChannel 与数据通道绑定，上下行均为 TRANSFER。
     */
    private void handleUdpConnect(Channel cmdChannel, String userId, String target) {
        String[] serverInfo = target.split(":");
        String ip = serverInfo[0];
        int port = Integer.parseInt(serverInfo[1]);
        String clientKey = AppProperties.getInstance().getStringValue("client.key");

        udpServerBootstrap.connect(ip, port).addListener(
                (io.netty.util.concurrent.GenericFutureListener<io.netty.channel.ChannelFuture>) future -> {
                    if (!future.isSuccess()) {
                        LOG.warn("connect udp realserver {}:{} failed", ip, port, future.cause());
                        cmdChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
                        return;
                    }

                    Channel udpChannel = future.channel();
                    udpChannel.attr(ProxyConstants.USER_ID).set(userId);
                    udpChannel.pipeline().addLast(new UdpRelayHandler(cmdChannel));

                    DataChannelPool.borrow(proxyBootstrap, new DataChannelPool.BorrowListener() {
                        @Override
                        public void success(Channel channel) {
                            channel.attr(ProxyConstants.NEXT_CHANNEL).set(udpChannel);
                            udpChannel.attr(ProxyConstants.NEXT_CHANNEL).set(channel);
                            channel.writeAndFlush(ProxyMessage.connect(0,
                                    userId + ProxyConstants.CONNECT_URI_SEPARATOR + clientKey));
                            RealServerRegistry.add(userId, udpChannel);
                            RealServerRegistry.setUserId(udpChannel, userId);
                            LOG.debug("udp relay bound, userId {}, {}:{}", userId, ip, port);
                        }

                        @Override
                        public void error(Throwable cause) {
                            LOG.warn("borrow data channel for udp failed, userId {}", userId, cause);
                            cmdChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
                        }
                    });
                });
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        Channel realServerChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (realServerChannel != null) {
            realServerChannel.config().setOption(ChannelOption.AUTO_READ, ctx.channel().isWritable());
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (DataChannelPool.getCmdChannel() == ctx.channel()) {
            // 指令通道断开：清空池内旧服务端数据通道与全部真实连接并触发重连
            DataChannelPool.setCmdChannel(null, null, 0);
            DataChannelPool.clearPool();
            RealServerRegistry.clearAll();
            channelStatusListener.channelInactive(ctx);
        } else {
            // 数据通道断开：联动关闭真实服务器连接
            Channel realServerChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
            if (realServerChannel != null && realServerChannel.isActive()) {
                realServerChannel.close();
            }
        }
        DataChannelPool.remove(ctx.channel());
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        LOG.error("exception caught, close channel {}", ctx.channel(), cause);
        ctx.close();
    }
}
