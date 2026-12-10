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

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.RuntimeMXBean;
import java.lang.management.ThreadMXBean;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.tunlink.common.Version;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.ClientDef;
import org.tunlink.server.config.ProxyConfig;

/**
 * 系统监控信息收集：JVM、运行时长、代理概况，供前端「系统监控」页展示。
 *
 */
public class SystemInfoCollector {

    private SystemInfoCollector() {
    }

    /**
     * 汇总当前系统信息（LinkedHashMap 保证前端展示顺序稳定）。
     */
    public static Map<String, Object> collect() {
        Map<String, Object> info = new LinkedHashMap<>();
        AppContext app = AppContext.get();

        // JVM / 运行环境
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        RuntimeMXBean runtime = ManagementFactory.getRuntimeMXBean();
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        long heapUsed = memory.getHeapMemoryUsage().getUsed();
        long heapMax = memory.getHeapMemoryUsage().getMax();

        info.put("version", Version.VERSION);
        info.put("javaVersion", System.getProperty("java.version"));
        info.put("osName", System.getProperty("os.name") + " " + System.getProperty("os.arch"));
        info.put("uptimeMillis", runtime.getUptime());
        info.put("heapUsed", heapUsed);
        info.put("heapMax", heapMax);
        info.put("threadCount", threads.getThreadCount());

        // 代理概况
        ProxyConfig config = ProxyConfig.getInstance();
        int totalClients = config.getClients().size();
        int onlineClients = 0;
        for (String key : config.getClientKeySet()) {
            if (app.channels().getCmdChannel(key) != null) {
                onlineClients++;
            }
        }
        info.put("clientsTotal", totalClients);
        info.put("clientsOnline", onlineClients);
        int mappingsTotal = 0;
        for (ClientDef client : config.getClients()) {
            mappingsTotal += client.proxyMappings().size();
        }
        info.put("mappingsTotal", mappingsTotal);
        info.put("portsTotal", config.getUserPorts().size());
        info.put("portsBound", app.boundUserPorts().size());

        // 累计流量（字节）
        long readBytes = 0;
        long wroteBytes = 0;
        long channels = 0;
        List<Metrics> all = app.metrics().getAllMetrics();
        for (Metrics m : all) {
            readBytes += m.readBytes();
            wroteBytes += m.wroteBytes();
            channels += m.channels();
        }
        info.put("readBytes", readBytes);
        info.put("wroteBytes", wroteBytes);
        info.put("activeChannels", channels);
        return info;
    }
}
