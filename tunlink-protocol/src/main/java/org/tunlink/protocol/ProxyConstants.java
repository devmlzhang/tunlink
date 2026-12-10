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

package org.tunlink.protocol;

import io.netty.util.AttributeKey;

import io.netty.channel.Channel;

/**
 * 协议与通道绑定的公共常量。
 *
 */
public interface ProxyConstants {

    /** 指令通道（控制连接）与数据通道（用户连接）的关联 */
    AttributeKey<Channel> NEXT_CHANNEL = AttributeKey.newInstance("nxt_channel");

    AttributeKey<String> USER_ID = AttributeKey.newInstance("user_id");

    AttributeKey<String> CLIENT_KEY = AttributeKey.newInstance("client_key");

    /** CONNECT 消息 uri 格式：userId@clientKey；STCP 访客为 userId@clientKey@secretKey */
    String CONNECT_URI_SEPARATOR = "@";

    /** STCP 访客通道标记（三段 CONNECT uri 的连接，服务端内部） */
    AttributeKey<Boolean> STCP_VISITOR = AttributeKey.newInstance("stcp_visitor");

    /** STCP 访客绑定完成前缓冲的 TRANSFER 数据（服务端，绑定后冲刷给提供方数据通道） */
    AttributeKey<java.util.List<byte[]>> STCP_PENDING = AttributeKey.newInstance("stcp_pending");

    /** UDP 映射的 lanInfo 前缀（服务端→客户端），如 udp://1.2.3.4:53 */
    String LAN_INFO_UDP_PREFIX = "udp://";

    /** 用户通道关联的公网端口（非 socket 通道如 UDP 会话桥时使用） */
    AttributeKey<Integer> USER_PORT = AttributeKey.newInstance("user_port");

    /**
     * 数据通道成功绑定用户通道后触发的用户事件（服务端内部）。
     * VhostHandler 依赖它感知绑定完成以冲刷缓冲的请求数据。
     */
    Object NEXT_CHANNEL_BOUND_EVENT = new Object();

    /** 单帧上限 2M（旧版为 1M，放宽以支持更大传输块，线缆格式不变） */
    int MAX_FRAME_LENGTH = 2 * 1024 * 1024;

    /** 数据通道池上限（与旧版一致） */
    int MAX_DATA_CHANNEL_POOL_SIZE = 100;

    // ---------- 协议版本协商（AUTH 消息 data 携带 JSON：clientVersion / protocolVersion） ----------

    /** 当前协议版本（AUTH 时上报；旧客户端 data 为空按 1 兼容） */
    int PROTOCOL_VERSION = 1;

    /** 服务端支持的最低协议版本，低于此版本拒绝接入 */
    int MIN_PROTOCOL_VERSION = 1;

    /** 通道绑定的客户端程序版本（AUTH 时上报，未上报为 null） */
    AttributeKey<String> CLIENT_VERSION = AttributeKey.newInstance("client_version");

    /** 通道绑定的客户端协议版本（AUTH 时上报，未上报按 1 兼容） */
    AttributeKey<Integer> CLIENT_PROTOCOL_VERSION = AttributeKey.newInstance("client_protocol_version");
}
