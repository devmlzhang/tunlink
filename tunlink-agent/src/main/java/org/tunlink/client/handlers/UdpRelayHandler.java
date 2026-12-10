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

package org.tunlink.client.handlers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.client.RealServerRegistry;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;

/**
 * UDP 中继处理器（客户端）：真实服务器 UDP 数据 <-> 数据通道 TRANSFER。
 *
 * <p>客户端 DatagramChannel 连接真实 UDP 服务后，收到数据报即封装为
 * TRANSFER 发回服务端；服务端下行 TRANSFER 写入本通道（连接态
 * DatagramChannel 可直接写 ByteBuf）送达真实服务器。
 *
 */
public class UdpRelayHandler extends SimpleChannelInboundHandler<DatagramPacket> {

    private static final Logger LOG = LoggerFactory.getLogger(UdpRelayHandler.class);

    private final Channel cmdChannel;

    public UdpRelayHandler(Channel cmdChannel) {
        this.cmdChannel = cmdChannel;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket packet) {
        Channel dataChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (dataChannel == null) {
            return;
        }
        byte[] bytes = new byte[packet.content().readableBytes()];
        packet.content().readBytes(bytes);
        dataChannel.writeAndFlush(ProxyMessage.transfer(0,
                ctx.channel().attr(ProxyConstants.USER_ID).get(), bytes));
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        String userId = ctx.channel().attr(ProxyConstants.USER_ID).get();
        if (userId != null) {
            RealServerRegistry.remove(userId);
        }
        Channel dataChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (dataChannel != null && dataChannel.isActive()) {
            // 后端断开传播：通知服务端关闭 UDP 会话
            dataChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.debug("udp relay exception, close {}", ctx.channel(), cause);
        ctx.close();
    }
}
