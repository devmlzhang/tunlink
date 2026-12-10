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

package org.tunlink.server.ssl;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.store.SqliteStore;

import io.netty.handler.ssl.ClientAuth;
import io.netty.handler.ssl.JdkSslContext;
import io.netty.handler.ssl.SslContext;

/**
 * HTTPS 证书管理：支持 PEM（证书链 + PKCS8 私钥）、JKS、P12 三种格式，
 * 域名支持精确与通配符（*.example.com）匹配，SNI 动态路由。
 *
 * <p>证书文件落盘 ~/.tunlink/certs/&lt;id&gt;/，元数据存 SQLite certs 表；
 * 上传/删除/启停后调用 {@link #reload()} 重建 SSL 上下文映射。
 *
 */
public class CertificateStore {

    private static final Logger LOG = LoggerFactory.getLogger(CertificateStore.class);

    /** 证书类型 */
    public static final String TYPE_PEM = "pem";
    public static final String TYPE_JKS = "jks";
    public static final String TYPE_P12 = "p12";

    public static final Path CERT_DIR = Path.of(
            System.getProperty("user.home"), ".tunlink", "certs");

    private static final Pattern PEM_BLOCK = Pattern.compile(
            "-----BEGIN ([A-Z ]+)-----([A-Za-z0-9+/=\\s]+)-----END \\1-----");

    /** 已加载证书：按配置顺序，精确匹配优先于通配符 */
    private volatile List<CertEntry> entries = List.of();

    private final SqliteStore store;
    private final EventRecorder events;

    public CertificateStore(SqliteStore store, EventRecorder events) {
        this.store = store;
        this.events = events;
    }

    /** 单张证书的运行时形态 */
    private record CertEntry(long id, String domain, String domains, SSLContext context) {
    }

    /** 启动时加载全部启用证书 */
    public void load() {
        reload();
    }

    /**
     * 重建证书映射（上传/删除/启停后调用）。
     */
    public synchronized void reload() {
        if (store == null) {
            return;
        }
        List<CertEntry> list = new ArrayList<>();
        for (SqliteStore.CertRow row : store.listCerts()) {
            if (!row.enabled()) {
                continue;
            }
            try {
                SSLContext context = buildContext(row);
                if (context != null) {
                    list.add(new CertEntry(row.id(), row.domain(), row.domains(), context));
                    LOG.info("certificate loaded, id {}, domain {}", row.id(), row.domain());
                }
            } catch (Exception e) {
                LOG.warn("certificate load failed, id {}, {}: {}", row.id(), row.domain(), e.getMessage());
            }
        }
        entries = List.copyOf(list);
    }

    /**
     * SNI 路由：按证书登记域名匹配（精确优先，其次通配符 *.suffix）。
     * @return 匹配的 SSLContext，无匹配返回 null
     */
    public SSLContext lookup(String hostname) {
        if (hostname == null || hostname.isEmpty()) {
            return null;
        }
        String host = hostname.trim().toLowerCase();
        List<CertEntry> list = entries;
        SSLContext wildcard = null;
        for (CertEntry entry : list) {
            for (String domain : entry.domains().split(",")) {
                domain = domain.trim().toLowerCase();
                if (domain.isEmpty()) {
                    continue;
                }
                if (domain.equals(host)) {
                    return entry.context();
                }
                if (wildcard == null && domain.startsWith("*.")
                        && host.endsWith(domain.substring(1))
                        && host.indexOf('.', 0) >= 0) {
                    wildcard = entry.context();
                }
            }
        }
        return wildcard;
    }

    /** 证书 id 是否已成功加载（诊断页判断用） */
    public boolean isLoaded(long certId) {
        for (CertEntry entry : entries) {
            if (entry.id() == certId) {
                return true;
            }
        }
        return false;
    }

    /**
     * Netty SNI 路由入口：把匹配到的 javax SSLContext 包装为 Netty SslContext。
     */
    public SslContext lookupNetty(String hostname) {
        SSLContext context = lookup(hostname);
        if (context == null) {
            LOG.warn("no certificate matched for https host {}", hostname);
            events.warn(EventRecorder.TYPE_SECURITY, "",
                    "HTTPS 握手失败：域名 " + hostname + " 无匹配证书");
            return null;
        }
        return new JdkSslContext(context, false, ClientAuth.NONE);
    }

    /**
     * 根据证书内容解析可绑定的域名集合（CN + SAN）。
     * @return 域名列表，解析失败返回空列表
     */
    public List<String> detectDomains(String type, byte[] certOrStore,
            String password, String alias) throws Exception {
        X509Certificate cert = parseMainCertificate(type, certOrStore, password, alias);
        if (cert == null) {
            return List.of();
        }
        List<String> domains = new ArrayList<>();
        // SAN 优先
        Collection<List<?>> sans = cert.getSubjectAlternativeNames();
        if (sans != null) {
            for (List<?> san : sans) {
                if (san.size() >= 2 && san.get(0) instanceof Integer t && t == 2
                        && san.get(1) instanceof String dns) {
                    domains.add(dns.toLowerCase());
                }
            }
        }
        // CN 兜底（SAN 缺失时）
        String cn = cnOf(cert.getSubjectX500Principal().getName());
        if (cn != null && domains.isEmpty()) {
            domains.add(cn.toLowerCase());
        }
        return domains.stream().distinct().toList();
    }

    private static String cnOf(String principal) {
        if (principal == null) {
            return null;
        }
        for (String part : principal.split(",")) {
            String[] kv = part.split("=", 2);
            if (kv.length == 2 && kv[0].trim().equalsIgnoreCase("CN")) {
                return kv[1].trim();
            }
        }
        return null;
    }

    /** 解析证书主文件中的第一张 X509 证书（用于域名识别） */
    private static X509Certificate parseMainCertificate(String type, byte[] content,
            String password, String alias) throws Exception {
        switch (type) {
            case TYPE_PEM -> {
                return parsePemCertificates(content).stream().findFirst().orElse(null);
            }
            case TYPE_JKS, TYPE_P12 -> {
                KeyStore ks = loadStore(type, content, password, alias);
                String a = alias != null && ks.containsAlias(alias) ? alias : firstKeyAlias(ks);
                if (a == null) {
                    return null;
                }
                Certificate[] chain = ks.getCertificateChain(a);
                if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate x) {
                    return x;
                }
                Certificate c = ks.getCertificate(a);
                return c instanceof X509Certificate x ? x : null;
            }
            default -> {
                return null;
            }
        }
    }

    /** 构建单张证书的 SSLContext */
    private static SSLContext buildContext(SqliteStore.CertRow row) throws Exception {
        Path base = Path.of(row.path());
        KeyManagerFactory kmf;
        switch (row.type()) {
            case TYPE_PEM -> {
                byte[] certPem = Files.readAllBytes(base.resolve("cert.pem"));
                byte[] keyPem = Files.readAllBytes(base.resolve("key.pem"));
                List<X509Certificate> chain = parsePemCertificates(certPem);
                PrivateKey key = parsePemPrivateKey(keyPem);
                if (chain.isEmpty() || key == null) {
                    throw new IllegalStateException("PEM 证书或私钥解析为空");
                }
                KeyStore ks = KeyStore.getInstance("PKCS12");
                ks.load(null, null);
                ks.setKeyEntry("tunlink", key, null, chain.toArray(new Certificate[0]));
                kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(ks, null);
            }
            case TYPE_JKS, TYPE_P12 -> {
                byte[] storeBytes = Files.readAllBytes(base.resolve(
                        TYPE_JKS.equals(row.type()) ? "store.jks" : "store.p12"));
                char[] pass = row.password() == null ? new char[0] : row.password().toCharArray();
                KeyStore ks = loadStore(row.type(), storeBytes, row.password(), row.alias());
                String alias = row.alias() != null && ks.containsAlias(row.alias())
                        ? row.alias() : firstKeyAlias(ks);
                if (alias == null) {
                    throw new IllegalStateException("证书库中无私钥条目");
                }
                kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                kmf.init(ks, pass);
            }
            default -> throw new IllegalStateException("未知证书类型 " + row.type());
        }
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        return context;
    }

    private static KeyStore loadStore(String type, byte[] content,
            String password, String alias) throws Exception {
        KeyStore ks = KeyStore.getInstance(TYPE_JKS.equals(type) ? "JKS" : "PKCS12");
        try (InputStream in = new ByteArrayInputStream(content)) {
            ks.load(in, password == null ? new char[0] : password.toCharArray());
        }
        return ks;
    }

    private static String firstKeyAlias(KeyStore ks) throws Exception {
        for (String a : Collections.list(ks.aliases())) {
            if (ks.isKeyEntry(a)) {
                return a;
            }
        }
        return null;
    }

    /** 从 PEM 提取全部证书 */
    private static List<X509Certificate> parsePemCertificates(byte[] pem) throws Exception {
        List<X509Certificate> result = new ArrayList<>();
        String text = new String(pem, StandardCharsets.UTF_8);
        Matcher matcher = PEM_BLOCK.matcher(text);
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        while (matcher.find()) {
            if (matcher.group(1).contains("CERTIFICATE")) {
                byte[] der = Base64.getMimeDecoder().decode(matcher.group(2));
                result.add((X509Certificate) factory.generateCertificate(
                        new ByteArrayInputStream(der)));
            }
        }
        return result;
    }

    /** 从 PEM 提取私钥（PKCS8 "BEGIN PRIVATE KEY"，兼容 RSA/EC/DSA） */
    private static PrivateKey parsePemPrivateKey(byte[] pem) throws Exception {
        String text = new String(pem, StandardCharsets.UTF_8);
        Matcher matcher = PEM_BLOCK.matcher(text);
        while (matcher.find()) {
            String header = matcher.group(1);
            if ("PRIVATE KEY".equals(header)) {
                byte[] der = Base64.getMimeDecoder().decode(matcher.group(2));
                PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
                for (String algorithm : new String[] {"RSA", "EC", "DSA"}) {
                    try {
                        return KeyFactory.getInstance(algorithm).generatePrivate(spec);
                    } catch (Exception ignore) {
                        // 尝试下一种算法
                    }
                }
                throw new IllegalStateException("私钥算法不支持（仅支持 RSA/EC/DSA PKCS8）");
            }
        }
        return null;
    }
}
