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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * API 路由注册器：path -> handler 的只增注册表。
 *
 * <p>由各领域 controller 在装配阶段调用 {@link #register} 写入；
 * 重复注册同一路径视为装配错误，立即抛 {@link IllegalStateException} 防呆。
 * 注册完成后仅读，分发阶段无锁访问（装配先行发生于流量接入）。
 *
 */
public class RouteRegistry {

    /** path -> handler（保持注册顺序，仅用于诊断展示） */
    private final Map<String, Function<FullHttpRequest, ApiResponse>> routes = new LinkedHashMap<>();

    /**
     * 注册路由；同一路径重复注册抛 {@link IllegalStateException}。
     */
    public void register(String path, Function<FullHttpRequest, ApiResponse> handler) {
        if (routes.putIfAbsent(path, handler) != null) {
            throw new IllegalStateException("API 路由重复注册: " + path);
        }
    }

    /**
     * 查找路由 handler；未知路径返回 null。
     */
    public Function<FullHttpRequest, ApiResponse> handlerFor(String path) {
        return routes.get(path);
    }

    /**
     * 已注册路径不可变快照（诊断用）。
     */
    public List<String> registeredPaths() {
        return List.copyOf(routes.keySet());
    }
}
