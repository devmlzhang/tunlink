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

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.security.GeneralSecurityException;
import java.security.KeyStore;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManagerFactory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.tunlink.common.AppProperties;

/**
 * 服务端 SSL 上下文工厂（JKS 证书）。
 *
 */
public class SslContextFactory {

    private static final Logger LOG = LoggerFactory.getLogger(SslContextFactory.class);

    private SslContextFactory() {
    }

    /**
     * 初始化 SSL 上下文；配置缺失或加载失败返回 null（禁用 SSL）。
     */
    public static SSLContext createServerContext() {
        AppProperties props = AppProperties.getInstance();
        String jksPath = props.getStringValue("server.ssl.jksPath");
        String keyStorePassword = props.getStringValue("server.ssl.keyStorePassword");
        String keyManagerPassword = props.getStringValue("server.ssl.keyManagerPassword");

        if (jksPath == null || jksPath.isEmpty()) {
            LOG.warn("The keystore path is null or empty. The SSL context won't be initialized.");
            return null;
        }
        if (keyStorePassword == null || keyStorePassword.isEmpty()
                || keyManagerPassword == null || keyManagerPassword.isEmpty()) {
            LOG.warn("The keystore password is null or empty. The SSL context won't be initialized.");
            return null;
        }

        try {
            InputStream is = jksDatastore(jksPath);
            if (is == null) {
                LOG.warn("The keystore file does not exist: {}", jksPath);
                return null;
            }
            KeyStore ks = KeyStore.getInstance("JKS");
            try (is) {
                ks.load(is, keyStorePassword.toCharArray());
            }

            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, keyManagerPassword.toCharArray());

            boolean needsClientAuth = props.getBooleanValue("server.ssl.needsClientAuth", false);
            TrustManagerFactory tmf = null;
            if (needsClientAuth) {
                LOG.info("Client authentication is enabled, use keystore as truststore: {}", jksPath);
                tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(ks);
            }

            SSLContext sslContext = SSLContext.getInstance("TLS");
            sslContext.init(kmf.getKeyManagers(), tmf == null ? null : tmf.getTrustManagers(), null);
            LOG.info("The SSL context has been initialized successfully.");
            return sslContext;
        } catch (GeneralSecurityException | IOException e) {
            LOG.error("Unable to initialize SSL context.", e);
            return null;
        }
    }

    public static SSLEngine createServerEngine(SSLContext sslContext, boolean needsClientAuth) {
        SSLEngine engine = sslContext.createSSLEngine();
        engine.setUseClientMode(false);
        if (needsClientAuth) {
            engine.setNeedClientAuth(true);
        }
        return engine;
    }

    private static InputStream jksDatastore(String jksPath) throws IOException {
        URL jksUrl = SslContextFactory.class.getClassLoader().getResource(jksPath);
        if (jksUrl != null) {
            LOG.info("Loading bundled keystore: {}", jksUrl.toExternalForm());
            return SslContextFactory.class.getClassLoader().getResourceAsStream(jksPath);
        }
        File jksFile = new File(jksPath);
        if (jksFile.exists()) {
            LOG.info("Loading external keystore: {}", jksFile.getAbsolutePath());
            return new FileInputStream(jksFile);
        }
        return null;
    }
}
