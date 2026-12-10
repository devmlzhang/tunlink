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

package org.tunlink.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.Json;

/**
 * 客户端配置落地：
 * <ul>
 *   <li>密钥在线轮换：原子写回 conf/config.properties 的 client.key；</li>
 *   <li>生效映射清单：写入 ~/.tunlink/client-state.json（排查"配置是否生效"用）。</li>
 * </ul>
 *
 * <p>配置文件定位：优先 -Dapp.home/conf/config.properties；无法定位时仅更新状态文件，
 * 密钥轮换仍生效于内存（重启后回退旧密钥）。
 *
 */
public final class ClientStateManager {

    private static final Logger LOG = LoggerFactory.getLogger(ClientStateManager.class);

    private ClientStateManager() {
    }

    /** 生效配置状态文件（服务端下发映射、当前密钥、更新时间） */
    private static final Path STATE_FILE = Path.of(
            System.getProperty("user.home"), ".tunlink", "client-state.json");

    /**
     * 持久化新密钥到 conf/config.properties（原子写：临时文件 + move 替换）。
     * @return true=写盘成功；false=无法定位配置文件
     */
    public static boolean persistClientKey(String newKey) {
        Path conf = locateConfigFile();
        if (conf == null || !Files.isWritable(conf)) {
            LOG.warn("client config file not located or not writable, key rotation memory-only");
            return false;
        }
        try {
            Properties props = new Properties();
            props.load(Files.newInputStream(conf));
            props.setProperty("client.key", newKey);

            Path tmp = Files.createTempFile(conf.getParent(), "config", ".tmp");
            try (var out = Files.newOutputStream(tmp)) {
                props.store(out, null);
            }
            try {
                Files.move(tmp, conf, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, conf, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("client.key persisted to {}", conf);
            return true;
        } catch (Exception e) {
            LOG.error("persist client key failed: {}", conf, e);
            return false;
        }
    }

    /**
     * 写入生效配置状态文件（原子写），便于排查下发是否生效。
     */
    public static void writeState(String configJson) {
        try {
            if (configJson == null) {
                return;
            }
            Path parent = STATE_FILE.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = Files.createTempFile(parent, "client-state", ".tmp");
            Files.writeString(tmp, configJson, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, STATE_FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, STATE_FILE, StandardCopyOption.REPLACE_EXISTING);
            }
            LOG.info("client state written: {}", STATE_FILE);
        } catch (Exception e) {
            LOG.warn("write client state failed: {}", e.getMessage());
        }
    }

    /** 定位运行中的客户端配置文件（app.home 优先） */
    private static Path locateConfigFile() {
        String appHome = System.getProperty("app.home");
        if (appHome != null && !appHome.isBlank()) {
            Path conf = Path.of(appHome, "conf", "config.properties");
            if (Files.exists(conf)) {
                return conf;
            }
        }
        // 兜底：当前目录 conf/config.properties
        Path local = Path.of("conf", "config.properties");
        return Files.exists(local) ? local.toAbsolutePath() : null;
    }

    /** 供日志展示用：仅透传，不做解析（解析由 Json 使用方负责） */
    public static String pretty(String json) {
        Object o = Json.fromJson(json, Object.class);
        return o == null ? String.valueOf(json) : Json.toJson(o);
    }
}
