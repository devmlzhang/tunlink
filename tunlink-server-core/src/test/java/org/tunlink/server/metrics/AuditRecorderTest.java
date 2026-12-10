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

package org.tunlink.server.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.tunlink.server.store.SqliteStore;

/**
 * AuditRecorder 单测：异步落库、action 前缀筛选、result 过滤与存储不可用降级。
 *
 */
class AuditRecorderTest {

    private static SqliteStore store;
    private static AuditRecorder audit;
    private static Path fakeHome;

    @BeforeAll
    static void setup() throws Exception {
        fakeHome = Files.createTempDirectory("audit-test-");
        System.setProperty("user.home", fakeHome.toString());
        store = new SqliteStore();
        audit = new AuditRecorder(store);
    }

    @AfterAll
    static void tearDown() {
        audit.stop();
    }

    private void awaitPersist(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline && !condition.getAsBoolean()) {
            Thread.sleep(50);
        }
    }

    @Test
    @DisplayName("记录连接拒绝、认证与操作审计，支持前缀与结果筛选")
    void recordAndFilter() throws Exception {
        audit.record("conn.vhost", "itclient", "1.2.3.4", "a.example.com", "白名单拒绝",
                AuditRecorder.RESULT_DENY);
        audit.record("conn.tcp", "itclient", "1.2.3.4", "18180", "转发到 10.0.0.5:80",
                AuditRecorder.RESULT_ACCEPT);
        audit.record("auth.login", "admin", "2.3.4.5", "", "登录成功", AuditRecorder.RESULT_ACCEPT);
        audit.record("op.config", "admin", "2.3.4.5", "2 个客户端", "配置更新",
                AuditRecorder.RESULT_ACCEPT);

        awaitPersist(() -> !store.listAuditLog(100, "", "").isEmpty());

        List<Map<String, Object>> all = store.listAuditLog(100, "", "");
        assertThat(all).hasSize(4);
        // 新记录在前
        assertThat(all.get(0).get("action")).isEqualTo("op.config");

        // conn. 前缀：仅连接类，两条（accept + deny）
        List<Map<String, Object>> conn = store.listAuditLog(100, "conn.", "");
        assertThat(conn).hasSize(2);
        assertThat(conn.stream().allMatch(r -> String.valueOf(r.get("action")).startsWith("conn.")))
                .isTrue();

        // conn. + deny：仅白名单拒绝一条
        List<Map<String, Object>> denies = store.listAuditLog(100, "conn.", AuditRecorder.RESULT_DENY);
        assertThat(denies).hasSize(1);
        assertThat(denies.get(0).get("action")).isEqualTo("conn.vhost");
        assertThat(denies.get(0).get("target")).isEqualTo("a.example.com");
        assertThat(denies.get(0).get("sourceIp")).isEqualTo("1.2.3.4");

        // auth.login 精确匹配
        List<Map<String, Object>> logins = store.listAuditLog(100, "auth.login", "");
        assertThat(logins).hasSize(1);
        assertThat(logins.get(0).get("actor")).isEqualTo("admin");

        // limit 生效
        assertThat(store.listAuditLog(2, "", "")).hasSize(2);

        // 空结果默认 accept（未传 result 落库为 accept）
        audit.record("op.cert", "admin", "1.1.1.1", "a.com", "上传", "");
        awaitPersist(() -> store.listAuditLog(100, "op.cert", "").size() == 1);
        assertThat(store.listAuditLog(100, "op.cert", "").get(0).get("result"))
                .isEqualTo(AuditRecorder.RESULT_ACCEPT);
    }

    @Test
    @DisplayName("存储不可用时静默降级不抛异常")
    void nullStoreDegrades() {
        AuditRecorder degraded = new AuditRecorder(null);
        degraded.record("conn.tcp", "", "1.1.1.1", "8080", "x", AuditRecorder.RESULT_ACCEPT);
        assertThat(degraded.list(10, "", "")).isEmpty();
        degraded.stop();
    }
}
