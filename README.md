# YUY-Box

> 基于 **sing-box 1.14.11** 的 Android 代理客户端，从零实现的全新项目（不基于 NekoBox 代码）。
> 外观信息结构参考 NekoBox，界面与实现全部重写；使用 Kotlin + Jetpack Compose + Material 3。

[![Android CI](https://github.com/seventhrainyday/YUY-Box/actions/workflows/android.yml/badge.svg)](https://github.com/seventhrainyday/YUY-Box/actions/workflows/android.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg)](LICENSE)
![minSdk](https://img.shields.io/badge/minSdk-26-3DDC84)
![targetSdk](https://img.shields.io/badge/targetSdk-37-3DDC84)
![kernel](https://img.shields.io/badge/sing--box-1.14.11-5E5E5E)

## 目录

- [功能概览](#功能概览)
- [安装](#安装)
- [使用说明](#使用说明)
- [构建](#构建)
- [GitHub Actions 云端构建](#github-actions-云端构建)
- [项目结构](#项目结构)
- [架构与设计](#架构与设计)
- [测试与验证](#测试与验证)
- [已知限制](#已知限制)
- [常见问题](#常见问题)
- [安全说明](#安全说明)
- [许可证与致谢](#许可证与致谢)

---

## 功能概览

| 类别 | 内容 |
|---|---|
| 内核 | sing-box **1.14.11**（官方源码以 gomobile 构建的 `libbox.aar`，版本显示在关于页与启动日志） |
| 协议 | Shadowsocks（含 2022 / 插件 / UDP over TCP）、VMess、VLESS（Reality / Vision / WS / gRPC / HTTPUpgrade / HTTP）、Trojan、Hysteria、Hysteria2、TUIC、WireGuard（endpoint）、AnyTLS、Naive、SSH、SOCKS、HTTP |
| 路由出站 | `direct`、`block`、DNS 劫持、**Selector**（手动选择组）、**URLTest**（自动测速组） |
| 出站能力 | 链式代理（detour）、多路复用（smux / yamux / h2mux）、uTLS 指纹、ECH、Reality、mux padding |
| 节点管理 | 手动添加/编辑/删除/克隆；分组（文件夹 / 选择组 / 自动测速组）与标签；搜索（后台线程 + 防抖）；排序；多选批量测速/重命名/删除；去重；二维码生成与扫码导入；剪贴板/文件导入 |
| 订阅 | URL 订阅；自动识别 **base64 / Clash YAML / sing-box JSON / 纯链接 / SIP008**；手动与定时更新（WorkManager）；更新失败保留旧节点；解析 `subscription-userinfo`（已用/总量/到期）；订阅节点与手动节点完全隔离 |
| 测速 | TCP 测速（单节点/批量/可调并发）；URL 测速（通过运行中内核，不打断已有连接）；结果排序；延迟历史小图 |
| 路由 | 全局 / 规则 / 直连三种模式；域名、域名后缀、关键词、正则、IP CIDR、端口/端口范围、协议（嗅探）、入站、geosite/geoip、应用包名、UID 规则；可排序、启停、指定任意出站或分组 |
| 按应用代理 | ① **VPN 分应用**（`VpnService` 的允许/排除列表，决定哪些 App 进隧道）② **路由规则按应用**（PACKAGE/UID 指定出站）——界面分两处明确区分 |
| DNS | 远程/直连双 DNS；DoH / DoT / DoQ / UDP / TCP；FakeIP；DNS 规则；缓存；IP 策略；域名解析走指定出站 |
| TUN 与入站 | `VpnService` TUN（system / gvisor / mixed 栈可选）；MTU 可调；IPv6 开 / 关 / 仅代理；sniff；本地 SOCKS/HTTP 混合入站；局域网共享与鉴权；绕过局域网 |
| 状态与统计 | 连接状态、当前节点、实时上下行速率、会话流量、按出站/分组流量统计、连接列表（目标 / 规则命中 / 出站 / 进程）、出口 IP 与地区检测、延迟历史 |
| 日志 | 实时日志；级别可选；暂停/清空/导出；**导出与界面显示自动脱敏**（密码、UUID、私钥、订阅链接、令牌） |
| 备份同步 | 本地全量备份/恢复；WebDAV 上传/下载/测试；备份可选口令加密（PBKDF2-HMAC-SHA256 + AES-256-GCM）；恢复前预览差异 |
| 系统集成 | 通知栏状态与快捷断开；快速设置磁贴；桌面小部件；开机自启；应用快捷方式；深链接 `yuybox://` |
| 设置 | 主题（浅/深/系统 + 动态取色）；语言（中文/英文/跟随系统）；日志级别；测速参数；订阅间隔；检查更新（只查本仓库正式版，只提示严格更新，不降级） |
| 配置预览 | 查看当前生成的完整 sing-box 配置（脱敏版）；校验失败给出字段路径与可读原因 |
| 安全 | 凭据/订阅 URL/口令 AES-GCM 加密存储（优先 Android Keystore）；应用锁 PIN（PBKDF2）；可选禁止截屏；备份加密；`allowBackup=false` |

更细的逐项状态与验收证据见 [FEATURE_MATRIX.md](FEATURE_MATRIX.md)。

## 安装

- 要求：Android 8.0+（API 26），arm64-v8a / armeabi-v7a / x86_64 三套 ABI 分包。
- 从 [Releases](https://github.com/seventhrainyday/YUY-Box/releases) 或 [Actions](https://github.com/seventhrainyday/YUY-Box/actions/workflows/android.yml) 的 Artifacts 下载与设备架构对应的 APK 安装。
- 首次连接 VPN 会弹出系统「VPN 连接请求」，需允许。

## 使用说明

1. **添加节点**：节点页右下角 `+` → 从剪贴板 / 文件 / 扫码 / 手动添加，或添加订阅。链接、Clash YAML、sing-box JSON、base64 会自动识别；解析失败会按行号提示，不会静默丢节点。
2. **选择节点**：点击节点卡片设为当前节点。分组可选择「选择组」「自动测速组」并作为出站。
3. **选择模式**：主页或「路由与分应用」里选 全局 / 规则 / 直连。**全局模式自定义规则不生效**（界面有明确提示），直连模式全部直出。
4. **连接**：底部圆形按钮。连接状态、实时速率、会话流量显示在底栏；失败会给出可读原因，校验失败时旧连接保持不动。
5. **路由规则**：规则按顺序匹配，可指定任意节点/分组/direct/block/DNS 劫持。规则引用的出站不存在会在生成配置阶段直接拦截报错。
6. **按应用**：
   - 「路由与分应用」下方 **VPN 分应用**：只决定哪些 App 进入 VPN（白名单/黑名单）。
   - 同一页的 **PACKAGE / UID 规则**：决定已进入隧道的流量走哪个出站。
7. **DNS**：远程/直连服务器、协议（DoH/DoT/DoQ/UDP/TCP）、FakeIP、缓存、策略、规则都可配置；在路由中使用 `dns` 出站即劫持 DNS。
8. **测速**：单节点点 TCP / URL 测速；节点页「多选」可批量测速。URL 测速通过运行中的内核完成，需要先连接。
9. **诊断**：日志页可暂停、清空、导出（自动脱敏）；连接页可看每条连接的进程归属、命中规则与出站；关于页可看内核版本与配置预览（脱敏）。

## 构建

### 环境要求

| 工具 | 版本 |
|---|---|
| JDK（Gradle） | 21 |
| JDK（sing-box libbox 脚本） | 17 |
| Android SDK | `platforms;android-37.0`、`platforms;android-37.1`、`platforms;android-24`、`build-tools;37.0.0`、`platform-tools` |
| Android NDK | `28.0.13004108` |
| Go | ≥ 1.26（本项目用 1.26.12） |
| gomobile / gobind | `github.com/sagernet/gomobile@v0.1.13` |

### 1. 构建内核 `libbox.aar`（必需，不入库）

`app/libs/libbox.aar` 不提交进 Git，需要从官方 sing-box 源码生成：

```bash
# 按 scripts/build-libbox.sh 的说明准备 Go / Android SDK / NDK / gomobile 后：
GOOS=linux go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
GOOS=linux go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13
scripts/build-libbox.sh
# 产物：app/libs/libbox.aar（默认构建 android/arm64,android/arm,android/amd64）
```

脚本等价于官方 `build_libbox` 流程：克隆 `SagerNet/sing-box v1.14.11`，用 `gomobile bind` 生成带 `with_gvisor,with_quic,with_wireguard,with_utls,with_naive_outbound,with_clash_api,...` 标签的 AAR。arm64 Linux 宿主机上 NDK 只提供 x86_64 宿主工具链，本项目构建时使用了「宿主原生 clang-19 + NDK sysroot」的 `prebuilt/linux-aarch64` 包装目录与打过最小补丁的 gomobile；x86_64 宿主机（如 GitHub Runner）无需补丁，直接使用官方流程即可（CI 已验证）。

### 2. 构建 APK

```bash
# 让 Gradle 找到 SDK
echo "sdk.dir=$ANDROID_HOME" > local.properties

# Debug（applicationId 为 com.yuybox.app.debug）
./gradlew :app:assembleDebug

# 释放签名配置后构建 Release（按 ABI 分包）
export YUYBOX_KEYSTORE=/path/to/release.jks
export YUYBOX_KEYSTORE_PASSWORD=...
export YUYBOX_KEY_ALIAS=...
export YUYBOX_KEY_PASSWORD=...
./gradlew :app:assembleRelease
```

或直接使用封装脚本 `scripts/build-release.sh`（会调用 `assembleRelease` 并用 `apksigner verify` 校验全部产物）。

> 未提供签名环境变量时，`assembleRelease` 会退回 debug 签名——**这种包不能作为正式发布**，仅用于本地验证。

### 3. 测试

```bash
./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest
```

## GitHub Actions 云端构建

工作流：[`.github/workflows/android.yml`](.github/workflows/android.yml)

- 触发：push 到 `main` / PR / 手动 `workflow_dispatch`；推送 `v*` 标签时自动创建 GitHub Release 并附上 APK。
- 每次流程：安装 Android SDK/NDK 28 + Go 1.26 + gomobile → 从 sing-box v1.14.11 源码构建三 ABI 的 `libbox.aar` → 跑全部单元测试 → 构建 APK → `apksigner verify` → 上传 Artifacts。
- 已配置仓库 Secrets（`YUYBOX_KEYSTORE_BASE64`、`YUYBOX_KEYSTORE_PASSWORD`、`YUYBOX_KEY_ALIAS`、`YUYBOX_KEY_PASSWORD`）时产出**签名 Release APK**；未配置时只产出 debug APK。
- 注意：libbox 编译约 8–10 分钟，且固定使用 NDK `28.0.13004108`（`libcronet.a` 需要 NDK 28）。

## 项目结构

```
YUY-Box/
├── app/                     Android 应用（Compose UI、Service、Room、libbox 集成）
│   ├── libs/                本地 libbox.aar（不入库）
│   └── src/main/java/com/yuybox/app/
│       ├── data/            Room、DataStore 设置、加密存储（SecretCipher）
│       ├── service/         YuyVpnService（VpnService + PlatformInterface）、连接编排、状态
│       ├── sub/             订阅更新、规则集下载、WorkManager Worker
│       ├── system/          磁贴、小部件、开机自启、无界面开关
│       ├── test/            TCP 测速、出口 IP 检测
│       ├── security/        应用锁 PIN（PBKDF2）
│       ├── ui/              主题、组件、各功能页面、MainViewModel
│       └── util/            更新检查
├── core-model/              共享数据模型（ProxyProfile、ProxyGroup、RouteRule、AppSettings…）
├── core-link/               链接/订阅解析与生成（91 个单测）
├── core-config/             sing-box 1.14 配置生成、校验、脱敏（41 个单测 + golden 配置）
├── core-backup/             备份加密、差异预览、WebDAV 客户端（46 个单测）
├── scripts/                 build-libbox.sh、build-release.sh
├── docs/                    补充文档
├── ARCHITECTURE.md          模块划分、数据流、配置生成管线、接口契约
├── FEATURE_MATRIX.md        对照 NekoBox 的功能矩阵与状态
├── THIRD_PARTY_NOTICES.md   第三方声明
└── LICENSE                  GPL-3.0-or-later
```

## 架构与设计

### 配置生成管线

```
链接/订阅/二维码/文件/深链接
        │ core-link（逐行解析，带行号错误）
        ▼
ProxyProfile / ProxyGroup / RouteRule / Subscription
        │ Room（payload 加密）+ DataStore（AppSettings JSON）
        ▼
Repository（StateFlow，后台线程）
        ├── UI（LazyColumn 稳定 key、后台防抖搜索）
        └── ConfigGenerator（core-config，后台线程）
                 │ 生成期校验：唯一 tag、引用存在、detour 环、规则值、端口、MTU…
                 ▼
           sing-box JSON → Libbox.checkConfig 二次校验
                 ▼
     CommandServer.startOrReloadService(json, OverrideOptions)
                 ▼
     sing-box 内核 ──openTun()──► VpnService.Builder.establish()
                 ├─ CommandClient 流：状态/流量、日志、连接事件、延迟
                 └─ PlatformInterface：findConnectionOwner / 网络接口 / 通知
```

关键设计：

- 出站 tag 为 `p_<节点id>`、分组 tag 为 `g_<分组id>`，全局唯一；规则引用不存在的出站（`MISSING_OUTBOUND`）、FOLDER 分组当出站（`GROUP_NOT_OUTBOUND`）、detour 环（`DETOUR_CYCLE`）在生成阶段报错，附带字段路径。
- **已知坑落实**：TUN 固定使用 `172.19.0.1/30` 与 `fdfe:dcba:9876::1/126`，`openTun` 原样加入 `VpnService.Builder`；Android 默认网络在 VPN 运行期间是 VPN 自身，`YuyVpnService` 会跳过 `TRANSPORT_VPN` 网络、只把 Wi-Fi/蜂窝/以太网底层接口交给内核，避免出站回环。
- **reload 与断线重连**：`CommandClient.disconnected()` **只重连 CommandClient**，不调用 `startOrReloadService`；主动 `disconnect()` 前设置标志位忽略其回调，避免「disconnected → 重连 → reload → disconnected」自激循环。服务 reload 只来自 `ACTION_RELOAD` 与 `serviceReload()`。reload 失败会恢复旧配置。
- 规则集：只引用 `files/rulesets/*.srs` 本地缓存；缺失时对应规则跳过并产生警告；下载先写 `.tmp` 再原子替换，失败保留旧缓存。
- 日志：服务生命周期事件（start/reload 来源、tun 注册、disconnected 消息等）与内核日志都进入 `ServiceState` 的 2000 行环形缓冲；导出时自动脱敏并移除 ANSI 颜色码。
- 脱敏：配置预览把 `password/uuid/private_key/pre_shared_key/auth/auth_str/token/secret/plugin_opts` 与敏感请求头替换为 `***`；文本脱敏覆盖 UUID、各类分享/订阅链接、`key=value` 凭据、Bearer 令牌、长 base64 串。

### sing-box 1.14.11 适配要点

- `dns` 使用新格式（`servers[].type = udp|tcp|tls|quic|https|fakeip`），已无顶层 `fakeip` 与旧格式服务器。
- TUN 入站的 legacy `sniff` 字段在 1.13 移除，嗅探改为路由首条 `{"action":"sniff"}`。
- DNS 出站 `type: dns` 已移除，规则引用 `dns` 时生成 `{"action":"hijack-dns"}`。
- ECH `config` 必须是 PEM 行数组（裸 base64 自动包装成 `ECH CONFIGS` PEM）。
- Hysteria/Hysteria2 端口跳跃写成 `start:end` 数组；WireGuard 为 endpoint（支持 `detour`）。
- 生成的 golden 配置已用真实 `sing-box 1.14.11 check` 校验通过（`core-config/src/test/resources/golden/`）。

## 测试与验证

### 单元测试（本机实测）

| 模块 | 数量 | 覆盖 |
|---|---|---|
| core-link | 91 | 逐协议链接解析/生成、userinfo 冒号、URL 编码、IPv6、中文/空格节点名、错误定位、Clash YAML/sing-box JSON/SIP008/base64 订阅、subscription-userinfo |
| core-config | 41 | 4 组 golden 配置、全部错误码、GLOBAL/DIRECT 语义、DNS/FakeIP、按应用规则、WG endpoint、ECH、脱敏、1000 节点+200 规则性能 |
| core-backup | 46 | AES-GCM 信封加密/篡改/错口令、备份编解码、恢复差异、WebDAV（本地 HTTP 测试服务器） |
| app | 15 | 更新检查版本比较、清单安全（receiver 非导出）、订阅 ID 全部 fields、恢复安全字段策略、日志 id/pinned |
| **合计** | **209** | 全部通过 |

性能：`ConfigGenerator` 生成 1000 节点 + 200 规则 + 10 分组在本机实测最优 **18ms**（目标 < 500ms）。

### 真机验证（Xiaomi 24031PN0DC / Android SDK 37）

- 覆盖安装签名 Release APK（v1.0.0 → v1.0.1，数据保留）。
- 直连模式静置 60 秒（v1.0.1，导出日志 21:34:13–21:36:52）：`sing-box started: source=ACTION_START` 仅 1 次、`tun interface registered: tun0`、`tunnel started: tun=tun0`、无 reload、无 tun1；508 条 TUN inbound、799 条进程命中；浏览器打开 example.com 正常。
- 规则模式走「日本大阪」VLESS：浏览器 `ipwho.is` 返回出口 `103.204.172.80`；日志 430 条 TUN inbound、691 条进程命中、68 条 `outbound/vless`、362 条 `outbound/direct`。
- 切模式触发 reload：日志 `reload requested: source=ACTION_RELOAD`、`sing-box reload finished: source=ACTION_RELOAD, tunnel=(tun1)`，隧道保持、计时与流量连续。
- FakeIP 开启后日志出现 `route(dns-fakeip)`、`198.18.0.2`、`found fakeip domain: ...`。
- 第三方 App 广播与 detour 失效真机验证未完成（工具/环境限制），仅有清单与配置生成单测覆盖，详见 `PROGRESS.md`。
- 已知未在真机完成的项见 [已知限制](#已知限制)。

## 发版检查清单

每次发版（打 `v*` 标签）时请同步：
1. 更新 `README.md` 功能/版本说明；
2. 更新 `FEATURE_MATRIX.md` 的完成度与证据；
3. 更新 `PROGRESS.md` 的当前状态与实测记录；
4. 确认 CI 通过（单测 + lint + `scripts/build-libbox.sh` + 签名 Release）；
5. 下载 Release APK 做覆盖安装验证（保留数据）。

## 已知限制

- **XHTTP / SplitHTTP 传输**：sing-box 1.14.11 不支持。链接解析会保留节点并标注 `unsupportedReason`，生成配置时明确报错（不会伪装成其他传输）。
- **tsubasa endpoint**：仅预留类型，尚未从私有分支移植；解析后标记不支持。
- **Naive 出站**：依赖 `with_naive_outbound`（libbox 已启用）；官方 CLI 自检脚本未包含该标签。
- **规则集**：依赖 SagerNet 规则集仓库在线下载；无网络时仅使用本地缓存。
- **出口 IP 实测**：本机无法在没有节点凭据的情况下验证「出口 IP = 节点 IP」；应用内提供「出口 IP 与地区」检测按钮（`https://ipwho.is/`）。
- **按应用规则命中**：依赖 Android 进程查找（`getConnectionOwnerUid`，API 29+）；在真机上日志已确认 `found package name` 命中，但未逐条验证 PACKAGE/UID 路由结果。
- **通知栏 PendingIntent 在 Android 12+**：S+ 上 `PendingIntent` 可变性已按 `IMMUTABLE` 处理，部分系统可能不显示快捷断开。
- **WebDAV** 仅实现了基本 GET/PUT/PROPFIND/MKCOL；未实现断点续传与冲突合并。
- **应用锁** 为 PIN（PBKDF2）而非生物识别。
- **Mihomo/Clash 规则集格式**：只支持 `.srs` 二进制，不解析 Clash `.yaml` 规则集。
- 原生库 `libbox.aar` 需在构建前由脚本生成（CI 每次重新编译），仓库不存二进制。
- 在 arm64 Linux 宿主机上本地构建时需要 aapt2（x86_64）的包装执行方式；普通 x86_64 构建机与 GitHub Runner 无此问题。

## 常见问题

**Q：点连接没反应/提示未授予权限？**
授权一次系统 VPN 请求即可；MIUI 等系统如拒绝敏感权限，不影响 VPN 授权。

**Q：全局模式下我的规则没生效？**
预期行为：全局模式不走自定义规则（界面有提示）。需要分流请切换到「规则」模式。

**Q：如何更改更新检查的仓库？**
修改 `app/build.gradle.kts` 的 `UPDATE_REPO`（当前为 `seventhrainyday/YUY-Box`）。

**Q：日志里的密码/UUID 会泄露吗？**
默认全部脱敏；但仍建议不要把含节点信息的截图直接公开发布。

**Q：为什么 `app/libs/libbox.aar` 不在仓库里？**
体积大（三 ABI 约 80MB）且可由 `scripts/build-libbox.sh` 与 CI 从官方源码复现构建。

## 安全说明

- 本地凭据（节点 payload、订阅 URL、WebDAV/局域网友口令）使用 **AES-256-GCM** 加密，密钥优先放 Android Keystore；Keystore 不可用时回退到应用私有目录随机密钥（关于页/设置会提示）。
- 应用锁 PIN 使用 PBKDF2-HMAC-SHA256（8 万次迭代 + 随机盐）保存哈希。
- 备份文件可选口令加密（PBKDF2-HMAC-SHA256 12 万次 + AES-256-GCM），口令不写入文件。
- `allowBackup=false`、`dataExtractionRules` 排除全部数据。
- 签名 keystore 不提交进仓库；发布前用 `apksigner verify` 校验，并做覆盖安装验证。
- 仓库测试/文档只使用假地址（`example.com`、`198.51.100.x`）与假凭据。

## 许可证与致谢

- 本项目以 **GNU General Public License v3.0 or later** 发布，见 [LICENSE](LICENSE)。
- 集成 / 链接 **sing-box v1.14.11**（GPL-3.0-or-later，SagerNet）。详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 界面布局与交互结构**仅参考** NekoBox 的公开信息架构；不包含其代码、图标、素材或商标。
- 依赖：AndroidX / Jetpack Compose / Material 3 / Room / WorkManager / DataStore、OkHttp、kotlinx.serialization、SnakeYAML、ZXing。

---

*本项目仍在持续开发，功能矩阵与实测证据见 [FEATURE_MATRIX.md](FEATURE_MATRIX.md) 与 [ARCHITECTURE.md](ARCHITECTURE.md)。*
