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

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.tunlink.server.store.SqliteStore;

/**
 * 服务端事件记录器：内存环形缓冲 + SQLite 持久化，记录客户端上下线、
 * 穿透失败等关键事件，供前端「事件日志」页展示。
 *
 * <p>内存保留 1000 条；SQLite 保留 30 天（查询以库为准，库不可用时降级内存）。
 *
 */
public class EventRecorder {

    /** 事件级别 */
    public static final String LEVEL_INFO = "info";
    public static final String LEVEL_WARN = "warn";
    public static final String LEVEL_ERROR = "error";

    /** 事件类型 */
    public static final String TYPE_CLIENT = "客户端";
    public static final String TYPE_TUNNEL = "穿透";
    public static final String TYPE_SECURITY = "安全";
    public static final String TYPE_SYSTEM = "系统";
    public static final String TYPE_ALARM = "告警";

    /** 默认保留 1000 条 */
    private static final int CAPACITY = 1000;

    private final ArrayDeque<Event> EVENTS = new ArrayDeque<>(CAPACITY);

    /** SQLite 写入与告警通知共用单线程，避免阻塞 IO 线程 */
    private final ScheduledExecutorService EVENT_EXECUTOR =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "event-persist");
                t.setDaemon(true);
                return t;
            });

    private final SqliteStore store;
    private final AlarmNotifier alarms;

    /** 事件监听器（控制台实时推送等场景，在持久化线程回调；失败静默忽略） */
    private volatile java.util.function.Consumer<Event> eventListener;

    public EventRecorder(SqliteStore store, AlarmNotifier alarms) {
        this.store = store;
        this.alarms = alarms;
    }

    /** 注册事件监听器（单播，后注册覆盖先注册） */
    public void setEventListener(java.util.function.Consumer<Event> listener) {
        this.eventListener = listener;
    }

    /**
     * 单条事件（time 为毫秒时间戳，展示时格式化）。
     */
    public record Event(long time, String level, String type, String clientKey, String message) {
    }

    /** 记录信息级事件 */
    public void info(String type, String clientKey, String message) {
        record(LEVEL_INFO, type, clientKey, message);
    }

    /** 记录警告级事件 */
    public void warn(String type, String clientKey, String message) {
        record(LEVEL_WARN, type, clientKey, message);
    }

    /** 记录错误级事件 */
    public void error(String type, String clientKey, String message) {
        record(LEVEL_ERROR, type, clientKey, message);
    }

    /**
     * 记录事件：内存环形缓冲（超容量淘汰最旧）+ 异步 SQLite 持久化 + 告警通知。
     */
    public void record(String level, String type, String clientKey, String message) {
        Event event = new Event(System.currentTimeMillis(), level, type,
                clientKey == null ? "" : clientKey, message);
        try {
            synchronized (EVENTS) {
                if (EVENTS.size() >= CAPACITY) {
                    EVENTS.pollFirst();
                }
                EVENTS.addLast(event);
            }
        } catch (Exception ignore) {
            // 事件记录失败不影响代理主流程
        }
        EVENT_EXECUTOR.execute(() -> {
            if (store != null) {
                store.insertEvent(event.time(), event.level(), event.type(),
                        event.clientKey(), event.message());
            }
            alarms.onEvent(event);
            java.util.function.Consumer<Event> listener = eventListener;
            if (listener != null) {
                try {
                    listener.accept(event);
                } catch (Exception ignore) {
                    // 监听器失败不影响事件持久化主流程
                }
            }
        });
    }

    /**
     * 查询事件（新事件在前）：优先 SQLite（持久化），不可用时降级内存缓冲。
     * level/keyword 可空；keyword 匹配 clientKey/message。
     */
    public List<Event> list(int limit, String level, String keyword) {
        if (store != null) {
            List<Map<String, Object>> rows = store.listEvents(limit, level, keyword);
            List<Event> result = new ArrayList<>(rows.size());
            for (Map<String, Object> row : rows) {
                result.add(new Event(
                        (Long) row.get("time"),
                        (String) row.get("level"),
                        (String) row.get("type"),
                        (String) row.get("clientKey"),
                        (String) row.get("message")));
            }
            if (!rows.isEmpty() || store.hasTable("events")) {
                return result;
            }
        }
        return recent(limit);
    }

    /**
     * 最近事件（新事件在前），limit <= 0 时取全部（内存降级路径）。
     */
    private synchronized List<Event> recent(int limit) {
        List<Event> all = new ArrayList<>(EVENTS);
        List<Event> result = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0 && (limit <= 0 || result.size() < limit); i--) {
            result.add(all.get(i));
        }
        return result;
    }

    /** 清空事件（内存 + 库） */
    public void clear() {
        synchronized (EVENTS) {
            EVENTS.clear();
        }
        if (store != null) {
            store.clearEvents();
        }
    }

    /** 在事件持久化线程执行任务（告警推送复用，避免阻塞 IO 线程；同包装配用） */
    void executeOnEventExecutor(Runnable task) {
        EVENT_EXECUTOR.execute(task);
    }
}
