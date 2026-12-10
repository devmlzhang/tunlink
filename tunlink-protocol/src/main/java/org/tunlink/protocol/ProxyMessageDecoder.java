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
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.LengthFieldBasedFrameDecoder;

import java.nio.charset.StandardCharsets;

/**
 * 消息解码器。线缆格式（大端，无 magic number）：
 * <pre>[4B bodyLength][1B type][8B serialNumber][1B uriLength][uri][data]</pre>
 *
 * <p>与旧版 ProxyMessageDecoder 完全兼容；修复了旧版中途返回 null 导致的
 * 内存泄漏与流不同步问题（解析失败统一抛 CorruptedFrameException 并释放缓冲）。
 *
 */
public class ProxyMessageDecoder extends LengthFieldBasedFrameDecoder {

    private static final int LENGTH_FIELD_SIZE = 4;
    private static final int TYPE_SIZE = 1;
    private static final int SERIAL_NUMBER_SIZE = 8;
    private static final int URI_LENGTH_SIZE = 1;
    private static final int HEADER_BODY_SIZE = TYPE_SIZE + SERIAL_NUMBER_SIZE + URI_LENGTH_SIZE;

    public ProxyMessageDecoder(int maxFrameLength) {
        super(maxFrameLength, 0, LENGTH_FIELD_SIZE, 0, 0);
    }

    @Override
    protected ProxyMessage decode(ChannelHandlerContext ctx, ByteBuf in) throws Exception {
        ByteBuf frame = (ByteBuf) super.decode(ctx, in);
        if (frame == null) {
            return null;
        }
        try {
            int bodyLength = frame.readInt();
            if (bodyLength < HEADER_BODY_SIZE) {
                throw new CorruptedFrameException("bodyLength too small: " + bodyLength);
            }
            if (frame.readableBytes() < bodyLength) {
                throw new CorruptedFrameException("frame body incomplete: expect " + bodyLength
                        + ", actual " + frame.readableBytes());
            }
            byte type = frame.readByte();
            long serialNumber = frame.readLong();
            int uriLength = frame.readByte() & 0xff;
            if (HEADER_BODY_SIZE + uriLength > bodyLength) {
                throw new CorruptedFrameException("uriLength overflow: " + uriLength);
            }
            String uri = frame.readCharSequence(uriLength, StandardCharsets.UTF_8).toString();
            int dataLength = bodyLength - HEADER_BODY_SIZE - uriLength;
            byte[] data = new byte[dataLength];
            frame.readBytes(data);
            return new ProxyMessage(type, serialNumber, uri, data);
        } finally {
            frame.release();
        }
    }
}
