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

package org.tunlink.server.ssl.acme;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * 最小 ASN.1 DER 编码器：仅为 ACME 证书签发链路服务（PKCS#10 CSR 构建），
 * 避免引入 BouncyCastle 等第三方依赖。支持本链路用到的原始类型，
 * 不做完整的 ASN.1 校验。
 *
 */
final class DerWriter {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    /** 追加一段已编码的 TLV 元素（子结构组合用，不额外加 tag） */
    DerWriter element(byte[] encodedTlv) {
        out.writeBytes(encodedTlv);
        return this;
    }

    /** 写入一个 TLV 元素（tag + length + content） */
    DerWriter write(int tag, byte[] content) {
        out.write(tag);
        writeLength(content.length);
        out.writeBytes(content);
        return this;
    }

    /** SEQUENCE（0x30） */
    DerWriter sequence(byte[] content) {
        return write(0x30, content);
    }

    /** SET（0x31） */
    DerWriter set(byte[] content) {
        return write(0x31, content);
    }

    /** INTEGER */
    DerWriter integer(long value) {
        if (value == 0) {
            return write(0x02, new byte[] {0x00});
        }
        int len = 64 - Long.numberOfLeadingZeros(value < 0 ? ~value : value);
        int bytes = (len + 7) / 8;
        byte[] content = new byte[bytes];
        for (int i = 0; i < bytes; i++) {
            content[bytes - 1 - i] = (byte) (value >>> (i * 8));
        }
        // 高位为 1（DER 视为负数）时补前导 0
        if ((content[0] & 0x80) != 0) {
            byte[] padded = new byte[bytes + 1];
            System.arraycopy(content, 0, padded, 1, bytes);
            content = padded;
        }
        return write(0x02, content);
    }

    /** BOOLEAN */
    DerWriter bool(boolean value) {
        return write(0x01, new byte[] {value ? (byte) 0xff : 0x00});
    }

    /** NULL */
    DerWriter nullValue() {
        return write(0x05, new byte[0]);
    }

    /** OID（点分十进制字符串，如 2.5.4.3） */
    DerWriter oid(String dotted) {
        String[] parts = dotted.split("\\.");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int first = Integer.parseInt(parts[0]);
        int second = Integer.parseInt(parts[1]);
        body.write(first * 40 + second);
        for (int i = 2; i < parts.length; i++) {
            long v = Long.parseLong(parts[i]);
            if (v == 0) {
                body.write(0x00);
                continue;
            }
            int bits = 64 - Long.numberOfLeadingZeros(v);
            int len = (bits + 6) / 7;
            for (int j = len - 1; j >= 0; j--) {
                int b = (int) ((v >>> (j * 7)) & 0x7f);
                body.write(j == 0 ? b : b | 0x80);
            }
        }
        return write(0x06, body.toByteArray());
    }

    /** UTF8String（0x0C） */
    DerWriter utf8String(String value) {
        return write(0x0c, value.getBytes(StandardCharsets.UTF_8));
    }

    /** UTCTime（0x17，格式 yyMMddHHmmssZ） */
    DerWriter utcTime(String value) {
        return write(0x17, value.getBytes(StandardCharsets.US_ASCII));
    }

    /** BIT STRING（内容前置一个未用位数 0） */
    DerWriter bitString(byte[] data) {
        byte[] content = new byte[data.length + 1];
        System.arraycopy(data, 0, content, 1, data.length);
        return write(0x03, content);
    }

    /** OCTET STRING（0x04） */
    DerWriter octetString(byte[] data) {
        return write(0x04, data);
    }

    /** context 标签（构造类型，0xA0 | n），PKCS#10 attributes 等使用 */
    DerWriter context(int n, byte[] content) {
        return write(0xa0 | n, content);
    }

    /** context 标签（原始类型，0x80 | n），SAN dNSName 使用 */
    DerWriter contextPrimitive(int n, byte[] content) {
        return write(0x80 | n, content);
    }

    byte[] toBytes() {
        return out.toByteArray();
    }

    private void writeLength(int length) {
        if (length < 0x80) {
            out.write(length);
        } else {
            int bytes = (32 - Integer.numberOfLeadingZeros(length) + 7) / 8;
            out.write(0x80 | bytes);
            for (int i = bytes - 1; i >= 0; i--) {
                out.write((length >>> (i * 8)) & 0xff);
            }
        }
    }
}
