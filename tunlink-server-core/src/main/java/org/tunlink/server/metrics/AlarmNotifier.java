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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;
import org.tunlink.server.store.SqliteStore;

/**
 * 告警通知：事件达到级别阈值时异步推送 Webhook，支持飞书/钉钉/Telegram 机器人与自定义 JSON。
 *
 * <p>设置项（settings 表）：alarm.enabled（1/0）、alarm.url、alarm.minLevel（warn/error）、
 * alarm.channel（auto/feishu/dingtalk/telegram/custom，auto 按 URL 特征自动识别）。
 * 飞书/钉钉/Telegram 渠道按各自机器人消息格式组包；custom 发送原生告警 JSON
 * {time, level, type, clientKey, message}；失败只记日志，重试由用户侧重发事件验证。
 *
 */
public class AlarmNotifier {

    private static final Logger LOG = LoggerFactory.getLogger(AlarmNotifier.class);

    /** 设置键 */
    public static final String KEY_ENABLED = "alarm.enabled";
    public static final String KEY_URL = "alarm.url";
    public static final String KEY_MIN_LEVEL = "alarm.minLevel";
    public static final String KEY_CHANNEL = "alarm.channel";

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final SqliteStore store;
    /** 事件记录器（其持久化线程用于异步推送，AppContext 装配时补环注入） */
    private EventRecorder events;

    private volatile Config config = new Config(false, "", "warn", "auto");

    public AlarmNotifier(SqliteStore store) {
        this.store = store;
    }

    /** 当前告警配置（enabled/url/minLevel/channel） */
    record Config(boolean enabled, String url, String minLevel, String channel) {
    }

    /** 注入事件记录器（推送任务复用其持久化线程，AppContext 装配时补环调用） */
    public void init(EventRecorder events) {
        this.events = events;
    }

    /** 从设置表重载配置（设置更新后调用） */
    public void reload() {
        if (store == null) {
            return;
        }
        Map<String, String> settings = store.getSettings();
        config = new Config(
                "1".equals(settings.getOrDefault(KEY_ENABLED, "0")),
                settings.getOrDefault(KEY_URL, ""),
                settings.getOrDefault(KEY_MIN_LEVEL, "warn"),
                settings.getOrDefault(KEY_CHANNEL, "auto"));
    }

    /**
     * 事件入口（由 EventRecorder 在持久化线程调用）：达到阈值则异步推送。
     */
    public void onEvent(EventRecorder.Event event) {
        if (EventRecorder.TYPE_ALARM.equals(event.type())) {
            return; // 避免推送失败事件本身再触发推送造成循环
        }
        Config c = config;
        if (!c.enabled() || c.url() == null || c.url().isBlank()) {
            return;
        }
        if (levelRank(event.level()) < levelRank(c.minLevel())) {
            return;
        }
        EVENT_EXECUTOR_OFFLOAD(event, c);
    }

    private void EVENT_EXECUTOR_OFFLOAD(EventRecorder.Event event, Config c) {
        events.executeOnEventExecutor(() -> push(event, c.url()));
    }

    private void push(EventRecorder.Event event, String url) {
        try {
            String channel = resolveChannel(config.channel(), url);
            if ("telegram".equals(channel) && extractTelegramChatId(url).isEmpty()) {
                LOG.warn("alarm telegram push skipped, url must carry chat_id param, url {}", url);
                return;
            }
            String body = buildBody(channel, url, event.time(), event.level(),
                    event.type(), event.clientKey(), event.message());
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() >= 300) {
                LOG.warn("alarm webhook push failed, status {}, channel {}, url {}",
                        resp.statusCode(), channel, url);
            } else {
                LOG.info("alarm webhook pushed, channel {}, level {}, url {}", channel, event.level(), url);
            }
        } catch (Exception e) {
            LOG.warn("alarm webhook push error, url {}, {}", url, e.getMessage());
        }
    }

    /** 推送测试结果：ok / 错误信息 */
    public record TestResult(boolean ok, String error) {
    }

    /**
     * 手动推送测试消息（url 为空用当前配置），同步等待结果。
     */
    public TestResult sendTest(String url) {
        Config c = config;
        String target = url != null && !url.isBlank() ? url : c.url();
        if (target == null || target.isBlank()) {
            return new TestResult(false, "未配置 Webhook 地址");
        }
        String channel = resolveChannel(c.channel(), target);
        if ("telegram".equals(channel) && extractTelegramChatId(target).isEmpty()) {
            return new TestResult(false, "Telegram 渠道需在 URL 携带 chat_id 参数");
        }
        try {
            String body = buildBody(channel, target, System.currentTimeMillis(), "info",
                    EventRecorder.TYPE_ALARM, "",
                    "Tunlink告警测试：如果你收到这条消息，说明告警渠道配置生效了（" + channel + "）");
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(target))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            HttpResponse<String> resp = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 300) {
                return new TestResult(true, null);
            }
            return new TestResult(false, "HTTP " + resp.statusCode());
        } catch (Exception e) {
            return new TestResult(false, e.getMessage() == null ? e.toString() : e.getMessage());
        }
    }

    /**
     * 解析实际推送渠道：显式配置（feishu/dingtalk/telegram/custom）优先，
     * auto 按 URL 特征识别（飞书/钉钉/Telegram 机器人地址），其余走自定义 JSON。
     */
    static String resolveChannel(String channel, String url) {
        if (channel != null && !channel.isBlank() && !"auto".equals(channel)) {
            return channel;
        }
        String u = url == null ? "" : url;
        if (u.contains("open.feishu.cn")) {
            return "feishu";
        }
        if (u.contains("oapi.dingtalk.com")) {
            return "dingtalk";
        }
        if (u.contains("api.telegram.org")) {
            return "telegram";
        }
        return "custom";
    }

    /**
     * 组装渠道推送体：飞书/钉钉/Telegram 按各自机器人消息格式组包（纯文本摘要），
     * custom 发送原生告警 JSON {time, level, type, clientKey, message}。
     */
    static String buildBody(String channel, String url, Object time, String level,
            String type, String clientKey, String message) {
        String text = "[Tunlink " + level + "] " + message
                + (clientKey == null || clientKey.isBlank() ? "" : "（客户端 " + clientKey + "）");
        return switch (channel) {
            case "feishu" -> Json.toJson(Map.of(
                    "msg_type", "text", "content", Map.of("text", text)));
            case "dingtalk" -> Json.toJson(Map.of(
                    "msgtype", "text", "text", Map.of("content", text)));
            case "telegram" -> Json.toJson(Map.of(
                    "chat_id", extractTelegramChatId(url), "text", text));
            default -> Json.toJson(Map.of(
                    "time", time, "level", level, "type", type,
                    "clientKey", clientKey, "message", message));
        };
    }

    /** 从 Telegram URL 的查询串提取 chat_id（如 .../sendMessage?chat_id=123456），缺失返回空串 */
    static String extractTelegramChatId(String url) {
        try {
            String query = URI.create(url).getRawQuery();
            if (query == null || query.isBlank()) {
                return "";
            }
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && "chat_id".equals(java.net.URLDecoder.decode(pair.substring(0, eq),
                        java.nio.charset.StandardCharsets.UTF_8))) {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1),
                            java.nio.charset.StandardCharsets.UTF_8);
                }
            }
        } catch (Exception e) {
            LOG.debug("telegram chat_id parse failed, url {}", url);
        }
        return "";
    }

    private int levelRank(String level) {
        return switch (level == null ? "" : level) {
            case EventRecorder.LEVEL_INFO -> 0;
            case EventRecorder.LEVEL_WARN -> 1;
            case EventRecorder.LEVEL_ERROR -> 2;
            default -> 0;
        };
    }
}
