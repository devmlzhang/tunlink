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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.ProxyChannelManager;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.handler.SpeedLimitManager;

import io.netty.channel.Channel;

/**
 * 每映射流量配额：日/月上限（MB），超限自动断开该映射全部活跃连接并记录告警事件，
 * 新连接在窗口重置前被拒绝（TCP/UDP 端口映射与 vhost 域名映射均生效）。
 *
 * <p>映射键：vhost 域名映射为 {@code h:<host>}，端口映射为 {@code p:<port>}（端口段逐端口计）。
 * 字节统计复用用户连接字节计数链路（ProxyChannelManager.countUserRead/countUserWrite），
 * 窗口按自然日/自然月对齐，每次计数时惰性重置，无额外定时任务。
 *
 */
public class QuotaManager {

    private static final Logger LOG = LoggerFactory.getLogger(QuotaManager.class);

    /** 单键用量：[dayKey, monthKey, dayBytes, monthBytes]，dayKey=yyyyMMdd，monthKey=yyyyMM */
    private static final class Usage {
        long dayKey;
        long monthKey;
        long dayBytes;
        long monthBytes;
        /** 本窗口内已发出超限告警（避免每帧刷事件） */
        boolean exceededNotified;
    }

    private final ProxyConfig config;
    private final ProxyChannelManager channels;
    private final EventRecorder events;

    private final ConcurrentHashMap<String, Usage> usage = new ConcurrentHashMap<>();

    public QuotaManager(ProxyConfig config, ProxyChannelManager channels, EventRecorder events) {
        this.config = config;
        this.channels = channels;
        this.events = events;
    }

    /** 用户通道对应的映射键（vhost 域名优先） */
    public String keyOf(Channel userChannel) {
        String host = userChannel.attr(SpeedLimitManager.USER_HOST).get();
        if (host != null && !host.isEmpty()) {
            return "h:" + host;
        }
        return "p:" + channels.userChannelPort(userChannel);
    }

    /**
     * 累计映射流量并检查配额（每次用户字节计数时调用）；超限时断开该映射全部连接。
     */
    public void count(String key, long bytes) {
        Usage u = usage.computeIfAbsent(key, k -> new Usage());
        synchronized (u) {
            long dayKey = dayKey();
            long monthKey = monthKey();
            if (u.dayKey != dayKey) {
                u.dayKey = dayKey;
                u.dayBytes = 0;
                u.exceededNotified = false;
            }
            if (u.monthKey != monthKey) {
                u.monthKey = monthKey;
                u.monthBytes = 0;
                u.exceededNotified = false;
            }
            u.dayBytes += bytes;
            u.monthBytes += bytes;
            if (exceeded(key, u) && !u.exceededNotified) {
                u.exceededNotified = true;
                notifyExceeded(key, u);
            }
        }
    }

    /**
     * 新连接是否放行（配额未超限）；仅检查已累计用量，不阻塞调用线程。
     */
    public boolean allowed(String key) {
        Usage u = usage.get(key);
        if (u == null) {
            return true;
        }
        synchronized (u) {
            if (u.dayKey != dayKey()) {
                u.dayKey = dayKey();
                u.dayBytes = 0;
                u.exceededNotified = false;
            }
            if (u.monthKey != monthKey()) {
                u.monthKey = monthKey();
                u.monthBytes = 0;
                u.exceededNotified = false;
            }
            return !exceeded(key, u);
        }
    }

    /** 配额用量：{dayBytes, monthBytes, quotaDailyMb, quotaMonthlyMb} */
    public Map<String, Object> usageOf(String key) {
        Map<String, Object> result = new HashMap<>();
        ProxyConfig.PortEntry entry = entryOf(key);
        Usage u = usage.get(key);
        synchronized (u == null ? new Object() : u) {
            result.put("dayBytes", u == null ? 0L : currentWindowValue(u, true));
            result.put("monthBytes", u == null ? 0L : currentWindowValue(u, false));
        }
        result.put("quotaDailyMb", entry == null ? 0L : entry.quotaDailyMb());
        result.put("quotaMonthlyMb", entry == null ? 0L : entry.quotaMonthlyMb());
        return result;
    }

    private long currentWindowValue(Usage u, boolean daily) {
        if (daily && u.dayKey != dayKey()) {
            return 0;
        }
        if (!daily && u.monthKey != monthKey()) {
            return 0;
        }
        return daily ? u.dayBytes : u.monthBytes;
    }

    /** 是否超限（需在持有 Usage 锁时调用） */
    private boolean exceeded(String key, Usage u) {
        ProxyConfig.PortEntry entry = entryOf(key);
        if (entry == null) {
            return false;
        }
        if (entry.quotaDailyMb() > 0 && u.dayBytes > entry.quotaDailyMb() * 1024 * 1024) {
            return true;
        }
        return entry.quotaMonthlyMb() > 0 && u.monthBytes > entry.quotaMonthlyMb() * 1024 * 1024;
    }

    private ProxyConfig.PortEntry entryOf(String key) {
        if (key.startsWith("h:")) {
            return config.getHostEntry(key.substring(2));
        }
        if (key.startsWith("p:")) {
            try {
                return config.getPortEntry(Integer.parseInt(key.substring(2)));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** 超限处理：断开该映射全部活跃连接 + 记录告警事件（走告警通知渠道） */
    private void notifyExceeded(String key, Usage u) {
        ProxyConfig.PortEntry entry = entryOf(key);
        String target = key.startsWith("h:") ? "域名 " + key.substring(2) : "端口 " + key.substring(2);
        String clientKey = entry == null ? "" : entry.clientKey();
        LOG.warn("quota exceeded, {}, day {}MB / month {}MB", key,
                u.dayBytes / 1024 / 1024, u.monthBytes / 1024 / 1024);
        events.error(EventRecorder.TYPE_ALARM, clientKey,
                "流量配额超限：" + target + " 已断开全部连接，新连接在配额窗口重置前被拒绝");
        List<Channel> toClose = new ArrayList<>();
        for (Channel userChannel : channels.allUserChannels()) {
            if (keyOf(userChannel).equals(key)) {
                toClose.add(userChannel);
            }
        }
        for (Channel userChannel : toClose) {
            userChannel.close();
        }
    }

    private long dayKey() {
        java.time.LocalDate d = java.time.LocalDate.now();
        return d.getYear() * 10000L + d.getMonthValue() * 100L + d.getDayOfMonth();
    }

    private long monthKey() {
        java.time.LocalDate d = java.time.LocalDate.now();
        return d.getYear() * 100L + d.getMonthValue();
    }
}
