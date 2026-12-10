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

package org.tunlink.server.web.controller;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.tunlink.common.Json;
import org.tunlink.server.AppContext;
import org.tunlink.server.config.ProxyConfig;
import org.tunlink.server.metrics.AuditRecorder;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.ssl.CertificateStore;
import org.tunlink.server.store.SqliteStore;
import org.tunlink.server.web.ApiRequests;
import org.tunlink.server.web.ApiResponse;
import org.tunlink.server.web.RouteRegistry;

import com.google.gson.reflect.TypeToken;

import io.netty.handler.codec.http.FullHttpRequest;

/**
 * HTTPS 证书管理 controller：证书列表/上传/删除/启停与单端口 443 统一入口状态。
 *
 * <p>路由：/certs/list、/certs/upload、/certs/delete、/certs/toggle、/entry/status。
 *
 */
public class CertController {

    private final AppContext app;

    public CertController(AppContext app) {
        this.app = app;
    }

    /** 注册本领域路由 */
    public void register(RouteRegistry registry) {
        // HTTPS 证书管理
        registry.register("/certs/list", this::handleCertsList);
        registry.register("/certs/upload", this::handleCertUpload);
        registry.register("/certs/delete", this::handleCertDelete);
        registry.register("/certs/toggle", this::handleCertToggle);
        // 单端口 443 统一入口状态（HTTP/HTTPS vhost 端口、绑定状态、域名与证书概况）
        registry.register("/entry/status", this::handleEntryStatus);
    }

    /** 证书列表 */
    private ApiResponse handleCertsList(FullHttpRequest request) {
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.okData(List.of());
        }
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (SqliteStore.CertRow row : store.listCerts()) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("id", row.id());
            m.put("domain", row.domain());
            m.put("domains", row.domains());
            m.put("type", row.type());
            m.put("enabled", row.enabled());
            m.put("time", row.time());
            result.add(m);
        }
        return ApiResponse.okData(result);
    }

    /**
     * 上传证书：pem 传 certContent/keyContent（PEM 文本）；jks/p12 传 storeContent（base64）+ password/alias。
     * domain 可空（自动从证书 CN+SAN 识别，支持通配符）。
     */
    private ApiResponse handleCertUpload(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null) {
            return ApiResponse.invalidParams("参数为空");
        }
        String type = (String) params.get("type");
        if (!CertificateStore.TYPE_PEM.equals(type) && !CertificateStore.TYPE_JKS.equals(type)
                && !CertificateStore.TYPE_P12.equals(type)) {
            return ApiResponse.invalidParams("证书类型仅支持 pem / jks / p12");
        }
        byte[] certBytes = null;
        byte[] keyBytes = null;
        byte[] storeBytes = null;
        try {
            if (CertificateStore.TYPE_PEM.equals(type)) {
                String certContent = (String) params.get("certContent");
                String keyContent = (String) params.get("keyContent");
                if (isBlank(certContent) || isBlank(keyContent)) {
                    return ApiResponse.invalidParams("PEM 需要证书链与私钥两部分内容");
                }
                certBytes = certContent.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                keyBytes = keyContent.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            } else {
                String storeContent = (String) params.get("storeContent");
                if (isBlank(storeContent)) {
                    return ApiResponse.invalidParams(type + " 需要证书库内容");
                }
                storeBytes = java.util.Base64.getMimeDecoder().decode(storeContent);
            }
        } catch (IllegalArgumentException e) {
            return ApiResponse.invalidParams("内容不是合法的 base64");
        }

        String password = params.get("password") instanceof String s ? s : "";
        String alias = params.get("alias") instanceof String s ? s : "";
        String domain = params.get("domain") instanceof String s ? s.trim() : "";

        // 校验并识别域名
        List<String> detected;
        try {
            detected = app.certs().detectDomains(type,
                    certBytes != null ? certBytes : storeBytes, password, alias);
        } catch (Exception e) {
            return ApiResponse.invalidParams("证书解析失败: " + e.getMessage());
        }
        String primary = domain.isEmpty()
                ? (detected.isEmpty() ? "" : detected.get(0))
                : domain;
        if (primary.isEmpty()) {
            return ApiResponse.invalidParams("无法识别证书域名，请手动指定 domain");
        }
        List<String> domains = new java.util.ArrayList<>(detected);
        if (!domains.contains(primary.toLowerCase())) {
            domains.add(0, primary.toLowerCase());
        }

        // 落盘
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.systemError("存储不可用");
        }
        Path dir = CertificateStore.CERT_DIR.resolve("cert-" + System.currentTimeMillis());
        try {
            java.nio.file.Files.createDirectories(dir);
            if (CertificateStore.TYPE_PEM.equals(type)) {
                java.nio.file.Files.write(dir.resolve("cert.pem"), certBytes);
                java.nio.file.Files.write(dir.resolve("key.pem"), keyBytes);
            } else {
                java.nio.file.Files.write(dir.resolve(
                        CertificateStore.TYPE_JKS.equals(type) ? "store.jks" : "store.p12"), storeBytes);
            }
        } catch (Exception e) {
            return ApiResponse.systemError("证书保存失败: " + e.getMessage());
        }

        long id = store.insertCert(primary.toLowerCase(), String.join(",", domains), type,
                dir.toString(), password, alias);
        if (id < 0) {
            return ApiResponse.systemError("证书记录保存失败");
        }
        app.certs().reload();
        app.events().info(EventRecorder.TYPE_SYSTEM, "",
                "证书上传成功：" + primary + "（类型 " + type + "，覆盖域名 " + String.join(", ", domains) + "）");
        app.audit().record("op.cert", "admin", ApiRequests.currentIp(), primary.toLowerCase(),
                "证书上传（类型 " + type + "，覆盖域名 " + String.join(", ", domains) + "）",
                AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okData(java.util.Map.of("id", id, "domains", domains));
    }

    /** 删除证书：body {"id":N} */
    private ApiResponse handleCertDelete(FullHttpRequest request) {
        Long id = ApiRequests.parseLongParam(request);
        if (id == null) {
            return ApiResponse.invalidParams("缺少 id");
        }
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.systemError("存储不可用");
        }
        SqliteStore.CertRow row = store.listCerts().stream()
                .filter(c -> c.id() == id).findFirst().orElse(null);
        store.deleteCert(id);
        if (row != null) {
            deleteRecursively(Path.of(row.path()));
        }
        app.certs().reload();
        if (row != null) {
            app.events().info(EventRecorder.TYPE_SYSTEM, "", "证书删除：" + row.domain());
            app.audit().record("op.cert", "admin", ApiRequests.currentIp(), row.domain(),
                    "证书删除（#" + row.id() + "）", AuditRecorder.RESULT_ACCEPT);
        }
        return ApiResponse.okMessage("success");
    }

    /** 证书启停：body {"id":N,"enabled":true|false} */
    private ApiResponse handleCertToggle(FullHttpRequest request) {
        Map<String, Object> params = Json.fromJson(ApiRequests.body(request),
                new TypeToken<Map<String, Object>>() { }.getType());
        if (params == null || !(params.get("id") instanceof Number n)) {
            return ApiResponse.invalidParams("缺少 id");
        }
        boolean enabled = Boolean.TRUE.equals(params.get("enabled"));
        SqliteStore store = app.store();
        if (store == null) {
            return ApiResponse.systemError("存储不可用");
        }
        store.setCertEnabled(n.longValue(), enabled);
        app.certs().reload();
        app.audit().record("op.cert", "admin", ApiRequests.currentIp(), "cert#" + n.longValue(),
                enabled ? "证书启用" : "证书停用", AuditRecorder.RESULT_ACCEPT);
        return ApiResponse.okMessage("success");
    }

    /**
     * 单端口 443 统一入口状态：HTTP/HTTPS vhost 端口、HTTPS 绑定状态、
     * 启用域名列表与证书加载概况（证书页顶部状态卡片用）。
     */
    private ApiResponse handleEntryStatus(FullHttpRequest request) {
        org.tunlink.common.AppProperties props = org.tunlink.common.AppProperties.getInstance();
        int httpsPort = app.vhostHttpsPort();
        SqliteStore store = app.store();
        long certTotal = store == null ? 0 : store.listCerts().size();
        long certEnabled = store == null ? 0
                : store.listCerts().stream().filter(SqliteStore.CertRow::enabled).count();
        long certLoaded = store == null ? 0 : store.listCerts().stream()
                .filter(c -> c.enabled() && app.certs().isLoaded(c.id())).count();
        ProxyConfig config = app.config();
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("httpPort", props.getIntValue("vhost.http.port", 8080));
        m.put("httpsPort", httpsPort);
        m.put("httpsBound", app.vhostHttpsBound());
        m.put("domains", List.copyOf(config.getHosts()));
        m.put("certTotal", certTotal);
        m.put("certEnabled", certEnabled);
        m.put("certLoaded", certLoaded);
        m.put("webSslEnabled", app.webSslEnabled());
        m.put("webSslDomain", app.webSslDomain());
        return ApiResponse.okData(m);
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private void deleteRecursively(Path path) {
        if (!java.nio.file.Files.exists(path)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = java.nio.file.Files.walk(path)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try {
                    java.nio.file.Files.delete(p);
                } catch (Exception ignore) {
                    // 清理失败不影响主流程
                }
            });
        } catch (Exception ignore) {
            // 清理失败不影响主流程
        }
    }
}
