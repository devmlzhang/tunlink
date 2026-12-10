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

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.tunlink.server.metrics.AlarmNotifier;
import org.tunlink.server.metrics.EventRecorder;
import org.tunlink.server.ssl.CertificateStore;
import org.tunlink.server.store.SqliteStore;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * ACME 全流程集成测试：内嵌一个最小假 ACME CA（目录/nonce/JWS 校验/http-01
 * 挑战验证/finalize 签发），验证 {@link AcmeCertificateManager} 从配置到证书
 * 落盘、certs 表登记与 SNI 生效的完整链路。
 *
 * <p>假 CA 对 CSR 真实解析（提取 SPKI）并真实签名出 X509 证书，
 * JWS 使用 ES256 逐请求验签 + nonce 校验，http-01 挑战回源 GET 挑战服务器
 * 比对 key authorization——与 Let's Encrypt 的核心交互逐字节对齐。
 *
 */
class AcmeCertificateManagerTest {

    private static final String PRIMARY_DOMAIN = "it1.example.com";
    private static final String SECOND_DOMAIN = "it2.example.com";
    private static final String CHALLENGE_TOKEN = "tok-it-1";

    private static Path fakeHome;
    private static SqliteStore store;
    private static CertificateStore certs;
    private static AcmeCertificateManager manager;
    private static FakeAcmeCa fakeCa;

    @BeforeAll
    static void setup() throws Exception {
        // user.home 隔离必须在 SqliteStore/CertificateStore 类加载前（静态常量固化路径）
        fakeHome = Files.createTempDirectory("acme-test-");
        System.setProperty("user.home", fakeHome.toString());
        store = new SqliteStore();
        AlarmNotifier alarms = new AlarmNotifier(store);
        EventRecorder events = new EventRecorder(store, alarms);
        alarms.init(events);
        certs = new CertificateStore(store, events);
        manager = new AcmeCertificateManager(store, events, certs, 0);
        fakeCa = new FakeAcmeCa(() -> manager.runningChallengePort());
        fakeCa.start();
        store.setSetting(AcmeCertificateManager.KEY_DIRECTORY, fakeCa.directoryUrl());
        manager.saveConfig("it@example.com", PRIMARY_DOMAIN + ", " + SECOND_DOMAIN.toUpperCase(), true);
    }

    @AfterAll
    static void tearDown() {
        fakeCa.stop();
    }

    @Test
    @DisplayName("域名归一化：大小写/分隔符/去重")
    void normalizeDomains() {
        assertThat(AcmeCertificateManager.normalizeDomains(" A.com, b.COM;;c.com  a.com"))
                .containsExactly("a.com", "b.com", "c.com");
        assertThat(AcmeCertificateManager.normalizeDomains("")).isEmpty();
        assertThat(AcmeCertificateManager.normalizeDomains(null)).isEmpty();
    }

    @Test
    @DisplayName("enabled 状态跟随配置")
    void enabledFollowsConfig() {
        assertThat(manager.enabled()).isTrue();
        store.setSetting(AcmeCertificateManager.KEY_DOMAINS, "");
        assertThat(manager.enabled()).isFalse();
        // 恢复双域名配置，避免污染全流程用例
        store.setSetting(AcmeCertificateManager.KEY_DOMAINS, PRIMARY_DOMAIN + "," + SECOND_DOMAIN);
        assertThat(manager.enabled()).isTrue();
    }

    @Test
    @DisplayName("全流程：JWS 验签注册 → newOrder → http-01 挑战回源校验 → finalize → 证书落盘与 SNI 生效")
    void fullIssuanceFlow() throws Exception {
        manager.issueNow();

        assertThat(manager.status().state())
                .as("签发状态 %s（message=%s）", manager.status().state(), manager.status().message())
                .isEqualTo(AcmeCertificateManager.State.OK);

        // 证书记录入库（域名归一化小写）
        List<SqliteStore.CertRow> rows = store.listCerts();
        assertThat(rows).hasSize(1);
        SqliteStore.CertRow row = rows.get(0);
        assertThat(row.domain()).isEqualTo(PRIMARY_DOMAIN);
        assertThat(row.domains()).isEqualTo(PRIMARY_DOMAIN + "," + SECOND_DOMAIN);
        assertThat(row.type()).isEqualTo(CertificateStore.TYPE_PEM);
        assertThat(row.enabled()).isTrue();

        // 证书文件与有效期
        Path dir = Path.of(row.path());
        List<X509Certificate> chain = CertificateFactory.getInstance("X.509").generateCertificates(
                new ByteArrayInputStream(Files.readAllBytes(dir.resolve("cert.pem"))))
                .stream().map(c -> (X509Certificate) c).toList();
        assertThat(chain).isNotEmpty();
        X509Certificate leaf = chain.get(0);
        assertThat(leaf.getNotAfter().getTime()).isGreaterThan(System.currentTimeMillis());
        assertThat(manager.status().expiresAt()).isEqualTo(leaf.getNotAfter().getTime());

        // SAN 覆盖全部申请域名（假 CA 从 CSR 真实解析而来）
        List<String> sans = leaf.getSubjectAlternativeNames().stream()
                .filter(s -> s.get(0) instanceof Integer t && t == 2)
                .map(s -> (String) s.get(1)).toList();
        assertThat(sans).containsExactlyInAnyOrder(PRIMARY_DOMAIN, SECOND_DOMAIN);

        // SNI 路由生效
        assertThat(certs.lookup(PRIMARY_DOMAIN)).isNotNull();
        assertThat(certs.lookup(SECOND_DOMAIN)).isNotNull();
        assertThat(certs.lookup("unknown.example.com")).as("无匹配证书域名返回 null").isNull();

        // ACME 交互断言：账号注册、JWS 全程验签、挑战回源比对通过、订单轮询发生
        assertThat(fakeCa.accountRegistered).isTrue();
        assertThat(fakeCa.jwsVerified).isTrue();
        assertThat(fakeCa.challengeValidated).isTrue();
        assertThat(fakeCa.orderPolls).isGreaterThanOrEqualTo(2);
        assertThat(store.getSettings().get("acme.account.url")).isNotBlank();
        assertThat(store.getSettings().get(AcmeCertificateManager.KEY_CERT_ID))
                .isEqualTo(String.valueOf(row.id()));
    }

    // ==================== 假 ACME CA ====================

    /** 最小假 ACME CA：JDK HttpServer 实现 RFC 8555 核心端点 */
    static final class FakeAcmeCa {

        private final Supplier<Integer> challengePortSupplier;
        private final HttpClient http = HttpClient.newHttpClient();
        private HttpServer server;
        private int port;
        private int nonceCounter;

        private final KeyPair caKey;
        private KeyPair accountKey;
        private volatile boolean accountRegistered;
        private volatile boolean challengeValidated;
        private volatile boolean finalized;
        private volatile int orderPolls;
        private volatile boolean jwsVerified;
        private volatile byte[] csr;
        private volatile List<String> domains = List.of();
        private volatile String lastNonce;

        FakeAcmeCa(Supplier<Integer> challengePortSupplier) throws Exception {
            this.challengePortSupplier = challengePortSupplier;
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
            generator.initialize(256);
            this.caKey = generator.generateKeyPair();
        }

        String directoryUrl() {
            return "http://127.0.0.1:" + port + "/directory";
        }

        void start() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            port = server.getAddress().getPort();
            server.createContext("/", this::handle);
            server.setExecutor(Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "fake-acme-ca");
                t.setDaemon(true);
                return t;
            }));
            server.start();
        }

        void stop() {
            if (server != null) {
                server.stop(0);
            }
        }

        private void handle(HttpExchange ex) throws java.io.IOException {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            byte[] body = ex.getRequestBody().readAllBytes();
            int status = 200;
            String response = "";
            String location = null;
            try {
                switch (path) {
                    case "/directory" -> {
                        JsonObject dir = new JsonObject();
                        dir.addProperty("newNonce", base() + "/newNonce");
                        dir.addProperty("newAccount", base() + "/newAccount");
                        dir.addProperty("newOrder", base() + "/newOrder");
                        response = dir.toString();
                    }
                    case "/newNonce" -> response = "{}";
                    case "/newAccount" -> {
                        ParsedJws jws = verifyJws(body, null);
                        accountKey = jws.keyPair();
                        accountRegistered = true;
                        status = 201;
                        location = base() + "/acme/account/1";
                        response = jws.payload() == null ? "{}" : jws.payload().toString();
                    }
                    case "/newOrder" -> {
                        JsonObject payload = verifyJws(body, accountUrl()).payload();
                        domains = new java.util.ArrayList<>();
                        for (var id : payload.getAsJsonArray("identifiers")) {
                            domains.add(id.getAsJsonObject().get("value").getAsString());
                        }
                        JsonObject order = new JsonObject();
                        order.addProperty("status", "pending");
                        JsonArray authz = new JsonArray();
                        authz.add(base() + "/acme/authz/1");
                        order.add("authorizations", authz);
                        order.addProperty("finalize", base() + "/acme/finalize/1");
                        status = 201;
                        location = base() + "/acme/order/1";
                        response = order.toString();
                    }
                    case "/acme/authz/1" -> {
                        verifyJws(body, accountUrl());
                        JsonObject authz = new JsonObject();
                        authz.addProperty("status", challengeValidated ? "valid" : "pending");
                        JsonObject challenge = new JsonObject();
                        challenge.addProperty("type", "http-01");
                        challenge.addProperty("url", base() + "/acme/challenge/1");
                        challenge.addProperty("token", CHALLENGE_TOKEN);
                        JsonArray challenges = new JsonArray();
                        challenges.add(challenge);
                        authz.add("challenges", challenges);
                        response = authz.toString();
                    }
                    case "/acme/challenge/1" -> {
                        verifyJws(body, accountUrl());
                        // 回源校验：GET 挑战服务器比对 key authorization（同 Let's Encrypt）
                        String expected = CHALLENGE_TOKEN + "." + thumbprint(accountKey.getPublic());
                        HttpRequest request = HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + challengePortSupplier.get()
                                        + AcmeChallengeServer.CHALLENGE_PREFIX + CHALLENGE_TOKEN)).GET().build();
                        HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
                        challengeValidated = resp.statusCode() == 200 && expected.equals(resp.body());
                        JsonObject result = new JsonObject();
                        result.addProperty("status", challengeValidated ? "valid" : "pending");
                        response = result.toString();
                    }
                    case "/acme/finalize/1" -> {
                        ParsedJws jws = verifyJws(body, accountUrl());
                        csr = Base64.getUrlDecoder().decode(jws.payload().get("csr").getAsString());
                        // CSR 验签：用 CSR 内嵌 SPKI 重建公钥校验 certificationRequestInfo 签名
                        verifyCsr(csr);
                        finalized = true;
                        orderPolls = 0;
                        JsonObject order = new JsonObject();
                        order.addProperty("status", "pending");
                        response = order.toString();
                    }
                    case "/acme/order/1" -> {
                        verifyJws(body, accountUrl());
                        orderPolls++;
                        JsonObject order = new JsonObject();
                        if (finalized && orderPolls >= 2) {
                            order.addProperty("status", "valid");
                            order.addProperty("certificate", base() + "/acme/cert/1");
                        } else {
                            order.addProperty("status", "pending");
                        }
                        response = order.toString();
                    }
                    case "/acme/cert/1" -> {
                        verifyJws(body, accountUrl());
                        response = pem(buildCertificate(csr, domains));
                    }
                    default -> status = 404;
                }
            } catch (Exception e) {
                status = 400;
                JsonObject problem = new JsonObject();
                problem.addProperty("type", "urn:ietf:params:acme:error:test");
                problem.addProperty("detail", e.getMessage() == null ? e.toString() : e.getMessage());
                response = problem.toString();
            }
            ex.getResponseHeaders().set("Content-Type", "application/json");
            if (location != null) {
                ex.getResponseHeaders().set("Location", location);
            }
            lastNonce = "nonce-" + (++nonceCounter);
            ex.getResponseHeaders().set("Replay-Nonce", lastNonce);
            boolean head = "HEAD".equals(method);
            if (head || response.isEmpty()) {
                ex.sendResponseHeaders(status, -1);
            } else {
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(status, bytes.length);
                ex.getResponseBody().write(bytes);
            }
            ex.close();
        }

        private String base() {
            return "http://127.0.0.1:" + port;
        }

        private String accountUrl() {
            return base() + "/acme/account/1";
        }

        // ---------- JWS ----------

        private record ParsedJws(JsonObject header, JsonObject payload, KeyPair keyPair) {
        }

        /** 验证 JWS（ES256 + nonce）并返回解析结果；expectedKid 为 null 时要求 jwk 头 */
        private ParsedJws verifyJws(byte[] body, String expectedKid) throws Exception {
            JsonObject jws = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            String protectedB64 = jws.get("protected").getAsString();
            String payloadB64 = jws.get("payload").getAsString();
            byte[] signature = Base64.getUrlDecoder().decode(jws.get("signature").getAsString());
            JsonObject header = JsonParser.parseString(new String(
                    Base64.getUrlDecoder().decode(protectedB64), StandardCharsets.UTF_8)).getAsJsonObject();

            if (!"ES256".equals(header.get("alg").getAsString())) {
                throw new IllegalStateException("alg != ES256");
            }
            if (!lastNonce.equals(header.get("nonce").getAsString())) {
                throw new IllegalStateException("nonce 不匹配");
            }
            if (expectedKid == null) {
                if (!header.has("jwk")) {
                    throw new IllegalStateException("缺少 jwk 头");
                }
            } else if (!expectedKid.equals(header.get("kid").getAsString())) {
                throw new IllegalStateException("kid 不匹配");
            }

            KeyPair keyPair = expectedKid == null ? ecKeyPair(header.getAsJsonObject("jwk")) : accountKey;
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(keyPair.getPublic());
            verifier.update((protectedB64 + "." + payloadB64).getBytes(StandardCharsets.US_ASCII));
            jwsVerified = verifier.verify(rawToDer(signature));
            if (!jwsVerified) {
                throw new IllegalStateException("JWS 签名验证失败");
            }
            JsonObject payload = payloadB64.isEmpty() ? null
                    : JsonParser.parseString(new String(
                            Base64.getUrlDecoder().decode(payloadB64), StandardCharsets.UTF_8)).getAsJsonObject();
            return new ParsedJws(header, payload, keyPair);
        }

        private KeyPair ecKeyPair(JsonObject jwk) throws Exception {
            BigInteger x = new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("x").getAsString()));
            BigInteger y = new BigInteger(1, Base64.getUrlDecoder().decode(jwk.get("y").getAsString()));
            ECPublicKey caPublic = (ECPublicKey) caKey.getPublic();
            PublicKey publicKey = KeyFactory.getInstance("EC").generatePublic(
                    new ECPublicKeySpec(new ECPoint(x, y), caPublic.getParams()));
            return new KeyPair(publicKey, null);
        }

        private static byte[] rawToDer(byte[] raw) {
            byte[] r = normalize(raw, 0), s = normalize(raw, 32);
            return new DerWriter()
                    .sequence(new DerWriter()
                            .element(intTlv(r))
                            .element(intTlv(s))
                            .toBytes())
                    .toBytes();
        }

        private static byte[] normalize(byte[] raw, int offset) {
            int start = offset;
            while (start < offset + 31 && raw[start] == 0) {
                start++;
            }
            int len = offset + 32 - start;
            byte[] v = new byte[len];
            System.arraycopy(raw, start, v, 0, len);
            return v;
        }

        private static byte[] intTlv(byte[] value) {
            byte[] v = value;
            if ((v[0] & 0x80) != 0) {
                byte[] padded = new byte[v.length + 1];
                System.arraycopy(v, 0, padded, 1, v.length);
                v = padded;
            }
            return new DerWriter().write(0x02, v).toBytes();
        }

        private static String thumbprint(PublicKey publicKey) throws Exception {
            ECPoint w = ((ECPublicKey) publicKey).getW();
            Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
            String json = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + b64.encodeToString(u32(w.getAffineX()))
                    + "\",\"y\":\"" + b64.encodeToString(u32(w.getAffineY())) + "\"}";
            return b64.encodeToString(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.US_ASCII)));
        }

        private static byte[] u32(BigInteger v) {
            byte[] b = v.toByteArray();
            if (b.length > 32) {
                return java.util.Arrays.copyOfRange(b, b.length - 32, b.length);
            }
            return b;
        }

        // ---------- CSR 解析与证书签发 ----------

        private void verifyCsr(byte[] csrDer) throws Exception {
            int[] outer = tlv(csrDer, 0);
            int[] cri = tlv(csrDer, outer[2]);
            int[] version = tlv(csrDer, cri[2]);
            int[] subject = tlv(csrDer, version[4]);
            int[] spki = tlv(csrDer, subject[4]);
            // SPKI / certificationRequestInfo 都取完整 TLV（含 tag+length）
            byte[] spkiBytes = java.util.Arrays.copyOfRange(csrDer, spki[1], spki[3]);
            byte[] criBytes = java.util.Arrays.copyOfRange(csrDer, cri[1], cri[3]);
            PublicKey publicKey = KeyFactory.getInstance("EC")
                    .generatePublic(new X509EncodedKeySpec(spkiBytes));
            int[] attributes = tlv(csrDer, spki[4]);
            int[] sigAlg = tlv(csrDer, attributes[4]);
            int[] signature = tlv(csrDer, sigAlg[4]);
            byte[] sigBytes = java.util.Arrays.copyOfRange(csrDer, signature[2] + 1, signature[3]);
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(criBytes);
            if (!verifier.verify(sigBytes)) {
                throw new IllegalStateException("CSR 签名验证失败");
            }
            // subject CN 必须是主域名
            String cn = extractCn(csrDer, subject[2], subject[3]);
            if (!domains.get(0).equals(cn)) {
                throw new IllegalStateException("CSR CN=" + cn + " != 主域名 " + domains.get(0));
            }
        }

        private static String extractCn(byte[] der, int start, int end) {
            // Name: SEQUENCE { SET { SEQUENCE { OID, UTF8String } } }
            int[] rdnSet = tlv(der, start);
            int[] attr = tlv(der, rdnSet[2]);
            int[] oid = tlv(der, attr[2]);
            int[] value = tlv(der, oid[4]);
            return new String(der, value[2], value[3] - value[2], StandardCharsets.UTF_8);
        }

        /** 用 CSR 的 SPKI 签发一张真实 X509 证书（v3 + SAN） */
        private byte[] buildCertificate(byte[] csrDer, List<String> domainList) throws Exception {
            int[] outer = tlv(csrDer, 0);
            int[] cri = tlv(csrDer, outer[2]);
            int[] version = tlv(csrDer, cri[2]);
            int[] subject = tlv(csrDer, version[4]);
            int[] spki = tlv(csrDer, subject[4]);
            byte[] spkiBytes = java.util.Arrays.copyOfRange(csrDer, spki[1], spki[3]);

            long now = System.currentTimeMillis();
            String notBefore = utc(now - 3600_000L);
            String notAfter = utc(now + 365L * 24 * 3600 * 1000);
            byte[] issuer = name("Fake ACME CA");
            byte[] subjectName = name(domainList.get(0));

            DerWriter sanNames = new DerWriter();
            for (String d : domainList) {
                sanNames.contextPrimitive(2, d.getBytes(StandardCharsets.US_ASCII));
            }
            byte[] san = new DerWriter()
                    .sequence(new DerWriter()
                            .oid("2.5.29.17")
                            .octetString(new DerWriter().sequence(sanNames.toBytes()).toBytes())
                            .toBytes())
                    .toBytes();
            byte[] extensions = new DerWriter()
                    .context(3, new DerWriter().sequence(san).toBytes())
                    .toBytes();

            byte[] tbs = new DerWriter()
                    .context(0, new DerWriter().integer(2).toBytes())
                    .integer(System.currentTimeMillis() % 100000)
                    .sequence(new DerWriter().oid("1.2.840.10045.4.3.2").toBytes())
                    .element(issuer)
                    .sequence(new DerWriter().utcTime(notBefore).utcTime(notAfter).toBytes())
                    .element(subjectName)
                    .element(spkiBytes)
                    .element(extensions)
                    .toBytes();

            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(caKey.getPrivate());
            signer.update(tbs);
            byte[] signature = signer.sign();

            // Certificate = SEQUENCE { TBS, signatureAlgorithm, signatureValue }
            return new DerWriter()
                    .sequence(new DerWriter()
                            .sequence(tbs)
                            .element(new DerWriter()
                                    .sequence(new DerWriter().oid("1.2.840.10045.4.3.2").toBytes())
                                    .toBytes())
                            .bitString(signature)
                            .toBytes())
                    .toBytes();
        }

        private static byte[] name(String cn) {
            return new DerWriter()
                    .sequence(new DerWriter()
                            .set(new DerWriter()
                                    .sequence(new DerWriter()
                                            .oid("2.5.4.3")
                                            .utf8String(cn)
                                            .toBytes())
                                    .toBytes())
                            .toBytes())
                    .toBytes();
        }

        private static String utc(long millis) {
            SimpleDateFormat format = new SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US);
            format.setTimeZone(TimeZone.getTimeZone("UTC"));
            return format.format(new Date(millis));
        }

        private static String pem(byte[] der) {
            Base64.Encoder encoder = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII));
            return "-----BEGIN CERTIFICATE-----\n" + encoder.encodeToString(der)
                    + "\n-----END CERTIFICATE-----\n";
        }

        /**
         * 极简 DER TLV 读取：返回 {tag, elemStart, contentStart, contentEnd, nextOffset}。
         */
        private static int[] tlv(byte[] der, int offset) {
            int tag = der[offset] & 0xff;
            int length = der[offset + 1] & 0xff;
            int header = 2;
            if (length >= 0x80) {
                int bytes = length & 0x7f;
                length = 0;
                for (int i = 0; i < bytes; i++) {
                    length = (length << 8) | (der[offset + 2 + i] & 0xff);
                }
                header = 2 + bytes;
            }
            int contentStart = offset + header;
            return new int[] {tag, offset, contentStart, contentStart + length, contentStart + length};
        }
    }
}
