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
import org.tunlink.protocol.MessageType;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.protocol.ProxyMessage;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * 真实服务器连接处理器：真实流量 <-> 数据通道。
 *
 */
public class RealServerChannelHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger LOG = LoggerFactory.getLogger(RealServerChannelHandler.class);

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf buf) throws Exception {
        Channel realServerChannel = ctx.channel();
        Channel dataChannel = realServerChannel.attr(ProxyConstants.NEXT_CHANNEL).get();
        if (dataChannel == null) {
            // 代理客户端连接断开
            ctx.channel().close();
        } else {
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            String userId = RealServerRegistry.getUserId(realServerChannel);
            dataChannel.writeAndFlush(ProxyMessage.transfer(0, userId, bytes));
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        Channel realServerChannel = ctx.channel();
        String userId = RealServerRegistry.getUserId(realServerChannel);
        RealServerRegistry.remove(userId);
        Channel dataChannel = realServerChannel.attr(ProxyConstants.NEXT_CHANNEL).get();
        if (dataChannel != null) {
            // 真实服务器断开传播：通知服务端断开用户连接
            dataChannel.writeAndFlush(ProxyMessage.disconnect(0, userId));
        }
        super.channelInactive(ctx);
    }

    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        Channel dataChannel = ctx.channel().attr(ProxyConstants.NEXT_CHANNEL).get();
        if (dataChannel != null) {
            dataChannel.config().setOption(ChannelOption.AUTO_READ, ctx.channel().isWritable());
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        LOG.error("exception caught, close channel {}", ctx.channel(), cause);
        ctx.close();
    }
}
