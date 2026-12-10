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

import java.io.Serializable;

/**
 * 统一 API 响应：{@code {code,message,data}}。
 * HTTP 状态码 = code/100（20000→200、40000→400、40100→401、40400→404、50000→500）。
 * 字段名与旧版完全兼容，不可改动。
 *
 */
public record ApiResponse(int code, String message, Object data, String warning) implements Serializable {

    public static final int CODE_OK = 20000;
    public static final int CODE_INVILID_PARAMS = 40000;
    public static final int CODE_UNAUTHORIZED = 40100;
    public static final int CODE_API_NOT_FOUND = 40400;
    public static final int CODE_SYSTEM_ERROR = 50000;

    public ApiResponse(int code, String message, Object data) {
        this(code, message, data, null);
    }

    public static ApiResponse okData(Object data) {
        return new ApiResponse(CODE_OK, "success", data, null);
    }

    /** 保存成功但存在需要用户知晓的告警（如端口绑定冲突） */
    public static ApiResponse okWithWarning(Object data, String warning) {
        return new ApiResponse(CODE_OK, "success", data, warning);
    }

    public static ApiResponse okMessage(String message) {
        return new ApiResponse(CODE_OK, message, null);
    }

    public static ApiResponse invalidParams(String message) {
        return new ApiResponse(CODE_INVILID_PARAMS, message, null);
    }

    public static ApiResponse unauthorized() {
        return new ApiResponse(CODE_UNAUTHORIZED, null, null);
    }

    public static ApiResponse apiNotFound() {
        return new ApiResponse(CODE_API_NOT_FOUND, "api not found", null);
    }

    public static ApiResponse systemError(String message) {
        return new ApiResponse(CODE_SYSTEM_ERROR, message, null);
    }
}
