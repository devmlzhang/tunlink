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

package org.tunlink.common;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 配置读取：默认加载 classpath 下的 config.properties，
 * 读取时 JVM 系统属性（-D）优先于配置文件，便于部署期覆盖。
 *
 */
public final class AppProperties {

    private static final String DEFAULT_CONF = "config.properties";

    private static final Map<String, AppProperties> INSTANCES = new ConcurrentHashMap<>();

    private final Properties configuration = new Properties();

    private AppProperties(String configFile) {
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        try (InputStream is = cl.getResourceAsStream(configFile) != null
                ? cl.getResourceAsStream(configFile)
                : AppProperties.class.getClassLoader().getResourceAsStream(configFile)) {
            if (is == null) {
                throw new IllegalStateException("配置文件不存在: " + configFile);
            }
            configuration.load(is);
        } catch (IOException e) {
            throw new IllegalStateException("配置文件读取失败: " + configFile, e);
        }
    }

    public static AppProperties getInstance() {
        return getInstance(DEFAULT_CONF);
    }

    public static AppProperties getInstance(String configFile) {
        return INSTANCES.computeIfAbsent(configFile, AppProperties::new);
    }

    private String getValue(String key) {
        String systemValue = System.getProperty(key);
        if (systemValue != null && !systemValue.isEmpty()) {
            return systemValue;
        }
        return configuration.getProperty(key);
    }

    public String getStringValue(String key) {
        return getValue(key);
    }

    public String getStringValue(String key, String defaultValue) {
        String value = getValue(key);
        return value == null ? defaultValue : value;
    }

    public int getIntValue(String key, int defaultValue) {
        return LangUtil.parseInt(getValue(key), defaultValue);
    }

    public long getLongValue(String key, long defaultValue) {
        return LangUtil.parseLong(getValue(key), defaultValue);
    }

    public boolean getBooleanValue(String key, boolean defaultValue) {
        return LangUtil.parseBoolean(getValue(key), defaultValue);
    }
}
