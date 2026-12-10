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

package org.tunlink.server.config;

import java.util.List;

/**
 * 代理客户端定义（JSON 字段名与旧版保持兼容，不可改动）。
 *
 * @param name 备注名称
 * @param clientKey 唯一标识密钥
 * @param proxyMappings 外网端口与真实服务映射
 * @param tags 分组标签（管理台筛选/归类用，null 视为无标签）
 */
public record ClientDef(String name, String clientKey, List<MappingDef> proxyMappings, List<String> tags) {

    /** 非空标签列表（去空白项，保持顺序去重） */
    public List<String> tagsOrEmpty() {
        if (tags == null) {
            return List.of();
        }
        java.util.LinkedHashSet<String> distinct = new java.util.LinkedHashSet<>();
        for (String tag : tags) {
            if (tag != null && !tag.isBlank()) {
                distinct.add(tag.trim());
            }
        }
        return List.copyOf(distinct);
    }
}
