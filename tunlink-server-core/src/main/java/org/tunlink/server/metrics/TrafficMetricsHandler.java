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

package org.tunlink.server.metrics;

import java.net.InetSocketAddress;

import org.tunlink.server.AppContext;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

/**
 * 用户端口流量统计（字节/消息数/连接数），按本地端口聚合。
 *
 */
public class TrafficMetricsHandler extends ChannelDuplexHandler {

    private final AppContext app;

    public TrafficMetricsHandler(AppContext app) {
        this.app = app;
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        int bytes = readableBytes(msg);
        if (bytes >= 0) {
            MetricsCollector collector = app.metrics().getCollector(localPort(ctx));
            collector.incrementReadBytes(bytes);
            collector.incrementReadMsgs(1);
        }
        ctx.fireChannelRead(msg);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        int bytes = readableBytes(msg);
        if (bytes >= 0) {
            MetricsCollector collector = app.metrics().getCollector(localPort(ctx));
            collector.incrementWroteBytes(bytes);
            collector.incrementWroteMsgs(1);
        }
        super.write(ctx, msg, promise);
    }

    /**
     * 统计消息可读字节数；非数据消息返回 -1 跳过统计。
     * UDP 通道的入站/出站是 DatagramPacket，不能强转 ByteBuf。
     */
    private static int readableBytes(Object msg) {
        if (msg instanceof ByteBuf buf) {
            return buf.readableBytes();
        }
        if (msg instanceof io.netty.channel.socket.DatagramPacket packet) {
            return packet.content().readableBytes();
        }
        return -1;
    }

    private static int localPort(ChannelHandlerContext ctx) {
        InetSocketAddress sa = (InetSocketAddress) ctx.channel().localAddress();
        return sa.getPort();
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        InetSocketAddress sa = (InetSocketAddress) ctx.channel().localAddress();
        app.metrics().getCollector(sa.getPort()).getChannels().incrementAndGet();
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        InetSocketAddress sa = (InetSocketAddress) ctx.channel().localAddress();
        app.metrics().getCollector(sa.getPort()).getChannels().decrementAndGet();
        super.channelInactive(ctx);
    }
}
