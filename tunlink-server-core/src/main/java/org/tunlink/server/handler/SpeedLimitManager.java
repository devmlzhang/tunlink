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

import org.tunlink.server.ProxyChannelManager;
import org.tunlink.server.config.ProxyConfig;

import io.netty.channel.Channel;
import io.netty.handler.traffic.ChannelTrafficShapingHandler;
import io.netty.util.AttributeKey;

/**
 * 每映射带宽限速：按配置 speedLimit（KB/s）对 TCP 用户通道与 vhost 域名通道
 * 加 {@link ChannelTrafficShapingHandler}（上下行各限该值）；UDP 会话为数据报
 * 不做整形（映射项不生效，文档说明）。
 *
 * <p>配置热更新时 {@link #refreshAll()} 重设全部用户通道限速。
 *
 */
public class SpeedLimitManager {

    public static final String HANDLER_NAME = "speed-limit";

    /** vhost 通道记录的路由域名（热更新时反查映射） */
    public static final AttributeKey<String> USER_HOST = AttributeKey.newInstance("user_host");

    private final ProxyChannelManager channels;

    public SpeedLimitManager(ProxyChannelManager channels) {
        this.channels = channels;
    }

    /**
     * 用户通道建立时应用限速（limit 为 0 时不加 handler）。
     * @param port 通道公网端口（TCP 用户通道），vhost 通道传 -1
     * @param host vhost 路由域名（TCP 通道传 null）
     */
    public void apply(Channel userChannel, int port, String host) {
        long limit = resolveLimit(port, host);
        if (limit > 0) {
            userChannel.pipeline().addFirst(HANDLER_NAME, new SpeedLimitHandler(limit));
        }
    }

    /**
     * 配置热更新：按新配置重设全部用户通道的限速（在各自 EventLoop 中执行，保证管线操作安全）。
     */
    public void refreshAll() {
        for (Channel userChannel : channels.allUserChannels()) {
            if (!userChannel.isActive()) {
                continue;
            }
            Runnable task = () -> {
                long newLimit = resolveLimit(channels.userChannelPort(userChannel),
                        userChannel.attr(USER_HOST).get());
                ChannelTrafficShapingHandler existing =
                        (ChannelTrafficShapingHandler) userChannel.pipeline().get(HANDLER_NAME);
                if (existing != null) {
                    userChannel.pipeline().remove(HANDLER_NAME);
                }
                if (newLimit > 0) {
                    userChannel.pipeline().addFirst(HANDLER_NAME, new SpeedLimitHandler(newLimit));
                }
            };
            if (userChannel.eventLoop().inEventLoop()) {
                task.run();
            } else {
                userChannel.eventLoop().execute(task);
            }
        }
    }

    /** KB/s -> bytes/s；端口与域名都查不到时为 0（不限） */
    private long resolveLimit(int port, String host) {
        ProxyConfig config = ProxyConfig.getInstance();
        ProxyConfig.PortEntry entry = host != null && !host.isEmpty()
                ? config.getHostEntry(host)
                : config.getPortEntry(port);
        return entry == null ? 0 : entry.speedLimit() * 1024L;
    }

    /** 单实例每通道一个（TrafficShaping 不可 @Sharable） */
    private static class SpeedLimitHandler extends ChannelTrafficShapingHandler {
        SpeedLimitHandler(long limitBytesPerSec) {
            super(limitBytesPerSec, limitBytesPerSec, 1000);
        }
    }
}
