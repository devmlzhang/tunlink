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

import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.List;

/**
 * PKCS#10 CSR 构建（EC P-256 + SHA256withECDSA）：JDK 没有公开的 CSR 生成 API，
 * 用 {@link DerWriter} 手工编码 CertificationRequest 结构，附 SAN 扩展请求
 * （SubjectAltName：全部映射域名），供 ACME finalize 上交 CA 签名。
 *
 * <p>结构：SEQUENCE { certificationRequestInfo, signatureAlgorithm, signature }；
 * certificationRequestInfo = SEQUENCE { version=0, subject(Name), subjectPublicKeyInfo,
 * attributes([0] SET{extensionRequest→SAN}) }。
 *
 */
public final class Pkcs10Csr {

    private Pkcs10Csr() {
    }

    private static final String OID_CN = "2.5.4.3";
    private static final String OID_ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2";
    private static final String OID_EXTENSION_REQUEST = "1.2.840.113549.1.9.14";
    private static final String OID_SUBJECT_ALT_NAME = "2.5.29.17";

    /**
     * 构建 CSR（DER 编码）。
     * @param keyPair 证书密钥对（EC P-256）
     * @param cn 主域名（证书 Common Name）
     * @param domains 全部域名（写入 SAN dNSName，含主域名）
     */
    public static byte[] build(KeyPair keyPair, String cn, List<String> domains) throws Exception {
        // Name: SEQUENCE { SET { SEQUENCE { OID 2.5.4.3, UTF8String cn } } }
        byte[] cnAttr = new DerWriter()
                .sequence(new DerWriter()
                        .oid(OID_CN)
                        .utf8String(cn)
                        .toBytes())
                .toBytes();
        byte[] name = new DerWriter()
                .sequence(new DerWriter().set(cnAttr).toBytes())
                .toBytes();

        // SubjectPublicKeyInfo（PublicKey.getEncoded() 即 SPKI DER）
        byte[] spki = keyPair.getPublic().getEncoded();

        // SAN：SEQUENCE { [2] dNSName, ... }
        DerWriter sanNames = new DerWriter();
        for (String domain : domains) {
            sanNames.contextPrimitive(2, domain.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        byte[] sanExtension = new DerWriter()
                .oid(OID_SUBJECT_ALT_NAME)
                .octetString(sanNames.toBytes())
                .toBytes();
        // extensionRequest 属性：SEQUENCE { OID, SET { extensions } }
        byte[] extensionRequest = new DerWriter()
                .oid(OID_EXTENSION_REQUEST)
                .set(sanExtension)
                .toBytes();
        // attributes [0] IMPLICIT：content = SET { attribute }
        byte[] attributes = new DerWriter()
                .context(0, new DerWriter().set(extensionRequest).toBytes())
                .toBytes();

        byte[] certificationRequestInfo = new DerWriter()
                .sequence(new DerWriter()
                        .integer(0)
                        .element(name)
                        .element(spki)
                        .element(attributes)
                        .toBytes())
                .toBytes();

        byte[] signature = sign(keyPair.getPrivate(), certificationRequestInfo);
        // AlgorithmIdentifier：SEQUENCE { OID, NULL }
        byte[] signatureAlgorithm = new DerWriter()
                .sequence(new DerWriter()
                        .oid(OID_ECDSA_WITH_SHA256)
                        .nullValue()
                        .toBytes())
                .toBytes();

        // CertificationRequest = SEQUENCE { certificationRequestInfo, signatureAlgorithm, signature }
        return new DerWriter()
                .sequence(new DerWriter()
                        .element(certificationRequestInfo)
                        .element(signatureAlgorithm)
                        .bitString(signature)
                        .toBytes())
                .toBytes();
    }

    private static byte[] sign(PrivateKey key, byte[] data) throws Exception {
        Signature signer = Signature.getInstance("SHA256withECDSA");
        signer.initSign(key);
        signer.update(data);
        return signer.sign();
    }
}
