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

/**
 * 外网端口与真实服务映射。
 *
 * <p>JSON 字段名与旧版保持兼容：旧版只有 inetPort/lan/name，新增字段缺失时按默认值处理，
 * 不影响旧配置文件解析。
 *
 * @param inetPort 代理服务器起始端口（http 域名映射时为 null）
 * @param lan      真实服务器信息，格式 ip:port；端口段映射时为起始端口
 * @param name     备注名称
 * @param type     协议类型：tcp（默认）/ udp / http（域名映射）
 * @param portTo   端口段结束端口（含）；null 表示单端口映射
 * @param allowIps 访问白名单，逗号分隔，支持前缀通配（如 10.*）；空表示不限制
 * @param enabled  是否启用；null 视为 true
 * @param host     http 类型映射的域名（按 Host 路由，共享 vhost 端口）
 * @param speedLimit 单连接带宽限制 KB/s（上下行各限此值）；null 或 0 表示不限速
 */
public record MappingDef(Integer inetPort, String lan, String name,
        String type, Integer portTo, String allowIps, Boolean enabled, String host,
        Integer speedLimit) {

    public static final String TYPE_TCP = "tcp";
    public static final String TYPE_UDP = "udp";
    public static final String TYPE_HTTP = "http";

    public String typeOrDefault() {
        return (type == null || type.isEmpty()) ? TYPE_TCP : type.toLowerCase();
    }

    public boolean enabledOrTrue() {
        return enabled == null || enabled;
    }

    public int speedLimitOrZero() {
        return speedLimit == null || speedLimit < 0 ? 0 : speedLimit;
    }

    /** 端口段大小（单端口映射为 1） */
    public int rangeSize() {
        return portTo == null ? 1 : portTo - inetPort + 1;
    }
}
