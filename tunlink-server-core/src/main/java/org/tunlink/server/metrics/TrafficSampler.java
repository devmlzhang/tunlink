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

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.store.SqliteStore;

/**
 * 流量历史采样：每 10 秒计算各端口增量并写入 SQLite traffic 表，
 * 供前端流量趋势图表展示；保留 7 天。
 *
 */
public class TrafficSampler {

    private static final Logger LOG = LoggerFactory.getLogger(TrafficSampler.class);

    public static final long INTERVAL_MILLIS = 10_000;
    /** 流量历史保留 7 天 */
    private static final long RETENTION_MILLIS = 7L * 24 * 3600 * 1000;

    /** 上次采样的累计值：port -> [readBytes, wroteBytes, channels] */
    private volatile Map<Integer, long[]> lastSnapshot = Map.of();

    private final ScheduledExecutorService EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "traffic-sampler");
                t.setDaemon(true);
                return t;
            });

    private final SqliteStore store;
    private final MetricsCollector metrics;

    public TrafficSampler(SqliteStore store, MetricsCollector metrics) {
        this.store = store;
        this.metrics = metrics;
    }

    public void start() {
        EXECUTOR.scheduleWithFixedDelay(this::sample, INTERVAL_MILLIS,
                INTERVAL_MILLIS, TimeUnit.MILLISECONDS);
        LOG.info("traffic sampler started (interval {}s)", INTERVAL_MILLIS / 1000);
    }

    private void sample() {
        try {
            List<Metrics> all = metrics.getAllMetrics();
            Map<Integer, long[]> prev = lastSnapshot;
            Map<Integer, long[]> current = new HashMap<>();
            Map<Integer, long[]> deltas = new LinkedHashMap<>();
            long now = System.currentTimeMillis();
            for (Metrics m : all) {
                long[] cur = {m.readBytes(), m.wroteBytes(), m.channels()};
                current.put(m.port(), cur);
                long[] old = prev.get(m.port());
                if (old == null) {
                    continue; // 首次见到该端口只记录基线，不产生增量
                }
                long readDelta = Math.max(0, cur[0] - old[0]);
                long wroteDelta = Math.max(0, cur[1] - old[1]);
                if (readDelta == 0 && wroteDelta == 0) {
                    continue; // 空闲端口不落库
                }
                deltas.put(m.port(), new long[] {readDelta, wroteDelta, cur[2]});
            }
            lastSnapshot = current;
            if (!deltas.isEmpty()) {
                if (store != null) {
                    store.insertTrafficSamples(now, deltas);
                }
            }
        } catch (Exception e) {
            LOG.warn("traffic sample error: {}", e.getMessage());
        }
    }
}
