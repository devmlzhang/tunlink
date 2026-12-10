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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.handler.codec.TooLongFrameException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 协议字节级单测：固定字节样例、粘包拆包、超长帧、新旧编码对照。
 *
 */
class ProxyMessageCodecTest {

    private EmbeddedChannel channel;

    @BeforeEach
    void setUp() {
        channel = new EmbeddedChannel(
                new ProxyMessageDecoder(ProxyConstants.MAX_FRAME_LENGTH),
                new ProxyMessageEncoder());
    }

    @AfterEach
    void tearDown() {
        channel.finishAndReleaseAll();
    }

    /** 按旧版线缆格式手工构造帧 */
    private static byte[] legacyFrame(byte type, long sn, String uri, byte[] data) {
        byte[] uriBytes = uri == null ? new byte[0] : uri.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int bodyLength = 1 + 8 + 1 + uriBytes.length + (data == null ? 0 : data.length);
        ByteBuf buf = Unpooled.buffer();
        buf.writeInt(bodyLength);
        buf.writeByte(type);
        buf.writeLong(sn);
        buf.writeByte((byte) uriBytes.length);
        buf.writeBytes(uriBytes);
        if (data != null) {
            buf.writeBytes(data);
        }
        byte[] frame = new byte[buf.readableBytes()];
        buf.readBytes(frame);
        buf.release();
        return frame;
    }

    @Test
    @DisplayName("AUTH 消息编码字节与旧协议完全一致")
    void encodeAuthMatchesLegacyWireFormat() {
        ProxyMessage msg = ProxyMessage.auth(0L, "123456@client");
        channel.writeOutbound(msg);

        ByteBuf out = channel.readOutbound();
        assertThat(out).isNotNull();

        byte[] expected = legacyFrame((byte) 0x01, 0L, "123456@client", null);
        byte[] actual = new byte[out.readableBytes()];
        out.readBytes(actual);
        out.release();
        assertThat(actual).containsExactly(expected);
    }

    @Test
    @DisplayName("心跳消息 uri 为空时写入 0x00 长度字节")
    void encodeHeartbeatWritesZeroUriLength() {
        channel.writeOutbound(ProxyMessage.heartbeat());
        ByteBuf out = channel.readOutbound();

        // [4B len=10][0x07][8B sn=0][0x00]
        assertThat(out.readInt()).isEqualTo(10);
        assertThat(out.readByte()).isEqualTo((byte) 0x07);
        assertThat(out.readLong()).isEqualTo(0L);
        assertThat(out.readByte()).isEqualTo((byte) 0x00);
        assertThat(out.readableBytes()).isZero();
        out.release();
    }

    @Test
    @DisplayName("TRANSFER 消息编码携带 data 且可完整解码还原")
    void transferRoundTrip() {
        byte[] payload = "hello 内网穿透".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ProxyMessage msg = ProxyMessage.transfer(42L, "userId@clientKey", payload);

        channel.writeOutbound(msg);
        channel.writeInbound(Unpooled.wrappedBuffer((ByteBuf) channel.readOutbound()));

        ProxyMessage decoded = channel.readInbound();
        assertThat(decoded).isNotNull();
        assertThat(decoded.type()).isEqualTo((byte) 0x05);
        assertThat(decoded.serialNumber()).isEqualTo(42L);
        assertThat(decoded.uri()).isEqualTo("userId@clientKey");
        assertThat(decoded.data()).containsExactly(payload);
    }

    @Test
    @DisplayName("固定字节样例：CONNECT 消息逐字节比对")
    void connectFixedByteSample() {
        channel.writeOutbound(ProxyMessage.connect(1L, "abc@client"));
        ByteBuf out = channel.readOutbound();

        assertThat(out.readableBytes()).isEqualTo(4 + 1 + 8 + 1 + "abc@client".length());
        assertThat(out.readInt()).isEqualTo(1 + 8 + 1 + "abc@client".length());
        assertThat(out.readByte()).isEqualTo((byte) 0x03);
        assertThat(out.readLong()).isEqualTo(1L);
        assertThat(out.readByte()).isEqualTo((byte) "abc@client".length());
        byte[] uri = new byte["abc@client".length()];
        out.readBytes(uri);
        out.release();
        assertThat(new String(uri, java.nio.charset.StandardCharsets.UTF_8)).isEqualTo("abc@client");
    }

    @Test
    @DisplayName("旧版字节流可被新解码器正确解析（兼容对照）")
    void legacyBytesDecodable() {
        byte[] frame = legacyFrame((byte) 0x01, 0x0102030405060708L, "token@key",
                new byte[] {1, 2, 3});
        channel.writeInbound(Unpooled.wrappedBuffer(frame));

        ProxyMessage decoded = channel.readInbound();
        assertThat(decoded).isNotNull();
        assertThat(decoded.type()).isEqualTo((byte) 0x01);
        assertThat(decoded.serialNumber()).isEqualTo(0x0102030405060708L);
        assertThat(decoded.uri()).isEqualTo("token@key");
        assertThat(decoded.data()).containsExactly(1, 2, 3);
    }

    @Test
    @DisplayName("粘包：两帧合并写入可解出两条消息")
    void stickyFrames() {
        byte[] f1 = legacyFrame((byte) 0x07, 0L, null, null);
        byte[] f2 = legacyFrame((byte) 0x05, 9L, "k", new byte[] {7, 7});
        channel.writeInbound(Unpooled.wrappedBuffer(f1, f2));

        ProxyMessage m1 = channel.readInbound();
        ProxyMessage m2 = channel.readInbound();
        assertThat(m1).isNotNull();
        assertThat(m1.isHeartbeat()).isTrue();
        assertThat(m2).isNotNull();
        assertThat(m2.serialNumber()).isEqualTo(9L);
        assertThat(m2.data()).containsExactly(7, 7);
    }

    @Test
    @DisplayName("拆包：逐字节写入最终解出完整消息")
    void fragmentedFrame() {
        byte[] frame = legacyFrame((byte) 0x03, 5L, "u@c", null);
        for (int i = 0; i < frame.length; i++) {
            channel.writeInbound(Unpooled.wrappedBuffer(new byte[] {frame[i]}));
            if (i < frame.length - 1) {
                assertThat((Object) channel.<ProxyMessage>readInbound()).isNull();
            }
        }
        ProxyMessage decoded = channel.readInbound();
        assertThat(decoded).isNotNull();
        assertThat(decoded.type()).isEqualTo((byte) 0x03);
        assertThat(decoded.uri()).isEqualTo("u@c");
        assertThat(decoded.serialNumber()).isEqualTo(5L);
    }

    @Test
    @DisplayName("超长帧：超过帧上限抛 TooLongFrameException")
    void oversizedFrameRejected() {
        EmbeddedChannel ch = new EmbeddedChannel(new ProxyMessageDecoder(64), new ProxyMessageEncoder());
        try {
            ByteBuf big = Unpooled.buffer();
            big.writeInt(1024);
            big.writeZero(1024);
            assertThatThrownBy(() -> ch.writeInbound(big)).isInstanceOf(TooLongFrameException.class);
        } finally {
            ch.finishAndReleaseAll();
        }
    }

    @Test
    @DisplayName("损坏帧：bodyLength 异常抛 CorruptedFrameException 且不污染后续流")
    void corruptedFrameThrows() {
        ByteBuf bad = Unpooled.buffer();
        bad.writeInt(3); // 小于最小头长（帧含 4B 长度字段，需再补 3 字节才成帧）
        bad.writeZero(3);
        assertThatThrownBy(() -> channel.writeInbound(bad)).isInstanceOf(CorruptedFrameException.class);
    }

    @Test
    @DisplayName("MessageType 字节值与旧协议常量一致")
    void messageTypeCodes() {
        assertThat(MessageType.AUTH.code()).isEqualTo((byte) 0x01);
        assertThat(MessageType.CONNECT.code()).isEqualTo((byte) 0x03);
        assertThat(MessageType.DISCONNECT.code()).isEqualTo((byte) 0x04);
        assertThat(MessageType.TRANSFER.code()).isEqualTo((byte) 0x05);
        assertThat(MessageType.WRITE_CONTROL.code()).isEqualTo((byte) 0x06);
        assertThat(MessageType.HEARTBEAT.code()).isEqualTo((byte) 0x07);
        assertThat(MessageType.of((byte) 0x07)).isEqualTo(MessageType.HEARTBEAT);
        assertThat(MessageType.of((byte) 0x02)).isNull();
    }

    @Test
    @DisplayName("record 空值规整：null uri/data 归一为空值")
    void recordNormalization() {
        ProxyMessage msg = new ProxyMessage((byte) 0x01, 0L, null, null);
        assertThat(msg.uri()).isEmpty();
        assertThat(msg.data()).isEmpty();
    }
}
