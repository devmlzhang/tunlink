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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.AppProperties;
import org.tunlink.protocol.ProxyConstants;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelOption;
import io.netty.util.AttributeKey;

/**
 * 数据通道池：到代理服务器的免认证数据连接，用后归还复用（上限 100，与旧版一致）。
 *
 */
public class DataChannelPool {

    private static final Logger LOG = LoggerFactory.getLogger(DataChannelPool.class);

    private static final AttributeKey<Boolean> USER_CHANNEL_WRITABLE = AttributeKey.newInstance("user_channel_writable");
    private static final AttributeKey<Boolean> CLIENT_CHANNEL_WRITABLE = AttributeKey.newInstance("client_channel_writable");

    private static final java.util.concurrent.ConcurrentLinkedQueue<Channel> POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    private static volatile Channel cmdChannel;

    /** 当前指令通道所在服务端地址（多服务端故障切换时数据通道必须跟随同一台） */
    private static volatile String serverHost;
    private static volatile int serverPort;

    private DataChannelPool() {
    }

    /**
     * 借用一条数据通道；池空时新建连接（异步，连接到指令通道所在服务端）。
     */
    public static void borrow(Bootstrap proxyBootstrap, BorrowListener listener) {
        Channel channel = POOL.poll();
        if (channel != null && channel.isActive()) {
            listener.success(channel);
            return;
        }

        AppProperties props = AppProperties.getInstance();
        String host = serverHost != null ? serverHost : props.getStringValue("server.host", "127.0.0.1");
        int port = serverHost != null ? serverPort : props.getIntValue("server.port", 4900);
        proxyBootstrap.connect(host, port)
                .addListener(future -> {
                    if (future.isSuccess()) {
                        listener.success(((io.netty.channel.ChannelFuture) future).channel());
                    } else {
                        LOG.warn("connect proxy server {}:{} failed", host, port, future.cause());
                        listener.error(future.cause());
                    }
                });
    }

    /**
     * 归还数据通道；超过池上限直接关闭。
     */
    public static void ret(Channel channel) {
        if (POOL.size() > ProxyConstants.MAX_DATA_CHANNEL_POOL_SIZE) {
            channel.close();
        } else {
            channel.config().setOption(ChannelOption.AUTO_READ, true);
            channel.attr(ProxyConstants.NEXT_CHANNEL).remove();
            POOL.offer(channel);
            LOG.debug("return data channel to pool, {}, pool size {}", channel, POOL.size());
        }
    }

    public static void remove(Channel channel) {
        POOL.remove(channel);
    }

    public static void setCmdChannel(Channel channel, String host, int port) {
        cmdChannel = channel;
        if (host != null) {
            serverHost = host;
            serverPort = port;
        }
    }

    /**
     * 清空并关闭池内全部数据通道（指令通道断开/切换服务端后，旧服务端的通道全部失效）。
     */
    public static void clearPool() {
        Channel ch;
        int count = 0;
        while ((ch = POOL.poll()) != null) {
            ch.close();
            count++;
        }
        if (count > 0) {
            LOG.info("cleared pooled data channels after cmd channel switch, {}", count);
        }
    }

    public static Channel getCmdChannel() {
        return cmdChannel;
    }

    /**
     * 数据通道是否可写（双向 writability 联动标记）。
     */
    public static boolean isWritable(Channel channel) {
        Boolean u = channel.attr(USER_CHANNEL_WRITABLE).get();
        Boolean c = channel.attr(CLIENT_CHANNEL_WRITABLE).get();
        return (u == null || u) && (c == null || c);
    }

    public static void markUserWritable(Channel channel, boolean writable) {
        channel.attr(USER_CHANNEL_WRITABLE).set(writable);
    }

    /**
     * 借用结果回调。
     *
     */
    public interface BorrowListener {
        void success(Channel channel);

        void error(Throwable cause);
    }
}
