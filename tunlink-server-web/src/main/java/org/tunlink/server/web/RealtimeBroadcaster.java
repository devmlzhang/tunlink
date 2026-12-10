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

package org.tunlink.server.web;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;
import org.tunlink.server.AppContext;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.web.controller.ConfigController;

import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

/**
 * 控制台实时推送广播器：维护 /ws/realtime 的 WebSocket 会话。
 *
 * <p>两类消息（JSON 文本帧）：
 * <ul>
 *   <li>snapshot：每 5 秒广播客户端列表（与 /config/detail 同构）与活跃连接列表，
 *       替代前端固定间隔轮询；</li>
 *   <li>event：事件实时下发（复用 EventRecorder 持久化线程，替代事件页 5 秒轮询）。</li>
 * </ul>
 *
 * <p>会话在握手完成并通过 token 校验后加入广播组（见 {@link RealtimeSocketHandler}），
 * 断开自动移出；无会话时快照任务直接返回，不产生开销。
 *
 */
public class RealtimeBroadcaster {

    private static final Logger LOG = LoggerFactory.getLogger(RealtimeBroadcaster.class);

    /** 快照广播周期（秒） */
    private static final int SNAPSHOT_INTERVAL_SECONDS = 5;

    private final Set<Channel> sessions = ConcurrentHashMap.newKeySet();
    private final ConfigController configController;
    private final AppContext app;
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "realtime-broadcast");
                t.setDaemon(true);
                return t;
            });

    public RealtimeBroadcaster(AppContext app) {
        this.app = app;
        this.configController = new ConfigController(app);
        // 事件实时下发：挂到事件持久化线程，失败由 EventRecorder 静默忽略
        app.events().setEventListener(this::broadcastEvent);
        scheduler.scheduleAtFixedRate(this::broadcastSnapshot,
                SNAPSHOT_INTERVAL_SECONDS, SNAPSHOT_INTERVAL_SECONDS, TimeUnit.SECONDS);
    }

    /** 加入广播组（握手完成且 token 校验通过后调用） */
    public void join(Channel channel) {
        sessions.add(channel);
        LOG.debug("realtime ws joined, {}, sessions {}", channel, sessions.size());
    }

    /** 移出广播组（断开时调用） */
    public void leave(Channel channel) {
        sessions.remove(channel);
    }

    /** 实时事件：{type:"event", data:{time,level,type,clientKey,message}} */
    private void broadcastEvent(EventRecorder.Event event) {
        sendAll(Json.toJson(Map.of(
                "type", "event",
                "data", Map.of(
                        "time", event.time(),
                        "level", event.level(),
                        "type", event.type(),
                        "clientKey", event.clientKey(),
                        "message", event.message()))));
    }

    /** 快照：{type:"snapshot", time, data:{clients:[...], connections:[...]}} */
    private void broadcastSnapshot() {
        if (sessions.isEmpty()) {
            return;
        }
        try {
            sendAll(Json.toJson(Map.of(
                    "type", "snapshot",
                    "time", System.currentTimeMillis(),
                    "data", Map.of(
                            "clients", configController.clientDetail(),
                            "connections", app.channels().listConnections()))));
        } catch (Exception e) {
            LOG.debug("realtime snapshot broadcast failed, {}", e.getMessage());
        }
    }

    private void sendAll(String text) {
        for (Channel channel : sessions) {
            if (channel.isActive()) {
                channel.writeAndFlush(new TextWebSocketFrame(text));
            }
        }
    }

    public void stop() {
        scheduler.shutdownNow();
        for (Channel channel : sessions) {
            channel.close();
        }
        sessions.clear();
    }
}
