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

import java.util.Map;

import org.tunlink.server.AppContext;
import org.tunlink.server.config.ClientDef;
import org.tunlink.server.config.MappingDef;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.config.ProxyConfig.PortEntry;

/**
 * Prometheus 文本格式（text/plain; version=0.0.4）指标渲染。
 *
 * <p>导出内容：在线客户端数、活跃连接数、映射统计、按端口累计流量、
 * 每映射配额用量与上限（bytes；limit 为 0 表示未配置上限）。
 * 流量指标为进程启动以来累计值（控制台"重置"操作会清零，与 /metrics/get 语义一致）。
 *
 */
public final class PrometheusTextRenderer {

    private PrometheusTextRenderer() {
    }

    /** 渲染全部指标为 Prometheus 文本格式 */
    public static String render(AppContext app) {
        StringBuilder sb = new StringBuilder(4096);
        appendGauge(sb, "tunlink_up", "Tunlink server is running (1 = up).", 1);

        appendGauge(sb, "tunlink_clients_online", "Online proxy clients.", app.channels().onlineClientCount());
        appendGauge(sb, "tunlink_clients_configured", "Configured proxy clients.", app.config().getClients().size());
        appendGauge(sb, "tunlink_connections_active", "Active user connections.",
                app.channels().allUserChannels().size());

        int total = 0;
        int enabled = 0;
        for (ClientDef client : app.config().getClients()) {
            for (MappingDef mapping : client.proxyMappings()) {
                total++;
                if (mapping.enabledOrTrue()) {
                    enabled++;
                }
            }
        }
        appendGauge(sb, "tunlink_mappings_total", "Total proxy mappings.", total);
        appendGauge(sb, "tunlink_mappings_enabled", "Enabled proxy mappings.", enabled);

        // 按端口累计流量（bytes 计数与 /metrics/get 同源）
        for (Metrics m : app.metrics().getAllMetrics()) {
            PortEntry entry = app.config().getPortEntry(m.port());
            String clientKey = escape(entry == null ? "" : entry.clientKey());
            appendLabeledGauge(sb, "tunlink_port_bytes_total", "Bytes read from users (ingress).",
                    "port=\"" + m.port() + "\",client=\"" + clientKey + "\",direction=\"read\"", m.readBytes());
            appendLabeledGauge(sb, "tunlink_port_bytes_total", "Bytes written to users (egress).",
                    "port=\"" + m.port() + "\",client=\"" + clientKey + "\",direction=\"write\"", m.wroteBytes());
        }

        // 每映射配额用量与上限
        ProxyConfig config = app.config();
        for (Map.Entry<Integer, PortEntry> e : config.portEntrySnapshot().entrySet()) {
            appendQuota(sb, app, "p:" + e.getKey());
        }
        for (Map.Entry<String, PortEntry> e : config.hostEntrySnapshot().entrySet()) {
            appendQuota(sb, app, "h:" + e.getKey());
        }
        return sb.toString();
    }

    /** 单个映射的配额指标（mapping 标签 = 端口 / 域名） */
    private static void appendQuota(StringBuilder sb, AppContext app, String key) {
        Map<String, Object> usage = app.quota().usageOf(key);
        long dayBytes = ((Number) usage.get("dayBytes")).longValue();
        long monthBytes = ((Number) usage.get("monthBytes")).longValue();
        long dayLimitMb = ((Number) usage.get("quotaDailyMb")).longValue();
        long monthLimitMb = ((Number) usage.get("quotaMonthlyMb")).longValue();
        String mappingLabel = escape(key.substring(2));
        String labels = "mapping=\"" + mappingLabel + "\"";
        appendLabeledGauge(sb, "tunlink_mapping_quota_used_bytes", "Quota usage in current window.",
                labels + ",window=\"day\"", dayBytes);
        appendLabeledGauge(sb, "tunlink_mapping_quota_used_bytes", "Quota usage in current window.",
                labels + ",window=\"month\"", monthBytes);
        appendLabeledGauge(sb, "tunlink_mapping_quota_limit_bytes", "Quota limit (0 = unlimited).",
                labels + ",window=\"day\"", dayLimitMb * 1024 * 1024);
        appendLabeledGauge(sb, "tunlink_mapping_quota_limit_bytes", "Quota limit (0 = unlimited).",
                labels + ",window=\"month\"", monthLimitMb * 1024 * 1024);
    }

    private static void appendGauge(StringBuilder sb, String name, String help, long value) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" gauge\n");
        sb.append(name).append(' ').append(value).append('\n');
    }

    /** 追加带标签的 gauge（labels 为已拼好的 `k="v",...` 文本） */
    private static void appendLabeledGauge(StringBuilder sb, String name, String help, String labels, long value) {
        sb.append("# HELP ").append(name).append(' ').append(help).append('\n');
        sb.append("# TYPE ").append(name).append(" gauge\n");
        sb.append(name).append('{').append(labels).append("} ").append(value).append('\n');
    }

    /** Prometheus label 值转义：\ " \n */
    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
