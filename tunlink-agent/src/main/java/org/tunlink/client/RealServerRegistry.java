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
import org.tunlink.protocol.ProxyConstants;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.util.AttributeKey;

/**
 * 真实服务器连接注册表：userId -> 真实服务器连接。
 *
 */
public class RealServerRegistry {

    private static final Logger LOG = LoggerFactory.getLogger(RealServerRegistry.class);

    private static final AttributeKey<String> USER_ID = AttributeKey.newInstance("real_server_user_id");

    private static final Map<String, Channel> REAL_SERVER_CHANNELS = new ConcurrentHashMap<>();

    private RealServerRegistry() {
    }

    public static void setUserId(Channel realServerChannel, String userId) {
        realServerChannel.attr(USER_ID).set(userId);
    }

    public static String getUserId(Channel realServerChannel) {
        return realServerChannel.attr(USER_ID).get();
    }

    public static void add(String userId, Channel realServerChannel) {
        REAL_SERVER_CHANNELS.put(userId, realServerChannel);
    }

    public static Channel remove(String userId) {
        return REAL_SERVER_CHANNELS.remove(userId);
    }

    /**
     * 指令通道断开时关闭全部真实服务器连接（旧版行为：flush 后关闭）。
     */
    public static void clearAll() {
        LOG.warn("cmd channel closed, clear all real server channels");
        for (Map.Entry<String, Channel> entry : REAL_SERVER_CHANNELS.entrySet()) {
            Channel channel = entry.getValue();
            if (channel.isActive()) {
                channel.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            }
        }
        REAL_SERVER_CHANNELS.clear();
    }
}
