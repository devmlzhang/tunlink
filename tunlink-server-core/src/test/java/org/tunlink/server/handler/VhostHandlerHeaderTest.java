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

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * VhostHandler 首请求代理信息头注入（X-Forwarded-For / X-Real-IP / X-Forwarded-Proto）单测。
 */
class VhostHandlerHeaderTest {

    private static ByteBuf buf(String text) {
        return Unpooled.wrappedBuffer(text.getBytes(StandardCharsets.US_ASCII));
    }

    private static String str(ByteBuf buf) {
        String s = buf.toString(StandardCharsets.US_ASCII);
        buf.release();
        return s;
    }

    @Test
    @DisplayName("无既有代理头：注入三头且 body 原样保留")
    void injectBasics() {
        ByteBuf out = VhostHandler.injectForwardHeaders(
                buf("GET / HTTP/1.1\r\nHost: a.com\r\n\r\nbody-bytes"), "9.9.9.9", false);
        assertThat(str(out))
                .startsWith("GET / HTTP/1.1\r\n")
                .contains("Host: a.com\r\n")
                .contains("X-Forwarded-For: 9.9.9.9\r\n")
                .contains("X-Real-IP: 9.9.9.9\r\n")
                .contains("X-Forwarded-Proto: http\r\n")
                .endsWith("\r\n\r\nbody-bytes");
    }

    @Test
    @DisplayName("已有 XFF 追加合并，伪造的 X-Real-IP / X-Forwarded-Proto 被覆盖")
    void mergeAndOverride() {
        ByteBuf out = VhostHandler.injectForwardHeaders(
                buf("GET / HTTP/1.1\r\nHost: a.com\r\n"
                        + "x-forwarded-for: 1.2.3.4\r\n"
                        + "X-Real-IP: 6.6.6.6\r\n"
                        + "X-Forwarded-Proto: https\r\n\r\n"), "9.9.9.9", false);
        String text = str(out);
        assertThat(text)
                .contains("X-Forwarded-For: 1.2.3.4, 9.9.9.9\r\n")
                .contains("X-Real-IP: 9.9.9.9\r\n")
                .contains("X-Forwarded-Proto: http\r\n")
                .doesNotContain("6.6.6.6");
        // 三头只出现一次
        assertThat(text.split("X-Real-IP:", -1).length - 1).isEqualTo(1);
    }

    @Test
    @DisplayName("HTTPS 入口：X-Forwarded-Proto 为 https")
    void httpsProto() {
        ByteBuf out = VhostHandler.injectForwardHeaders(
                buf("GET / HTTP/1.1\r\nHost: a.com\r\n\r\n"), "9.9.9.9", true);
        assertThat(str(out)).contains("X-Forwarded-Proto: https\r\n");
    }

    @Test
    @DisplayName("来源 IP 为空或头部不完整：原样返回不注入")
    void passthroughCases() {
        ByteBuf emptyIp = buf("GET / HTTP/1.1\r\nHost: a.com\r\n\r\n");
        assertThat(VhostHandler.injectForwardHeaders(emptyIp, "", false)).isSameAs(emptyIp);

        ByteBuf noHeaders = buf("GET / HTTP/1.1\r\nHost: a.com\r\n");
        assertThat(VhostHandler.injectForwardHeaders(noHeaders, "9.9.9.9", false)).isSameAs(noHeaders);
    }
}
