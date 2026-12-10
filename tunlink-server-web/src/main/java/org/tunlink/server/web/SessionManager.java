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

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 控制台登录会话管理：多会话（token -> 会话信息），支持强制下线。
 *
 * <p>会话 24 小时无活动自动过期（访问时惰性清理）；重启后会话失效。
 *
 */
public class SessionManager {

    private static final long SESSION_TTL_MILLIS = 24 * 3600 * 1000L;

    /** token -> 会话 */
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** 会话信息 */
    public record Session(String token, String ip, long loginTime, long lastActive) {
    }

    /**
     * 创建会话并返回 token；惰性清理过期会话。
     */
    public String create(String ip) {
        cleanup();
        String token = UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        sessions.put(token, new Session(token, ip == null ? "" : ip, now, now));
        return token;
    }

    /**
     * 校验 token（存在且未过期）；命中时刷新活跃时间。
     */
    public boolean validate(String token) {
        Session session = token == null ? null : sessions.get(token);
        if (session == null) {
            return false;
        }
        if (System.currentTimeMillis() - session.lastActive() > SESSION_TTL_MILLIS) {
            sessions.remove(token);
            return false;
        }
        sessions.put(token, new Session(token, session.ip(), session.loginTime(),
                System.currentTimeMillis()));
        return true;
    }

    /** 请求携带的会话 token（cookie 或空） */
    public String tokenOf(FullHttpRequest request) {
        return tokenOf(request.headers());
    }

    /** 从 HTTP 头提取会话 token（cookie 或空） */
    public String tokenOf(io.netty.handler.codec.http.HttpHeaders headers) {
        String cookieHeader = headers.get(io.netty.handler.codec.http.HttpHeaderNames.COOKIE);
        if (cookieHeader == null) {
            return null;
        }
        for (String cookie : cookieHeader.split(";")) {
            String[] pair = cookie.split("=", 2);
            if (pair.length == 2 && "token".equals(pair[0].trim())) {
                return pair[1];
            }
        }
        return null;
    }

    /** 注销会话 */
    public void remove(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /** 强制下线指定 token */
    public boolean kick(String token) {
        return sessions.remove(token) != null;
    }

    /** 会话列表（新会话在前） */
    public List<Session> list() {
        cleanup();
        List<Session> result = new ArrayList<>(sessions.values());
        result.sort((a, b) -> Long.compare(b.loginTime(), a.loginTime()));
        return result;
    }

    private void cleanup() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Session>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().lastActive() > SESSION_TTL_MILLIS) {
                it.remove();
            }
        }
    }
}
