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

package org.tunlink.server.handler;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 映射级多后端负载均衡：`lan` 支持逗号分隔的多后端（`ip:port,ip:port,...`），
 * 每条用户连接轮询（round-robin）选择一个后端，通过 CONNECT 下发给客户端连接。
 *
 * <p>故障剔除：客户端连接真实服务器失败时回传 DISCONNECT，按 lan 标记失败；
 * 最近 {@value #COOLDOWN_MILLIS}ms 内失败过的后端被跳过（全部失败时仍轮询全部候选，
 * 保证服务可恢复探测）。单后端直通，无额外开销。
 *
 */
public class BackendSelector {

    private static final Logger LOG = LoggerFactory.getLogger(BackendSelector.class);

    /** 失败后端的剔除冷却时间（此后重新参与轮询探测） */
    static final long COOLDOWN_MILLIS = 30_000L;

    /** lan -> {okAt, failAt} */
    private final Map<String, long[]> states = new ConcurrentHashMap<>();
    private final AtomicInteger cursor = new AtomicInteger();

    /**
     * 从 lan（可能为逗号分隔的多后端列表）中选择一个后端；单后端直通返回。
     */
    public String select(String lan) {
        List<String> backends = split(lan);
        if (backends.size() <= 1) {
            return lan == null ? null : lan.trim();
        }
        List<String> healthy = new ArrayList<>(backends.size());
        for (String backend : backends) {
            if (isHealthy(backend)) {
                healthy.add(backend);
            }
        }
        List<String> pool = healthy.isEmpty() ? backends : healthy;
        String selected = pool.get(Math.floorMod(cursor.getAndIncrement(), pool.size()));
        LOG.debug("backend selected: {} of {} (healthy {}/{}), lan {}",
                selected, pool, healthy.size(), backends.size(), lan);
        return selected;
    }

    /** 后端可达（客户端连接真实服务器成功） */
    public void markOk(String lan) {
        long[] state = states.computeIfAbsent(lan, k -> new long[2]);
        state[0] = System.currentTimeMillis();
    }

    /** 后端不可达（客户端连接真实服务器失败回传） */
    public void markFail(String lan) {
        long[] state = states.computeIfAbsent(lan, k -> new long[2]);
        state[1] = System.currentTimeMillis();
        LOG.warn("backend marked fail, lan {}, cooldown {}ms", lan, COOLDOWN_MILLIS);
    }

    /** 后端健康：从未失败、或最近成功晚于失败、或失败已过冷却期 */
    boolean isHealthy(String lan) {
        long[] state = states.get(lan);
        if (state == null) {
            return true;
        }
        return state[1] <= state[0]
                || System.currentTimeMillis() - state[1] > COOLDOWN_MILLIS;
    }

    /** lan 列表拆分：逗号分隔、去空白项 */
    static List<String> split(String lan) {
        List<String> result = new ArrayList<>();
        if (lan != null) {
            for (String part : lan.split(",")) {
                if (!part.isBlank()) {
                    result.add(part.trim());
                }
            }
        }
        return result;
    }
}
