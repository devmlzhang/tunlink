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

package org.tunlink.server.ssl.acme;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.ssl.CertificateStore;
import org.tunlink.server.store.SqliteStore;

import com.google.gson.JsonObject;

/**
 * ACME 自动证书管理：Let's Encrypt（或兼容 ACME v2 服务）证书自动申请与续期。
 *
 * <p>配置存 settings 表（{@link #KEY_EMAIL} / {@link #KEY_DOMAINS} / {@link #KEY_STAGING}），
 * 账号密钥落盘 ~/.tunlink/acme/account.key，签发的证书写入现有证书管道
 * （~/.tunlink/certs/acme/ + certs 表 + {@link CertificateStore#reload()}），
 * 与手工上传证书完全同构。后台每 6 小时检查一次，距过期 30 天内自动续期。
 *
 * <p>http-01 挑战需要公网 80 端口可达（acme.http.port 可改端口，前置代理转发
 * /.well-known/acme-challenge/ 即可）；挑战端口只在申请期间临时占用。
 *
 */
public class AcmeCertificateManager {

    private static final Logger LOG = LoggerFactory.getLogger(AcmeCertificateManager.class);

    public static final String KEY_EMAIL = "acme.email";
    public static final String KEY_DOMAINS = "acme.domains";
    public static final String KEY_STAGING = "acme.staging";
    /** 自定义 ACME 目录地址（兼容 ZeroSSL/Buypass 等 ACME v2 服务，空 = Let's Encrypt） */
    public static final String KEY_DIRECTORY = "acme.directory";
    /** 账号 URL（kid，复用注册结果） */
    static final String KEY_ACCOUNT_URL = "acme.account.url";
    /** 签发证书在 certs 表中的行 id */
    static final String KEY_CERT_ID = "acme.cert.id";

    public static final String DIRECTORY_PRODUCTION =
            "https://acme-v02.api.letsencrypt.org/directory";
    public static final String DIRECTORY_STAGING =
            "https://acme-staging-v02.api.letsencrypt.org/directory";

    /** 距过期不足该天数时自动续期 */
    private static final long RENEW_BEFORE_MILLIS = 30L * 24 * 3600 * 1000;

    /** ACME 证书目录（CERT_DIR 下的 acme 子目录） */
    private static final Path ACME_DIR = CertificateStore.CERT_DIR.resolve("acme");
    private static final Path ACCOUNT_KEY_FILE = Path.of(
            System.getProperty("user.home"), ".tunlink", "acme", "account.key");

    /** 签发状态 */
    public enum State { IDLE, RUNNING, OK, ERROR }

    public record Status(State state, String message, long lastIssueTime, long expiresAt, long certId) {
    }

    private final SqliteStore store;
    private final EventRecorder events;
    private final CertificateStore certs;
    private final int challengePort;

    private final AtomicBoolean issuing = new AtomicBoolean();
    private final ExecutorService issueExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "acme-issue");
        t.setDaemon(true);
        return t;
    });
    private final ScheduledExecutorService renewalExecutor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "acme-renewal");
        t.setDaemon(true);
        return t;
    });

    private volatile Status status = new Status(State.IDLE, "", 0, 0, 0);
    private volatile AcmeChallengeServer challengeServer;

    public AcmeCertificateManager(SqliteStore store, EventRecorder events,
            CertificateStore certs, int challengePort) {
        this.store = store;
        this.events = events;
        this.certs = certs;
        this.challengePort = challengePort;
    }

    /** 启动续期检查（ProxyServerContainer.start() 调用） */
    public void start() {
        renewalExecutor.scheduleWithFixedDelay(this::checkRenewal,
                60_000, 6L * 3600 * 1000, TimeUnit.MILLISECONDS);
        LOG.info("acme certificate manager started");
    }

    // ---------- 配置 ----------

    /** ACME 是否已配置（email + 域名齐备即启用） */
    public boolean enabled() {
        if (store == null) {
            return false;
        }
        Map<String, String> settings = store.getSettings();
        return !settings.getOrDefault(KEY_EMAIL, "").isBlank()
                && !settings.getOrDefault(KEY_DOMAINS, "").isBlank();
    }

    /** 已配置的域名列表（归一化后） */
    public List<String> configuredDomains() {
        if (store == null) {
            return List.of();
        }
        return normalizeDomains(store.getSettings().getOrDefault(KEY_DOMAINS, ""));
    }

    public boolean staging() {
        return store != null && "1".equals(store.getSettings().getOrDefault(KEY_STAGING, ""));
    }

    /** ACME 目录地址：自定义优先（acme.directory），否则按 staging 开关取 Let's Encrypt */
    String directory() {
        if (store != null) {
            String custom = store.getSettings().getOrDefault(KEY_DIRECTORY, "").trim();
            if (!custom.isEmpty()) {
                return custom;
            }
        }
        return staging() ? DIRECTORY_STAGING : DIRECTORY_PRODUCTION;
    }

    /** 保存 ACME 配置（域名自动归一化：去空白/去重/小写） */
    public void saveConfig(String email, String domains, boolean staging) {
        if (store == null) {
            throw new IllegalStateException("存储不可用");
        }
        store.setSetting(KEY_EMAIL, email == null ? "" : email.trim());
        store.setSetting(KEY_DOMAINS, String.join(",", normalizeDomains(domains)));
        store.setSetting(KEY_STAGING, staging ? "1" : "0");
    }

    /** 域名归一化：按逗号/空白拆分、小写、去重、去空 */
    public static List<String> normalizeDomains(String raw) {
        Set<String> result = new LinkedHashSet<>();
        if (raw != null) {
            for (String part : raw.toLowerCase().split("[,;\\s]+")) {
                if (!part.isBlank()) {
                    result.add(part.trim());
                }
            }
        }
        return List.copyOf(result);
    }

    // ---------- 状态 ----------

    public Status status() {
        return status;
    }

    /** 当前是否正在签发 */
    public boolean issuing() {
        return issuing.get();
    }

    /** 当前挑战服务器端口（未运行返回 -1，诊断用） */
    public int runningChallengePort() {
        AcmeChallengeServer server = challengeServer;
        return server == null ? -1 : server.actualPort();
    }

    // ---------- 签发 ----------

    /** 异步触发签发/续期；已在进行中返回 false */
    public boolean issueAsync() {
        if (!enabled()) {
            return false;
        }
        if (!issuing.compareAndSet(false, true)) {
            return false;
        }
        issueExecutor.submit(() -> {
            try {
                issueNow();
            } finally {
                issuing.set(false);
            }
        });
        return true;
    }

    /** 同步签发（测试与异步任务共用） */
    void issueNow() {
        List<String> domains = configuredDomains();
        try {
            if (domains.isEmpty()) {
                throw new IllegalStateException("未配置 ACME 域名");
            }
            String email = store.getSettings().getOrDefault(KEY_EMAIL, "");
            String directory = directory();
            status = new Status(State.RUNNING, "正在申请：" + String.join(", ", domains),
                    status.lastIssueTime(), status.expiresAt(), status.certId());

            AcmeChallengeServer server = new AcmeChallengeServer(challengePort);
            this.challengeServer = server;
            int boundPort = server.start();
            try {
                AcmeClient client = new AcmeClient(directory, loadOrCreateAccountKey());
                client.loadDirectory();
                String kid = store.getSettings().get(KEY_ACCOUNT_URL);
                if (kid == null || kid.isBlank()) {
                    kid = client.registerAccount(email);
                    store.setSetting(KEY_ACCOUNT_URL, kid);
                }

                AcmeClient.AcmeOrder order = client.createOrder(domains);
                for (String authzUrl : order.authorizationUrls()) {
                    completeAuthorization(client, server, authzUrl);
                }

                KeyPair certKey = generateCertKey();
                byte[] csr = Pkcs10Csr.build(certKey, domains.get(0), domains);
                client.finalizeOrder(order.finalizeUrl(), csr);
                JsonObject orderJson = pollUntilValid(client, order.url(), "订单");
                String certUrl = orderJson.has("certificate") ? orderJson.get("certificate").getAsString() : null;
                if (certUrl == null) {
                    throw new IllegalStateException("订单完成但缺少证书下载地址");
                }
                String pemChain = client.downloadCertificate(certUrl);

                X509Certificate leaf = parseLeaf(pemChain);
                long expiresAt = leaf.getNotAfter().getTime();
                saveCert(pemChain, encodePem("PRIVATE KEY", certKey.getPrivate().getEncoded()),
                        domains, expiresAt);
                certs.reload();

                status = new Status(State.OK, "证书有效，" + domains.size() + " 个域名",
                        System.currentTimeMillis(), expiresAt, status.certId());
                events.info(EventRecorder.TYPE_SYSTEM, "",
                        "ACME 证书" + (staging() ? "（测试环境）" : "") + "申请成功："
                                + String.join(", ", domains) + "，有效期至 "
                                + new java.util.Date(expiresAt));
                LOG.info("acme certificate issued: {}, expires at {}", domains, expiresAt);
            } finally {
                server.stop();
            }
        } catch (Exception e) {
            LOG.warn("acme issue failed", e);
            status = new Status(State.ERROR, e.getMessage() == null ? e.toString() : e.getMessage(),
                    status.lastIssueTime(), status.expiresAt(), status.certId());
            events.error(EventRecorder.TYPE_SYSTEM, "", "ACME 证书申请失败：" + e.getMessage());
        }
    }

    /** 完成单个授权：注册 http-01 挑战、触发并轮询到 valid */
    private void completeAuthorization(AcmeClient client, AcmeChallengeServer server, String authzUrl)
            throws Exception {
        JsonObject authz = client.fetchObject(authzUrl);
        String statusText = authz.has("status") ? authz.get("status").getAsString() : "pending";
        if ("valid".equals(statusText)) {
            return;
        }
        JsonObject challenge = findHttp01(authz);
        if (challenge == null) {
            throw new IllegalStateException("授权响应中没有 http-01 挑战：" + authzUrl);
        }
        String token = challenge.get("token").getAsString();
        server.putToken(token, client.keyAuthorization(token));
        client.triggerChallenge(challenge.get("url").getAsString());
        pollUntilValid(client, authzUrl, "授权");
    }

    private JsonObject findHttp01(JsonObject authz) {
        if (authz.getAsJsonArray("challenges") == null) {
            return null;
        }
        for (var e : authz.getAsJsonArray("challenges")) {
            JsonObject c = e.getAsJsonObject();
            if ("http-01".equals(c.get("type").getAsString())) {
                return c;
            }
        }
        return null;
    }

    /** 轮询对象状态到 valid（超时抛异常） */
    private JsonObject pollUntilValid(AcmeClient client, String url, String what) throws Exception {
        for (int i = 0; i < AcmeClient.POLL_ATTEMPTS; i++) {
            JsonObject obj = client.fetchObject(url);
            String s = obj.has("status") ? obj.get("status").getAsString() : "pending";
            if ("valid".equals(s)) {
                return obj;
            }
            if ("invalid".equals(s)) {
                throw new IllegalStateException(what + "校验失败（域名未解析到本服务器，或 80 端口挑战不可达）");
            }
            TimeUnit.MILLISECONDS.sleep(AcmeClient.POLL_INTERVAL_MILLIS);
        }
        throw new IllegalStateException(what + "校验超时（" + AcmeClient.POLL_ATTEMPTS + " 次轮询）");
    }

    // ---------- 续期 ----------

    private void checkRenewal() {
        try {
            if (!enabled() || issuing.get()) {
                return;
            }
            long expiresAt = readStoredExpiry();
            if (expiresAt > 0 && expiresAt - System.currentTimeMillis() > RENEW_BEFORE_MILLIS) {
                return;
            }
            LOG.info("acme certificate renewal triggered (expires at {})", expiresAt);
            issueAsync();
        } catch (Exception e) {
            LOG.warn("acme renewal check failed: {}", e.getMessage());
        }
    }

    /** 已签发证书的过期时间（certs 表 acme 记录的 cert.pem），无记录返回 0 */
    private long readStoredExpiry() {
        long certId = certIdFromSettings();
        if (certId <= 0) {
            return 0;
        }
        for (SqliteStore.CertRow row : store.listCerts()) {
            if (row.id() == certId) {
                try {
                    List<X509Certificate> chain = parseCertificates(
                            Files.readAllBytes(Path.of(row.path()).resolve("cert.pem")));
                    return chain.isEmpty() ? 0 : chain.get(0).getNotAfter().getTime();
                } catch (Exception e) {
                    return 0; // 证书文件缺失 → 重新申请
                }
            }
        }
        return 0;
    }

    // ---------- 密钥与证书落盘 ----------

    /** 账号密钥：~/.tunlink/acme/account.key（PKCS8 + X509 两段 Base64） */
    private KeyPair loadOrCreateAccountKey() throws Exception {
        if (Files.exists(ACCOUNT_KEY_FILE)) {
            try {
                String pem = Files.readString(ACCOUNT_KEY_FILE, StandardCharsets.UTF_8);
                byte[] pkcs8 = decodePemBlock(pem, "PRIVATE KEY");
                byte[] x509 = decodePemBlock(pem, "PUBLIC KEY");
                KeyFactory factory = KeyFactory.getInstance("EC");
                PrivateKey key = factory.generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
                PublicKey publicKey = factory.generatePublic(new X509EncodedKeySpec(x509));
                return new KeyPair(publicKey, key);
            } catch (Exception e) {
                LOG.warn("account key reload failed, regenerate: {}", e.getMessage());
            }
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair keyPair = generator.generateKeyPair();
        Files.createDirectories(ACCOUNT_KEY_FILE.getParent());
        String pem = encodePem("PRIVATE KEY", keyPair.getPrivate().getEncoded())
                + encodePem("PUBLIC KEY", keyPair.getPublic().getEncoded());
        Files.writeString(ACCOUNT_KEY_FILE, pem, StandardCharsets.UTF_8);
        return keyPair;
    }

    /** 签发证书密钥（每次签发新生成 EC P-256） */
    private KeyPair generateCertKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        return generator.generateKeyPair();
    }

    /**
     * 证书落盘 + certs 表 upsert：写入 ~/.tunlink/certs/acme/，已有 ACME 记录则原地
     * 更新域名（保持 id 不变），否则新增记录。
     */
    private void saveCert(String certPem, String keyPem, List<String> domains, long expiresAt)
            throws Exception {
        Files.createDirectories(ACME_DIR);
        Files.writeString(ACME_DIR.resolve("cert.pem"), certPem, StandardCharsets.UTF_8);
        Files.writeString(ACME_DIR.resolve("key.pem"), keyPem, StandardCharsets.UTF_8);

        String primary = domains.get(0);
        String joined = String.join(",", domains);
        long certId = certIdFromSettings();
        boolean rowExists = certId > 0 && store.listCerts().stream().anyMatch(c -> c.id() == certId);
        if (rowExists) {
            store.updateCertDomains(certId, primary, joined);
        } else {
            long newId = store.insertCert(primary, joined, CertificateStore.TYPE_PEM,
                    ACME_DIR.toString(), "", "");
            if (newId < 0) {
                throw new IllegalStateException("ACME 证书记录写入失败");
            }
            store.setSetting(KEY_CERT_ID, String.valueOf(newId));
            status = new Status(status.state(), status.message(), status.lastIssueTime(),
                    status.expiresAt(), newId);
        }
        status = new Status(status.state(), status.message(), status.lastIssueTime(),
                expiresAt, certIdFromSettings());
    }

    private long certIdFromSettings() {
        if (store == null) {
            return 0;
        }
        try {
            return Long.parseLong(store.getSettings().getOrDefault(KEY_CERT_ID, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    // ---------- 解析工具 ----------

    private static X509Certificate parseLeaf(String pem) throws Exception {
        List<X509Certificate> chain = parseCertificates(pem.getBytes(StandardCharsets.UTF_8));
        if (chain.isEmpty()) {
            throw new IllegalStateException("签发的证书链为空");
        }
        return chain.get(0);
    }

    private static List<X509Certificate> parseCertificates(byte[] pem) throws Exception {
        List<X509Certificate> result = new ArrayList<>();
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        for (java.security.cert.Certificate cert : factory.generateCertificates(
                new ByteArrayInputStream(pem))) {
            result.add((X509Certificate) cert);
        }
        return result;
    }

    private static String encodePem(String type, byte[] der) {
        Base64.Encoder encoder = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
        return "-----BEGIN " + type + "-----\n" + encoder.encodeToString(der)
                + "\n-----END " + type + "-----\n";
    }

    private static byte[] decodePemBlock(String pem, String type) {
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int start = pem.indexOf(begin);
        int stop = pem.indexOf(end);
        if (start < 0 || stop < 0 || stop <= start) {
            throw new IllegalStateException("PEM 缺少 " + type + " 块");
        }
        return Base64.getMimeDecoder().decode(pem.substring(start + begin.length(), stop));
    }
}
