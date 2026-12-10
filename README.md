# Tunlink

<p align="center">
  <a href="README_EN.md">English</a> | 简体中文
  <br/>
  <a href="LICENSE"><img alt="license" src="https://img.shields.io/badge/license-Apache--2.0-blue.svg"></a>
  <img alt="java" src="https://img.shields.io/badge/Java-21-orange.svg">
  <img alt="netty" src="https://img.shields.io/badge/Netty-4.1-green.svg">
</p>

高性能内网穿透工具（基于 Java 21 + Netty 4.1）。将公网服务器的端口流量，穿透转发到位于内网的客户端所连接的真实服务，并提供 WEB 控制台进行配置管理与流量统计。

**核心特性**：

- **TCP / UDP / HTTP 域名映射**：端口映射、端口段展开、vhost 按 Host 路由，行为与 frp 对齐；
  另有 **静态文件映射**（服务端目录直接对外服务）、**STCP 加密映射**（不开公网端口，访客凭密钥配对，类 frp stcp）
  与 **映射级多后端负载均衡**（`lan` 逗号分隔多后端，轮询分摊 + 故障自动剔除）
- **SSL 加密通道**：服务端与客户端之间可选 TLS；单端口 443 SNI 分流，全部 HTTPS 域名共享一个入口；
  **ACME 自动证书**（Let's Encrypt 自动申请/续期，无需手工上传）
- **WEB 控制台**：Vue3 管理台，拓扑可视化、实时流量统计、一键诊断、日志在线查看，深浅双主题；客户端支持分组标签归类与筛选
- **运维友好**：SQLite 单文件持久化（免装数据库）、配置在线下发、密钥在线轮换、带宽限速、Webhook 告警（飞书/钉钉/Telegram 机器人）、**Prometheus `/metrics` 监控端点**、**连接级审计（90 天）**
- **安全内建**：登录防爆破、IP 封禁、IP 白名单、管理台 HTTPS、演示证书一键替换

## 界面预览

<p align="center">
  <img src="docs/images/console-overview-zh.svg" alt="Tunlink WEB 控制台总览" width="900">
</p>

> WEB 控制台总览页：客户端在线状态（呼吸灯 / 分组标签）、统计卡片与实时吞吐趋势、端口映射（按类型着色、健康状态、启停开关），WebSocket 实时推送，深浅双主题。

## 部署架构

<p align="center">
  <img src="docs/images/architecture-zh.svg" alt="Tunlink 部署架构图" width="900">
</p>

**端口一览（服务端）**

| 端口 | 用途 | 可否修改 |
|------|------|----------|
| 4900 | 与客户端通信（指令+数据通道） | `server.port` |
| 4993 | 同上，SSL 加密通道 | `server.ssl.port` |
| 8090 | WEB 控制台（前后端一体，无需单独部署前端） | `config.server.port` |
| 8080 | 域名映射共享端口（HTTP 按 Host 路由） | `vhost.http.port` |
| 18180 等 | 对外服务端口，每个映射一个 | 控制台映射配置 `inetPort` |

> 防火墙/安全组需放行以上端口；对外服务端口在控制台新增映射后即为自动监听。

## 技术栈

| 层次   | 技术                                                              |
| ---- | --------------------------------------------------------------- |
| 运行时  | Java 21（record / NIO）                                           |
| 网络框架 | Netty 4.1.115                                                   |
| 序列化  | Gson 2.12（配置 JSON / API 响应）                                     |
| 持久化  | SQLite 单文件（事件 / 流量历史 / 快照 / 设置 / 证书）                            |
| 日志   | slf4j 2.0 + logback 1.5                                         |
| 前端   | Vue 3 + TypeScript + Vite 7 + Element Plus + Pinia + Vue Router |
| 测试   | JUnit 5 + AssertJ（协议字节级单测 + 全链路集成测试）                            |
| 构建   | Maven 多模块聚合 + maven-assembly 发布 + exec-maven-plugin 前端构建集成      |

## 模块结构

```
tunlink/
├── pom.xml                # 聚合父 pom（org.tunlink:tunlink-parent:0.2.0）
├── tunlink-common/           # 通用：AppProperties(-D 覆盖) / Json / LangUtil
├── tunlink-protocol/         # 线缆协议：ProxyMessage(record) / 编解码器 / 空闲心跳
├── tunlink-server-store/     # 服务端持久化：SQLite 存储 / 事件记录 / 证书仓库
├── tunlink-server-core/      # 服务端代理引擎：通道管理 / 端口映射 / 限速 / 防护 / 指标
├── tunlink-server-web/       # 服务端 WEB 控制台：管理 API / 静态托管 / 启动装配
├── tunlink-agent/            # 客户端（agent）：指令连接 / 数据通道池 / 真实服务器注册表
├── frontend/              # Vue3 前端源码（构建产物输出到 tunlink-server-web/target/web）
└── distribution/          # 发布目录（mvn package 自动生成）
    ├── tunlink-server-0.2.0.tar.gz / .zip   # 服务端发布包（含前端 UI，解压即用）
    ├── tunlink-agent-0.2.0.tar.gz / .zip    # 客户端发布包
    ├── tunlink-server-0.2.0/ # 目录形式：bin / conf / lib / web
    └── tunlink-agent-0.2.0/  # 目录形式：bin / conf / lib
```

## 环境要求

| 角色 | 要求 |
|------|------|
| 服务端 | JDK 21+（无其他依赖），建议 1核1G 起 |
| 客户端 | JDK 21+（无其他依赖） |
| 构建机（仅自行编译时） | JDK 21，无需 Node.js（构建自动下载） |

```bash
java -version   # 应输出 21.x
```

## 构建

**一键打包（推荐）**：自动定位 JDK 21（无需配置 JAVA_HOME），打包成功后直接列出发布包位置：

```bash
# macOS / Linux
./build.sh
./build.sh -Dskip.frontend=true   # 跳过前端构建
```

```cmd
:: Windows（可双击运行）
build.bat
build.bat -Dskip.frontend=true
```

|           | macOS / Linux                    | Windows                                         |
| --------- | -------------------------------- | ----------------------------------------------- |
| 一键脚本      | `./build.sh`                     | `build.bat`（可双击）                                |
| 发布包产物     | `.tar.gz` + `.zip`               | `.zip`                                          |
| JDK 21 安装 | `brew install --cask temurin@21` | `winget install EclipseAdoptium.Temurin.21.JDK` |
| Maven 安装  | `brew install maven`             | `winget install Apache.Maven`                   |

**手动构建**：只需 JDK 21，无需安装 Node.js（构建时自动下载项目级 Node 到构建目录）：

```bash
# GitHub（主仓库）
git clone https://github.com/devmlzhang/tunlink.git
cd tunlink
mvn package            # 完整构建（含前端）
mvn package -Dskip.frontend=true   # 跳过前端构建
```

> Gitee 镜像：`https://gitee.com/weirdo-dev/tunlink.git`

产物输出至 `distribution/`：每个组件生成 `tar.gz`（Linux/macOS，保留脚本执行权限）、`zip`（Windows）压缩包与同名目录。

## 服务端部署（公网机器）

### 上传并解压

```bash
# 上传 tunlink-server-0.2.0.tar.gz 到服务器，如 /opt
cd /opt
tar xzf tunlink-server-0.2.0.tar.gz
cd tunlink-server-0.2.0
```

目录结构：

```
tunlink-server-0.2.0/
├── bin/    # startup.sh / stop.sh / startup.bat
├── conf/   # config.properties / logback.xml / tunlink.jks
├── lib/    # 运行 jar
└── web/    # WEB 控制台前端（已内置）
```

### 配置（conf/config.properties）

```properties
server.bind=0.0.0.0
server.port=4900              # 客户端通信端口

server.ssl.enable=true        # SSL 端口开关
server.ssl.port=4993
server.ssl.jksPath=tunlink.jks   # 生产环境建议替换为自己的证书（JKS 格式）
server.ssl.keyStorePassword=123456
server.ssl.keyManagerPassword=123456

config.server.port=8090       # WEB 控制台端口
# 管理台 HTTPS（true 时 8090 以 HTTPS 提供服务，登录密码不再明文传输）
#web.ssl.enable=true
#web.ssl.domain=console.example.com   # 复用「HTTPS 证书」页上传的证书；未配置时回退 server.ssl 的 JKS
config.admin.username=admin   # 务必修改默认账号密码
config.admin.password=admin

# 域名映射共享端口（http 类型按 Host 路由；0 = 关闭）
vhost.http.port=8080
vhost.http.bind=0.0.0.0
# HTTPS 统一入口端口（SNI 按证书域名分流；0 = 关闭；443 为特权端口，非 root 请用 8443 等）
vhost.https.port=0
# ACME http-01 挑战端口（默认 80；被占用可改并在前置代理转发 /.well-known/acme-challenge/）
#acme.http.port=80
```

所有配置项均支持以 `java -D同名key` 覆盖，不改配置文件即可临时变更：

```bash
java -Dapp.home=$PWD -Dserver.port=5900 -Dconfig.server.port=9090 \
     -Dconfig.admin.password=NewPass123 \
     -classpath "conf:lib/*" org.tunlink.server.ProxyServerContainer
```

### 启动与验证

```bash
bin/startup.sh                # 后台启动，PID 写入 bin/app.pid
bin/stop.sh                   # 停止
bin/startup.sh debug          # 远程调试（8000 端口）
JAVA_OPTS="-Xms512m -Xmx1g" bin/startup.sh   # 自定义 JVM 参数
```

```bash
tail -f logs/tunlink-server.log     # 应看到 proxy server start on port 4900 / web server start on port 8090
curl http://127.0.0.1:8090/      # 返回前端页面 HTML
```

浏览器打开 `http://服务器IP:8090`，使用配置的管理员账号登录。

### 开机自启（systemd，可选）

创建 `/etc/systemd/system/tunlink-server.service`：

```ini
[Unit]
Description=tunlink server
After=network.target

[Service]
Type=simple
User=root
WorkingDirectory=/opt/tunlink-server-0.2.0
ExecStart=/usr/bin/java -Dapp.home=/opt/tunlink-server-0.2.0 -classpath "conf:lib/*" org.tunlink.server.ProxyServerContainer
ExecStop=/bin/kill -INT $MAINPID
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
```

```bash
systemctl daemon-reload
systemctl enable --now tunlink-server
systemctl status tunlink-server
```

### 配置端口映射

映射配置存于 `~/.tunlink/config.json`（首次启动自动创建为 `[]`），推荐通过 WEB 控制台配置，也可手工编辑：

```json
[
  {
    "name": "测试客户端",
    "clientKey": "client",
    "tags": ["生产", "华东"],
    "proxyMappings": [
      { "inetPort": 18180, "lan": "192.168.1.99:80", "name": "内网web", "type": "tcp" },
      { "host": "app.example.com", "lan": "192.168.1.100:8080", "name": "域名应用", "type": "http" },
      { "inetPort": 19000, "lan": "192.168.1.101:53", "name": "DNS转发", "type": "udp" },
      { "inetPort": 18080, "lan": "/data/www", "name": "静态站点", "type": "static_file" },
      { "lan": "192.168.1.99:22", "name": "SSH加密穿透", "type": "stcp", "secretKey": "访问密钥" }
    ]
  }
]
```

| 字段 | 说明 |
|------|------|
| `clientKey` | 客户端认证密钥，全局唯一，与客户端配置一致 |
| `tags` | 分组标签数组（可选），控制台总览/客户端配置页筛选与归类用，服务端自动去重去空白 |
| `proxyMappings[].type` | 协议类型：`tcp`（默认）/ `udp` / `http`（域名映射）/ `static_file`（静态文件）/ `stcp`（加密映射） |
| `proxyMappings[].inetPort` | 对外服务端口（1–65535；`http`/`stcp` 类型不需要） |
| `proxyMappings[].lan` | 客户端侧真实服务地址，格式 `ip:port`（端口段时为起始端口），支持逗号分隔多后端（见下方「多后端负载均衡」）；`static_file` 时为**服务端本机目录路径** |
| `proxyMappings[].secretKey` | `stcp` 类型映射的访问密钥（必填），访客连接时必须携带 |
| `proxyMappings[].portTo` | 端口段结束端口（含），如 `18180`→`18182` 一次性展开 3 个映射 |
| `proxyMappings[].allowIps` | 访问白名单，逗号分隔，支持前缀通配（如 `10.*,192.168.1.*`）；空为不限制 |
| `proxyMappings[].enabled` | 是否启用（默认 true），停用即解绑端口，可随时重新启用 |
| `proxyMappings[].host` | `http` 类型映射的域名，按请求 Host 头路由 |
| `proxyMappings[].quotaDailyMb` | 每日流量上限 MB（0 不限），超限自动断开该映射全部连接并拒绝新连接，自然日重置 |
| `proxyMappings[].quotaMonthlyMb` | 每月流量上限 MB（0 不限），自然月重置 |

**域名映射（http 类型）**：多个域名共享一个对外端口（默认 `8080`，`vhost.http.port` 可改，`0` 关闭），按请求 Host 头转发，行为与 frp vhost 一致：

```bash
curl -H 'Host: app.example.com' http://服务器IP:8080/
```

域名解析到服务器 IP（本地测试可改 hosts 文件）。HTTP/1.1 keep-alive 的同一连接始终路由到同一后端。首请求会注入代理信息头：`X-Forwarded-For`（追加访客 IP，已有前置代理时合并）、`X-Real-IP`、`X-Forwarded-Proto`（HTTPS 入口为 https），后端应用可据此还原真实访客地址；WebSocket 升级请求、101 响应与 WS 帧原样透传，无需额外配置。

**HTTPS 域名映射（SNI 路由）**：`vhost.https.port` 开启 HTTPS 共享端口（默认 `0` 关闭；443 为特权端口，非 root 请用 8443 等）。证书在控制台「HTTPS 证书」页上传（PEM / JKS / P12，域名从 CN+SAN 自动识别，支持 `*.example.com` 通配符），TLS 握手按 SNI 匹配证书，握手后仍按 Host 头转发，同一域名映射同时支持 http/https 访问。

**单端口 443 统一入口**：`vhost.https.port=443` 后全部 HTTPS 域名共享 443 一个端口（SNI 分流），云服务器只需放行 443 即可承载所有域名服务。入口状态（端口、绑定结果、承载域名、证书加载情况）在「HTTPS 证书」页顶部实时展示；443 被 nginx 等程序占用时服务正常启动，仅入口绑定失败——会记录事件并在一键诊断中给出明确提示。

**ACME 自动证书（Let's Encrypt）**：在「HTTPS 证书」页的 ACME 卡片填写账号邮箱与域名列表（逗号分隔，需已解析到本服务器）即可自动申请与续期，无需手工上传。实现要点：纯 JDK 的 RFC 8555 客户端（EC P-256 账号密钥 + ES256 JWS），http-01 挑战默认走 80 端口（`acme.http.port` 可改，或在前置代理转发 `/.well-known/acme-challenge/` 路径）；挑战端口只在申请期间临时占用。签发成功后证书自动进入证书列表参与 SNI 分流，服务端每 6 小时检查、距过期 30 天自动续签；`acme.staging=1` 可切换 Let's Encrypt 测试环境（不占正式签发额度），`acme.directory` 支持接入 ZeroSSL/Buypass 等兼容 ACME v2 的 CA。

**UDP 映射**：`type=udp` 的映射对外提供 UDP 通道，服务端按「端口 + 来源地址」区分会话，空闲 60 秒自动清理。

**端口段映射**：`inetPort=18180` + `portTo=18182` 表示 18180/18181/18182 三个端口分别映射到 `lan` 起始端口、起始端口+1、起始端口+2。

**多后端负载均衡**：`lan` 支持逗号分隔多个后端（如 `192.168.1.99:80,192.168.1.100:80`），tcp/udp/http 映射均生效，每条用户连接轮询（round-robin）选择一个后端下发。客户端连接后端失败时服务端自动将该后端剔除（冷却 30 秒，期间新连接只走健康后端），冷却期满后重新参与轮询探测；全部后端失败时仍轮询全池保证可恢复。单后端配置零额外开销。

**静态文件映射（static_file 类型）**：`lan` 填**服务端本机目录绝对路径**（如 `/data/www`），服务端以静态文件方式直接对外服务该端口，流量不经过代理客户端——适合把公网服务器上的静态站点挂到统一入口，或客户端不在线时仍需对外提供文件服务。目录请求回退 `index.html`（无则 404，与 frp static_file 一致，不做目录列表）；内置路径穿越防护（`../` 与符号链接均拒绝，403）。仅支持 GET/HEAD，不支持端口段。

**STCP 加密映射（stcp 类型）**：与 frp stcp 语义一致——**不占用任何公网端口**，`lan` 指向提供方内网服务（`ip:port`），`secretKey` 为访问密钥。访客侧运行一个启用了访客模式的 tunlink-agent（可与提供方同机或任意能连通服务端的机器）：

```properties
visitor.bindPort=18022          # 本地监听端口，本地应用连此端口即打到提供方内网服务
visitor.serverKey=client        # 提供方 clientKey
visitor.secretKey=访问密钥      # 与提供方 stcp 映射的 secretKey 一致
```

本地应用连接 `127.0.0.1:18022` → 访客 agent 通过服务端指令端口发起三段 CONNECT（`userId@clientKey@secretKey`）→ 服务端常数时间校验密钥后与提供方隧道配对转发。密钥错误直接拒绝并记录安全事件；流量全程走客户端隧道，公网侧无任何新暴露端口。

## 客户端部署（内网机器）

```bash
tar xzf tunlink-agent-0.2.0.tar.gz
cd tunlink-agent-0.2.0
```

修改 `conf/config.properties`：

```properties
client.key=client            # 与服务端 config.json 中的 clientKey 一致
server.host=服务器公网IP      # 支持逗号分隔多个地址实现故障切换，如 ip1,ip2:5900
server.port=4900             # 走 SSL 时改为 4993
ssl.enable=false             # 走 SSL 改为 true
ssl.jksPath=tunlink.jks     # 需与服务端使用同一证书（客户端作信任库）
ssl.keyStorePassword=123456

# —— STCP 访客模式（可选，提供方配置了 stcp 映射时使用）——
# visitor.bindPort=18022       # 本地监听端口
# visitor.serverKey=client     # 提供方 clientKey
# visitor.secretKey=访问密钥   # 与提供方 stcp 映射的 secretKey 一致
```

```bash
bin/startup.sh
tail -f logs/tunlink-agent.log    # 应看到 connect proxy server success
```

- 客户端断线自动重连（1s 起步 ×2 递增至 60s 封顶）；同一 `clientKey` 只允许一个客户端在线，新连接会顶替旧连接
- **多服务端故障切换**：`server.host` 支持逗号分隔多个地址（条目可为 `host` 或 `host:port`，省略端口用 `server.port`），每次重连自动轮换到下一台——主服务端不可达或掉线时 agent 自动切到备用服务端继续穿透；数据通道始终跟随指令通道所在服务端
- **密钥在线轮换**：客户端在线时，可在控制台「密钥管理」页对该密钥点「在线轮换」——新密钥通过协议下发，客户端自动写回 `conf/config.properties` 并断开重连（约 1 秒），全程无需登录客户端机器；客户端未确认持久化时服务端自动放弃轮换，原密钥保持有效。
  注意：若客户端以 `-Dclient.key` 方式启动，重启后仍以 JVM 参数为准，请勿混用两种配置来源
- 客户端映射配置在服务端下发后落地为 `~/.tunlink/client-state.json`，随时可核对"配置是否生效"

## SSL 加密通道

默认自带演示证书 `tunlink.jks`（密码 123456，自签名 CN=tunlink.demo，10 年有效期），**生产环境请替换**：

```bash
# 生成自签名 JKS（或用 keytool 导入购买的证书）
keytool -genkeypair -alias tunlink -keyalg RSA -keysize 2048 \
        -validity 3650 -keystore conf/tunlink.jks \
        -storepass 你的密码 -keypass 你的密码 \
        -dname "CN=你的域名"
```

服务端 `config.properties` 与客户端 `config.properties` 指向同一 jks 文件：

- 服务端：`server.ssl.jksPath` + 两个密码
- 客户端：`ssl.jksPath` + `ssl.keyStorePassword`，并设置 `ssl.enable=true`、`server.port=4993`

## WEB 控制台（<http://server:8090）>

控制台采用深青品牌主色的 Design Token 主题体系，内置浅色 / 深色双主题，侧栏底部一键切换并持久化记忆。
总览、连接管理、事件日志通过内置 WebSocket 通道（`/ws/realtime`）实时推送刷新（快照 5s + 事件即时下发），
推送断开时自动回退 REST 轮询。

- **总览**：客户端在线状态（含连接 IP、版本号、在线时长、呼吸灯动画）、端口映射（按类型着色、端口段与域名展示）、
  统计卡片（大数字 + 图标 + 最近 10 分钟实时吞吐迷你趋势图），10s 自动刷新
- **连接管理**：当前活跃连接列表——类型、内网目标、来源 IP、公网端口、持续时长、上下行字节，可一键断开
- **访问日志**：用户连接关闭时记录（端口/域名、内网目标、来源 IP、双向字节、时长），SQLite 保留 30 天，支持按客户端与端口筛选
- **连接级审计**：连接决策时刻记录「放行/拒绝 + 原因」（端口映射、域名映射、STCP 配对），并覆盖客户端认证、
  管理台登录与全部管理操作（配置/证书/ACME/设置/封禁），SQLite 保留 90 天，安全页支持按类型与结果筛选
- **网络拓扑**：可视化 客户端 → 服务端 → 内网服务 链路（在线状态着色、连线粗细为活跃连接数、悬浮看流量），10s 自动刷新
- **一键诊断**：端口绑定冲突、客户端离线、后端不可达、配置错误、白名单格式、证书加载失败、默认密码、近期错误事件，一键体检输出报告
- **端口映射**：可视化增删客户端与映射，保存即生效；支持 TCP / UDP / HTTP 域名 / 静态文件 / STCP 五种类型、
  端口段（如 18180–18182 一次展开）、IP 白名单（支持 `10.*` 前缀通配）、启停开关（停用即解绑）、
  **客户端分组标签（可创建/筛选，总览页支持按标签过滤）**、
  **每映射带宽限速（KB/s，上下行各限该值，TCP 与域名映射生效，保存即热更新）**、
  **每映射流量配额（日/月上限 MB，超限自动断开并拒绝新连接，端口映射与域名映射均生效）**、
  后端健康状态实时展示（ok / fail / unknown）；保存前自动快照（保留 20 份可回滚）、配置导出
- **密钥管理**：认证密钥独立页面管理——生成 / 重置 / 改名 / 删除；「部署」按钮一键生成
  客户端接入配置（服务器地址 + TLS 开关 + clientKey），二维码扫码或一键复制发送给客户；
  客户端在线时可「在线轮换」密钥——新密钥通过加密通道下发到客户端自动持久化并重连，
  客户端未确认则自动放弃，原密钥仍有效，无需手动改配置文件
- **配置在线下发**：客户端上线 / 代理配置热更新时，服务端自动推送生效映射清单，客户端落地为
  `~/.tunlink/client-state.json`
- **延迟探测**：服务端 ↔ 客户端 RTT 每 10 秒自动测量（指数平滑，总览页按延迟着色展示）；
  一键诊断页支持按需"内网探测"——客户端逐个 TCP 连接其映射的内网服务并回传耗时，
  定位"慢在哪一段"
- **安全设置**：修改管理密码（SQLite 持久化，立即生效）、登录会话列表与强制下线、
  IP 封禁管理（同 IP 10 分钟失败 5 次自动封 30 分钟 + 手动黑名单持久化，同时作用于 Web 登录与客户端认证）；
  **管理台 HTTPS**：`web.ssl.enable=true` 后 8090 以 HTTPS 提供服务，配置 `web.ssl.domain`
  可复用「HTTPS 证书」页上传的证书（热生效），未配置时回退 server.ssl 的 JKS 证书
- **日志查看**：在线 tail 服务端日志（控制台风格、级别/关键字过滤、行数选择、3s 自动刷新）
- **HTTPS 证书**：证书上传（PEM / JKS / P12）、域名自动识别（CN+SAN）、启停与删除；
  支持 `*.example.com` 通配符，SNI 按域名动态路由；
  **ACME 自动证书**：配置邮箱与域名后一键向 Let's Encrypt 申请，申请进度实时展示，到期前 30 天自动续期
- **事件日志**：SQLite 持久化（保留 30 天）记录客户端上下线、穿透失败、域名路由失败、
  白名单拒绝、HTTPS 无证书等事件，5s 自动刷新，可按级别/关键字过滤
- **数据统计**：按端口读写字节/消息数/连接数表格 + ECharts 流量趋势图（10s 采样、保留 7 天、
  支持时间范围与端口筛选）
- **系统监控**：服务端版本、JVM 堆内存 / 线程数 / 运行时长、在线客户端、端口绑定情况、累计流量；
  底部告警通知设置（Webhook 地址 + 推送渠道 + 触发级别 + 推送测试）；
  推送渠道支持飞书/钉钉/Telegram 机器人（自动按 URL 识别或手动指定，按各机器人消息格式组包）与自定义 JSON

**新增一条穿透的完整操作**：

1. 控制台 → 客户端配置 → 新增客户端（或选中已有客户端）
2. 填写 `clientKey`，添加映射：公网端口 `18180`、内网 `192.168.1.99:80`
3. 保存 → 服务端自动监听 18180
4. 内网客户端 `client.key` 保持一致并重启（若为新增的 key）
5. 外网访问 `http://服务器IP:18180` 即打到内网 192.168.1.99:80

## REST API

全部 **POST**，响应 `{code,message,data}`，HTTP 状态码 = code/100（20000→200、40000→400、40100→401、40400→404、50000→500）。

```bash
# 1. 登录拿 token
TOKEN=$(curl -s -X POST http://127.0.0.1:8090/login \
  -d '{"username":"admin","password":"admin"}' | sed 's/.*"data":"\([^"]*\)".*/\1/')

# 2. 携带 token（Cookie 方式）
curl -X POST http://127.0.0.1:8090/config/detail -H "Cookie: token=$TOKEN"

# 兼容方式：Authorization 明文头
curl -X POST http://127.0.0.1:8090/config/detail -H "Authorization: admin admin"
```

| 接口 | 说明 |
|------|------|
| `/login` | 登录，data 返回 token（连续失败 5 次锁定 5 分钟） |
| `/logout` | 注销当前 token |
| `/password/change` | 修改管理密码（body：oldPassword / newPassword） |
| `/sessions/list` | 登录会话列表 |
| `/sessions/kick` | 强制下线指定会话（body：token） |
| `/config/detail` | 客户端列表（status 1 在线 / 0 离线为动态字段，在线含 clientIp / clientVersion / protocolVersion；映射含 type/portTo/allowIps/enabled/host/health） |
| `/config/update` | 全量替换代理映射配置；端口绑定失败时返回 `warning` 冲突告警 |
| `/config/snapshots` | 配置快照列表 |
| `/config/rollback` | 回滚到指定快照（body：id） |
| `/config/export` | 导出当前映射配置 JSON |
| `/client/rotateKey` | 密钥在线轮换（body：clientKey） |
| `/connections/list` | 当前活跃连接列表 |
| `/connections/kick` | 断开指定连接（body：clientKey / userId） |
| `/accesslog/list` | 访问日志（连接关闭时落库，SQLite 保留 30 天；body：limit / clientKey / port） |
| `/audit/list` | 连接级审计（连接放行/拒绝、客户端认证、管理操作；SQLite 保留 90 天；body：limit / action 前缀 / result） |
| `/metrics/get` | 当前指标 |
| `/metrics/getandreset` | 读取并重置指标 |
| `/traffic/history` | 流量历史（ECharts 数据源） |
| `/probe/lan` | 内网探测（body：clientKey） |
| `/system/info` | 系统信息（JVM / 版本 / 在线客户端） |
| `/diagnose` | 一键诊断报告 |
| `/events/list` | 事件日志列表 |
| `/acme/status` | ACME 配置与签发状态（state：IDLE / RUNNING / OK / ERROR） |
| `/acme/save` | 保存 ACME 配置（body：email / domains / staging） |
| `/acme/issue` | 手动触发签发/续期（异步执行，进度看 `/acme/status`） |

**Prometheus 抓取端点（GET）**：`GET http://server:8090/metrics` 返回 text/plain（version=0.0.4）格式指标——在线客户端数、活跃连接数、映射统计、按端口累计流量（`tunlink_port_bytes_total`）、每映射配额用量与上限（`tunlink_mapping_quota_*`）。默认匿名可读；在控制台「系统监控 → 告警通知设置」所在页的系统设置中配置 `metrics.token` 后，抓取必须携带 `?token=xxx` 或 `Authorization: Bearer xxx`，否则 401。Prometheus 抓取配置示例：

```yaml
scrape_configs:
  - job_name: tunlink
    metrics_path: /metrics
    params:
      token: [your-metrics-token]
    static_configs:
      - targets: ['server-ip:8090']
```

## 数据持久化（SQLite）

服务端使用单文件 SQLite（`~/.tunlink/tunlink.db`，无需部署数据库服务）持久化：
事件日志（30 天）、流量历史采样（10s 一次，保留 7 天，图表数据源）、配置快照（20 份）、
系统设置（Webhook 告警、metrics.token、ACME 配置）、证书记录（文件存 `~/.tunlink/certs/`，
ACME 账号密钥存 `~/.tunlink/acme/`）与连接级审计（90 天）。

**连接级审计（audit_log）**：与访问日志互补——访问日志记录连接关闭时的流量明细，审计在连接决策时刻
记录「谁被放行/拒绝、为什么」：用户连接（conn.tcp / conn.vhost / conn.stcp，含白名单拒绝、配额超限、
客户端离线等拒绝原因）、客户端认证与管理台登录（auth.client / auth.login，成功与失败均记录）、
管理操作（op.config / op.cert / op.acme / op.settings / op.security）。控制台「安全设置」页可按类型
（连接/认证/管理操作）与结果（放行/拒绝）筛选查看。

## 日志与升级

**日志位置**：`logs/tunlink-server.log` / `logs/tunlink-agent.log`（按天 + 50MB 滚动，保留 30 天，总量 2GB 封顶）；后台启动的标准输出在 `logs/stdout.log`。

**升级流程**：

```bash
bin/stop.sh
cd /opt && mv tunlink-server-0.2.0 tunlink-server-0.2.0.bak
tar xzf tunlink-server-0.2.0-new.tar.gz
cp tunlink-server-0.2.0.bak/conf/config.properties tunlink-server-0.2.0/conf/   # 保留原配置
cd tunlink-server-0.2.0 && bin/startup.sh
```

> 客户端映射配置在服务端 `~/.tunlink/config.json`，升级服务端不影响。

## 故障排查

| 现象 | 排查 |
|------|------|
| 客户端反复重连 | 确认 `client.key` 在服务端 config.json 中存在；服务端 4900/4993 端口可达（`telnet host 4900`） |
| 端口通但访问超时 | 客户端是否在线（控制台 status）；真实服务 `ip:port` 是否存活；内网机器能否访问该服务 |
| 控制台 401 | cookie token 失效（服务端重启后 token 失效），重新登录 |
| 登录被锁 | 连续失败 5 次锁 5 分钟，等待或重启服务端 |
| 端口已被占用 | 服务端日志 `user port xxx already bound, skip`；确认无其他进程占用该公网端口 |
| SSL 握手失败 | 双方 jks 与密码是否一致；客户端 `ssl.enable` 与 `server.port=4993` 是否同时设置 |
| 客户端 key 冲突 | 同一 key 重复连接会互踢，检查是否有第二台机器使用相同 key |

## 安全建议

1. **立即修改**默认管理员账号密码（`config.admin.username/password`）
2. 生产环境启用 SSL 通道并替换演示证书，避免明文传输
3. 对外服务端口按需开放，勿在公网暴露 8090 给不可信来源；公网部署建议开启管理台 HTTPS
   （`web.ssl.enable=true`），或在前面加一层 nginx 做鉴权/HTTPS
4. `clientKey` 使用强随机串（≥16 位），定期轮换（支持控制台在线轮换）
5. 控制台已内置防爆破与安全响应头；如需更严格可限制 8090 来源 IP

## 协议说明

```
[4B bodyLength][1B type][8B serialNumber][1B uriLength][uri][data]   # 大端，无 magic
```

- 消息类型：0x01 AUTH / 0x03 CONNECT / 0x04 DISCONNECT / 0x05 TRANSFER / 0x06 写控 / 0x07 心跳 / 0x08 配置下发 / 0x09 下发确认
- AUTH data 携带版本信息 JSON（`clientVersion` / `protocolVersion`），服务端做最低协议版本校验
- 指令通道：AUTH(uri=clientKey) 绑定端口映射；收到心跳必须应答
- 数据通道：免 AUTH，CONNECT(uri=userId\@clientKey) 远程绑定，池上限 100
- 用户连接触发 CONNECT(data=lanInfo ip:port)；心跳收到即忽略
- 单帧上限 2M；写空闲发心跳、读空闲断连（服务端 40/60s，客户端 30/60s）

## 开源协议

本项目基于 [Apache License 2.0](LICENSE) 开源，欢迎提交 Issue 与 Pull Request。
