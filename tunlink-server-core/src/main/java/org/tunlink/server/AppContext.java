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

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.config.ConfigPushManager;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.handler.BackendSelector;
import org.tunlink.server.handler.SpeedLimitManager;
import org.tunlink.server.handler.UdpUpstreamHandler;
import org.tunlink.server.metrics.AccessLogRecorder;
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.AlarmNotifier;
import org.tunlink.server.metrics.BackendHealth;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.metrics.LatencyProbe;
import org.tunlink.server.metrics.LogTailService;
import org.tunlink.server.metrics.MetricsCollector;
import org.tunlink.server.metrics.QuotaManager;
import org.tunlink.server.metrics.TrafficSampler;
import org.tunlink.server.security.IpBlocker;
import org.tunlink.server.ssl.CertificateStore;
import org.tunlink.server.ssl.acme.AcmeCertificateManager;
import org.tunlink.server.store.SqliteStore;

import io.netty.channel.Channel;

/**
 * 进程内服务装配容器：手工构造注入全部服务实例（不依赖 Spring/Guice），
 * 并持有服务器运行时状态（已绑定端口 / UDP 通道 / vhost HTTPS / 管理台 SSL）。
 *
 * <p>装配顺序：store → alarms → events（补环注入 alarms）→ backendHealth →
 * channels（注册配置热更新监听）→ speedLimit → metrics → udp → channels 补环注入 udp →
 * ipBlocker → configPush → trafficSampler → latencyProbe → certs → logTail。
 *
 * <p>进程级访问 {@link #get()} 为过渡设计（Phase 3 逐步下沉为构造注入）；
 * 可变状态全部挂在实例字段上，测试可构造多套互不干扰的上下文。
 *
 */
public final class AppContext {

    private static final Logger LOG = LoggerFactory.getLogger(AppContext.class);

    private static volatile AppContext instance;

    /** 获取进程级上下文（ProxyServerContainer.start() 装配后可用） */
    public static AppContext get() {
        AppContext ctx = instance;
        if (ctx == null) {
            throw new IllegalStateException("AppContext 尚未初始化：请先经由 ProxyServerContainer.start() 完成服务装配");
        }
        return ctx;
    }

    /** 进程级初始化（仅 ProxyServerContainer.start() 调用一次） */
    public static void init(AppContext ctx) {
        instance = ctx;
    }

    private final ProxyConfig config;
    private final SqliteStore store;
    private final AlarmNotifier alarms;
    private final EventRecorder events;
    private final AccessLogRecorder accessLog;
    private final AuditRecorder audit;
    private final QuotaManager quota;
    private final BackendHealth backendHealth;
    private final BackendSelector backendSelector;
    private final ProxyChannelManager channels;
    private final SpeedLimitManager speedLimit;
    private final MetricsCollector metrics;
    private final UdpUpstreamHandler udp;
    private final IpBlocker ipBlocker;
    private final ConfigPushManager configPush;
    private final TrafficSampler trafficSampler;
    private final LatencyProbe latencyProbe;
    private final CertificateStore certs;
    private final AcmeCertificateManager acme;
    private final LogTailService logTail;

    // ---------- 服务器运行时状态（自 ProxyServerContainer 静态字段迁移） ----------

    /** 本进程已成功绑定的用户外网端口（配置保存后的冲突提示用） */
    private final Set<Integer> boundUserPorts = ConcurrentHashMap.newKeySet();
    /** 已绑定的 UDP 映射端口 -> UDP 通道（组合根维护） */
    private final Map<Integer, Channel> udpChannels = new ConcurrentHashMap<>();
    /** HTTPS 域名映射配置端口（0 未开启；绑定失败仍保留配置值，诊断页判断用） */
    private volatile int vhostHttpsPort = 0;
    /** HTTPS 统一入口绑定状态：true=端口已成功绑定；绑定失败保持 false */
    private volatile boolean vhostHttpsBound = false;
    /** 管理台传输加密状态（诊断与状态接口用） */
    private volatile boolean webSslEnabled = false;
    /** 管理台绑定的证书域名（空=回退 server.ssl JKS 演示证书） */
    private volatile String webSslDomain = "";

    public AppContext() {
        this.config = ProxyConfig.getInstance();

        // SQLite 初始化失败时降级为无持久化运行（与旧版 getInstance 失败返回 null 语义一致）
        SqliteStore store;
        try {
            store = new SqliteStore();
        } catch (Exception e) {
            LOG.error("sqlite init failed, persistence disabled", e);
            store = null;
        }
        this.store = store;

        this.alarms = new AlarmNotifier(this.store);
        this.events = new EventRecorder(this.store, this.alarms);
        this.alarms.init(this.events);
        this.backendHealth = new BackendHealth();
        this.backendSelector = new BackendSelector();
        this.channels = new ProxyChannelManager(this.config);
        this.speedLimit = new SpeedLimitManager(this.channels);
        this.metrics = new MetricsCollector();
        this.udp = new UdpUpstreamHandler(this.channels, this.config, this.events);
        this.channels.initUdp(this.udp);
        this.udp.initBackendSelector(this.backendSelector);
        this.accessLog = new AccessLogRecorder(this.store);
        this.channels.initAccessLog(this.accessLog);
        this.audit = new AuditRecorder(this.store);
        this.quota = new QuotaManager(this.config, this.channels, this.events);
        this.channels.initQuota(this.quota);
        this.udp.initQuota(this.quota);
        this.ipBlocker = new IpBlocker(this.store, this.events);
        this.configPush = new ConfigPushManager(this.channels, this.config, this.events);
        this.trafficSampler = new TrafficSampler(this.store, this.metrics);
        this.latencyProbe = new LatencyProbe(this.channels, this.config);
        this.certs = new CertificateStore(this.store, this.events);
        this.acme = new AcmeCertificateManager(this.store, this.events, this.certs,
                org.tunlink.common.AppProperties.getInstance().getIntValue("acme.http.port", 80));
        this.logTail = new LogTailService();
    }

    // ---------- 服务实例访问 ----------

    /** 代理配置（进程单例） */
    public ProxyConfig config() {
        return config;
    }

    /** SQLite 持久化（初始化失败为 null，调用方需判空降级） */
    public SqliteStore store() {
        return store;
    }

    /** 告警通知 */
    public AlarmNotifier alarms() {
        return alarms;
    }

    /** 事件记录器 */
    public EventRecorder events() {
        return events;
    }

    /** 访问日志记录器 */
    public AccessLogRecorder accessLog() {
        return accessLog;
    }

    /** 连接级审计记录器 */
    public AuditRecorder audit() {
        return audit;
    }

    /** 每映射流量配额 */
    public QuotaManager quota() {
        return quota;
    }

    /** 后端健康状态 */
    public BackendHealth backendHealth() {
        return backendHealth;
    }

    /** 多后端负载均衡选择器 */
    public BackendSelector backendSelector() {
        return backendSelector;
    }

    /** 通道管理 */
    public ProxyChannelManager channels() {
        return channels;
    }

    /** 每映射带宽限速 */
    public SpeedLimitManager speedLimit() {
        return speedLimit;
    }

    /** 按端口聚合的流量指标 */
    public MetricsCollector metrics() {
        return metrics;
    }

    /** UDP 会话管理 */
    public UdpUpstreamHandler udp() {
        return udp;
    }

    /** IP 封禁 */
    public IpBlocker ipBlocker() {
        return ipBlocker;
    }

    /** 客户端配置在线下发 */
    public ConfigPushManager configPush() {
        return configPush;
    }

    /** 流量历史采样 */
    public TrafficSampler trafficSampler() {
        return trafficSampler;
    }

    /** 延迟探测 */
    public LatencyProbe latencyProbe() {
        return latencyProbe;
    }

    /** HTTPS 证书管理 */
    public CertificateStore certs() {
        return certs;
    }

    /** ACME 自动证书 */
    public AcmeCertificateManager acme() {
        return acme;
    }

    /** 日志在线查看 */
    public LogTailService logTail() {
        return logTail;
    }

    // ---------- 服务器运行时状态访问（组合根维护写、web 层只读） ----------

    /** 已成功绑定的用户外网端口快照（不可变副本） */
    public Set<Integer> boundUserPorts() {
        return Set.copyOf(boundUserPorts);
    }

    /** 记录端口绑定成功（组合根调用） */
    public void addBoundUserPort(int port) {
        boundUserPorts.add(port);
    }

    /** 移除端口绑定记录（组合根调用） */
    public void removeBoundUserPort(int port) {
        boundUserPorts.remove(port);
    }

    /** 已绑定的 UDP 映射端口 -> UDP 通道（组合根内部维护，勿在别处增删） */
    public Map<Integer, Channel> udpChannels() {
        return udpChannels;
    }

    /** HTTPS 域名映射配置端口（0 未开启） */
    public int vhostHttpsPort() {
        return vhostHttpsPort;
    }

    public void setVhostHttpsPort(int port) {
        this.vhostHttpsPort = port;
    }

    /** HTTPS 统一入口绑定状态 */
    public boolean vhostHttpsBound() {
        return vhostHttpsBound;
    }

    public void setVhostHttpsBound(boolean bound) {
        this.vhostHttpsBound = bound;
    }

    /** 管理台传输加密状态 */
    public boolean webSslEnabled() {
        return webSslEnabled;
    }

    public void setWebSslEnabled(boolean enabled) {
        this.webSslEnabled = enabled;
    }

    /** 管理台绑定的证书域名（空=回退 JKS 演示证书） */
    public String webSslDomain() {
        return webSslDomain;
    }

    public void setWebSslDomain(String domain) {
        this.webSslDomain = domain;
    }
}
