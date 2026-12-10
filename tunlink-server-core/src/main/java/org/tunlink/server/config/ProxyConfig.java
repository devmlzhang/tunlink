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

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.AppProperties;
import org.tunlink.common.Json;

import com.google.gson.reflect.TypeToken;

/**
 * 服务端代理配置：config.properties（进程参数）+ ~/.tunlink/config.json（代理映射）。
 *
 * <p>JSON 字段名与旧版完全兼容（clients[].clientKey / proxyMappings[].inetPort / lan），
 * 全量替换式更新；写盘采用临时文件 + 原子移动，避免写入中断导致配置损坏。
 *
 */
public class ProxyConfig {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyConfig.class);

    /** 代理映射配置文件 */
    public static final Path CONFIG_FILE = Path.of(
            System.getProperty("user.home"), ".tunlink", "config.json");

    private static final ProxyConfig INSTANCE = new ProxyConfig();

    public static ProxyConfig getInstance() {
        return INSTANCE;
    }

    /** 代理服务器绑定主机 */
    private final String serverBind;
    /** 代理服务器与代理客户端通信端口 */
    private final int serverPort;
    /** 配置服务绑定主机 */
    private final String configServerBind;
    /** 配置服务端口 */
    private final int configServerPort;
    /** 管理员用户名 */
    private final String configAdminUsername;
    /** 管理员密码 */
    private final String configAdminPassword;

    /** 代理客户端列表 */
    private volatile List<ClientDef> clients = new ArrayList<>();

    /** clientKey -> 外网端口列表（仅启用的映射） */
    private volatile Map<String, List<Integer>> clientInetPortMapping = new HashMap<>();
    /** 外网端口 -> 端口条目（真实服务、类型、白名单等，仅启用的 tcp/udp 映射） */
    private volatile Map<Integer, PortEntry> portEntries = new HashMap<>();
    /** 域名(小写) -> 端口条目（仅启用的 http 映射，按 Host 路由共享 vhost 端口） */
    private volatile Map<String, PortEntry> hostEntries = new HashMap<>();

    /**
     * 外网端口对应的转发条目。
     *
     * @param lan      真实服务 ip:port（端口段映射时按偏移展开后的实际端口）
     * @param type     tcp / udp
     * @param allowIps 访问白名单（原样存储，空表示不限制）
     * @param clientKey 所属客户端密钥
     */
    public record PortEntry(String lan, String type, String allowIps, String clientKey, int speedLimit,
            long quotaDailyMb, long quotaMonthlyMb) {
    }

    private final List<ConfigChangedListener> configChangedListeners = new ArrayList<>();

    private ProxyConfig() {
        AppProperties props = AppProperties.getInstance();
        this.serverBind = props.getStringValue("server.bind", "0.0.0.0");
        this.serverPort = props.getIntValue("server.port", 4900);
        this.configServerBind = props.getStringValue("config.server.bind", "0.0.0.0");
        this.configServerPort = props.getIntValue("config.server.port", 8090);
        this.configAdminUsername = props.getStringValue("config.admin.username", "admin");
        this.configAdminPassword = props.getStringValue("config.admin.password", "admin");

        LOG.info("config init serverBind {}, serverPort {}, configServerBind {}, configServerPort {}, "
                + "configAdminUsername {}, configAdminPassword {}",
                serverBind, serverPort, configServerBind, configServerPort, configAdminUsername, "***");

        update(null);
    }

    public String getServerBind() {
        return serverBind;
    }

    public int getServerPort() {
        return serverPort;
    }

    public String getConfigServerBind() {
        return configServerBind;
    }

    public int getConfigServerPort() {
        return configServerPort;
    }

    public String getConfigAdminUsername() {
        return configAdminUsername;
    }

    public String getConfigAdminPassword() {
        return configAdminPassword;
    }

    public List<ClientDef> getClients() {
        return clients;
    }

    /**
     * 解析并替换代理映射配置。json 为 null 时从磁盘读取。
     *
     * @throws IllegalArgumentException clientKey 或公网端口重复
     */
    public synchronized void update(String json) {
        File file = CONFIG_FILE.toFile();
        boolean fromDisk = json == null;
        if (json == null) {
            if (file.exists()) {
                try {
                    json = Files.readString(CONFIG_FILE, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException("读取配置失败: " + CONFIG_FILE, e);
                }
            } else {
                json = "[]";
            }
        }

        List<ClientDef> parsed = Json.fromJson(json, new TypeToken<List<ClientDef>>() { }.getType());
        if (parsed == null) {
            if (fromDisk) {
                // 磁盘配置损坏：保留原文件与当前状态，绝不能用空配置覆盖写回
                if (json != null && !json.isBlank() && !"[]".equals(json.trim())) {
                    LOG.error("配置文件解析失败，保留原文件不做变更: {}", CONFIG_FILE);
                    return;
                }
                parsed = new ArrayList<>();
            } else {
                throw new IllegalArgumentException("配置 JSON 解析失败");
            }
        }

        Map<String, List<Integer>> newPortMapping = new HashMap<>();
        Map<Integer, PortEntry> newPortEntries = new HashMap<>();
        Map<String, PortEntry> newHostEntries = new HashMap<>();
        // 同类型端口的占用检查：tcp 与 udp 是两套端口空间，可共存相同端口号
        Map<String, Map<Integer, String>> occupied = new HashMap<>();

        for (ClientDef client : parsed) {
            String clientKey = client.clientKey();
            if (clientKey == null || clientKey.isEmpty()) {
                throw new IllegalArgumentException("clientKey 不能为空");
            }
            if (newPortMapping.containsKey(clientKey)) {
                throw new IllegalArgumentException("密钥同时作为客户端标识，不能重复： " + clientKey);
            }
            List<Integer> ports = new ArrayList<>();
            newPortMapping.put(clientKey, ports);
            for (MappingDef mapping : client.proxyMappings()) {
                validateMapping(mapping);
                String type = mapping.typeOrDefault();

                if (!mapping.enabledOrTrue()) {
                    // 停用的映射不占用端口、不参与转发
                    continue;
                }

                if (MappingDef.TYPE_HTTP.equals(type)) {
                    // 域名映射：共享 vhost 端口，按 Host 路由，不占独立端口
                    String host = mapping.host().trim().toLowerCase();
                    if (newHostEntries.containsKey(host)) {
                        throw new IllegalArgumentException("域名映射重复: " + host);
                    }
                    newHostEntries.put(host, new PortEntry(mapping.lan(), type,
                            normalizeAllowIps(mapping.allowIps()), clientKey, mapping.speedLimitOrZero(),
                            mapping.quotaDailyMbOrZero(), mapping.quotaMonthlyMbOrZero()));
                    continue;
                }

                if (MappingDef.TYPE_STATIC_FILE.equals(type)) {
                    // 静态文件映射：服务端本机目录直接对外服务，不经过代理客户端，仅单端口
                    int sfPort = mapping.inetPort();
                    Map<Integer, String> sfTypePorts = occupied.computeIfAbsent(type, k -> new HashMap<>());
                    String sfPrev = sfTypePorts.putIfAbsent(sfPort, clientKey);
                    if (sfPrev != null) {
                        throw new IllegalArgumentException("同类型(" + type + ")公网端口不能重复: " + sfPort
                                + "，已属于客户端 " + sfPrev);
                    }
                    ports.add(sfPort);
                    newPortEntries.put(sfPort, new PortEntry(mapping.lan().trim(), type,
                            normalizeAllowIps(mapping.allowIps()), clientKey, mapping.speedLimitOrZero(),
                            mapping.quotaDailyMbOrZero(), mapping.quotaMonthlyMbOrZero()));
                    continue;
                }

                if (MappingDef.TYPE_STCP.equals(type)) {
                    // STCP 加密映射：不占公网端口，访客凭 secretKey 经指令端口配对（lan 校验已通过）
                    continue;
                }

                int base = mapping.inetPort();
                int size = mapping.rangeSize();
                // 多后端：lan 支持逗号分隔（ip:port,ip:port），端口段展开时对每个后端同步偏移
                List<String[]> backends = new java.util.ArrayList<>();
                for (String backend : mapping.lan().split(",")) {
                    String[] p = backend.trim().split(":", 2);
                    backends.add(new String[] {p[0], p[1]});
                }
                Map<Integer, String> typePorts = occupied.computeIfAbsent(type, k -> new HashMap<>());
                for (int i = 0; i < size; i++) {
                    int port = base + i;
                    String prev = typePorts.putIfAbsent(port, clientKey);
                    if (prev != null) {
                        throw new IllegalArgumentException("同类型(" + type + ")公网端口不能重复: " + port
                                + "，已属于客户端 " + prev);
                    }
                    ports.add(port);
                    StringBuilder lan = new StringBuilder();
                    for (int b = 0; b < backends.size(); b++) {
                        if (b > 0) {
                            lan.append(',');
                        }
                        lan.append(backends.get(b)[0]).append(':')
                                .append(Integer.parseInt(backends.get(b)[1]) + i);
                    }
                    newPortEntries.put(port, new PortEntry(lan.toString(), type,
                            normalizeAllowIps(mapping.allowIps()), clientKey, mapping.speedLimitOrZero(),
                            mapping.quotaDailyMbOrZero(), mapping.quotaMonthlyMbOrZero()));
                }
            }
        }

        this.clientInetPortMapping = newPortMapping;
        this.portEntries = newPortEntries;
        this.hostEntries = newHostEntries;
        this.clients = parsed;

        // 原子写盘
        if (file.getParentFile() != null && !file.getParentFile().isDirectory()) {
            try {
                Files.createDirectories(CONFIG_FILE.getParent());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        try {
            Path tmp = Files.createTempFile(CONFIG_FILE.getParent(), "config", ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, CONFIG_FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                Files.move(tmp, CONFIG_FILE, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("写入配置失败: " + CONFIG_FILE, e);
        }

        notifyConfigChangedListeners();
    }

    private void notifyConfigChangedListeners() {
        for (ConfigChangedListener listener : List.copyOf(configChangedListeners)) {
            listener.onChanged();
        }
    }

    public void addConfigChangedListener(ConfigChangedListener listener) {
        configChangedListeners.add(listener);
    }

    public void removeConfigChangedListener(ConfigChangedListener listener) {
        configChangedListeners.remove(listener);
    }

    /** clientKey 对应的外网端口列表（仅启用的映射） */
    public List<Integer> getClientInetPorts(String clientKey) {
        return clientInetPortMapping.get(clientKey);
    }

    public Set<String> getClientKeySet() {
        return clientInetPortMapping.keySet();
    }

    /** 公网端口对应的转发条目（含真实服务 ip:port、类型、白名单），未启用/不存在返回 null */
    public PortEntry getPortEntry(int port) {
        return portEntries.get(port);
    }

    /** 域名（不区分大小写，可带端口会被忽略）对应的 http 转发条目，未启用/不存在返回 null */
    public PortEntry getHostEntry(String host) {
        if (host == null) {
            return null;
        }
        String h = host.trim().toLowerCase();
        int colon = h.lastIndexOf(':');
        if (colon > 0) {
            h = h.substring(0, colon);
        }
        return hostEntries.get(h);
    }

    /** 端口条目快照（Prometheus 指标导出等只读遍历用） */
    public java.util.Map<Integer, PortEntry> portEntrySnapshot() {
        return Map.copyOf(portEntries);
    }

    /** 域名条目快照（Prometheus 指标导出等只读遍历用，键为小写域名） */
    public java.util.Map<String, PortEntry> hostEntrySnapshot() {
        return Map.copyOf(hostEntries);
    }

    public boolean hasHttpMappings() {
        return !hostEntries.isEmpty();
    }

    /** 当前启用（待绑定）的域名映射域名集合（小写） */
    public java.util.Set<String> getHosts() {
        return java.util.Set.copyOf(hostEntries.keySet());
    }

    /** 公网端口对应的真实服务器信息（ip:port） */
    public String getLanInfo(Integer port) {
        PortEntry entry = portEntries.get(port);
        return entry == null ? null : entry.lan();
    }

    /**
     * STCP 访客校验：返回 clientKey + secretKey 匹配的 stcp 映射 lan（不匹配返回 null）。
     * 密钥比较使用常数时间算法。
     */
    public String matchStcpLan(String clientKey, String secretKey) {
        if (clientKey == null || secretKey == null) {
            return null;
        }
        for (ClientDef client : clients) {
            if (!clientKey.equals(client.clientKey())) {
                continue;
            }
            for (MappingDef mapping : client.proxyMappings()) {
                if (!MappingDef.TYPE_STCP.equals(mapping.typeOrDefault()) || mapping.secretKey() == null) {
                    continue;
                }
                if (java.security.MessageDigest.isEqual(
                        mapping.secretKey().trim().getBytes(StandardCharsets.UTF_8),
                        secretKey.getBytes(StandardCharsets.UTF_8))) {
                    return mapping.lan();
                }
            }
        }
        return null;
    }

    /** 需要绑定在代理服务器上的用户请求端口（仅启用的映射，已按类型展开） */
    public List<Integer> getUserPorts() {
        return new ArrayList<>(portEntries.keySet());
    }

    /**
     * 单条映射合法性校验。
     */
    private void validateMapping(MappingDef mapping) {
        String type = mapping.typeOrDefault();
        if (!MappingDef.TYPE_TCP.equals(type) && !MappingDef.TYPE_UDP.equals(type)
                && !MappingDef.TYPE_HTTP.equals(type) && !MappingDef.TYPE_STATIC_FILE.equals(type)
                && !MappingDef.TYPE_STCP.equals(type)) {
            throw new IllegalArgumentException("映射类型仅支持 tcp/udp/http/static_file/stcp: " + type);
        }

        if (MappingDef.TYPE_STATIC_FILE.equals(type)) {
            // 静态文件映射：lan 为服务端本机目录路径（非 ip:port），仅支持单端口
            if (mapping.lan() == null || mapping.lan().isBlank()) {
                throw new IllegalArgumentException("静态文件映射必须填写服务端目录路径");
            }
            Integer sfPort = mapping.inetPort();
            if (sfPort == null || sfPort <= 0 || sfPort > 65535) {
                throw new IllegalArgumentException("公网端口非法: " + sfPort);
            }
            Integer sfPortTo = mapping.portTo();
            if (sfPortTo != null && sfPortTo != sfPort) {
                throw new IllegalArgumentException("静态文件映射不支持端口段: " + sfPortTo);
            }
            return;
        }

        String lan = mapping.lan();
        if (lan == null || !lan.contains(":")) {
            throw new IllegalArgumentException("内网代理信息格式必须为 ip:port（多后端逗号分隔）: " + lan);
        }
        for (String backend : lan.split(",")) {
            String[] lanParts = backend.trim().split(":", 2);
            if (lanParts[0].isBlank() || lanParts.length < 2) {
                throw new IllegalArgumentException("内网代理信息 ip 不能为空: " + lan);
            }
            try {
                int lanPort = Integer.parseInt(lanParts[1].trim());
                if (lanPort <= 0 || lanPort > 65535) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("内网代理信息端口非法: " + lan);
            }
        }

        if (MappingDef.TYPE_HTTP.equals(type)) {
            if (mapping.host() == null || mapping.host().isBlank()) {
                throw new IllegalArgumentException("域名映射必须填写 host");
            }
            return;
        }

        if (MappingDef.TYPE_STCP.equals(type)) {
            // STCP 映射：lan 为提供方内网 ip:port（上方已校验），必须有访问密钥
            if (mapping.secretKey() == null || mapping.secretKey().isBlank()) {
                throw new IllegalArgumentException("STCP 映射必须填写访问密钥 secretKey");
            }
            return;
        }

        Integer port = mapping.inetPort();
        if (port == null || port <= 0 || port > 65535) {
            throw new IllegalArgumentException("公网端口非法: " + port);
        }
        Integer portTo = mapping.portTo();
        if (portTo != null && (portTo < port || portTo > 65535)) {
            throw new IllegalArgumentException("端口段结束端口非法（需 >= 起始端口且 <= 65535）: " + portTo);
        }
    }

    /**
     * 白名单规范化：去空白项；"*" 或空表示不限制（返回 null）。
     */
    private static String normalizeAllowIps(String allowIps) {
        if (allowIps == null || allowIps.isBlank() || allowIps.trim().equals("*")) {
            return null;
        }
        return allowIps.trim();
    }

    /**
     * 配置更新回调。
     *
     */
    @FunctionalInterface
    public interface ConfigChangedListener {
        void onChanged();
    }
}
