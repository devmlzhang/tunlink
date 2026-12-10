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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.store.SqliteStore;

/**
 * 登录防爆破：同一账号连续失败 5 次锁定 5 分钟；同 IP 失败过多由 IpBlocker 自动封禁。
 * 密码支持控制台修改（settings 表 admin.password 覆盖 config.properties）。
 *
 */
public class LoginGuard {

    private static final Logger LOG = LoggerFactory.getLogger(LoginGuard.class);

    /** 控制台修改密码后的覆盖项（settings 表键） */
    public static final String KEY_PASSWORD = "admin.password";

    private static final int MAX_LOGIN_FAIL_COUNT = 5;
    private static final long LOGIN_LOCK_MILLIS = 5 * 60 * 1000L;

    /** key: username, value: [失败次数, 锁定截止时间戳] */
    private final Map<String, Object[]> loginFailures = new ConcurrentHashMap<>();

    private final AppContext app;

    public LoginGuard(AppContext app) {
        this.app = app;
    }

    /**
     * 是否处于锁定状态；锁定时返回剩余等待秒数，否则返回 -1。
     */
    public long lockedSeconds(String username) {
        Object[] failInfo = loginFailures.get(username);
        if (failInfo == null) {
            return -1;
        }
        long lockUntil = (Long) failInfo[1];
        if (lockUntil > System.currentTimeMillis()) {
            return (lockUntil - System.currentTimeMillis()) / 1000 + 1;
        }
        return -1;
    }

    /**
     * 当前生效的管理密码：settings 覆盖项优先，未设置时用 config.properties。
     */
    public String currentPassword() {
        SqliteStore store = app.store();
        if (store != null) {
            String overridden = store.getSettings().get(KEY_PASSWORD);
            if (overridden != null && !overridden.isEmpty()) {
                return overridden;
            }
        }
        return ProxyConfig.getInstance().getConfigAdminPassword();
    }

    /**
     * 校验用户名密码；成功清除失败记录与 IP 失败计数。
     */
    public boolean check(String username, String password, String ip) {
        ProxyConfig config = ProxyConfig.getInstance();
        if (username.equals(config.getConfigAdminUsername()) && password.equals(currentPassword())) {
            loginFailures.remove(username);
            app.ipBlocker().clearFails(ip);
            return true;
        }
        recordFailure(username);
        app.ipBlocker().recordFail(ip);
        return false;
    }

    private void recordFailure(String username) {
        Object[] failInfo = loginFailures.computeIfAbsent(username,
                k -> new Object[] { new AtomicInteger(0), 0L });
        AtomicInteger failCount = (AtomicInteger) failInfo[0];
        if (failCount.incrementAndGet() >= MAX_LOGIN_FAIL_COUNT) {
            failInfo[1] = System.currentTimeMillis() + LOGIN_LOCK_MILLIS;
            failCount.set(0);
            LOG.warn("login locked for user {} after {} failed attempts", username, MAX_LOGIN_FAIL_COUNT);
        }
    }
}
