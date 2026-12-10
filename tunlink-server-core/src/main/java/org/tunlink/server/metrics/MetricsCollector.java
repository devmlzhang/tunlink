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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 按端口聚合的流量指标收集器。
 *
 */
public class MetricsCollector {

    private final Map<Integer, MetricsCollector> METRICS_COLLECTORS = new ConcurrentHashMap<>();

    private final Integer port;
    private final AtomicLong readBytes = new AtomicLong();
    private final AtomicLong wroteBytes = new AtomicLong();
    private final AtomicLong readMsgs = new AtomicLong();
    private final AtomicLong wroteMsgs = new AtomicLong();
    private final AtomicInteger channels = new AtomicInteger();

    /** 按端口聚合的指标收集器实例（AppContext 持有） */
    public MetricsCollector() {
        this.port = null;
    }

    private MetricsCollector(Integer port) {
        this.port = port;
    }

    public MetricsCollector getCollector(Integer port) {
        return METRICS_COLLECTORS.computeIfAbsent(port, p -> new MetricsCollector(p));
    }

    public List<Metrics> getAndResetAllMetrics() {
        List<Metrics> allMetrics = new ArrayList<>();
        for (MetricsCollector collector : METRICS_COLLECTORS.values()) {
            allMetrics.add(collector.getAndResetMetrics());
        }
        return allMetrics;
    }

    public List<Metrics> getAllMetrics() {
        List<Metrics> allMetrics = new ArrayList<>();
        for (MetricsCollector collector : METRICS_COLLECTORS.values()) {
            allMetrics.add(collector.getMetrics());
        }
        return allMetrics;
    }

    public Metrics getAndResetMetrics() {
        return new Metrics(port, readBytes.getAndSet(0), wroteBytes.getAndSet(0),
                readMsgs.getAndSet(0), wroteMsgs.getAndSet(0), channels.get(), System.currentTimeMillis());
    }

    public Metrics getMetrics() {
        return new Metrics(port, readBytes.get(), wroteBytes.get(),
                readMsgs.get(), wroteMsgs.get(), channels.get(), System.currentTimeMillis());
    }

    public void incrementReadBytes(long bytes) {
        readBytes.addAndGet(bytes);
    }

    public void incrementWroteBytes(long bytes) {
        wroteBytes.addAndGet(bytes);
    }

    public void incrementReadMsgs(long msgs) {
        readMsgs.addAndGet(msgs);
    }

    public void incrementWroteMsgs(long msgs) {
        wroteMsgs.addAndGet(msgs);
    }

    public AtomicInteger getChannels() {
        return channels;
    }

    public Integer getPort() {
        return port;
    }
}
