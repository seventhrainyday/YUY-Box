# YUY-Box 架构设计

> 全新项目（GPL-3.0-or-later），不基于 NekoBox 源码。参考的仅是 NekoBox 与
> sing-box 官方 Android 客户端的公开交互结构与 libbox 公共 API。
> 当前构建使用 sing-box 1.14.12 / Mihomo v1.19.36 / Xray v26.12.22。下文的 libbox 调用流程仅适用于 sing-box。

## 1. 模块划分与文件归属

| 模块 | 包名 | 职责 | 文件归属（并行开发时互不重叠） |
|---|---|---|---|
| `:core-model` | `com.yuybox.core.model` | 节点/分组/订阅/规则/设置数据模型、协议常量、规则集定义、统一 JSON | `core-model/**` |
| `:core-link` | `com.yuybox.core.link` | 分享链接解析/生成、订阅内容解析（base64/Clash YAML/sing-box JSON）、订阅流量头解析、链接脱敏 | `core-link/**` |
| `:core-config` | `com.yuybox.core.config` | 三内核配置生成、生成期校验、错误定位、脱敏、日志脱敏 | `core-config/**` |
| `:core-backup` | `com.yuybox.core.backup` | 备份包模型、本地备份加解密、恢复差异、WebDAV 客户端 | `core-backup/**` |
| `:app` | `com.yuybox.app` | Android 应用：Room/DataStore、内核会话管理、VpnService、WorkManager、Compose UI、系统集成 | 按子包划分（见下） |
| `scripts/` | — | 可复现构建脚本 | 文档负责人 |

`:app` 内部包：

- `data/` Room 数据库、Repository、DataStore 设置仓库。
- `service/` `YuyBoxService`（前台服务 + CommandServer）、`YuyVpnService`（VpnService + PlatformInterface）、libbox 会话管理、通知。
- `test/` TCP/URL 测速、出口 IP/地区检测。
- `sub/` 订阅更新、规则集下载更新（WorkManager Worker）。
- `ui/` Compose 主题/组件/各屏幕；`ui/state/` ViewModel。
- `system/` 磁贴、桌面小部件、开机启动、快捷方式、深链接。
- `security/` 日志脱敏接入、应用锁、安全屏幕。

**并行开发规则**：任一子代理只修改自己模块/子目录内的文件；跨模块改动先由主协调者更新
契约（本文件 + `core-model`），再通知相关子代理。

## 2. 数据流

EngineSelection 根据全局设置与节点覆盖选择内核。EngineConfigs 分派到各自的生成器，输出 sing-box JSON、Mihomo YAML 或 Xray JSON。VpnService 管理 TUN 和连接归属查询，Mihomo、Xray 使用项目内 JNI 适配层。按应用规则决定进入 VPN 后的出站，系统分应用名单决定哪些流量进入 VPN。下图以 sing-box 为例。

```
链接/订阅/二维码/文件/深链接
        │  core-link（解析，带行号错误）
        ▼
ProxyProfile / ProxyGroup / Subscription / RouteRule
        │  Room（节点、分组、规则、订阅） + DataStore（设置 JSON）
        ▼
Repository（StateFlow，后台线程）
        │
        ├── UI（Compose，LazyColumn 稳定 key、后台过滤防抖）──► 用户操作
        │
        └── ConfigGenerator（core-config，后台线程）
                 │ 模型 + 设置 + 本地规则集清单
                 ▼
            sing-box JSON（校验通过） ──► Libbox.checkConfig 二次校验
                 ▼
        LibboxCommandServer.startOrReloadService(json, override)
                 ▼
        sing-box 内核 ──openTun()──► VpnService.Builder.establish()（VPN 模式）
                 │
                 ├─ CommandClient 流：状态/流量、日志、连接事件、出站延迟
                 └─ PlatformInterface：findConnectionOwner / 网络接口 / 通知
```

## 3. 配置生成管线（`core-config`）

入口：

```kotlin
data class ConfigRequest(
    val profiles: List<ProxyProfile>,
    val groups: List<ProxyGroup>,
    val rules: List<RouteRule>,
    val selectedProfileId: String? = null,
    val settings: AppSettings = AppSettings(),
    val ruleSetDir: String = "/data/user/0/com.yuybox.app/files/rulesets",
    val availableRuleSets: Set<String> = emptySet(),
    val workingDir: String = "/data/user/0/com.yuybox.app/files",
    val platform: ConfigPlatform = ConfigPlatform(),
)

data class ConfigPlatform(
    val isAndroid: Boolean = true,
    val tunAvailable: Boolean = true, // VPN 权限由 App 层检查
)

sealed interface ConfigResult {
    data class Success(
        val json: String,
        val warnings: List<ConfigMessage>,
        val profileTags: Map<String, String>, // profileId -> outbound/endpoint tag
        val groupTags: Map<String, String>,
        val finalTag: String,
        val ruleSetFiles: List<RuleSetFile>, // 生成时引用的本地规则集
    ) : ConfigResult
    data class Failure(val errors: List<ConfigMessage>) : ConfigResult
}

data class ConfigMessage(val code: String, val path: String, val message: String, val hint: String = "")
data class RuleSetFile(val tag: String, val fileName: String, val url: String)

object ConfigGenerator {
    fun generate(request: ConfigRequest): ConfigResult
    fun validate(request: ConfigRequest): List<ConfigMessage>
}
```

生成顺序：校验 → 出站/端点 → 分组 → 入站 → DNS → 路由 → 实验项 → JSON。

### 3.1 唯一性与引用校验

- 每个节点 tag = `p_<id 去连字符>`；每个组 tag = `g_<id 去连字符>`。
- 生成前收集所有 tag，重复直接报错（`DUPLICATE_TAG`）。
- `Rule.outbound` 只允许：`direct`、`block`、`dns`、`proxy`、`profile:<存在 id>`、`group:<存在 id>`；
  组必须是 SELECTOR、URL_TEST 或 CHAIN（`FOLDER` 不能作为出站，报 `GROUP_NOT_OUTBOUND`）。
- 规则引用不存在的出站 → `MISSING_OUTBOUND`，**在配置生成阶段拦截**，不交给内核。
- 链式代理 `detourProfileId` 必须存在且不能形成环（`DETOUR_CYCLE` / `MISSING_DETOUR`）。
- 选中节点不存在/已禁用 → `NO_ACTIVE_PROFILE`。
- 协议不支持的传输（如 `network=xhttp`）→ `UNSUPPORTED_TRANSPORT`，附可读说明。
- 规则所需的 SRS 缺失或校验不通过时，连接准备阶段尝试重新下载。仍不可用时阻止生成，返回 RULESET_MISSING。
- 规则集有效标签从 `availableRuleSets` 判断；本地路径 `ruleSetDir/<fileName>`，只生成
  `type: local, format: binary` 的 rule_set。

### 3.2 模式语义

| 模式 | 路由结果 | 规则是否生效 | UI 提示 |
|---|---|---|---|
| GLOBAL | `final = 当前节点/组`，不输出用户规则 | 不生效 | 设置页与首页明确提示「全局模式下自定义路由规则不生效」 |
| RULE | 先按 `sortOrder` 输出启用规则，再按设置输出绕过局域网/绕过大陆，`final = 当前节点/组` | 生效 | 正常 |
| DIRECT | `final = direct`，不输出用户规则 | 不生效 | 明确提示「直连模式全部流量直连，规则不生效」 |

`proxy` 引用解析为当前最终出站 tag；`finalTag`：

- 选中节点所在组为 `URL_TEST` → 组 tag（自动挑延迟最低节点）；
- 选中节点所在组为 `SELECTOR` → 组 tag（默认选中该节点）；
- 否则 → 该节点 tag。

### 3.3 入站

- VPN 模式生成 `type: tun`：`address` 固定 `172.19.0.1/30`，IPv6 开启时加
  `fdfe:dcba:9876::1/126`（PROXY_ONLY 另加 `route_exclude_address: fc00::/7, fe80::/10`）；
  `auto_route: true`、`mtu`、`stack: system|gvisor|mixed`、`sniff` 来自设置。
  该地址是已知坑「按应用路由必须命中」的关键：libbox 的 `MyInterfaceAddress()` 取自 TUN
  选项的 Inet4/Inet6Address，Java 侧 `openTun` 必须把这些地址原样加到 VpnService.Builder。
- 本地 `mixed` 入站（`127.0.0.1:<port>`；局域网共享时 `0.0.0.0:<port>` 并可带用户名密码）。
- PROXY_ONLY 服务模式不生成 tun，仅 mixed 入站。

### 3.4 出站 / 端点映射（sing-box 1.14.12）

| 协议 | 配置形态 | 关键字段 |
|---|---|---|
| shadowsocks | outbound | method/password/plugin/plugin_opts/udp_over_tcp/multiplex |
| vmess | outbound | uuid/security/alter_id/tls/transport/multiplex |
| vless | outbound | uuid/flow/tls（utls/reality/ech）/transport |
| trojan | outbound | password/tls/transport |
| hysteria | outbound | up_mbps/down_mbps/auth_str/obfs/tls/network |
| hysteria2 | outbound | password/obfs/up_mbps/down_mbps/tls/server_ports/hop_interval |
| tuic | outbound | uuid/password/congestion_control/udp_relay_mode/zero_rtt_handshake/tls |
| wireguard | **endpoint** | address/private_key/peers/mtu/reserved/peers.allowed_ips |
| anytls | outbound | password/tls |
| naive | outbound | username/password/tls/quic |
| ssh | outbound | user/password/private_key/host_key |
| socks | outbound | version/username/password/udp_over_tcp |
| http | outbound | username/password/tls/path/headers |
| direct/block/dns | 内置出站 | `{"type":"direct","tag":"direct"}` 等 |

公共字段：`detour`（来自 `detourProfileId` → 其 tag）、`multiplex`（`mux=smux|yamux|h2mux`）、
TLS（`enabled/server_name/insecure/alpn/utls{fingerprint}/reality{public_key,short_id}/ech`）。
传输：`ws/path+headers+early_data`、`grpc/service_name`、`httpupgrade/path+host`、`http`、`quic`。
**XHTTP**：sing-box 1.14.12 无此传输（`transport/` 中只有 HTTP/WS/gRPC/QUIC/HTTPUpgrade），
解析器保留节点并给出明确不支持提示，生成配置时报错，不得静默改成其他传输。

分组：`selector`（`outbounds` 为成员 tag）与 `urltest`（`outbounds`、`url`、`interval`、
`tolerance`）。另生成内部自动测速组 `YT_AUTO_GROUP_TAG = "yuy_auto"`（包含全部节点出站）用于
URL 测速结果回传；`urlTest("yuy_auto")` 触发全量测速，延迟从 `CommandOutbounds` 流读取。

### 3.5 DNS（1.14 新格式）

```
servers:
  remote (type=udp|tcp|tls|quic|https, server, server_port, path, tls, detour=proxy tag)
  direct (... detour=direct)
  fakeip (type=fakeip, inet4_range=198.18.0.0/15, inet6_range=fc00::/18)   // fakeIp 开启时
rules:
  query_type AAAA + ipv6 禁用策略 -> action predefined, rcode NOERROR（返回空答案）
  用户 DNS 规则 -> action route, server=direct/remote
  fakeip 开启 -> query_type A,AAAA -> action route, server=fakeip（用户规则之后）
final: remote/direct（来自 finalTarget，DIRECT 路由模式强制 direct）
strategy: prefer_ipv4|prefer_ipv6|ipv4_only|ipv6_only（来自 dns.strategy 与 ipv6Mode）
independent_cache/cache 通过 disable_cache 控制
```

`route.default_domain_resolver` 指向解析代理服务器域名的 DNS 标签；DNS 的 `detour` = `proxy`
时使用最终出站 tag（实现「域名解析走指定出站」）。

### 3.6 路由规则映射

| RuleType | JSON 条件 |
|---|---|
| DOMAIN | `domain: [..]` |
| DOMAIN_SUFFIX | `domain_suffix: [..]` |
| DOMAIN_KEYWORD | `domain_keyword: [..]` |
| DOMAIN_REGEX | `domain_regex: [..]` |
| IP_CIDR | `ip_cidr: [..]` |
| PORT | 纯数字 → `port`；`a-b` → `port_range` |
| PROTOCOL | `protocol: [..]` |
| INBOUND | `inbound: [..]` |
| GEOSITE | `rule_set: ["geosite-<name>"]` |
| GEOIP | `rule_set: ["geoip-<name>"]` |
| PACKAGE | `package_name: [..]`（Android，需 `find_process: true`） |
| UID | `user_id: [..]`（Android，需 `find_process: true`） |

动作统一为 `{"action":"route","outbound":"<tag>","invert":...}`
（`block` → `{"action":"reject"}`；`dns` 出站 → `{"action":"route","outbound":"dns-out"}` 内置 DNS 出站）。
内置规则：`bypassLan` 生成 `ip_cidr` 私网段（RFC1918 + 链路本地，`LanBypassRules` 三核同一常量）
→ `direct`（位于用户规则之后；不再用内置 `ip_is_private`）；
`bypassCn` 生成 geosite-cn → direct、geoip-cn → direct，需要一个**已缓存**的
`geosite-geolocation-!cn`? 不——直接查 `geosite-cn` 与 `geoip-cn`，未缓存则跳过并警告。
`route.find_process = true`（VPN 或存在 PACKAGE/UID 规则时），`auto_detect_interface: true`。

## 4. libbox 集成（`:app`）

初始化：`Application.onCreate` 中 `Libbox.setup(SetupOptions(...))`。
`basePath = filesDir`（unix socket `command.sock` 也在此），`workingPath = filesDir`，
`tempPath = cacheDir`，`logMaxLines`，`appVersion`，`appMarketingVersion`，`debug`。
端口 0 时 CommandServer/CommandClient 走 unix socket，无网络暴露。

`YuyBoxService`（前台服务）：

1. `Libbox.newCommandServer(handler, platformInterface).start()`。
2. `Libbox.newCommandClient(clientHandler, CommandClientOptions(commands = [Status, Group, Log,
   Connections, Outbounds], statusInterval = 500ms)).connect()`。
3. 后台线程调用 `server.startOrReloadService(json, OverrideOptions)`；VPN 模式下先
   `VpnService.prepare()`，用户同意后启动 `YuyVpnService`。
4. 停止：`server.closeService()`、`client.disconnect()`、关闭 tun fd、停前台服务。
5. 网络切换：`ConnectivityManager.registerDefaultNetworkCallback` → 更新 `PlatformInterface`
   的默认网络并 `server.updateWIFIState()`，让内核重新绑定底层网络。
6. 断线检测：CommandClient `disconnected` 回调 + 状态心跳超时 → 触发自动重连（指数退避，
   取消/用户断开时停止）。

`YuyVpnService : VpnService(), PlatformInterface`：

- `openTun(options)`：按 `TunOptions` 的地址/路由/MTU 构建 `VpnService.Builder`；
  分应用策略在这里应用（来自设置，与路由规则里的 PACKAGE 规则不同）：
  ALLOWLIST → `addAllowedApplication`，DENYLIST → `addDisallowedApplication`（自家包始终排除）；
  `allowBypass` 来自设置；`setHttpProxy` 可选；`establish()` 后保存 `ParcelFileDescriptor`。
- `findConnectionOwner(...)`：API 29+ 用 `ConnectivityManager.getConnectionOwnerUid`，低版本用
  `Libbox.findConnectionOwner`；用 `PackageManager.getPackagesForUid` 填包名，返回
  `ConnectionOwner(userId, userName = 首个包名, processPath = "", androidPackageNames)`。
- `getInterfaces()`：枚举 `ConnectivityManager.allNetworks` 的链路属性 + `NetworkInterface`，
  返回 `NetworkInterfaceIterator`（名称、索引、MTU、地址、flags、类型、DNS、网关、metered）。
- `startDefaultInterfaceMonitor`：注册默认网络回调，调用
  `listener.updateDefaultInterface(name, index, isExpensive, isConstrained)`。
- `usePlatformAutoDetectInterfaceControl = true`，`autoDetectInterfaceControl(fd) = protect(fd)`。
- 其余 SSH/Shell/Bridge/邻居发现/通知相关方法返回 false/null 或空实现（非本机所需）。

**已知坑落实**：TUN 配置地址必须是 `172.19.0.1/30` + `fdfe:dcba:9876::1/126`；`openTun`
必须把这些 `TunOptions.inet4Address/inet6Address` 加进 `VpnService.Builder`。libbox 内部
`myTunAddress` 由 TUN 选项生成，`Router.isLocalSource` 才认可来自 TUN 的源地址，进而
`searchProcessInfo` 才会调用 `findConnectionOwner`。验收时日志应出现
`found package name: ...` 或 `found user id: ...`。

## 5. 存储

Room 表：

- `profiles`：`id` PK、`payload`（完整 `ProxyProfile` JSON，AES-GCM Keystore 加密）、
  `name`、`type`、`sortOrder`、`groupId`、`subscriptionId`、`updatedAt`。
  名称/类型明文索引用于快速列表；筛选在内存 + 后台 Dispatchers.Default。
- `groups`：`id` PK、`payload`（加密）。
- `rules`：`id` PK、`payload`（加密，升级时迁移旧明文记录）。
- `subscriptions`：`id` PK、`payload`（加密，包含 URL）、`name`、`lastUpdatedAt`。
- `latency`（可选缓存）：`profileId` PK、`tcpMs`、`urlMs`、`testedAt`。

DataStore Preferences：`app_settings_json`（`AppSettings` JSON）。订阅 URL、WebDAV 密码若写入
设置，由 `SecretCipher` 在序列化前加密（不落明文）；导出/备份必须显式解密或要求口令。

## 6. 后台任务

- `SubscriptionUpdateWorker`（WorkManager，周期 ≥ 24h 可配，约束联网）：
  逐个订阅下载（ETag/If-Modified-Since）→ 解析 → 对比旧节点 → **事务内**替换该订阅的节点；
  失败不动旧数据，只写 `lastError`。手动节点（`source=MANUAL` 且 subscriptionId=null）
  永远不被订阅更新触碰。
- `RuleSetUpdateWorker`：每 12 小时从固定 HTTPS 源刷新已缓存的 SRS。校验类型和完整结构，将来源与标签绑定到本地摘要，原子替换文件。失败保留旧版。未被引用的 GFW 及其属性缓存不再刷新。
- GeoDataUpdateWorker 每 12 小时检查 DAT。自动模式先走系统默认网络，传输失败且本应用已连接时尝试当前代理。强制代理与强制直连不切换通道。可选镜像只提供 DAT 文件，校验值仍来自官方源。
- 无空闲轮询；UI 统计刷新由 CommandClient 状态流驱动并节流到 500ms–1s；
  日志使用有界队列（RingBuffer），超出上限丢弃最旧行。

## 7. 测试与验收

- 纯 JVM 单元测试：`core-link`（逐协议链接、URL 编码、IPv6、空格/特殊字符名、错误定位、
  Clash/JSON/base64 订阅、subscription-userinfo 头）、`core-config`（golden JSON、引用校验、
  模式语义、DNS 生成、脱敏）、`core-backup`（加解密、差异）。
- 设备实测：安装 arm64 release APK；VpnService 授权；连接后 `adb shell`/UI 检查出口 IP、
  DNS、UDP（如 `curl`/`ping` 受限时用 App 内出口检测）、按应用规则命中日志、备份恢复、
  订阅更新、负向用例。
- 性能：冷启动（`am start -W` + logcat 首帧）、1000 节点配置生成耗时（JUnit 基准）、
  5000 节点列表滚动（设备上 macrobenchmark 或 jank 统计，若无法执行则如实标注）、
  空闲 CPU/内存（`dumpsys meminfo`/`top`）。

## 8. 已知内核限制

- sing-box 1.14.12 不支持 XHTTP 传输 → 保留解析、生成时明确报错（降级）。
- tsubasa endpoint：仅预留类型与扩展接口，等待从用户私有分支移植（未实现）。
- 设备实测需要真实节点凭据；仓库只含假凭据测试，真实连接验收在设备上用测试凭据完成，
  测试日志与仓库不保留真实凭据。
