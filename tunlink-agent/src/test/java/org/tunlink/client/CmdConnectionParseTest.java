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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CmdConnection 多服务端地址解析（server.host 逗号分隔，host 或 host:port）单测。
 */
class CmdConnectionParseTest {

    @Test
    @DisplayName("单个 host：使用默认端口")
    void singleHost() {
        String[][] servers = CmdConnection.parseServers("10.0.0.1", 4900);
        assertThat(servers).hasDimensions(1, 2);
        assertThat(servers[0]).containsExactly("10.0.0.1", "4900");
    }

    @Test
    @DisplayName("逗号分隔多地址：host 与 host:port 混用，空条目剔除")
    void multipleHosts() {
        String[][] servers = CmdConnection.parseServers(
                " primary.example.com , backup.example.com:5900 , 10.0.0.3 ,, ", 4900);
        assertThat(servers).hasDimensions(3, 2);
        assertThat(servers[0]).containsExactly("primary.example.com", "4900");
        assertThat(servers[1]).containsExactly("backup.example.com", "5900");
        assertThat(servers[2]).containsExactly("10.0.0.3", "4900");
    }

    @Test
    @DisplayName("IPv6 裸地址（多个冒号）整段作为 host 使用默认端口")
    void ipv6Address() {
        String[][] servers = CmdConnection.parseServers("2001:db8::1", 4993);
        assertThat(servers).hasDimensions(1, 2);
        assertThat(servers[0]).containsExactly("2001:db8::1", "4993");
    }

    @Test
    @DisplayName("全空配置：返回空数组（构造方回退默认地址）")
    void emptyConfig() {
        assertThat(CmdConnection.parseServers("", 4900)).isEmpty();
    }
}
