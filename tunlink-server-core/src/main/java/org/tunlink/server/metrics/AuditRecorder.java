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

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.store.SqliteStore;

/**
 * 连接级审计：连接接受/拒绝（含原因）、客户端认证、管理操作，异步写入 SQLite
 * （audit_log 表，保留 90 天）。与访问日志（access_log，连接关闭时的流量明细）
 * 互补：审计在连接决策时刻记录「谁被放行/谁被拒绝/为什么」，不依赖连接存活时长。
 *
 * <p>action 命名规范（前缀分域，控制台按前缀筛选）：
 * <ul>
 *   <li>conn.tcp / conn.vhost / conn.stcp —— 用户连接接受/拒绝；</li>
 *   <li>auth.client / auth.login —— 客户端认证、管理台登录；</li>
 *   <li>op.config / op.cert / op.acme / op.settings / op.security —— 管理操作。</li>
 * </ul>
 * result：accept / deny。写入走独立 daemon 线程，SQLite 不可用时静默降级。
 *
 */
public class AuditRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(AuditRecorder.class);

    public static final String RESULT_ACCEPT = "accept";
    public static final String RESULT_DENY = "deny";

    private final SqliteStore store;
    private final ScheduledExecutorService EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "audit-log-persist");
                t.setDaemon(true);
                return t;
            });

    public AuditRecorder(SqliteStore store) {
        this.store = store;
    }

    /**
     * 记录一条审计（连接决策点/认证点/管理操作点调用）。
     *
     * @param action   动作（conn.tcp / conn.vhost / conn.stcp / auth.* / op.*）
     * @param actor    操作者（clientKey / 用户名 / admin）
     * @param sourceIp 来源 IP（连接审计为访客 IP，管理操作为请求 IP）
     * @param target   操作对象（端口 / 域名 / IP / 配置名）
     * @param detail   详情（拒绝原因、变更摘要等）
     * @param result   accept / deny
     */
    public void record(String action, String actor, String sourceIp, String target,
            String detail, String result) {
        if (store == null) {
            return;
        }
        long time = System.currentTimeMillis();
        EXECUTOR.execute(() -> store.insertAuditLog(time, action, actor, sourceIp, target,
                detail, result));
    }

    /**
     * 查询审计记录（新记录在前）。
     *
     * @param action 前缀筛选（conn. / auth. / op.），空返回全部
     * @param result accept / deny / 空
     */
    public List<Map<String, Object>> list(int limit, String action, String result) {
        if (store == null || !store.hasTable("audit_log")) {
            return List.of();
        }
        return store.listAuditLog(limit, action, result);
    }

    public void stop() {
        EXECUTOR.shutdownNow();
    }
}
