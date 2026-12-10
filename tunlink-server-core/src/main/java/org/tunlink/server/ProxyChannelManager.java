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

package org.tunlink.server;

import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.protocol.ProxyConstants;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.handler.SpeedLimitManager;
import org.tunlink.server.metrics.AccessLogRecorder;
import org.tunlink.server.handler.UdpUpstreamHandler;

import io.netty.channel.Channel;
import io.netty.util.AttributeKey;

/**
 * 代理连接管理：代理客户端（指令/数据通道）连接 + 用户请求连接。
 *
 * <p>绑定关系：外网端口 -> 指令通道；指令通道 -> 用户连接集合。
 * 配置热更新时自动增删端口映射并关闭失效的用户连接（与旧版行为一致）。
 *
 */
public class ProxyChannelManager {

    private static final Logger LOG = LoggerFactory.getLogger(ProxyChannelManager.class);

    private static final AttributeKey<Map<String, Channel>> USER_CHANNELS = AttributeKey.newInstance("user_channels");
    private static final AttributeKey<String> REQUEST_LAN_INFO = AttributeKey.newInstance("request_lan_info");
    private static final AttributeKey<List<Integer>> CHANNEL_PORT = AttributeKey.newInstance("channel_port");
    private static final AttributeKey<String> CHANNEL_CLIENT_KEY = AttributeKey.newInstance("channel_client_key");
    private static final AttributeKey<Long> CHANNEL_CONNECT_TIME = AttributeKey.newInstance("channel_connect_time");
    /** 用户连接创建时间与双向字节计数（连接查看器展示用） */
    private static final AttributeKey<Long> USER_CREATE_TIME = AttributeKey.newInstance("user_create_time");
    private static final AttributeKey<java.util.concurrent.atomic.AtomicLong> USER_READ_BYTES =
            AttributeKey.newInstance("user_read_bytes");
    private static final AttributeKey<java.util.concurrent.atomic.AtomicLong> USER_WRITE_BYTES =
            AttributeKey.newInstance("user_write_bytes");

    /** 外网端口 -> 指令通道 */
    private final Map<Integer, Channel> PORT_CMD_CHANNEL_MAPPING = new ConcurrentHashMap<>();
    /** clientKey -> 指令通道 */
    private final Map<String, Channel> CMD_CHANNELS = new ConcurrentHashMap<>();

    private final ProxyConfig config;
    /** UDP 会话管理（kickConnection 踢 UDP 会话用，AppContext 装配时补环注入） */
    private UdpUpstreamHandler udp;
    /** 访问日志（用户连接注销时异步写 SQLite，AppContext 装配时补环注入） */
    private AccessLogRecorder accessLog;
    /** 流量配额（用户字节计数时检查，AppContext 装配时补环注入） */
    private org.tunlink.server.metrics.QuotaManager quota;

    public ProxyChannelManager(ProxyConfig config) {
        this.config = config;
        config.addConfigChangedListener(this::onConfigChanged);
    }

    /** 注入 UDP 会话管理实例（AppContext 装配时补环调用） */
    public void initUdp(UdpUpstreamHandler udp) {
        this.udp = udp;
    }

    /** 注入访问日志记录器（AppContext 装配时补环调用） */
    public void initAccessLog(AccessLogRecorder accessLog) {
        this.accessLog = accessLog;
    }

    /** 注入流量配额管理器（AppContext 装配时补环调用） */
    public void initQuota(org.tunlink.server.metrics.QuotaManager quota) {
        this.quota = quota;
    }

    /**
     * 配置变化：同步端口映射，移除已删除的 clientKey，关闭 lan 信息已变化的用户连接。
     */
    private synchronized void onConfigChanged() {
        Set<String> clientKeySet = config.getClientKeySet();
        for (Map.Entry<String, Channel> entry : Map.copyOf(CMD_CHANNELS).entrySet()) {
            Channel proxyChannel = entry.getValue();
            String clientKey = proxyChannel.attr(CHANNEL_CLIENT_KEY).get();

            if (!clientKeySet.contains(clientKey)) {
                removeCmdChannel(proxyChannel);
                continue;
            }

            if (proxyChannel.isActive()) {
                List<Integer> inetPorts = new ArrayList<>(config.getClientInetPorts(clientKey));
                Set<Integer> inetPortSet = new HashSet<>(inetPorts);
                // 直接使用 attr 中的列表（addCmdChannel 存入的可变 ArrayList），
                // 保证增删同步反映到通道属性，避免与 PORT_CMD_CHANNEL_MAPPING 漂移
                List<Integer> channelInetPorts = proxyChannel.attr(CHANNEL_PORT).get();
                if (channelInetPorts == null) {
                    channelInetPorts = new ArrayList<>();
                    proxyChannel.attr(CHANNEL_PORT).set(channelInetPorts);
                }

                synchronized (PORT_CMD_CHANNEL_MAPPING) {
                    // 移除新配置中不存在的端口（仅当映射仍指向本通道）
                    for (Integer channelPort : List.copyOf(channelInetPorts)) {
                        Channel channel = PORT_CMD_CHANNEL_MAPPING.get(channelPort);
                        if (channel == null) {
                            continue;
                        }
                        if (proxyChannel == channel) {
                            if (!inetPortSet.contains(channelPort)) {
                                PORT_CMD_CHANNEL_MAPPING.remove(channelPort);
                                channelInetPorts.remove(channelPort);
                            } else {
                                inetPorts.remove(channelPort);
                            }
                        }
                    }

                    // 新配置中新增的端口写入映射
                    for (Integer inetPort : inetPorts) {
                        PORT_CMD_CHANNEL_MAPPING.put(inetPort, proxyChannel);
                        channelInetPorts.add(inetPort);
                    }
                }

                checkAndClearUserChannels(proxyChannel);
            }
        }

        for (Map.Entry<String, Channel> entry : CMD_CHANNELS.entrySet()) {
            Channel proxyChannel = entry.getValue();
            LOG.info("proxyChannel config, {}, {}, {}, {}", entry.getKey(), proxyChannel,
                    getUserChannels(proxyChannel).size(), proxyChannel.attr(CHANNEL_PORT).get());
        }
    }

    /**
     * 关闭 lan 信息与当前配置不一致的用户连接。
     */
    private void checkAndClearUserChannels(Channel proxyChannel) {
        Map<String, Channel> userChannels = getUserChannels(proxyChannel);
        for (Map.Entry<String, Channel> entry : userChannels.entrySet()) {
            Channel userChannel = entry.getValue();
            String requestLanInfo = getUserChannelRequestLanInfo(userChannel);
            String lanInfo = config.getLanInfo(userChannelPort(userChannel));

            // lan 匹配：多后端映射（逗号分隔）下请求 lan 是配置列表的成员也算匹配
            if (lanInfo == null || !lanMatches(lanInfo, requestLanInfo)) {
                userChannels.remove(entry.getKey());
                logAccess(proxyChannel, userChannel);
                userChannel.close();
            }
        }
    }

    /**
     * 用户通道关联的公网端口：优先取 USER_PORT 属性（UDP 会话通道虽是
     * 真实 DatagramChannel，但 localAddress 是临时端口）；真实 socket 回退本地端口。
     */
    public int userChannelPort(Channel userChannel) {
        Integer port = userChannel.attr(ProxyConstants.USER_PORT).get();
        if (port != null) {
            return port;
        }
        if (userChannel.localAddress() instanceof InetSocketAddress sa) {
            return sa.getPort();
        }
        return -1;
    }

    /**
     * 注册指令通道并绑定外网端口映射。
     */
    public void addCmdChannel(List<Integer> ports, String clientKey, Channel channel) {
        if (ports == null) {
            throw new IllegalArgumentException("port can not be null");
        }
        synchronized (PORT_CMD_CHANNEL_MAPPING) {
            for (int port : ports) {
                PORT_CMD_CHANNEL_MAPPING.put(port, channel);
            }
        }
        channel.attr(CHANNEL_PORT).set(new ArrayList<>(ports));
        channel.attr(CHANNEL_CLIENT_KEY).set(clientKey);
        channel.attr(CHANNEL_CONNECT_TIME).set(System.currentTimeMillis());
        channel.attr(USER_CHANNELS).set(new ConcurrentHashMap<>());
        CMD_CHANNELS.put(clientKey, channel);
    }

    /**
     * 指令通道绑定的 clientKey（数据通道返回 null）。
     */
    public String channelClientKey(Channel channel) {
        return channel.attr(CHANNEL_CLIENT_KEY).get();
    }

    /**
     * 指令通道的客户端连接 IP（无法解析返回空串）。
     */
    public String channelRemoteIp(Channel channel) {
        if (channel.remoteAddress() instanceof InetSocketAddress sa) {
            return sa.getAddress() == null ? "" : sa.getAddress().getHostAddress();
        }
        return "";
    }

    /**
     * 指令通道上线时间（毫秒时间戳，未记录返回 0）。
     */
    public long channelOnlineTime(Channel channel) {
        Long time = channel.attr(CHANNEL_CONNECT_TIME).get();
        return time == null ? 0L : time;
    }

    /**
     * 指令通道携带的客户端版本号（AUTH 时记录，未携带返回空串）。
     */
    public String channelClientVersion(Channel channel) {
        String version = channel.attr(ProxyConstants.CLIENT_VERSION).get();
        return version == null ? "" : version;
    }

    /**
     * 指令通道协商的协议版本（AUTH 时记录，未协商返回 0）。
     */
    public int channelProtocolVersion(Channel channel) {
        Integer version = channel.attr(ProxyConstants.CLIENT_PROTOCOL_VERSION).get();
        return version == null ? 0 : version;
    }

    /**
     * 指令通道断开后清除绑定关系与用户连接。
     */
    public void removeCmdChannel(Channel channel) {
        LOG.warn("channel closed, clear user channels, {}", channel);
        List<Integer> ports = channel.attr(CHANNEL_PORT).get();
        if (ports == null) {
            return;
        }

        String clientKey = channel.attr(CHANNEL_CLIENT_KEY).get();
        Channel channel0 = CMD_CHANNELS.remove(clientKey);
        if (channel != channel0) {
            // 在执行断连之前新的连接已经连上来了，保留新连接
            CMD_CHANNELS.put(clientKey, channel0);
        }

        for (int port : ports) {
            Channel proxyChannel = PORT_CMD_CHANNEL_MAPPING.remove(port);
            if (proxyChannel == null) {
                continue;
            }
            if (proxyChannel != channel) {
                PORT_CMD_CHANNEL_MAPPING.put(port, proxyChannel);
            }
        }

        if (channel.isActive()) {
            LOG.info("disconnect proxy channel {}", channel);
            channel.close();
        }

        Map<String, Channel> userChannels = getUserChannels(channel);
        for (String userId : userChannels.keySet()) {
            Channel userChannel = userChannels.remove(userId);
            if (userChannel != null) {
                logAccess(channel, userChannel);
                if (userChannel.isActive()) {
                    userChannel.close();
                    LOG.info("disconnect user channel {}", userChannel);
                }
            }
        }
    }

    public Channel getCmdChannel(Integer port) {
        return PORT_CMD_CHANNEL_MAPPING.get(port);
    }

    public Channel getCmdChannel(String clientKey) {
        return CMD_CHANNELS.get(clientKey);
    }

    /** 当前在线代理客户端数量（指令通道注册表大小，监控导出用） */
    /**
     * 配置热更新时校验请求 lan 是否仍然有效：单后端要求相等；
     * 多后端（逗号分隔列表）允许请求 lan 是其中一员（忽略 udp:// 前缀）。
     */
    private static boolean lanMatches(String configLan, String requestLan) {
        if (requestLan == null) {
            return false;
        }
        String plain = requestLan.replace(ProxyConstants.LAN_INFO_UDP_PREFIX, "");
        for (String backend : configLan.split(",")) {
            if (backend.trim().equals(plain.trim())) {
                return true;
            }
        }
        return false;
    }

    public int onlineClientCount() {
        return CMD_CHANNELS.size();
    }

    public void addUserChannelToCmdChannel(Channel cmdChannel, String userId, Channel userChannel) {
        // UDP 会话桥等非 socket 通道 localAddress 为 null，不能强转 InetSocketAddress
        String lanInfo = config.getLanInfo(userChannelPort(userChannel));
        addUserChannelToCmdChannel(cmdChannel, userId, userChannel, lanInfo);
    }

    /**
     * 显式指定 lan 信息注册用户通道（vhost 域名映射通道无端口归属，由路由方提供）。
     */
    public void addUserChannelToCmdChannel(Channel cmdChannel, String userId,
            Channel userChannel, String lanInfo) {
        userChannel.attr(ProxyConstants.USER_ID).set(userId);
        userChannel.attr(REQUEST_LAN_INFO).set(lanInfo);
        userChannel.attr(USER_CREATE_TIME).set(System.currentTimeMillis());
        userChannel.attr(USER_READ_BYTES).set(new java.util.concurrent.atomic.AtomicLong());
        userChannel.attr(USER_WRITE_BYTES).set(new java.util.concurrent.atomic.AtomicLong());
        Map<String, Channel> userChannels = cmdChannel.attr(USER_CHANNELS).get();
        if (userChannels != null) {
            userChannels.put(userId, userChannel);
        }
    }

    /** 统计用户连接上行字节（用户 -> 客户端方向），同时计入流量配额 */
    public void countUserRead(Channel userChannel, int bytes) {
        java.util.concurrent.atomic.AtomicLong counter = userChannel.attr(USER_READ_BYTES).get();
        if (counter != null) {
            counter.addAndGet(bytes);
        }
        if (quota != null && bytes > 0) {
            quota.count(quota.keyOf(userChannel), bytes);
        }
    }

    /** 统计用户连接下行字节（客户端 -> 用户方向），同时计入流量配额 */
    public void countUserWrite(Channel userChannel, int bytes) {
        java.util.concurrent.atomic.AtomicLong counter = userChannel.attr(USER_WRITE_BYTES).get();
        if (counter != null) {
            counter.addAndGet(bytes);
        }
        if (quota != null && bytes > 0) {
            quota.count(quota.keyOf(userChannel), bytes);
        }
    }

    /**
     * 当前全部活跃用户通道（限速热更新等遍历用）。
     */
    public List<Channel> allUserChannels() {
        List<Channel> result = new ArrayList<>();
        for (Channel cmdChannel : CMD_CHANNELS.values()) {
            result.addAll(getUserChannels(cmdChannel).values());
        }
        return result;
    }

    /**
     * 当前活跃连接列表（供连接查看器展示）。
     * 返回 [{clientKey, userId, lan, type, remoteIp, port, startTime, readBytes, writeBytes}]。
     */
    public List<Map<String, Object>> listConnections() {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map.Entry<String, Channel> entry : CMD_CHANNELS.entrySet()) {
            String clientKey = entry.getKey();
            for (Map.Entry<String, Channel> uc : getUserChannels(entry.getValue()).entrySet()) {
                Channel userChannel = uc.getValue();
                String lan = getUserChannelRequestLanInfo(userChannel);
                boolean udp = lan != null && lan.startsWith(ProxyConstants.LAN_INFO_UDP_PREFIX);
                String type = udp ? "udp" : "http";
                int port = userChannelPort(userChannel);
                if (!udp) {
                    ProxyConfig.PortEntry entryInfo = config.getPortEntry(port);
                    type = entryInfo != null ? entryInfo.type() : "http";
                }
                Map<String, Object> row = new java.util.LinkedHashMap<>();
                row.put("clientKey", clientKey);
                row.put("userId", uc.getKey());
                row.put("lan", lan == null ? "" : lan.replace(ProxyConstants.LAN_INFO_UDP_PREFIX, ""));
                row.put("type", type);
                row.put("remoteIp", channelRemoteIp(userChannel));
                row.put("port", port);
                Long start = userChannel.attr(USER_CREATE_TIME).get();
                row.put("startTime", start == null ? 0L : start);
                java.util.concurrent.atomic.AtomicLong read = userChannel.attr(USER_READ_BYTES).get();
                java.util.concurrent.atomic.AtomicLong write = userChannel.attr(USER_WRITE_BYTES).get();
                row.put("readBytes", read == null ? 0L : read.get());
                row.put("writeBytes", write == null ? 0L : write.get());
                row.put("clientVersion", channelClientVersion(entry.getValue()));
                row.put("protocolVersion", channelProtocolVersion(entry.getValue()));
                result.add(row);
            }
        }
        return result;
    }

    /**
     * 踢掉指定连接：关闭用户通道（断开自动向客户端传播）。
     * @return 是否找到并关闭
     */
    public boolean kickConnection(String clientKey, String userId) {
        Channel cmdChannel = CMD_CHANNELS.get(clientKey);
        if (cmdChannel == null) {
            return false;
        }
        if (userId != null && userId.startsWith("udp-")) {
            // UDP 会话由会话表管理，走定向清理
            return udp.closeSessionByUserId(userId);
        }
        Channel userChannel = getUserChannel(cmdChannel, userId);
        if (userChannel == null) {
            return false;
        }
        userChannel.close();
        return true;
    }

    public Channel removeUserChannelFromCmdChannel(Channel cmdChannel, String userId) {
        Map<String, Channel> userChannels = cmdChannel.attr(USER_CHANNELS).get();
        if (userChannels == null) {
            return null;
        }
        Channel removed = userChannels.remove(userId);
        if (removed != null) {
            logAccess(cmdChannel, removed);
        }
        return removed;
    }

    /**
     * 记录访问日志（用户连接注销时调用）：clientKey/端口/类型/域名/内网目标/来源 IP/
     * 双向字节/持续时长。vhost 域名从限速处理器写入的 USER_HOST 属性读取。
     */
    private void logAccess(Channel cmdChannel, Channel userChannel) {
        if (accessLog == null) {
            return;
        }
        try {
            String lan = getUserChannelRequestLanInfo(userChannel);
            boolean udp = lan != null && lan.startsWith(ProxyConstants.LAN_INFO_UDP_PREFIX);
            String lanText = lan == null ? "" : lan.replace(ProxyConstants.LAN_INFO_UDP_PREFIX, "");
            int port = userChannelPort(userChannel);
            String host = userChannel.attr(SpeedLimitManager.USER_HOST).get();
            String type;
            if (udp) {
                type = "udp";
            } else {
                ProxyConfig.PortEntry entry = config.getPortEntry(port);
                type = entry != null ? entry.type() : "http";
            }
            Long start = userChannel.attr(USER_CREATE_TIME).get();
            long duration = start == null ? 0L : System.currentTimeMillis() - start;
            java.util.concurrent.atomic.AtomicLong read = userChannel.attr(USER_READ_BYTES).get();
            java.util.concurrent.atomic.AtomicLong write = userChannel.attr(USER_WRITE_BYTES).get();
            accessLog.record(channelClientKey(cmdChannel), port, type, host == null ? "" : host,
                    lanText, channelRemoteIp(userChannel),
                    read == null ? 0 : read.get(), write == null ? 0 : write.get(), duration);
        } catch (Exception e) {
            LOG.debug("access log record failed, {}", e.getMessage());
        }
    }

    public Channel getUserChannel(Channel cmdChannel, String userId) {
        Map<String, Channel> userChannels = cmdChannel.attr(USER_CHANNELS).get();
        return userChannels == null ? null : userChannels.get(userId);
    }

    public String getUserChannelUserId(Channel userChannel) {
        return userChannel.attr(ProxyConstants.USER_ID).get();
    }

    public String getUserChannelRequestLanInfo(Channel userChannel) {
        return userChannel.attr(REQUEST_LAN_INFO).get();
    }

    public Map<String, Channel> getUserChannels(Channel cmdChannel) {
        Map<String, Channel> userChannels = cmdChannel.attr(USER_CHANNELS).get();
        return userChannels == null ? Map.of() : userChannels;
    }
}
