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

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BackendSelector 单测：多后端拆分、轮询分摊、故障剔除与冷却恢复。
 *
 */
class BackendSelectorTest {

    @Test
    @DisplayName("单后端直通与多后端拆分")
    void singleAndSplit() {
        BackendSelector selector = new BackendSelector();
        assertThat(selector.select("127.0.0.1:80")).isEqualTo("127.0.0.1:80");
        assertThat(selector.select(null)).isNull();
        // 逗号分隔的多后端：轮询覆盖全部
        Set<String> seen = Set.of(
                selector.select(" 1.1.1.1:80 , 2.2.2.2:80 "),
                selector.select("1.1.1.1:80,2.2.2.2:80"));
        assertThat(seen).containsExactlyInAnyOrder("1.1.1.1:80", "2.2.2.2:80");
        assertThat(BackendSelector.split("a:1,,b:2,")).containsExactly("a:1", "b:2");
    }

    @Test
    @DisplayName("轮询分摊：连续选择均匀覆盖两个后端")
    void roundRobinDistribution() {
        BackendSelector selector = new BackendSelector();
        String a = "10.0.0.1:8080";
        String b = "10.0.0.2:8080";
        int aCount = 0;
        int bCount = 0;
        for (int i = 0; i < 10; i++) {
            String picked = selector.select(a + "," + b);
            if (picked.equals(a)) {
                aCount++;
            } else {
                bCount++;
            }
        }
        assertThat(aCount).isEqualTo(5);
        assertThat(bCount).isEqualTo(5);
    }

    @Test
    @DisplayName("故障剔除：标记失败的后端被跳过，冷却后重新参与")
    void failoverAndCooldown() throws Exception {
        BackendSelector selector = new BackendSelector();
        String a = "10.0.0.1:80";
        String b = "10.0.0.2:80";
        selector.markFail(b);
        // 冷却期内只选健康后端
        for (int i = 0; i < 5; i++) {
            assertThat(selector.select(a + "," + b)).isEqualTo(a);
        }
        // 模拟冷却期结束（把失败时间戳拨回 31 秒前）
        expireFail(selector, b);
        assertThat(selector.select(a + "," + b)).isEqualTo(b);
    }

    @Test
    @DisplayName("全部失败时仍轮询全部候选（恢复探测）")
    void allFailedFallback() {
        BackendSelector selector = new BackendSelector();
        String a = "10.0.0.1:80";
        String b = "10.0.0.2:80";
        selector.markFail(a);
        selector.markFail(b);
        Set<String> seen = Set.of(selector.select(a + "," + b), selector.select(a + "," + b));
        assertThat(seen).containsExactlyInAnyOrder(a, b);
    }

    @Test
    @DisplayName("成功标记覆盖失败状态：后端重新参与轮询")
    void markOkCoversFail() {
        BackendSelector selector = new BackendSelector();
        String a = "10.0.0.1:80";
        String b = "10.0.0.2:80";
        selector.markFail(a);
        // 失败期间只选 b
        assertThat(selector.select(a + "," + b)).isEqualTo(b);
        selector.markOk(a);
        // 恢复后重新参与轮询（RR 游标延续，两后端交替）
        Set<String> seen = Set.of(selector.select(a + "," + b), selector.select(a + "," + b));
        assertThat(seen).containsExactlyInAnyOrder(a, b);
    }

    /** 反射将指定后端的失败时间戳拨回冷却期之前 */
    @SuppressWarnings("unchecked")
    private static void expireFail(BackendSelector selector, String lan) throws Exception {
        Field field = BackendSelector.class.getDeclaredField("states");
        field.setAccessible(true);
        Map<String, long[]> states = (ConcurrentHashMap<String, long[]>) field.get(selector);
        states.get(lan)[1] = System.currentTimeMillis() - BackendSelector.COOLDOWN_MILLIS - 1000;
    }
}
