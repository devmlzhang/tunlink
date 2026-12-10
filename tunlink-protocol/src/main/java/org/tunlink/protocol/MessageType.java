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

/**
 * 线缆协议消息类型（字节值为对外协议契约，不可改动）。
 *
 */
public enum MessageType {

    /** 认证消息，检测 clientKey 是否正确 */
    AUTH((byte) 0x01),

    /** 代理后端服务器建立连接消息 */
    CONNECT((byte) 0x03),

    /** 代理后端服务器断开连接消息 */
    DISCONNECT((byte) 0x04),

    /** 代理数据传输 */
    TRANSFER((byte) 0x05),

    /** 用户与代理服务器以及代理客户端与真实服务器连接是否可写状态同步 */
    WRITE_CONTROL((byte) 0x06),

    /** 心跳消息 */
    HEARTBEAT((byte) 0x07),

    /** 配置下发（服务端 → 客户端）：data=JSON（clientKey 为空表示仅同步映射清单） */
    CONFIG_PUSH((byte) 0x08),

    /** 配置下发确认（客户端 → 服务端）：data=已持久化的 clientKey */
    CONFIG_ACK((byte) 0x09);

    private final byte code;

    MessageType(byte code) {
        this.code = code;
    }

    public byte code() {
        return code;
    }

    public static MessageType of(byte code) {
        for (MessageType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        return null;
    }
}
