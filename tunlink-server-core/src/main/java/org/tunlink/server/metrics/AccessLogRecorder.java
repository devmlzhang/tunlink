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
 * 访问日志：用户连接关闭时异步写入 SQLite（保留 30 天），供控制台查询审计
 * 「谁在什么时间访问了哪个端口」。写入走独立 daemon 线程，不阻塞代理链路；
 * SQLite 不可用时静默降级（只记 debug 日志）。
 *
 */
public class AccessLogRecorder {

    private static final Logger LOG = LoggerFactory.getLogger(AccessLogRecorder.class);

    private final SqliteStore store;
    private final ScheduledExecutorService EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "access-log-persist");
                t.setDaemon(true);
                return t;
            });

    public AccessLogRecorder(SqliteStore store) {
        this.store = store;
    }

    /**
     * 记录一条访问日志（连接关闭时调用）。
     *
     * @param port     公网端口（vhost 域名映射为共享端口）
     * @param type     tcp / udp / http
     * @param host     vhost 域名（非域名映射为空）
     * @param lan      内网目标 ip:port
     * @param sourceIp 访客来源 IP
     */
    public void record(String clientKey, int port, String type, String host, String lan,
            String sourceIp, long readBytes, long wroteBytes, long durationMillis) {
        if (store == null) {
            return;
        }
        long time = System.currentTimeMillis();
        EXECUTOR.execute(() -> store.insertAccessLog(time, clientKey, port, type, host,
                lan, sourceIp, readBytes, wroteBytes, Math.max(durationMillis, 0)));
    }

    /**
     * 查询访问日志（新记录在前）。
     *
     * @param clientKey 为空返回全部客户端
     * @param port      null 或 <=0 返回全部端口
     */
    public List<Map<String, Object>> list(int limit, String clientKey, Integer port) {
        if (store == null || !store.hasTable("access_log")) {
            return List.of();
        }
        return store.listAccessLog(limit, clientKey, port);
    }

    public void stop() {
        EXECUTOR.shutdownNow();
    }
}
