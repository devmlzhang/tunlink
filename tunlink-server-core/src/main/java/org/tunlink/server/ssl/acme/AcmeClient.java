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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECPoint;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.tunlink.common.Json;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * 最小 ACME 客户端（RFC 8555，http-01 挑战）：纯 JDK 实现，不依赖第三方库。
 *
 * <p>账号密钥为 EC P-256，JWS 使用 ES256（DER 签名转 raw r||s）。流程：
 * 目录发现 → newAccount（JWK 头注册，后续用 kid）→ newOrder → 授权轮询
 * （http-01 触发）→ finalize（CSR）→ 下载证书链。
 *
 */
public class AcmeClient {

    /** ACME 订单：order URL + 授权 URL 列表 + finalize URL */
    public record AcmeOrder(String url, List<String> authorizationUrls, String finalizeUrl) {
    }

    private record Response(int status, String body, Map<String, List<String>> headers) {

        String location() {
            return first("Location");
        }

        String nonce() {
            return first("Replay-Nonce");
        }

        private String first(String name) {
            List<String> values = headers.get(name);
            return values == null || values.isEmpty() ? null : values.get(0);
        }
    }

    private static final Base64.Encoder B64URL = Base64.getUrlEncoder().withoutPadding();
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    /** 轮询上限与间隔（授权/订单状态） */
    static final int POLL_ATTEMPTS = 30;
    static final long POLL_INTERVAL_MILLIS = 2000;

    private final HttpClient http = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(TIMEOUT)
            .build();
    private final String directoryUrl;
    private final KeyPair accountKey;

    private JsonObject directory;
    private String accountUrl;
    private String nonce;

    public AcmeClient(String directoryUrl, KeyPair accountKey) {
        this.directoryUrl = directoryUrl;
        this.accountKey = accountKey;
    }

    /** 拉取 ACME 服务目录（newNonce/newAccount/newOrder 等 URL） */
    public void loadDirectory() throws IOException, InterruptedException {
        Response resp = send(HttpRequest.newBuilder().uri(URI.create(directoryUrl)).GET());
        if (resp.status() != 200) {
            throw new IOException("目录获取失败 HTTP " + resp.status() + ": " + resp.body());
        }
        directory = Json.fromJson(resp.body(), JsonObject.class);
        if (directory == null || text(directory, "newAccount") == null) {
            throw new IOException("目录响应缺少 newAccount 字段");
        }
    }

    /** 注册账号（幂等：已注册时返回已有账号 URL），返回 account URL（kid） */
    public String registerAccount(String email) throws IOException, InterruptedException {
        JsonObject payload = new JsonObject();
        payload.addProperty("termsOfServiceAgreed", true);
        if (email != null && !email.isBlank()) {
            JsonArray contact = new JsonArray();
            contact.add("mailto:" + email.trim());
            payload.add("contact", contact);
        }
        Response resp = post(text(directory, "newAccount"), payload, null);
        String location = resp.location();
        if (location == null) {
            throw new IOException("newAccount 未返回 Location（HTTP " + resp.status() + "）: " + resp.body());
        }
        this.accountUrl = location;
        return location;
    }

    /** 创建订单，返回 order URL / 授权 URL 列表 / finalize URL */
    public AcmeOrder createOrder(List<String> domains) throws IOException, InterruptedException {
        JsonObject payload = new JsonObject();
        JsonArray identifiers = new JsonArray();
        for (String domain : domains) {
            JsonObject identifier = new JsonObject();
            identifier.addProperty("type", "dns");
            identifier.addProperty("value", domain);
            identifiers.add(identifier);
        }
        payload.add("identifiers", identifiers);
        Response resp = post(text(directory, "newOrder"), payload, accountUrl);
        JsonObject body = Json.fromJson(resp.body(), JsonObject.class);
        if (resp.location() == null || body == null) {
            throw new IOException("newOrder 失败 HTTP " + resp.status() + ": " + resp.body());
        }
        List<String> authzUrls = new java.util.ArrayList<>();
        if (body.getAsJsonArray("authorizations") != null) {
            for (JsonElement e : body.getAsJsonArray("authorizations")) {
                authzUrls.add(e.getAsString());
            }
        }
        String finalizeUrl = body.has("finalize") ? body.get("finalize").getAsString() : null;
        if (finalizeUrl == null) {
            throw new IOException("newOrder 响应缺少 finalize URL");
        }
        return new AcmeOrder(resp.location(), authzUrls, finalizeUrl);
    }

    /** POST-as-GET 拉取对象（授权/订单） */
    public JsonObject fetchObject(String url) throws IOException, InterruptedException {
        Response resp = post(url, null, accountUrl);
        JsonObject body = Json.fromJson(resp.body(), JsonObject.class);
        if (resp.status() != 200 || body == null) {
            throw new IOException("查询失败 HTTP " + resp.status() + ": " + resp.body());
        }
        return body;
    }

    /** 触发挑战（POST-as-GET 到 challenge URL） */
    public void triggerChallenge(String challengeUrl) throws IOException, InterruptedException {
        post(challengeUrl, null, accountUrl);
    }

    /** finalize：提交 CSR，返回订单 JSON（调用方轮询状态） */
    public JsonObject finalizeOrder(String finalizeUrl, byte[] csrDer)
            throws IOException, InterruptedException {
        JsonObject payload = new JsonObject();
        payload.addProperty("csr", B64URL.encodeToString(csrDer));
        Response resp = post(finalizeUrl, payload, accountUrl);
        JsonObject body = Json.fromJson(resp.body(), JsonObject.class);
        if (resp.status() != 200 || body == null) {
            throw new IOException("finalize 失败 HTTP " + resp.status() + ": " + resp.body());
        }
        return body;
    }

    /** 下载证书链（PEM 文本） */
    public String downloadCertificate(String certUrl) throws IOException, InterruptedException {
        Response resp = post(certUrl, null, accountUrl);
        if (resp.status() != 200 || resp.body() == null || resp.body().isBlank()) {
            throw new IOException("证书下载失败 HTTP " + resp.status());
        }
        return resp.body();
    }

    /** RFC 7638 JWK 指纹（key authorization 后缀） */
    public String thumbprint() {
        try {
            ECPoint w = ((ECPublicKey) accountKey.getPublic()).getW();
            String json = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"" + B64URL.encodeToString(unsigned(w.getAffineX()))
                    + "\",\"y\":\"" + B64URL.encodeToString(unsigned(w.getAffineY())) + "\"}";
            return B64URL.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(json.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IllegalStateException("thumbprint 计算失败", e);
        }
    }

    /** http-01 key authorization：token + "." + thumbprint */
    public String keyAuthorization(String token) {
        return token + "." + thumbprint();
    }

    public String accountUrl() {
        return accountUrl;
    }

    // ---------- JWS + HTTP ----------

    private Response post(String url, JsonObject payload, String kid)
            throws IOException, InterruptedException {
        Response resp = postOnce(url, payload, kid);
        // badNonce 重试一次（ACME 服务端 nonce 有时效）
        if (resp.status() == 400 && resp.body() != null && resp.body().contains("badNonce")) {
            resp = postOnce(url, payload, kid);
        }
        return resp;
    }

    private Response postOnce(String url, JsonObject payload, String kid)
            throws IOException, InterruptedException {
        if (nonce == null) {
            nonce = newNonce();
        }
        String protectedJson = protectedHeader(nonce, url, kid).toString();
        String protectedB64 = B64URL.encodeToString(protectedJson.getBytes(StandardCharsets.UTF_8));
        String payloadB64 = payload == null ? "" : B64URL.encodeToString(
                payload.toString().getBytes(StandardCharsets.UTF_8));
        byte[] signature = signEs256(accountKey.getPrivate(),
                (protectedB64 + "." + payloadB64).getBytes(StandardCharsets.US_ASCII));

        JsonObject jws = new JsonObject();
        jws.addProperty("protected", protectedB64);
        jws.addProperty("payload", payloadB64);
        jws.addProperty("signature", B64URL.encodeToString(signature));

        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/jose+json")
                .POST(HttpRequest.BodyPublishers.ofString(jws.toString()));
        Response resp = send(builder);
        String next = resp.nonce();
        if (next != null) {
            nonce = next;
        }
        return resp;
    }

    private JsonObject protectedHeader(String nonce, String url, String kid) {
        JsonObject header = new JsonObject();
        header.addProperty("alg", "ES256");
        header.addProperty("nonce", nonce);
        header.addProperty("url", url);
        if (kid == null) {
            ECPoint w = ((ECPublicKey) accountKey.getPublic()).getW();
            JsonObject jwk = new JsonObject();
            jwk.addProperty("kty", "EC");
            jwk.addProperty("crv", "P-256");
            jwk.addProperty("x", B64URL.encodeToString(unsigned(w.getAffineX())));
            jwk.addProperty("y", B64URL.encodeToString(unsigned(w.getAffineY())));
            header.add("jwk", jwk);
        } else {
            header.addProperty("kid", kid);
        }
        return header;
    }

    private String newNonce() throws IOException, InterruptedException {
        Response resp = send(HttpRequest.newBuilder()
                .uri(URI.create(text(directory, "newNonce")))
                .HEAD());
        String value = resp.nonce();
        if (value == null) {
            throw new IOException("newNonce 未返回 Replay-Nonce");
        }
        return value;
    }

    private Response send(HttpRequest.Builder builder)
            throws IOException, InterruptedException {
        HttpResponse<byte[]> response = http.send(builder.build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return new Response(response.statusCode(),
                response.body() == null ? "" : new String(response.body(), StandardCharsets.UTF_8),
                response.headers().map());
    }

    private static byte[] signEs256(PrivateKey key, byte[] data) throws IOException {
        try {
            Signature signer = Signature.getInstance("SHA256withECDSA");
            signer.initSign(key);
            signer.update(data);
            byte[] der = signer.sign();
            // DER SEQUENCE{INTEGER r, INTEGER s} → raw r||s（各 32 字节）
            int rLen = der[3];
            byte[] r = new BigInteger(1, java.util.Arrays.copyOfRange(der, 4, 4 + rLen)).toByteArray();
            int sOffset = 4 + rLen + 2;
            int sLen = der[4 + rLen + 1];
            byte[] s = new BigInteger(1,
                    java.util.Arrays.copyOfRange(der, sOffset, sOffset + sLen)).toByteArray();
            ByteArrayOutputStream out = new ByteArrayOutputStream(64);
            writePadded(out, r, 32);
            writePadded(out, s, 32);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IOException("ES256 签名失败", e);
        }
    }

    private static void writePadded(ByteArrayOutputStream out, byte[] value, int len) {
        int vlen = Math.min(value.length, len);
        for (int i = 0; i < len - vlen; i++) {
            out.write(0x00);
        }
        out.writeBytes(java.util.Arrays.copyOfRange(value, value.length - vlen, value.length));
    }

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 32) {
            return java.util.Arrays.copyOfRange(bytes, bytes.length - 32, bytes.length);
        }
        if (bytes.length < 32 && bytes.length > 1 && bytes[0] == 0) {
            return java.util.Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return bytes;
    }

    private static String text(JsonObject obj, String key) {
        JsonElement e = obj.get(key);
        return e == null || e.isJsonNull() ? null : e.getAsString();
    }
}
