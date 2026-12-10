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

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 代理客户端与代理服务器消息交换协议。
 *
 * <p>线缆格式（大端，无 magic number）：
 * <pre>[4B bodyLength][1B type][8B serialNumber][1B uriLength][uri][data]</pre>
 *
 */
public record ProxyMessage(byte type, long serialNumber, String uri, byte[] data) {

    public static final byte TYPE_HEARTBEAT = MessageType.HEARTBEAT.code();
    public static final byte TYPE_AUTH = MessageType.AUTH.code();
    public static final byte TYPE_CONNECT = MessageType.CONNECT.code();
    public static final byte TYPE_DISCONNECT = MessageType.DISCONNECT.code();
    public static final byte TYPE_TRANSFER = MessageType.TRANSFER.code();
    public static final byte TYPE_WRITE_CONTROL = MessageType.WRITE_CONTROL.code();
    public static final byte TYPE_CONFIG_PUSH = MessageType.CONFIG_PUSH.code();
    public static final byte TYPE_CONFIG_ACK = MessageType.CONFIG_ACK.code();

    public ProxyMessage {
        if (uri == null) {
            uri = "";
        }
        if (data == null) {
            data = EMPTY_DATA;
        }
    }

    private static final byte[] EMPTY_DATA = new byte[0];

    public static ProxyMessage heartbeat() {
        return new ProxyMessage(TYPE_HEARTBEAT, 0, "", EMPTY_DATA);
    }

    public static ProxyMessage auth(long serialNumber, String uri) {
        return new ProxyMessage(TYPE_AUTH, serialNumber, uri, EMPTY_DATA);
    }

    /**
     * AUTH 携带版本信息（data = JSON：clientVersion / protocolVersion）。
     * 线缆格式不变，data 为可选拓展字段；旧服务端会忽略非空 data。
     */
    public static ProxyMessage auth(long serialNumber, String uri, byte[] data) {
        return new ProxyMessage(TYPE_AUTH, serialNumber, uri, data);
    }

    public static ProxyMessage connect(long serialNumber, String uri) {
        return new ProxyMessage(TYPE_CONNECT, serialNumber, uri, EMPTY_DATA);
    }

    public static ProxyMessage disconnect(long serialNumber, String uri) {
        return new ProxyMessage(TYPE_DISCONNECT, serialNumber, uri, EMPTY_DATA);
    }

    public static ProxyMessage transfer(long serialNumber, String uri, byte[] data) {
        return new ProxyMessage(TYPE_TRANSFER, serialNumber, uri, data);
    }

    public boolean isHeartbeat() {
        return type == TYPE_HEARTBEAT;
    }

    public String uriData() {
        return uri != null ? uri : "";
    }

    public String dataAsText() {
        return data == null ? "" : new String(data, StandardCharsets.UTF_8);
    }

    @Override
    public String toString() {
        return "ProxyMessage[type=" + (type & 0xff) + ", serialNumber=" + serialNumber
                + ", uri=" + uri + ", data=" + (data == null ? 0 : data.length) + "B]";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ProxyMessage that)) {
            return false;
        }
        return type == that.type && serialNumber == that.serialNumber
                && uri.equals(that.uri) && Arrays.equals(data, that.data);
    }

    @Override
    public int hashCode() {
        int result = type;
        result = 31 * result + Long.hashCode(serialNumber);
        result = 31 * result + uri.hashCode();
        result = 31 * result + Arrays.hashCode(data);
        return result;
    }
}
