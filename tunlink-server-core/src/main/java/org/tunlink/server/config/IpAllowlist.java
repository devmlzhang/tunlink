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
 * IP 访问白名单匹配。
 *
 * <p>规则用逗号/分号/空白分隔，支持：
 * <ul>
 *   <li>精确 IP：192.168.1.100</li>
 *   <li>前缀通配：10.* 或 192.168.1.*（以 * 结尾的前缀匹配）</li>
 *   <li>"*"：放行所有</li>
 * </ul>
 *
 */
public final class IpAllowlist {

    private IpAllowlist() {
    }

    /** 白名单为空（null/空白/*）返回 true 表示不限制 */
    public static boolean unrestricted(String allowIps) {
        return allowIps == null || allowIps.isBlank() || allowIps.trim().equals("*");
    }

    public static boolean allowed(String remoteIp, String allowIps) {
        if (unrestricted(allowIps)) {
            return true;
        }
        for (String rule : allowIps.split("[,;\\s]+")) {
            rule = rule.trim();
            if (rule.isEmpty()) {
                continue;
            }
            if (rule.equals("*")) {
                return true;
            }
            if (rule.endsWith("*")) {
                if (remoteIp.startsWith(rule.substring(0, rule.length() - 1))) {
                    return true;
                }
            } else if (rule.equals(remoteIp)) {
                return true;
            }
        }
        return false;
    }

    /** 展示用：拆分规则 */
    public static List<String> rules(String allowIps) {
        if (unrestricted(allowIps)) {
            return List.of();
        }
        return List.of(allowIps.trim().split("[,;\\s]+"));
    }
}
