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

import org.tunlink.server.AppContext;

import io.netty.handler.ssl.SniHandler;
import io.netty.handler.ssl.SslContext;

/**
 * 动态 SNI 处理器：按 {@link CertificateStore#lookupNetty} 匹配证书（支持通配符域名）。
 * 无匹配证书时 SniHandler 不安装 TLS，连接进入 vhost 管道后被 Host 解析失败断开；
 * 无匹配事件由 CertificateStore 记录。
 *
 */
public class DynamicSniHandler extends SniHandler {

    public DynamicSniHandler(AppContext app) {
        super(hostname -> app.certs().lookupNetty(hostname));
    }
}
