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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.tunlink.server.AppContext;
import org.tunlink.server.config.ClientDef;
import org.tunlink.server.config.MappingDef;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.store.SqliteStore;
import org.tunlink.server.web.LoginGuard;

/**
 * 一键诊断：对配置、端口、客户端、健康、证书、安全做例行体检，输出问题报告。
 *
 * <p>检查项：端口绑定冲突、客户端离线、后端不可达、配置错误（lan/host/端口段/重复域名）、
 * 白名单格式、证书加载失败、默认密码、HTTPS 端口未开启、近期错误事件。
 *
 */
public class DiagnosticService {

    private DiagnosticService() {
    }

    /**
     * 运行全部检查。
     * @param loginGuard 登录防爆破（默认密码检查用）
     * @return [{level: error|warn|info, item: 检查项, message: 描述}]
     */
    public static List<Map<String, Object>> run(LoginGuard loginGuard) {
        List<Map<String, Object>> report = new ArrayList<>();
        AppContext app = AppContext.get();
        ProxyConfig config = ProxyConfig.getInstance();

        // 1. 端口绑定冲突
        List<Integer> wanted = new ArrayList<>(config.getUserPorts());
        List<Integer> bound = new ArrayList<>(app.boundUserPorts());
        List<Integer> unbound = new ArrayList<>(wanted);
        unbound.removeAll(bound);
        for (Integer port : unbound) {
            report.add(item("error", "端口绑定", "公网端口 " + port
                    + " 绑定失败（可能被其他程序占用），对应映射暂不可用；请释放端口或修改映射后保存"));
        }

        // 2. 客户端离线 / 健康失败 / 配置问题
        java.util.Set<String> hostSeen = new java.util.HashSet<>();
        for (ClientDef client : config.getClients()) {
            boolean online = app.channels().getCmdChannel(client.clientKey()) != null;
            if (!online) {
                report.add(item("warn", "客户端", "客户端 " + client.clientKey() + " 离线，其映射全部不可用"));
            }
            for (MappingDef m : client.proxyMappings()) {
                String label = m.name() == null || m.name().isEmpty()
                        ? client.clientKey() + " 的映射" : m.name();
                // 健康状态
                if (online && m.inetPort() != null) {
                    String[] health = healthOf(m);
                    if ("fail".equals(health[0])) {
                        report.add(item("error", "后端健康", "端口 " + m.inetPort() + " 后端不可达："
                                + (health[1] == null ? "连接内网服务失败" : health[1])
                                + "，请确认内网服务 " + m.lan() + " 正在运行"));
                    }
                }
                // 配置合法性
                if (m.lan() == null || m.lan().trim().isEmpty()) {
                    report.add(item("error", "配置", label + " 的内网目标为空，无法转发"));
                }
                if (!"http".equals(m.typeOrDefault()) && m.inetPort() != null
                        && m.portTo() != null && m.portTo() < m.inetPort()) {
                    report.add(item("error", "配置", label + " 的端口段非法（结束端口小于起始端口）"));
                }
                if ("http".equals(m.typeOrDefault()) && (m.host() == null || m.host().trim().isEmpty())) {
                    report.add(item("error", "配置", label + " 为 http 域名映射但未填写域名"));
                }
                if (m.host() != null && !m.host().isEmpty()
                        && !hostSeen.add(m.host().trim().toLowerCase())) {
                    report.add(item("error", "配置", "域名 " + m.host() + " 被多个映射重复使用，只有第一个生效"));
                }
                // 白名单格式
                if (m.allowIps() != null && !m.allowIps().isEmpty()) {
                    for (String token : m.allowIps().split(",")) {
                        String t = token.trim();
                        if (t.isEmpty()) {
                            continue;
                        }
                        if (!t.matches("(\\d{1,3}\\.){1,3}\\*|(\\d{1,3}\\.){3}\\d{1,3}(/\\d{1,2})?")) {
                            report.add(item("warn", "白名单", label + " 的白名单项 \"" + t
                                    + "\" 格式可疑（支持完整 IP、CIDR 或 10.* 前缀通配）"));
                        }
                    }
                }
            }
        }

        // 3. 证书加载失败
        SqliteStore store = app.store();
        if (store != null) {
            for (SqliteStore.CertRow cert : store.listCerts()) {
                if (cert.enabled() && !app.certs().isLoaded(cert.id())) {
                    report.add(item("warn", "HTTPS 证书", "证书 " + cert.domain()
                            + " 已启用但加载失败（文件缺失或格式错误），SNI 将无法匹配该域名"));
                }
            }
        }

        // 4. 默认密码
        if ("admin".equals(loginGuard.currentPassword())) {
            report.add(item("warn", "安全", "管理密码仍为默认值 admin，公网部署强烈建议在「安全设置」中修改"));
        }

        // 5. HTTPS 统一入口状态
        boolean domainsExist = !hostSeen.isEmpty() || !config.getHosts().isEmpty();
        boolean httpsEnabled = httpsEnabled();
        if (domainsExist && !httpsEnabled) {
            report.add(item("info", "HTTPS", "存在域名映射，但 vhost.https.port 未开启（0 为关闭），域名仅支持 HTTP 访问；"
                    + "开启后可仅用 443 端口承载全部 HTTPS 域名（SNI 分流统一入口）"));
        }
        if (httpsEnabled && !app.vhostHttpsBound()) {
            report.add(item("error", "HTTPS", "HTTPS 统一入口绑定失败（端口 " + app.vhostHttpsPort()
                    + " 可能被 nginx 等其他程序占用），HTTPS 域名映射暂不可用；请释放端口或将该程序改为前置分流"));
        }
        if (httpsEnabled && app.vhostHttpsBound()) {
            long enabledCerts = store == null ? 0 : store.listCerts().stream().filter(SqliteStore.CertRow::enabled).count();
            long loadedCerts = store == null ? 0 : store.listCerts().stream()
                    .filter(c -> c.enabled() && app.certs().isLoaded(c.id())).count();
            if (enabledCerts == 0) {
                report.add(item("warn", "HTTPS", "统一入口已开启但尚未上传任何证书，所有 HTTPS 握手都会失败；"
                        + "请到「HTTPS 证书」页上传证书"));
            } else if (loadedCerts < enabledCerts) {
                report.add(item("warn", "HTTPS", "部分证书加载失败（" + loadedCerts + "/" + enabledCerts
                        + " 加载成功），对应域名的 HTTPS 握手将失败"));
            }
        }

        // 7. 管理台传输加密
        if (!app.webSslEnabled()) {
            report.add(item("info", "管理台安全", "管理台当前为 HTTP，登录密码明文传输；公网部署建议在 config.properties 中"
                    + "设置 web.ssl.enable=true 开启管理台 HTTPS"));
        } else if (app.webSslDomain().isEmpty()) {
            report.add(item("warn", "管理台安全", "管理台 HTTPS 已开启但未配置 web.ssl.domain，正在使用演示证书 tunlink.jks，"
                    + "浏览器会提示证书不受信任；请配置管理域名并上传对应证书"));
        }

        // 8. 近期错误事件
        List<EventRecorder.Event> recent = app.events().list(100, "error", "");
        long hourAgo = System.currentTimeMillis() - 3600_000L;
        long recentErrors = recent.stream().filter(e -> e.time() > hourAgo).count();
        if (recentErrors > 0) {
            report.add(item("warn", "事件", "最近 1 小时有 " + recentErrors
                    + " 条错误事件，详见事件日志页"));
        }

        if (report.isEmpty()) {
            report.add(item("info", "总体", "一切正常：全部端口绑定成功，客户端在线，后端健康，未发现配置问题"));
        }
        return report;
    }

    private static boolean httpsEnabled() {
        return AppContext.get().vhostHttpsPort() > 0;
    }

    private static String[] healthOf(MappingDef m) {
        if (!m.enabledOrTrue()) {
            return new String[] {"off", null};
        }
        long okAt = 0;
        long failAt = 0;
        String error = null;
        for (int i = 0; i < m.rangeSize(); i++) {
            BackendHealth.State st = AppContext.get().backendHealth().get(m.inetPort() + i);
            okAt = Math.max(okAt, st.okAt());
            if (st.failAt() > failAt) {
                failAt = st.failAt();
                error = st.error();
            }
        }
        if (failAt > okAt) {
            return new String[] {"fail", error};
        }
        return new String[] {"ok", null};
    }

    private static Map<String, Object> item(String level, String item, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("level", level);
        m.put("item", item);
        m.put("message", message);
        return m;
    }
}
