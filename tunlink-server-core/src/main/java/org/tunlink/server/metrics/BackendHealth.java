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
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 后端真实服务健康状态（按公网端口维度）。
 *
 * <p>判定来源（无需主动探测）：
 * <ul>
 *   <li>ok：代理客户端成功连上后端并回传数据通道 CONNECT 绑定</li>
 *   <li>fail：客户端后端连接失败/借不到数据通道，经指令通道回传 DISCONNECT</li>
 * </ul>
 *
 */
public final class BackendHealth {

    private static final Logger LOG = LoggerFactory.getLogger(BackendHealth.class);

    /**
     * 端口健康状态。
     *
     * @param okAt   最近一次后端可达时间戳（0 表示从未成功）
     * @param failAt 最近一次后端不可达时间戳（0 表示从未失败）
     * @param error  最近失败原因
     */
    public record State(long okAt, long failAt, String error) {

        public static final State EMPTY = new State(0, 0, null);

        public String status() {
            if (failAt > okAt) {
                return "fail";
            }
            if (okAt > 0) {
                return "ok";
            }
            return "unknown";
        }
    }

    private final Map<Integer, State> STATES = new ConcurrentHashMap<>();

    /** 后端可达（数据通道绑定成功） */
    public void markOk(int port) {
        State prev = STATES.get(port);
        STATES.put(port, new State(System.currentTimeMillis(), prev == null ? 0 : prev.failAt(),
                prev == null ? null : prev.error()));
    }

    /** 后端不可达（客户端回传连接失败） */
    public void markFail(int port, String error) {
        State prev = STATES.get(port);
        STATES.put(port, new State(prev == null ? 0 : prev.okAt(), System.currentTimeMillis(), error));
        LOG.warn("backend health fail, port {}, {}", port, error);
    }

    public State get(int port) {
        return STATES.getOrDefault(port, State.EMPTY);
    }
}
