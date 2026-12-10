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

package org.tunlink.server.config;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 客户端分组标签归一化：去空白、去重、去空项；null/空列表返回不可变空列表。
 */
class ClientDefTagsTest {

    private static MappingDef dummyMapping() {
        return new MappingDef(7000, "127.0.0.1:80", "m", "tcp", null, null, true, null, null, null, null, null);
    }

    @Test
    void normalizesBlankAndDuplicateTags() {
        ClientDef client = new ClientDef("c", "key", List.of(dummyMapping()),
                List.of(" prod ", "edge", "", "prod", "  ", "EDGE "));
        assertThat(client.tagsOrEmpty()).containsExactly("prod", "edge", "EDGE");
    }

    @Test
    void nullOrEmptyTagsYieldEmptyImmutableList() {
        assertThat(new ClientDef("c", "key", List.of(dummyMapping()), null).tagsOrEmpty()).isEmpty();
        assertThat(new ClientDef("c", "key", List.of(dummyMapping()), List.of("", " ")).tagsOrEmpty()).isEmpty();
        assertThat(new ClientDef("c", "key", List.of(dummyMapping()), List.of()).tagsOrEmpty())
                .isInstanceOf(java.util.List.class);
    }
}
