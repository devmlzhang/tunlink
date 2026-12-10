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

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务端日志在线查看：读取 logback 输出文件（${app.home:-.}/logs/tunlink-server.log）尾部。
 *
 */
public class LogTailService {

    private static final Logger LOG = LoggerFactory.getLogger(LogTailService.class);

    private static volatile Path resolvedLog;

    /** 日志尾部读取服务实例（AppContext 持有） */
    public LogTailService() {
    }

    /**
     * 定位日志文件：优先 app.home/logs，其次进程 cwd 下 logs/；返回 null 表示未找到。
     */
    public Path resolveLogFile() {
        Path cached = resolvedLog;
        if (cached != null && Files.exists(cached)) {
            return cached;
        }
        List<Path> candidates = new ArrayList<>();
        String appHome = System.getProperty("app.home");
        if (appHome != null) {
            candidates.add(Path.of(appHome, "logs", "tunlink-server.log"));
        }
        candidates.add(Path.of("logs", "tunlink-server.log"));
        candidates.add(Path.of("logs", "tunlink-agent.log"));
        for (Path p : candidates) {
            if (Files.exists(p)) {
                resolvedLog = p;
                return p;
            }
        }
        return null;
    }

    /**
     * 读取日志尾部。
     * @param maxLines 最多返回行数（<=0 默认 200，上限 1000）
     * @param keyword 关键字过滤（可空）
     * @param level 级别过滤（ERROR/WARN/INFO，可空）
     * @return {file, totalLines, lines:[...]}；文件不存在返回空列表
     */
    public synchronized java.util.LinkedHashMap<String, Object> tail(int maxLines, String keyword, String level) {
        java.util.LinkedHashMap<String, Object> result = new java.util.LinkedHashMap<>();
        Path file = resolveLogFile();
        result.put("file", file == null ? "" : file.toString());
        List<String> lines = new ArrayList<>();
        if (file != null) {
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
                long fileLength = raf.length();
                // 从尾部按块向前扫描，最多回看 4MB
                long readStart = Math.max(0, fileLength - 4L * 1024 * 1024);
                byte[] buf = new byte[(int) (fileLength - readStart)];
                raf.seek(readStart);
                raf.readFully(buf);
                String text = new String(buf, StandardCharsets.UTF_8);
                String[] all = text.split("\n");
                if (readStart > 0 && all.length > 0) {
                    all = java.util.Arrays.copyOfRange(all, 1, all.length); // 去掉可能截断的首行
                }
                int limit = maxLines <= 0 ? 200 : Math.min(maxLines, 1000);
                String kw = keyword == null ? "" : keyword.trim().toLowerCase();
                for (int i = all.length - 1; i >= 0 && lines.size() < limit; i--) {
                    String line = all[i].trim();
                    if (line.isEmpty()) {
                        continue;
                    }
                    if (!kw.isEmpty() && !line.toLowerCase().contains(kw)) {
                        continue;
                    }
                    if (level != null && !level.isEmpty()
                            && !line.contains(" " + level + " ")
                            && !line.matches(".*\\b" + level + "\\b.*")) {
                        continue;
                    }
                    lines.add(0, line);
                }
            } catch (IOException e) {
                LOG.warn("tail log failed: {}", e.getMessage());
            }
        }
        result.put("lines", lines);
        return result;
    }
}
