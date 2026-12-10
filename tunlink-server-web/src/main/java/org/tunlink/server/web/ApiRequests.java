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

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.tunlink.common.Json;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * 共享请求解析辅助：JSON body 读取与常用参数提取。
 *
 * <p>注意 {@link #body} 会消费请求内容（读移 reader index），同一请求仅可读取一次。
 *
 */
public final class ApiRequests {

    private ApiRequests() {
    }

    /** 读取请求 body（UTF-8 文本；JSON 接口约定 body 为 JSON） */
    public static String body(FullHttpRequest request) {
        byte[] buf = new byte[request.content().readableBytes()];
        request.content().readBytes(buf);
        return new String(buf, StandardCharsets.UTF_8);
    }

    /** 从 body JSON 提取 id（数字），缺失或类型不符返回 null */
    public static Long parseLongParam(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        return params != null && params.get("id") instanceof Number n ? n.longValue() : null;
    }
}
