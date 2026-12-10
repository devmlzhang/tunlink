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

package org.tunlink.server.security;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.store.SqliteStore;

/**
 * IP 封禁：登录/认证失败过多自动临时封禁 + 手动黑名单（SQLite 持久化）。
 *
 * <p>自动封禁：同一 IP 在 10 分钟内失败 5 次，封禁 30 分钟（内存记录，重启失效）。
 * 手动黑名单永久生效。生效点：Web 控制台登录、代理客户端 AUTH 认证。
 *
 */
public class IpBlocker {

    private static final int MAX_FAIL_COUNT = 5;
    private static final long FAIL_WINDOW_MILLIS = 10 * 60 * 1000L;
    private static final long AUTO_BLOCK_MILLIS = 30 * 60 * 1000L;

    /** 自动封禁：ip -> 封禁截止时间戳 */
    private final Map<String, Long> AUTO_BLOCKS = new ConcurrentHashMap<>();

    /** 失败计数：ip -> [次数, 窗口起始时间戳] */
    private final Map<String, long[]> FAIL_COUNTS = new ConcurrentHashMap<>();

    /** 手动黑名单缓存 */
    private volatile Map<String, String> manualBlocks = Map.of();

    private final SqliteStore store;
    private final EventRecorder events;

    public IpBlocker(SqliteStore store, EventRecorder events) {
        this.store = store;
        this.events = events;
    }

    /** 启动时加载手动黑名单 */
    public void load() {
        reload();
    }

    public synchronized void reload() {
        if (store == null) {
            return;
        }
        Map<String, String> blocks = new ConcurrentHashMap<>();
        for (Map<String, Object> row : store.listIpBlocks()) {
            blocks.put((String) row.get("ip"), (String) row.get("note"));
        }
        manualBlocks = blocks;
    }

    /**
     * 是否被封禁（手动黑名单或自动临时封禁）。
     */
    public boolean blocked(String ip) {
        if (ip == null || ip.isEmpty()) {
            return false;
        }
        if (manualBlocks.containsKey(ip)) {
            return true;
        }
        Long until = AUTO_BLOCKS.get(ip);
        if (until == null) {
            return false;
        }
        if (until < System.currentTimeMillis()) {
            AUTO_BLOCKS.remove(ip);
            return false;
        }
        return true;
    }

    /** 剩余封禁秒数（未封禁返回 -1） */
    public long remainSeconds(String ip) {
        Long until = AUTO_BLOCKS.get(ip);
        if (until == null || until < System.currentTimeMillis()) {
            return -1;
        }
        return (until - System.currentTimeMillis()) / 1000 + 1;
    }

    /**
     * 记录一次失败（登录密码错误 / AUTH 认证失败），达到阈值自动封禁。
     */
    public void recordFail(String ip) {
        if (ip == null || ip.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        long[] count = FAIL_COUNTS.computeIfAbsent(ip, k -> new long[] {0, now});
        if (now - count[1] > FAIL_WINDOW_MILLIS) {
            count[0] = 0;
            count[1] = now;
        }
        count[0]++;
        if (count[0] >= MAX_FAIL_COUNT) {
            FAIL_COUNTS.remove(ip);
            AUTO_BLOCKS.put(ip, now + AUTO_BLOCK_MILLIS);
            events.warn(EventRecorder.TYPE_SECURITY, "",
                    "IP " + ip + " 自动封禁 30 分钟（连续失败 " + MAX_FAIL_COUNT + " 次）");
        }
    }

    /** 成功登录清除失败计数 */
    public void clearFails(String ip) {
        if (ip != null) {
            FAIL_COUNTS.remove(ip);
        }
    }

    /** 手动加入黑名单（持久化） */
    public void addManual(String ip, String note) {
        if (store != null) {
            store.insertIpBlock(ip, note);
        }
        reload();
        events.warn(EventRecorder.TYPE_SECURITY, ip, "IP 加入黑名单：" + (note == null ? "" : note));
    }

    /** 移除黑名单（手动 + 自动封禁 + 失败计数） */
    public void remove(String ip) {
        if (store != null) {
            store.deleteIpBlock(ip);
        }
        AUTO_BLOCKS.remove(ip);
        FAIL_COUNTS.remove(ip);
        reload();
        events.info(EventRecorder.TYPE_SECURITY, ip, "IP 移出黑名单");
    }

    /** 黑名单列表（手动 + 自动临时），[{ip, note, time, auto}] */
    public List<Map<String, Object>> list() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, String> e : manualBlocks.entrySet()) {
            result.add(Map.of("ip", e.getKey(), "note",
                    e.getValue() == null ? "" : e.getValue(), "auto", false));
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Long> e : AUTO_BLOCKS.entrySet()) {
            if (e.getValue() > now) {
                result.add(Map.of("ip", e.getKey(), "note",
                        "自动封禁（剩余 " + (e.getValue() - now) / 1000 + " 秒）", "auto", true));
            }
        }
        return result;
    }
}
