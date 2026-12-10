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

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToByteEncoder;

import java.nio.charset.StandardCharsets;

/**
 * 消息编码器。线缆格式（大端，无 magic number）：
 * <pre>[4B bodyLength][1B type][8B serialNumber][1B uriLength][uri][data]</pre>
 *
 * <p>uri 为 null/空时写入 0x00 长度字节，与旧版行为一致。
 *
 */
public class ProxyMessageEncoder extends MessageToByteEncoder<ProxyMessage> {

    private static final int TYPE_SIZE = 1;
    private static final int SERIAL_NUMBER_SIZE = 8;
    private static final int URI_LENGTH_SIZE = 1;

    @Override
    protected void encode(ChannelHandlerContext ctx, ProxyMessage msg, ByteBuf out) throws Exception {
        String uri = msg.uri();
        byte[] uriBytes = (uri == null || uri.isEmpty()) ? null : uri.getBytes(StandardCharsets.UTF_8);
        byte[] data = msg.data();

        int bodyLength = TYPE_SIZE + SERIAL_NUMBER_SIZE + URI_LENGTH_SIZE;
        if (uriBytes != null) {
            bodyLength += uriBytes.length;
        }
        if (data != null) {
            bodyLength += data.length;
        }

        out.writeInt(bodyLength);
        out.writeByte(msg.type());
        out.writeLong(msg.serialNumber());
        if (uriBytes != null) {
            out.writeByte((byte) uriBytes.length);
            out.writeBytes(uriBytes);
        } else {
            out.writeByte((byte) 0x00);
        }
        if (data != null && data.length > 0) {
            out.writeBytes(data);
        }
    }
}
