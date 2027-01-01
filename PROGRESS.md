# 进度（PROGRESS）

## 2.0.0 全运行模式整合（本次自动接续，进行中）

- 本次接续起点 `276678b`，本地/远端一致；`859f875` 已提交统一模式枚举与重复 gate 防护，`276678b` 已补齐 legacy/sequenced gate 清理。遗留 `RootPolicy.kt` 由配置线接管，不重复已完成实现。旧 CI `53048228825` 仅属于 `147498d`，不能作为本批通过证据。
- 按最新用户要求分六线并行：三核配置、各模式防火墙、Android 一键启停、统一界面、三核 CLI/CI、eBPF 后端。保留失败阻断、所有权与精确清理；root 设置在会话副本中隔离，保留用户原偏好。
- 本批全部功能与 CI 验证结束后只交付一个最终测试包，不逐线取包，不等待中间真机反馈。原生 eBPF 能力正在按固定上游与真实后端核实，不能以改名或静默切换冒充支持。

## 2.0.0 root TPROXY 阶段一

设计：[方案与状态机](docs/2.0.0-root-tproxy-design.md)。实现：独立 root 前台面板、su 权限适配、sing-box CLI、IPv4 TCP/UDP TPROXY、UID 名单/路由编译、持久阻断与残留清理（失败先阻断再终止旧 CLI，部分持久化失败保留归属；探测中断残留可清理，清理不依赖完整 TPROXY 能力）、VPN/守卫双向门禁（含 TUN 建立前复检）、包变更广播阻断。无 root 且无残留时停止 root 不申请 su，不阻塞普通连接。重新探测失败或通知拒权时，有归属会话先走阻断流程并保留清理责任；启动或重建中服务销毁也会使监督心跳失效。无归属故障明确显示未接管。显式停止会取消迟到的配置编辑，禁止自动复活；活动 root 配置编辑/模式切换走独立串行重建，规则编辑器按 root UID 策略预检。root 编译使用本次实际 TPROXY 入站清单，普通仅代理模式与用户标签校验继续生效。运行确认核对私有链完整内容/顺序、首条挂接、路由和监听；规则缺失/插前不会只凭监听就报就绪，阻断时先补回首条守卫与 DROP；查询失败保留清理归属与阻断，不报告成功。默认关闭，既有 VpnService 继续默认运行。Mihomo/Xray、IPv6 代理、FakeIP、mixed/LAN 分享、endpoint、root TUN/REDIRECT/eBPF 明确拒绝；root 遥测/自动健康切换/现有 VPN 拨测暂不提供。组合及错误码见 FEATURE_MATRIX 与设计矩阵；最终 CI 强制要求 root 原生配置证据。[验证步骤与 ROOT_* 日志关键字](docs/2.0.0-root-tproxy-validation.md)；真机全部待验，新增 root 原生配置摘要纳入最终证据门禁并随包保存四 ABI ELF 摘要；CI 结果只以最终 HEAD 原始产物为准，旧测试数字不沿用。


> 每次发版请同步更新本文件、`FEATURE_MATRIX.md` 与 `README.md`。

## 1.0.18 开发分支

当前分支 fix/1.0.18 使用 sing-box 1.14.12、Mihomo v1.19.36 和 Xray v26.12.22。「我的」分七组，常用入口置顶。规则页提供分类模板、手动模拟和连通性自检。代码与测试范围见 [审计表](docs/1.0.18-audit.md)，设备待验项目见 [验证清单](docs/1.0.18-validation.md)。核对 CI 时要使用与被测 APK 一致的完整提交号。

## 历史状态（v1.0.3，含 2026-12 全仓审计修复 + 残留修复 + 启动闪退修复）

- 内核：sing-box **1.14.11**（`scripts/build-libbox.sh` 唯一构建入口，GitHub Actions 从源码构建并缓存）。
- 协议：Shadowsocks（含 2022/插件）、VMess、VLESS（Reality/Vision/WS/gRPC/HTTPUpgrade/HTTP）、Trojan、Hysteria、Hysteria2、TUIC、WireGuard endpoint、AnyTLS、Naive、SSH、SOCKS、HTTP；XHTTP/kcp 保留节点并标 `unsupportedReason`，配置生成阶段拦截。
- 核心能力：订阅（plain/base64/Clash/sing-box JSON/SIP008）、测速（TCP/URL）、路由（全局/规则/直连 + 无条件 hijack-dns）、两套按应用代理、DNS（远程/直连/FakeIP/规则）、TUN、日志（脱敏、自增 id、贴底跟随）、备份（加密/WebDAV/安全字段默认不导入）、系统集成（通知/磁贴/小部件/开机自启/深链接）、检查更新、配置预览。
- 安全：receiver 全部非导出；toggle 走独立非导出 receiver + Mutex；WebDAV 拒绝 http Basic、上传强制加密；日志/预览脱敏补充 passphrase、Authorization/Cookie 冒号形式与裸密钥；恢复备份安全字段默认不导入。
- 稳定性：reload 自激循环已修（disconnected 只重连 CommandClient、epoch 标志、sessionMutex、遥测降级不停隧道）；reload 300ms 防抖、同 hash 跳过、logLevel 不 reload、同组选节点走 selectOutbound。
- 网络：底层网络监控改为 `registerNetworkCallback(INTERNET + NOT_VPN)`，优选 VALIDATED，`name:index` 去重，`setUnderlyingNetworks`，`addDnsServer` 失败日志。

## v1.0.3 启动闪退修复

- 根因：`MainViewModel` 在 `init` 中启动 `collectServiceState()`，`ServiceState.status` 的首个 `STOPPED` 值会同步进入收集器并执行 `lastReloadHash = null`；该属性的 setter 访问 `reloadHashes`，而 `reloadHashes` 当时声明在 init 之后尚未初始化，导致启动时 NPE 闪退。已把 `reloadHashes` 初始化移到 init 之前。
- 回归：`HashesTest`、`ReloadHashTrackerTest`、全部 231 个单测通过；lint、`assembleDebug` 通过；CI `build`（含签名 Release、tag 版本/versionCode 断言）与 release job 通过。

## 2026-12 残留修复（v1.0.2）

- **深链接安全**：`yuybox://toggle|on|off|import|subscription|profile` 一律进入确认弹窗（`UiState.pendingDeepLink`），确认前/应用锁未解锁/设置未加载时绝不执行；网页 BROWSABLE 入口走同一策略（`DeepLinkPolicy` + `DeepLinkPolicyTest`）。
- **订阅 detour 重映射**：`SubscriptionIds.profileId` 纳入 detour 目标；`replaceSubscriptionProfiles` 使用 `remapForSubscription` 重映射节点 id 与 `detourProfileId`；新增 `ChainSubscriptionConfigTest`（链式订阅导入后配置 detour 指向正确出站）与 `SubscriptionIdsTest`。
- **versionCode**：由 tag 版本号派生 `major*10000+minor*100+patch`（`Versioning` + `VersioningTest`），CI 断言 VERSION_NAME 与 VERSION_CODE，`scripts/build-release.sh` 同步注入版本。
- **hop_interval 与证书 pin**：`normalizeHopInterval` 保留单位（30s 不再剥成 30）；Clash/链接 hex/冒号 SHA-256 pin 转 base64 SPKI；`LinkBuilder` 导出 `pinSHA256`/`pcs`；VLESS/Trojan 解析 pin。
- **reload 幂等与 hash**：ACTION_START 幂等检查移入 `sessionMutex` 锁内复查；ViewModel reload hash 改 SHA-256（`Hashes`/`ReloadHashTracker`），失败清空可重试；`YuyVpnService` reload 失败恢复旧配置时记录旧 hash。
- **日志**：批内/跨批时间戳严格递增；重连前清非 pinned 防止重放重复；pinned 行数上限 200；`applyLogLevel` 运行中即时生效（无需 reload）。
- **其他**：底栏会话总量改 `formatBytes`；FakeIP 豁免移到用户规则之前（golden 重新生成）；`headerType=http` 与 VLESS `encryption` 非 none 标 unsupported；恢复备份隔离订阅 URL（`RestorePolicy.mergeSubscriptions`）；README 单测分项数字对齐；矩阵 R6/R7 按真机实测更新；删除 docs/ 幻影引用。

## 测试与验证（v1.0.1）

- 单元测试（开发容器内 `./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest` 通过）：core-link 102、core-config 51、core-backup 47、app 31，共 **231** 全部通过；Android lint 与 `assembleDebug` 通过。
- GitHub Actions（v1.0.1 标签）：`build`（libbox 源码构建/缓存 → 单测 → lint → 签名 Release → 版本断言 → apksigner verify）与 `release`（挂载三个 ABI APK 到 Release）均成功。
- 真机（Xiaomi 24031PN0DC / Android SDK 37，v1.0.1 签名包覆盖安装、数据保留）：
  - 直连模式静置 60 秒（最终版日志 `/sdcard/yuybox-logs-1798292212253.txt`，21:34:13–21:36:52）：
    - `sing-box started: source=ACTION_START` 仅 1 次；`tun interface registered: tun0`、`tunnel started: tun=tun0`；
    - `sing-box reload` / `reload requested` 0 次；tun1 0 次；
    - 508 条 `inbound/tun[tun-in]: inbound connection`、799 条 `router: found package name`、473 条 `outbound/direct`；
    - Quetta 加载 example.com 正常。
  - 切到规则模式（`/sdcard/yuybox-logs-1798293123400.txt`）：
    - `reload requested: source=ACTION_RELOAD` 1 次；`sing-box reload: source=ACTION_RELOAD`；
    - `tun interface registered: tun1`、`sing-box reload finished: source=ACTION_RELOAD, tunnel=(tun1)`；
    - 会话计时与流量连续（reload 后继续增长），无失败恢复；
    - 430 条 TUN inbound、691 条进程命中、68 条 `outbound/vless`、362 条 `outbound/direct`。
  - 规则模式走「日本大阪」VLESS：浏览器 `ipwho.is` 返回节点出口（公网出口 IP 已脱敏；此前一版日志：TUN TCP 294、DNS 86、outbound/vless 180、进程命中 555）。
  - FakeIP 开启：日志 `route(dns-fakeip)`、`198.18.0.2`、`found fakeip domain: <已脱敏域名>`。
  - 启动时内核 `clearLogs` 回调不再清掉 pinned 生命周期行（本次修复），用户手动清空仍清全部。
- 未能在真机完成（如实记录，不用单测冒充实测）：
  - 第三方 App 广播开关 VPN：`android_shell` 工具在本会话被禁用，proot 环境无法执行 `/system/bin/am`（linker 限制），无本地终端 App；仅由 `ManifestSecurityTest`（receiver exported=false）与清单检查覆盖。
  - 链式代理 detour 失效报错：仅由 `ConfigGeneratorTest.auditTransitiveDetourFailurePropagatesNotFallbackToDirect`、`auditUnsupportedReasonProfileIsRejectedAtGeneration` 与订阅回填单测覆盖，未在真机 UI 构造 detour 失效节点。

## 已知未完成 / 降级

- 规则模式出口 IP 与 FakeIP 域名分流需要真实测试节点，本环境无法提供；应用内已提供出口 IP 检测。
- WebDAV 仅实现基本 GET/PUT/PROPFIND/MKCOL；无断点续传与冲突合并。
- 应用锁为 PIN（PBKDF2），非生物识别。
- 规则集仅支持 `.srs` 二进制，不解析 Clash `.yaml` 规则集。
- Redroid 模拟器未在本环境运行；真机验收为主。

## 2026-12 三内核 + 链式代理增强（进行中，未完成）

> 任务起点：HEAD d085e77（v1.0.3）。本轮完成架构摸底、依赖/源码可获取性确认，以及第 6 部分中的两项残留修复；三内核与链式增强主体尚未合入。

### 已确认的环境/现状
- 仓库现有 `:app`、`:core-model`、`:core-link`、`:core-config`、`:core-backup`；sing-box 以 `app/libs/libbox.aar` + `YuyVpnService`（实现 PlatformInterface/CommandServerHandler）接入。
- 现有 VM 统一事件流：`ServiceState.traffic/logs/connections/outboundDelays/...`，由 `MainViewModel` 暴露 `trafficFlow/logsFlow/connectionsFlow`。
- 开发容器 `yuybox-dev`（Docker）JDK21/SDK37/NDK28/Go 仍可用；Mihomo 上游可访问（`https://github.com/MetaCubeX/mihomo.git` tag v1.19.0 可达），Xray 上游网络测试仅完成第一条，尚未验证构建。

### 接口契约（待实现）
- `Engine` 接口：`start/stop/reload/selectOutbound`、流量/连接/日志/延迟事件流；事件统一写 `ServiceState`，UI 不感知内核。
- 节点级字段 `ProxyProfile.engineOverride`（跟随全局/sing-box/Xray/Mihomo）；设置 `AppSettings.defaultEngine`。
- 链式组：`ProxyGroup` 增加 CHAIN 类型与有序 members（节点或组 id）；链是首跳→…→末跳，末跳为出口；生成配置时必须展开为显式出站链，任一跳失效/成环/重复均生成期报错。
- 功能矩阵：按内核分列 protocol/transport/rule/fakeip/per-app/chain/urltest/dns，配置生成前逐节点/逐规则校验，不支持必须报错，禁止静默改语义或 fail-open。
- 新内核配置器：`MihomoConfigGenerator`（YAML）、`XrayConfigGenerator`（JSON）；钉版构建脚本 `scripts/build-mihomo.sh`、`scripts/build-xray.sh`，产物校验/缓存/CI 断言。

### 未开始/阻塞
- 第 1 部分链式代理 UI/模型/生成器/测速/回归测试：未开始。
- 第 2 部分 Engine 抽象与 Sing-box 迁移：未开始（需先抽接口再迁移，保证现有 231 单测+真机行为零回归）。
- 第 3 部分 Mihomo AAR 构建/YAML 生成/TUN/Clash API/随机 secret 遥测：未开始；需先克隆钉版源码并验证 gomobile 构建（ClashMetaForAndroid core 集成方式）。
- 第 4 部分 Xray AAR 构建/JSON 生成/XHTTP/REALITY/MLKEM/Vision/tun2socks/stats API：未开始；注意 Xray 无稳定 Android TUN，需 hev-socks5-tunnel 或等效方案并做 UDP 实测。
- 第 5 部分三内核打包/ABI 分包/CI 三内核版本断言/版本展示：未开始。
- 第 6 部分残留：**已修** auto_connect extra 删除（MainActivity 不再读取任何 auto_connect 启动 extra）；**已修** reloadSession 锁内重入 startSession 的死锁（拆出 startSessionLocked）；**已做** v1.0.2 的订阅 URL 恢复隔离。**待做**：恢复预览明确列出订阅 URL 差异、TUIC/AnyTLS pin 补齐、字段级 validateProfile 兜底、hop_interval 输出前归一化。
- 验收矩阵（三内核×三模式×IP/TCP/UDP/DNS、链式两跳、Xray 独有、Mihomo 独有、内核切换、分应用/FakeIP/绕过局域网、不支持组合报错、覆盖升级）全部未开始；不得用单测冒充。

### 续做顺序建议
1. 先定 `Engine`/`ProxyProfile.engineOverride`/`AppSettings.defaultEngine`/`ProxyGroup.CHAIN` 契约并编译通过（不改现有行为）。
2. 迁移 SingBoxEngine + 回归 231 单测 + 真机直连/规则模式复测。
3. 链式组与 UI（主页/节点页入口、增删拖拽恢复、整链/逐跳测速、主页链路全貌）。
4. 并行 Mihomo、Xray AAR 构建与配置生成器；每内核单独 golden + 生成前矩阵校验。
5. 打包/CI/版本展示/事件流；最后逐项真机验收，未实测项如实列明。

## 三内核 + 链式增强并行线进度（2026-12-27 起）

> 接口契约已落地（commit 316aac1）：`KernelEngine`/`ProxyProfile.engineOverride`/`AppSettings.defaultEngine`、
> `GroupType.CHAIN` + `ProxyGroup.members`、`EngineConfigResult`/`EngineConfigGenerator`/`EngineConfigs`/`EngineSelection`、
> `EngineCapabilities` 桩。选中 CHAIN 组：`selectedProfileId` 可直接为链组 id。
> 每条线在独立 worktree/分支开发，逐单元 commit+push；完成后由主线合并并在下方记录。

### A 线（line-a-chain）链式构建器
- 状态：已合并 main（48333aa，测试在 yuybox-dev 容器通过）；后续合并修正 CHAIN_SELECTED_BY_MEMBER 文案（20d2683）与 B 审计修复合并（b9b6328）。真机未测。
- 已完成：CHAIN 组显式出站链（合成 tag 用 ChainTags、首跳无 detour、后续 detour 指向前跳；组跳/嵌套/节点 detour 冲突/环/重复/失效报错，被引用链整链 Failure 不直连）；规则 group:<chainId> 指向末跳；选中链 selectedProfileId=链组 id；订阅刷新在落库事务内重映射 CHAIN members/规则 profile 引用/选中项；`ChainConfigGeneratorTest`、`ChainSubscriptionRefreshTest`、`ChainUiLogicTest`；独立 ChainBuilderScreen（创建/多跳编辑/长按拖拽重排/保存/设为当前/整链+逐跳测速）、主页链路全貌、Dashboard/Profiles 入口。

### B 线（line-b-engine）Engine 抽象 + SingBoxEngine
- 状态：已合并 main（454a718、22d7812、b9b6328）。审计回归修复（1095192 / b9b6328）：③ 运行中 ACTION_START 恢复热重载（启动前 reloadSession、同引擎 engine.reload 保留 TUN/旧会话、失败恢复旧配置，仅内核变化才拆建）；④ 切内核/reload 失败完整回滚（SessionRollbackSnapshot：ServiceState engine/engineVersion/profileTags/tagProfiles/groupTags/chainHopTags/profileName + currentConfig/currentMeta/currentSettings/hash + 磁盘 active meta/config 一并回滚；损坏/缺失 active meta 明确报错拒绝静默回退）；新增 ActiveSessionStore、SessionRollback 与单测。yuybox-dev 容器 `:app:testDebugUnitTest`、`:app:assembleDebug` 通过。真机数据面（直连静置 60s、规则模式出口/TCP/UDP/DNS、运行中切内核）**未实测**。
- 契约与迁移：详见 08115d4/14cfd8f；`Engine`/`EngineHost`/`EngineEvent`/`EngineFactory`/`EngineRegistry`，SingBoxEngine 承接 libbox；UI 不感知内核；全局 defaultEngine + 节点 engineOverride + 默认内核/版本设置页。

### C 线（line-c-mihomo）Mihomo
- 状态：代码已合并 main（生成器 bfff71f；引擎 aeaf4a2）；容器 `:app:testDebugUnitTest`（C 分支）通过。
- 构建：`scripts/build-mihomo.sh` + `mihomo-jni/`（自建 JNI c-shared，不用 gomobile Java 绑定，规避与 libbox.aar 的 go.Seq 重复类）；在 yuybox-dev 容器实跑 arm64-v8a 成功（libmihomo.aar 13MB，内 libmihomo.so 38.1MiB，SHA256 见构建日志），三 ABI 全量待跑。
- 生成器：`MihomoConfigGenerator`（主线实现，基于 C 的 MihomoYaml/MihomoConfigSupport）：调用 EngineCapabilities.validate；协议 ss/vmess/vless/trojan/hysteria/hysteria2/tuic/wireguard/ssh/socks5/http 映射，AnyTLS/Naive/XHTTP 等由矩阵拒绝；链式 dialer-proxy；select/url-test 组；规则映射/不支持逐条报错；DNS/FakeIP；tun（file-descriptor 0 占位由 JNI 注入）；LAN 无鉴权报错；不写 external-controller/secret、无 0.0.0.0；golden mihomo/chain-two-hop.yaml、clash-import-ruleset.yaml 已在容器生成并通过 EngineGoldenTest。
- 引擎：`app/engine/mihomo/*`（MihomoNative @Keep、ClashApiClient 仅 127.0.0.1+Bearer secret、MihomoSession 随机端口/64hex secret/TUN、MihomoEngine 四路遥测重连不重启内核、MihomoFactory 版本/初始化隔离）；`YuyBoxApp` 已注册 MihomoFactory。测试用纯 JDK ServerSocket 假 HTTP（避免 Android 测试 classpath 无 com.sun.net.httpserver）。自身流量回环由宿主 `excludeSelf`（YuyVpnService addDisallowedApplication 自身包名）避免；真实 protect 回调未实现。

### D 线（line-d-xray）Xray
- 状态：代码已合并 main（生成器 bfff71f；引擎 8af3cfb）；容器 `:app:testDebugUnitTest`（D 分支）通过。
- 构建：`scripts/build-xray.sh` + `xray-jni/`（自建 JNI c-shared，Go 1.27 GOTOOLCHAIN=auto）；yuybox-dev 容器实跑 arm64-v8a 成功（libxray.aar 12MB，libxray.so 35M，SHA256 1a44acc3...），三 ABI 全量待跑。
- 生成器：`XrayConfigGenerator`（主线实现）：vless（flow/encryption/xhttp/ws/grpc/httpupgrade/kcp/reality+tls 字段）、vmess、trojan、shadowsocks/2022（插件不支持报错）、socks/http、wireguard、hysteria2（protocol=hysteria+version=2+hysteriaSettings），协议不支持/字段缺失/HTTP2/QUIC 传输/allowInsecure/SPKI pin/ECH 不支持等显式报错；链式用 `streamSettings.sockopt.dialerProxy`（v26.9.30 已移除 proxySettings）；规则映射（DOMAIN/SUFFIX/KEYWORD/REGEX/IP/PORT/NETWORK/INBOUND/GEOSITE/GEOIP 等，PACKAGE/UID/invert 报错）；DNS（UDP/TCP/HTTPS/QUIC+local，DoT 报错；FakeDNS + sniffing fakedns；DNS 规则映射）；TUN inbound `tun-in` + mixed 入站 + stats:{} + policy 统计开关；golden xray/chain-two-hop.json、xhttp-vless-encryption.json 已生成并通过 EngineGoldenTest。
- 引擎：`app/engine/xray/*`（XrayNative、XrayEngine 原生 TUN fd 经 env、stats 轮询、不支持 selectOutbound/urlTest/connections 明确抛错不造假、reload 复用 TUN 失败回滚；XrayFactory 版本/初始化隔离），`YuyBoxApp` 已注册 XrayFactory；原生 TUN 取代 tun2socks（TCP/UDP/ICMP 由 Xray proxy/tun + gVisor 提供），真机 UDP 待实测。

### E 线（line-e-matrix）功能矩阵与生成前校验
- 状态：已合并 main（e0c8af5）；yuybox-dev 容器 `:core-config:test` 通过（89 tests，随后含 golden 共 136 tests 通过）。
- 内容：EngineCapabilities/EngineCapabilityMatrix/EngineValidator；矩阵校验测试（数量以 1.0.8 测试结果为准）；按协议/传输/TLS/规则/能力/DNS 分列三内核支持/部分/不支持与证据；生成器集成方式 errorsOf/warningsOf；矩阵摘要 core-config/src/test/resources/engine-capability-matrix.md（待同步 FEATURE_MATRIX.md）；sing-box 生成器尚未直接调用矩阵（保持原有 validateProfile 行为）。

### F 线（line-f-packaging）打包/CI
- 状态：已合并 main（2219026，冲突与 B 引擎合并解决；导入冲突 a0e5038 修正）。容器 `:app:testDebugUnitTest :app:assembleDebug` 通过（使用 arm64 AAR）；三 ABI 全量 AAR 与 release 包待构建。
- 内容：三内核 AAR 依赖（libbox/libmihomo/libxray）；CI 三内核分别构建+缓存（脚本 hash）、失败即红、AAR 三 ABI 断言、APK 每 ABI 仅含对应 ABI 三内核 so、apk-sizes 报告；BuildConfig LIBBOX/MIHOMO/XRAY_VERSION；设置页/关于页三内核版本与默认内核说明；日志头/启动行含 engine=<wire> version=...；scripts/assert-kernel-versions.sh、assert-kernel-aars.sh、verify-apk-abis.sh。

### G 线（line-g-tests）测试与验收
- 状态：已合并 main（bec8fc3、8151b0b）；容器 `:core-config:test` 通过（含 EngineGoldenTest/EngineSelectionTest）。golden 已生成：singbox/chain-two-hop.json、mihomo/chain-two-hop.yaml、mihomo/clash-import-ruleset.yaml、xray/chain-two-hop.json、xray/xhttp-vless-encryption.json。
- 内容：ACCEPTANCE.md 验收矩阵（当前均未实测）、EngineFixtures/EngineGoldenTest/EngineSelectionTest、scripts/validate-kernel-configs.sh（官方二进制 check，缺失 SKIP 不伪造）、scripts/acceptance/* 与 evidence/ 模板。真机/Redroid 取证未做。

### H 线（line-h-residuals）残留收尾
- 状态：全部完成并合并 main（8e9c1b0、eb4d598、5de9b61、9fffc4b/ff13c80）。
- 单元 1：恢复预览列订阅 URL 脱敏差异（默认保留旧值，勾选敏感字段后替换）。单元 2：TUIC/AnyTLS 证书 pin 解析/导出。单元 3+4：validateProfile 字段级兜底、共享 normalizeHopInterval 输出前归一化、URL_TEST/settings 基本校验。
- 回归修复：Clash VMess security:tls 无 cipher 不再误杀（显式 cipher 仍校验，buildOutbound 输出 auto+TLS）；选中节点 groupId 指向 CHAIN 组报 CHAIN_SELECTED_BY_MEMBER，不再产生悬空 finalTag；ConfigGeneratorTest 两个回归用例；容器 core-link/core-config/core-backup 通过。

### 构建纪律与环境（重启后必读）
- 所有 Gradle/Go/gomobile 构建与测试**只在开发主机 yuybox-dev 容器执行**，手机 proot 本地禁止构建（手机只做编排、读写代码、git 提交推送）。
- 连接方式：手机通过本机已保存的开发主机连接脚本进入 `yuybox-dev` 容器（**主机地址、SSH 端口、用户名与凭据不写入文档**；容器内 `/workspace/repo` 为从 GitHub 拉取的最新仓库，`app/libs/libbox.aar` 已从 `/workspace/libbox.aar` 复制）。
- 容器资源：1 vCPU、约 1.5GB 可用内存 + 6GB swap、约 5GB 磁盘。构建必须**串行**：一次只跑一个 Gradle 或 Go 进程；Gradle 用 `--no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1200m -XX:MaxMetaspaceSize=512m"`；Go AAR 三内核逐个（每内核三 ABI 内逐个）构建；构建前 `free -m`/`df -h`，不足先降并行/清理生成目录（不要乱删源码）。
- 流程：手机提交分支并 push → 容器 `git fetch origin` 后 checkout 分支或主线的指定 commit → 容器构建/测试 → 失败日志回传对应子代理修复 → 通过后主线合并 main 并更新 PROGRESS。

## 2026-12-27 三内核 + 链式增强最终汇总（构建/配置层完成，真机数据面未实测）

### 各线产出与提交
- A 链式：`line-a-chain`（913a679、59402d5 合并 main）→ main `48333aa`；CHAIN 显式出站链、订阅 remap、链式构建器 UI、整链/逐跳测速、主页链路全貌与回归测试；后续 `20d2683` 统一 CHAIN_SELECTED_BY_MEMBER。
- B Engine：`454a718`/`22d7812` 合入；审计回归 `1095192`→`b9b6328` 合入（ACTION_START 热重载恢复、切内核/reload 完整回滚+磁盘 meta 回滚、损坏 meta 明确报错）。
- C Mihomo：引擎 `aeaf4a2`；构建脚本/`mihomo-jni/` 从 `line-c-build` 合入（6a1dc9c/5c54c23）；生成器（主线实现）`bfff71f`。
- D Xray：引擎 `8af3cfb`；构建脚本/`xray-jni/`（4e8f9a3/ecebf7f）；生成器（主线实现）`bfff71f`。
- E 矩阵/预检：`e0c8af5` 合入；矩阵校验测试（数量以 1.0.8 测试结果为准）+ 矩阵摘要文件。
- F 打包/CI：`2219026` 合入；三内核 AAR 依赖、CI 构建/缓存/版本/AAR/ABI 断言、设置页/关于页版本、日志头内核标识；R8 JNI keep 与 CI 缓存 key 覆盖 JNI wrapper（`701361f`）。
- G 验收：`bec8fc3` 合入；三内核 golden、引擎选择测试、ACCEPTANCE 矩阵、官方二进制校验脚本与证据模板。
- H 残留：8e9c1b0、eb4d598、5de9b61、9fffc4b 合入；订阅 URL 差异预览、TUIC/AnyTLS pin、字段级校验、hop_interval 归一化、VMess security:tls 修复、CHAIN 选中悬空报 `CHAIN_SELECTED_BY_MEMBER`。
- 主线补充：VLESS Encryption 格式校验（按 Xray 源码）、Mihomo udpOverTcp 默认值修正、生成器内核归属语义、MihomoFactory/XrayFactory 注册、Mihomo/Xray 自身流量 excludeSelf（无 protect 回调）、golden 回填。

### 构建/测试证据（yuybox-dev 容器，详见 evidence/2026-12-27/build-and-validation.md）
- main 全量单测：core-link 104 + core-config 136 + core-backup 50 + app 120 = **410 tests，0 failures/errors/skipped**。
- AAR：libbox 85,780,246（已有）；libmihomo 41,172,660（SHA256 f214f2ed…）；libxray 37,992,987（SHA256 257ec2c9…）；均为三 ABI，自建脚本分别从钉版源码构建（`mihomo-jni`/`xray-jni` 为 JNI c-shared，规避 libbox 的 go.Seq 重复类）。
- Debug 分包 APK：arm64 75,642,908；armeabi-v7a 76,731,702；x86_64 80,458,117 字节，各仅含对应 ABI 的 libbox/libmihomo/libxray。
- 签名 Release 分包 APK：arm64 56,001,241；armeabi-v7a 56,827,523；x86_64 59,983,034 字节；apksigner v2 验证通过，证书 SHA-256 64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0；arm64 包已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.3-arm64-v8a-release.apk`（SHA256 b6229f5f…）。
- 官方二进制配置解析：sing-box check 通过；Xray `run -test` 对 chain-two-hop 与 xhttp-vless-encryption 均 Configuration OK；Mihomo `-t` 对 chain-two-hop 与 clash-import-ruleset 均 test successful（GeoSite/MMDB 加载）。
- 黄金配置：singbox/chain-two-hop.json、mihomo/chain-two-hop.yaml、mihomo/clash-import-ruleset.yaml、xray/chain-two-hop.json、xray/xhttp-vless-encryption.json。

### 尚未完成/未实测（如实）
- 真机/Redroid 数据面全部未实测：手机无障碍「DSH 手机操控」未开、`android_shell` disabled、`mcp__phone__open` 被取消，无法自动安装/操作新 APK；无 Redroid；无真实代理服务端（XHTTP/VLESS Encryption/REALITY/两跳链式）。验收矩阵中三内核×三模式×出口/TCP/UDP/DNS、两跳链式、XHTTP+Vless Encryption 连通、Mihomo Clash 导入+规则集分流、运行中切内核、分应用/FakeIP/绕过局域网、覆盖安装、真机版本/日志头均保持未实测。
- Mihomo/Xray 无 JNI protect 回调，当前通过宿主 excludeSelf 避免回环（应用自身出口检测/订阅更新不走 VPN）；真机需验证并视需要实现 protect 回调。
- Xray 不支持运行时 selectOutbound/urlTest/连接列表，引擎明确抛不支持错误；Mihomo/Xray validateConfig 仅轻量结构校验。
- `ACCEPTANCE.md` 数据面项保持未实测；G 线文档同步已合入（README/FEATURE_MATRIX/THIRD_PARTY）。

## 2026-12-27 审计未闭环项修复（已逐条修 + 回归测试 + 容器验证）

1. **Mihomo GLOBAL 模式实际出站**：`MihomoEngine.startKernel` 在 Clash API 就绪后识别 `mode: global` 并 `PUT /proxies/GLOBAL {"name": finalTag}`（finalTag 为空或 PUT 失败即抛错中止启动，不留半启动内核）；回归 `MihomoEngineTest.globalModeSelectsFinalOutboundOnStart` 断言实际请求与请求体。
2. **Xray/Mihomo 规则默认出站 `proxy`**：`XrayConfigGenerator.resolveRuleRef`、`MihomoConfigGenerator.resolveTarget` 处理 `OutboundRefs.PROXY` → 当前 `finalTag`（Xray final 为 URL_TEST 时用 `balancerTag`）；回归 `EngineAuditRegressionTest.xrayRuleOutboundProxyUsesFinalTag` / `mihomoRuleOutboundProxyUsesFinalTag`；Xray golden 重新生成并官方 `xray run -test` 通过。
3. **exclude-self ALLOWLIST/失败中止/UI 文案**：新增 `VpnTunPolicy`（`SelfVpnPolicy.INCLUDED / EXCLUDED_BY_ALLOWLIST / DISALLOWED_EXPLICITLY`）；ALLOWLIST 下自身不加入 allowed 且绝不再调用 `addDisallowedApplication`；DENYLIST/无 perApp 才显式 disallow，失败 `Log.e` 后抛 `IllegalStateException` 中止 TUN 建立（不吞）；`RoutingScreen` 文案改为 sing-box 自身进隧道、Mihomo/Xray 自身流量直连且出口检测显示直连出口；回归 `VpnTunPolicyTest`。
4. **文档脱敏**：`evidence/2026-12-27/build-and-validation.md` 删除开发主机 IP/SSH 端口行；全仓扫描确认无开发主机 IP/SSH 端口等访问地址（仅保留历史出口 IP（已脱敏）与测试保留地址）。**删除工作树行不等于清除 git 历史**。
5. **版本递增再出包**：默认 `versionName` 1.0.3→**1.0.4**（versionCode **10004**）；yuybox-dev 容器重新构建签名 Release 1.0.4 三 ABI APK：arm64-v8a 56,003,829 bytes（SHA256 `fa389fb7c23132de107f5238164079bcf7d4031b493e7d5b9c5ccacc42f1e2bb`）、armeabi-v7a 56,830,111 bytes（`e02e35e4…a693`）、x86_64 59,985,622 bytes（`57392f9e…7a35`）；apksigner v2 验签通过，每包仅含对应 ABI 三内核 so；arm64 包已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.4-arm64-v8a-release.apk`。
6. **生成器/矩阵一致性**：
   - Mihomo WireGuard 多 IPv4/IPv6 本地地址生成期报 `INVALID_FIELD@profiles[i].fields.localAddress`（不再悬空引用），回归 `EngineAuditRegressionTest.mihomoWireGuardWithMultipleAddressesFailsAtGenerationInsteadOfDangling`；
   - Mihomo reload 为 stop→start（cmfa 禁用 Clash API `/configs`、`/restart`），在 `MihomoEngine.reload` KDoc、reload 前 pinned WARN、README/PROGRESS 明确标注短暂直连窗口；后续方案为 mihomo-jni 增加 `hub.Parse` 进程内热重载并复用 TUN fd；
   - Xray remote DNS 显式路由：新增 `inboundTag=dns-remote` → 最终出站（remote detour=PROXY）/或 direct（非 PROXY/直连模式）与 `inboundTag=dns-direct` → direct 路由规则（利用 Xray nameserver.tag 写入 session inbound tag），防止 remote DNS 直连泄漏；回归 `EngineAuditRegressionTest.xrayRemoteDnsIsExplicitlyRoutedThroughFinalOutbound`；Xray golden 已更新并经官方 `xray run -test` Configuration OK；
   - 矩阵与 FEATURE_MATRIX：Mihomo/Xray 证书 pin 改为不支持（SPKI pin 无法安全转换为 DER 证书 pin，生成器/矩阵报错），Mihomo 链式组跳改为不支持（生成器只接受节点跳，报 `CHAIN_HOP_UNSUPPORTED`），与生成器一致；`EngineCapabilitiesTest` 同步。

### 验证结果（yuybox-dev 容器）
- 全量单测：core-link 104 + core-config 142 + core-backup 50 + app 125 = **421，0 失败/0 错误/0 skip**（审计前 410，新增 11 个回归用例）。
- 官方二进制配置解析复测：sing-box `check` 通过；Xray 26.9.30 `run -test` 对更新后的 chain-two-hop.json 与 xhttp-vless-encryption.json 均 `Configuration OK`；Mihomo v1.19.0 `-t` 对 chain-two-hop.yaml `test is successful`。
- 真机/Redroid 数据面仍未实测（手机无障碍未开、android_shell disabled、phone open 被取消、无 Redroid、无真实代理服务端），验收矩阵保持“未实测”。


## 2026-12-27 1.0.4 安装后闪退修复（1.0.5）

- 反馈：1.0.4 签名包安装后启动即闪退（打不开）。
- 定位：`YuyBoxApp.onCreate` 原先调用 `EngineRegistry.initializeAll(this)`，会在进程启动时依次初始化三个内核工厂并加载 `libbox.so`（gomobile）+ `libxray.so`/`libmihomo.so`（自建 c-shared Go runtime）；三个独立 Go runtime 在同一进程启动阶段同时加载触发原生崩溃。命令行/单测无法覆盖 Android 进程启动，因此此前未暴露。
- 修复（commit f40f909）：`YuyBoxApp.onCreate` 只注册 `SingBoxFactory`/`XrayFactory`/`MihomoFactory`，不再调用 `initializeAll`；各引擎原生库改为按需加载——在连接/配置预览/切换内核时由 `EngineRegistry.ensureInitialized(engine, context)` 初始化，失败仍只记录 `initError` 不拖垮 App。默认 sing-box 路径、设置页版本展示（回退常量）与预览/连接校验保持原有接口。
- 版本：默认 versionName 1.0.4 → **1.0.5**（versionCode **10005**）。
- 容器验证（yuybox-dev）：全量单测通过（core-link 104 / core-config 142 / core-backup 50 / app 125 = 421）；`:app:assembleRelease` 成功，签名 1.0.5 APK：arm64-v8a 56,003,725 bytes（SHA256 `3e6cd9f465ad04e4a350bc6f247cf124ca711193f8313e7b19aed849d7a76a8d`）、armeabi-v7a 56,830,007 bytes（`f0352428…fb01`）、x86_64 59,985,518 bytes（`8e87056a…3770`）；apksigner v2 验签通过；arm64 包已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.5-arm64-v8a-release.apk`。
- 未实测声明：启动修复需用户在真机覆盖安装 1.0.5 后验证；当前手机无障碍“DSH 手机操控”仍未开启、`android_shell` disabled、`mcp__phone__open` 被停止，无法自动安装/启动验证。若 1.0.5 仍崩溃，需要提供 logcat/tombstone 或开启手机操控权限后再定位（可能需进一步把内核原生库隔离到独立进程）；不能把“代码已改为按需加载”写成真机已通过。审计项 1-6 的代码/单测/构建证据见上一节；真机数据面继续未实测。

## 2026-12-27 1.0.5 真机复测反馈与 1.0.6 修复（真机待用户复测）

### 用户 1.0.5 真机反馈（小米 14 Ultra）
- sing-box 正常；运行中切换到 Mihomo 时 App 闪退；重新打开后开启代理（Mihomo）可用，但关闭代理时闪退；Xray 内核启动失败，日志实锤：`xray: start instance: app/dns/fakedns: invalid fakeDNS setting`。
- 结论：懒加载只把崩溃延后；单进程同时加载多个 Go runtime（libbox/libmihomo/libxray）在切换时仍崩；Mihomo stop 有 TUN fd 双关/重复 stop/遥测竞态问题；Xray FakeIP 生成格式不符合 26.9.30。

### 1.0.6 修复（commit 范围见 fix/engine-isolation-1.0.6 → main）
1. **内核进程隔离方案（评估后选用户允许的进程重启方案）**：完整「每内核独立进程 + IPC 传 TUN fd/控制指令」需要重写 VpnService/ServiceState/EngineCommands/UI 状态与日志桥，风险与改动量过大；采用用户允许的另一方案——**切内核强制重启 App 进程**：
   - `EngineRegistry` 记录当前进程已加载的内核原生库（`loadedEngine`），同进程禁止加载第二个内核，返回明确错误；`requiresProcessRestart(target)` 供所有连接/预览路径判断。
   - `EngineProcessPolicy`/`ProcessRestart` + 独立 `:restart` 进程跳板 `EngineRestartActivity`：保存新 active 配置（先向用户确认 VPN 授权若需要）→ 启动独立跳板 → 旧进程停止旧服务并结束 → 跳板拉起新进程 `MainActivity`；新进程只加载目标内核，并通过私有 `auto_connect_after_restart` 标记自动恢复连接。
   - `YuyBoxApp` 在 `:restart` 进程跳过数据库/日志/内核初始化；`MainActivity` 消费一次性标记，`MainViewModel` 在设置加载后自动 `connect()`。
   - 运行中切内核（Settings/节点覆盖/配置变更触发 reload）与「关闭代理后再切内核连接」都走重启；`ConnectionManager.build`/预览在目标内核与已加载内核不同时跳过该进程 native 初始化，交新进程加载，避免同进程多 runtime。
   - 注：切内核时会有一次进程重启/短暂断线并自动重连，不是无感无损热切换；真机需复测。
2. **实时日志落盘（优先完成）**：新增 `logging/PersistentLog.kt`（`PersistentLogCore` 可 JVM 单测）：
   - 所有经 `ServiceState.appendLogs` 的日志实时写入 `files/logs/`，**每行写入并 flush**；按天/大小（2MB）轮转，仅保留最近 3 份；重启不清空；
   - 每次进程启动写 `===== PROCESS START pid=... version=... device=... previousLogFiles=N =====` 进程边界；导出日志（`buildLogExportText`）读取全部保留文件并带文件/进程边界，包含上一进程最后日志，便于 native 崩溃后下次启动导出；
   - `YuyBoxApp.onCreate` 安装 `UncaughtExceptionHandler`：Java 崩溃堆栈同步写入 `[fatal]` 日志并 flush 后再交默认处理器；
   - 内核 start/stop/reload/switch 时序日志 `EngineTrace`：service startEngine/stopEngine/switch、Mihomo/Xray 每个 native 调用前后与返回值、SingBox Libbox commandServer/startOrReloadService/closeService；native 崩溃可从最后一行定位死在哪一步；
   - 日志页/导出说明更新；用户手动清空同时清理落盘文件；`PersistentLogCoreTest` 覆盖轮转保留 3 份、跨天、跨进程边界/崩溃堆栈导出、脱敏、清空。
3. **冷启动恢复漏初始化**：`YuyVpnService.startEngine` 在 create 前通过 `EngineStartup.ensureForStart` 调 `EngineRegistry.ensureInitialized` 并检查 initError（之前冷启动/system 重建服务直接 create 会报「尚未初始化」）；`EngineStartupTest` 覆盖先初始化再 create 与失败原因透传。
4. **Mihomo stop 闪退排查/修复**：
   - 根因之一：mihomo 的 sing-tun 对传入 `file-descriptor` 用 `os.NewFile` 并在关闭时关闭该 fd；原实现把 VpnService 的 fd 直接传入，VpnService/服务层又关闭同一 fd → double-close。`mihomo-jni` 现在启动时 `syscall.Dup` 一份交给 sing-tun，原 fd 只由 Android VpnService 关闭；
   - `MihomoEngine.stop` 用 `AtomicBoolean` 幂等，重复 stop 不再二次执行 native stop/closeTun；JNI `GoMihomoStop` 仅在 running/controller 活跃时 teardown，重复调用无操作；
   - stop 前先取消/关闭 Clash API 流并 `cancelAndJoin` 遥测协程，再 native stop，避免 Go route handler 在 teardown 后回调/竞态；
   - start/stop/reload 全链路 `[ENGINE][mihomo]` 时序日志（含 openTun/native start/stop 前后、返回值）。
5. **Xray FakeIP 修复**：`XrayConfigGenerator` 的 `fakeDns` 从非法 `{"pools":[...]}` 改为 Xray 26.9.30 接受的 `ipPool`/`poolSize` 对象数组；按 queryStrategy 输出 IPv4 池 `198.18.0.0/15`（poolSize 65535）和/或 IPv6 池 `2001:2::/48`（32768），满足 poolSize 约束；新增 `golden/xray/fakeip-dns.json` 与 FakeIP IPv4-only 单测；`xray run -test` 对 FakeIP 开启 golden 与既有 chain/xhttp（关闭）全部 `Configuration OK`（官方 Xray 26.9.30 b26a91d）。
6. **Xray 启动失败透传**：`XrayEngine` 将 native 错误分类为配置解析/FakeDNS/TUN/端口/原生等前缀（含原始错误），pinned ERROR 事件 + 服务 `serviceError` 展示完整原因（不再只有「启动失败」），并写入落盘日志；`XrayEngineTest` 既有断言通过。

### 1.0.6 容器验证结果（yuybox-dev，非真机）
- 全量单测：core-link 104 + core-config 145（含 1 个 `LinuxSmokeConfigDumpTest` 门控 skip）+ core-backup 50 + app 134 = **433 项，0 failures/0 errors，1 skipped**。
- 三 ABI AAR：`libmihomo.aar` 重建为 41,172,108 bytes（SHA256 `6cd6b8c727110c80e1ec238763506564875205fd0fc61f30f6a8b5bfaf8cb915`；三 ABI so 40,000,360 / 37,486,852 / 42,734,952）；`libbox.aar` 85,780,246、`libxray.aar` 37,992,987 沿用。
- 官方配置解析：Xray `fakeip-dns.json`（FakeIP 开）`Configuration OK`；`chain-two-hop.json`、`xhttp-vless-encryption.json`（FakeIP 关）均 `Configuration OK`；Mihomo `chain-two-hop.yaml`/`clash-import-ruleset.yaml`、sing-box `singbox/chain-two-hop.json` PASS；`scripts/validate-kernel-configs.sh --golden` 汇总 8 PASS/2 FAIL（2 个旧版 sing-box golden 因容器缺少 cronet 动态库 / Android rulesets 文件路径而失败，与本次改动无关；Xray 目标配置全部 PASS）。
- 签名 Release **1.0.6 / versionCode 10006** 三 ABI APK：arm64-v8a 56,010,481 bytes（SHA256 `a83fee3fc767d1b46d6deeab1ee5adb1e965d61726a9eb12150aa684f2d6c227`）、armeabi-v7a 56,837,151 bytes（`54201ebf8f65b799f47975823f995aceb9c885413760349931e26f52b5ab5911`）、x86_64 59,992,574 bytes（`aca860ea6c224e06abcaee58ca9ab9080d10babec1a28b5fd67a509e2c2a7847`）；apksigner v2 通过；每包仅含对应 ABI 三内核 so；arm64 包已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.6-arm64-v8a-release.apk`。
- 真机复测：待用户安装 1.0.6 后验证（切内核重启、Mihomo 关闭、Xray FakeIP 启动、日志落盘导出）；主线不声称真机已通过。

## 2026-12-27 1.0.7：1.0.6 真机日志驱动的 A–H 修复（真机复测待用户）

### 1.0.6 真机日志分析结论（Xiaomi 24031PN0DC，4367 行）
- **Mihomo 首启 GLOBAL**：日志 08:59:03 明确打印 `Mihomo GLOBAL 模式已落地选中出站：p_...`，随后连接 using GLOBAL；08:59:48 reload 后变为 `match Match using p_...`。该首启 YAML 由当时设置生成，`mode` 为 global（引擎按配置执行；不是默认 global 或 selectOutbound 未落地）；reload 后设置/配置为 rule。已改为 GLOBAL 模式显式生成 `GLOBAL` select 组且首项=finalTag（规则模式不操作 GLOBAL），并在启动日志打印真实 mode/finalTag，四路径可核对。
- **sing-box command client**：每次启动先 connect CommandClient 再 `startOrReloadService`，导致 `get default log level: invalid argument`；reload 后旧 client 的多个 stream `context canceled` 回调被逐个当成 disconnected 排重连。已改为服务先就绪再订阅、reload 先 retire 旧 client、旧/重复/停止中的 disconnected 不告警不重连，只重连 client。
- **Xray FakeIP**：1.0.6 已修 `fakeDns` 格式；1.0.6 日志 Xray 首启成功但无连接日志，1.0.7 开启 access/error 文件并 tail 进应用日志。
- **FakeIP 记录缺失**：sing-box `router: missing fakeip record` 出现 1 次（在从 Xray 切到 sing-box 后，旧 Xray fake IP 无法映射）；Mihomo reload 后 `fake DNS record missing` 多次（store-fake-ip 未启用）。已启用 Mihomo `profile.store-fake-ip: true`，sing-box `experimental.cache_file.store_fakeip=true` 保持并加测试；Xray fakeDns 无持久化字段（原生限制，矩阵如实标注）。
- **进程归属**：`failed to search process: android: connection owner not found` 15 次；已加 procfs 回退，未找到时返回空 owner（不再刷错误；按应用规则对未知 owner fail-closed）。
- **09:00:19 进程启动无引擎 / 09:00:37 wasConnected=true 重启**：09:00:19 是关闭代理后打开 App 的正常空进程；09:00:37 是配置预览在此进程初始化过内核后连接另一内核触发重启。已让预览不再为预览加载内核原生库；连接分支补 loaded/target 日志。
- **IPv6**：日志中 AAAA 被 `predefined(NOERROR)` 空答，说明当时设置为 IPv6=关；已在启动/重载日志明确打印 `IPv6 mode=disabled by setting`（用户选择，不静默）并保留默认值。
- **单卡片/双卡片**：1.0.6 跳板 Activity 已 excludeFromRecents/noHistory 但用 NEW_TASK|CLEAR_TASK 拉起 MainActivity，产生第二张卡片；1.0.7 改 NEW_TASK|CLEAR_TOP|SINGLE_TOP + finishAndRemoveTask，并保持独立 taskAffinity（1.0.8 再改为 `finish()` 保留主任务，待真机验证）。

### 1.0.7 逐项修复（A–H）
- **A 绕过大陆**：Mihomo 生成 `GEOSITE,cn,DIRECT` + `GEOIP,cn,DIRECT,no-resolve` + `geodata-mode:true`；Xray 生成 `geosite:cn`/`geoip:cn` 直连并支持 GEOSITE/GEOIP 路由/DNS 规则；sing-box 保持 `.srs`；规则顺序 LAN→绕过大陆→用户规则→MATCH；Mihomo 国内域名 DNS 走直连并设 `fake-ip-filter: [geosite:cn]`，Xray 直连 DNS 注入 `geosite:cn`；新增 `GeoDataProvisioner`（随 APK 打包 Xray v26.9.30 官方 geosite.dat/geoip.dat，SHA256 校验，离线解压到 files/ 与 files/mihomo/；缺失明确报错）、`scripts/fetch-geodata.sh`、三内核 `bypass-cn` golden + 官方校验（新 golden 全 PASS）。矩阵/README 三核语义表已同步。
- **B Mihomo 模式/选中节点**：GLOBAL 显式组首项 finalTag；规则模式无 GLOBAL PUT（新增测试）；启动日志 `Mihomo 规则/直连模式已生效…` / `GLOBAL 模式已落地选中出站`；服务启动日志记录 settings routeMode/bypassCn。`mihomo/global-mode.yaml` golden 通过官方 mihomo -t。
- **C 最近任务**：见上；1.0.7 跳板独立任务并 finishAndRemoveTask，等旧 pid 退出后复用主任务（1.0.8 已改文件锁握手 + `finish()`）。
- **D Xray 可观测性**：`log.access` 写 `files/xray-access.log`；`XrayEngine` 每 500ms tail access/error（只读完整行、脱敏、分级、连接/路由 `[tun-in >> direct]` 入日志），新增 XrayLogTail 测试；stats 流量计数保持；不支持出站切换/测速/连接列表仍明确抛 EngineException 并在矩阵标注。
- **E sing-box 控制通道**：先 startOrReloadService 再订阅 CommandClient；reload 前 retireClient；ClientHandler 仅在当前 epoch+未停止+connected 时处理首个 disconnected（CommandClientPolicy 测试），重连只重建 client 不碰隧道。
- **F 进程归属/FakeIP/拒绝**：`ProcFsSocketOwner` 回退 + 解析测试；未知 owner 返回空（不再刷 failed to search process）；sing-box cache_file 单测、Mihomo store-fake-ip golden 断言；`NetworkLogClassifier` 对 connection refused/超时附加 outbound/target 并测试（接入 sing-box/Mihomo/Xray 日志）。
- **G IPv6 显式**：`SessionSettingsLog` 启动日志输出 routeMode/bypassCn/bypassLan/IPv6 模式；关闭时明确 `IPv6 mode=disabled by setting… user-selected, not silent`；设置页原有 IPv6 三档入口保留，默认 ENABLED 不变；单测覆盖。
- **H 防直连窗口（1.0.7 状态，非零窗口）**：Mihomo reload 保留 TUN fd（stop 不关 VpnService TUN，失败恢复复用同一 fd；新增单测）；Xray/sing-box reload 原本保留 TUN；切内核前在独立 `:guard` 进程启动守卫 VPN（黑洞 TUN，fail-closed，30s 超时；`GeoDataProvisioner` 与 guard 均失败显式报错不直连），守卫就绪后 `:restart` 跳板等旧进程退出再启动新进程；新引擎建 VPN 后替换/停止守卫。**1.0.8 已将守卫 30 秒自动退出改为持续阻断（8 秒仅通知）**；VpnService 接管时序由系统决定，仍有短暂断网/非零窗口，真机未验证。

### 1.0.7 验证结果（yuybox-dev 容器）
- 全量单测：core-link 104 + core-config 153（含 1 个门控 skip）+ core-backup 50 + app 145 = **452 项，0 failures/errors，1 skipped**。
- 官方二进制解析校验（`scripts/validate-kernel-configs.sh --golden`，使用随包离线 geodata + 本地 sing-box `.srs`）：**13 PASS / 1 FAIL**；新增 `singbox/bypass-cn.json`、`mihomo/bypass-cn.yaml`、`mihomo/global-mode.yaml`、`xray/bypass-cn.json` 全部 PASS；唯一 FAIL 为旧版 `multi-protocol.json` 缺少 Linux cronet 动态库（环境问题，与 1.0.7 改动无关）。报告：`evidence/2026-12-27/kernel-config-validate-1.0.7.txt`。
- 签名 Release **1.0.7 / versionCode 10007** 三 ABI APK：arm64-v8a 63,348,611 bytes（SHA256 `fb07cd4287851632ac100bf81e3b4172057be34c91b418fc002f125d4de1dd05`）、armeabi-v7a 64,175,281 bytes（`4dd1f23c60ed868d1c6abaedad6165b8fcdcee3943350ca4e3de7a1c93a04fa5`）、x86_64 67,330,704 bytes（`d568a14eb44fce92673fde356f17447d6405fce9bbee39b64ec7deed74b4440e`）；apksigner v2 通过；每包含对应 ABI 三内核 so 与 assets/geodata/geosite.dat+geoip.dat；arm64 包已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.7-arm64-v8a-release.apk`。
- **真机未实测项（待用户复测，不声称通过）**：三核×（冷启动、绕过大陆开/关、国内直连/国外代理、DNS 不泄漏、UDP、按应用路由、切节点、切内核、reload、停止、最近任务单卡片）、Xray access/error 日志与 stats、sing-box 连续冷启动/reload 控制通道、FakeIP 重启、Mihomo 模式四路径、守卫 VPN 实测出口 IP 无直连。操作步骤/预期日志关键字见 evidence 1.0.7 节与 README。

## 2026-12-27 1.0.8：A0–H 修复、并行审计与最终构建（真机待用户）

> 分支 `fix/1.0.8`，并行子代理完成 A0–H 审计/修复，主代理集成并在 yuybox-dev 容器完成全量单测、官方二进制解析、签名 Release 构建/验签；**没有真机安装/通过证据**
> （本文档任务按约束禁止这些动作）。以下全部是代码/单测层面的修复说明，**不声称真机已通过**。

### 1.0.8 修复摘要

- **A0 Mihomo DIRECT DNS**：`bypassLan` 排除 `198.18.0.0/15`；直连模式关闭 FakeIP、改用直连 DNS；`default-nameserver` 必须为纯 IP UDP/TCP 直连 DNS 作 bootstrap（否则 `DNS_BOOTSTRAP_INVALID`）；代理域名 DNS 固定直连；`geo-auto-update: false`。
- **A0 Xray FakeIP**：直连禁用并告警 `FAKEIP_DISABLED_DIRECT`；FakeIP 强制启用 sniffing、`destOverride` 含 `fakedns`、`metadataOnly=false`（否则 `FAKEIP_FORCES_SNIFF` 并自动启用）；`fakeDns` 使用 `ipPool/poolSize` 数组；路由把 FakeIP 段指向 blackhole，记录缺失不把假 IP 发给节点/直连。
- **A0 切内核窗口**：跳板以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 进入原主任务（1.0.8 不再使用独立 taskAffinity/excludeFromRecents）；新主 Activity 以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 复用任务；跳板 `finish()` 而非 `finishAndRemoveTask()`，不再 `CLEAR_TASK`。最近任务单卡片仍待真机确认。
- **A 守卫/失败处理**：`:guard` 8 秒后只更新通知继续黑洞阻断，**不再 30 秒自动停止**；服务启动失败先启守卫 VPN，守卫失败保留现有 TUN 继续阻断；旧进程退出用 `files/restart-old.lock` 文件锁握手，跳板拿到锁才拉起新进程；`ProcessRestart` 失败通过 `onFailure` 回传 UI（`actionError`），守卫已就绪时绝不停止守卫。
- **B reload/TUN**：reload 前比较 `TunRequest.tunFingerprint()`，TUN 参数变化明确拒绝并要求重连；`EngineReloadException(oldConfigRestored=true)` 防服务层二次 reload；`mihomo-jni` 的 `syscall.Dup` TUN fd 证据保留（原 fd 仍由 VpnService 单次关闭）。
- **C 日志**：Xray access/error 源文件单文件上限 1 MiB（`XrayLogFiles`，合计最多 2 MiB），完整消费后原地截断；清空日志同步清源文件；导出走 `PersistentLog.exportText`（历史进程日志 + `LOG FILE` 边界，自动脱敏；导出的是已 tail 入应用日志的行）。应用 `files/logs/` 仍为 2 MiB/份、保留 3 份，两套上限不同已分别写明。
- **D 防篡改**：`GeoDataProvisioner.ensure` 每次启动都校验 geosite/geoip SHA-256（即使版本标记匹配），损坏拒绝启动；Mihomo `geo-auto-update: false`；根 `.gitattributes` 仅 `*.dat binary`。
- **E GLOBAL 根因（未证实）**：代码路径只证明 `mode` 严格来自 `settings.routeMode`、无自动 GLOBAL→RULE；1.0.6 日志无法反推启动与 reload 之间设置是否被改，根因未证实；新增 `active config prepared` 日志，继续显式生成 GLOBAL 组并 `PUT /proxies/GLOBAL`。`store-selected: false` 意味着 Mihomo 组内手动选择在 reload/重启后回退到配置顺序首节点，UI 已提示。
- **F procfs/能力边界**：全量扫描最多 4 次/秒、查询缓存 5 秒（256 项）、owner 命中日志 5 秒限频、fakeip 缺记录日志 5 秒限频；现代 Android /proc 可读性/厂商限制下**能力未证实**。FakeIP 映射跨内核尤其 Xray 无持久化会缺失，不静默改错出站，真机待验证。
- **G IPv6**：关闭/自动/开启三档日志明确；自动模式检测当前网络全局 IPv6 得到 effective，并把 configured/effective 写入 active meta，服务按 effective 构建配置与 TUN；`[ENGINE] active config prepared: ... ipv6Configured=... ipv6Effective=...`。

### 1.0.8 验证状态（干净 clone 已验证）

- **1e3dd45 复审补修**：B hash 纳入 TUN 指纹（per-app/allowBypass 不再被静默吞）；A 跳板 ready marker 未确认不杀旧进程、守卫 marker 写失败时 onRevoke 置 FAILED；A0 FakeIP 段用户 IP-CIDR DIRECT 拦截 + FakeIP 关/直连残留假 IP 兜底；C 1MiB 硬上限与异核清空源文件；E 根因未证实；G UI 文案“需断开重连”。
- **单元测试**：干净 clone（commit d97c43a，`--no-build-cache --rerun-tasks`）全量 526 项（core-link 104 / core-config 173 含 1 skip / core-backup 50 / app 199），0 failures/errors；原始日志 `evidence/2026-12-27/clean-clone-test-build-108.log`。

- **1.0.8 签名 Release APK（干净 clone）**：versionName 1.0.8 / versionCode 10008；arm64 63,371,943 bytes（SHA256 `69966bbe370ed6ba593b96f199aab122016785abf10070630e65de4ab862ca5a`）、armv7 64,198,613（`f41e388d048752c49e8031d314fedf2ecac7055bffd0eb2cde2f9eb2f904efa5`）、x86_64 67,354,036（`0669368e15b49c5f16c88c8df5208315af0eaf1402204016d35d7caf484f4c8a`）；apksigner v2 通过；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.8-arm64-v8a-release.apk`。官方解析 13 PASS / 1 FAIL（旧 multi-protocol.json 缺 cronet 环境库）；1.0.8 AAR 沿用既有三内核 AAR，未重新构建；覆盖安装未验证。
- **真机**：`ACCEPTANCE.md` 3.10 的 18 格（三内核 × 冷启动/绕过大陆开与关/国内直连与国外代理/DNS 不泄漏/UDP/按应用路由）与守卫 abort/超时、Xray `accepted`、sing-box 零 `invalid argument`、断网无 geodata 下载等补充项全部标为 `待用户真机验收`；**当前没有任何 1.0.8 真机通过证据**。
- **文档脱敏**：全仓非二进制文本扫描未发现开发主机 IP/SSH 端口/`root@`/`sshpass`/实际 `storePass`、`keyPass` 值；历史出口 IP、第三方域名、本地 devsh 路径已脱敏/删除。删除工作树行不等于清除 git 历史。

## 2026-12-28 1.0.9：切内核自动恢复、详细通知、新图标、Xray 应用层 URL 测速（真机待用户验收）

> 分支 `fix/1.0.9`（从 1.0.8 文档提交 `9366834` 分出）；干净 clone 验证代码 commit `aca2d9f`；无真机通过证据。1.0.8 真机手动证据：三核手动连接后数据面可通，但两次切内核新进程已启动、守卫 VPN 持续黑洞、主窗口未回前台，手动打开 App 才 `startEngine`（日志时间 2026-12-28 01:49/01:53 与 02:10/02:12）——作为 1.0.9 根因修复输入。

### 1.0.9 修复摘要
- **自动恢复解耦**：`EngineRestartActivity` 确认旧进程退出后直接启 `YuyVpnService ACTION_START`（带目标引擎/切换前连接状态），不依赖 `MainActivity` 创建；服务先置 STARTING、校验 active meta 目标、成功启动/热重载才写 started/撤守卫；失败写 failed 并保留守卫+通知（内容点开 App、按钮重试）；主窗口以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 拉起，失败不影响已恢复连接；`MainActivity` 不再要求 `savedInstanceState==null` 消费自动重连标记；`MainViewModel` 延迟 1.2s 才判 guard blocking 误报；ACTION_START 幂等（sessionMutex+hash+状态），`RestoreHandoffPolicyTest`。
- **详细通知**：节点标题、速度、展开总量/内核·路由·绕过大陆·时长（chronometer）/错误；断开+切换模式（build/persist/requestReload，失败回滚/展示原因）+重试；守卫阻断提示；STOPPED 无通知；私密锁屏+publicVersion；LOW；`YuyNotificationsTest`。
- **图标**：`docs/assets/icon-1024.png` 原图；adaptive 前景 80dp 安全区、蓝紫渐变背景、round、mipmap mdpi~xxxhdpi、monochrome 剪影、通知/快捷方式盒+Y 单色、README 顶部；默认 splash 随 launcher 更新。
- **Xray URL 测速**：应用层 HEAD 经本地 mixed 入口（已连接且当前链路），首字节耗时、延迟事件 `type=app` 进同一历史/曲线并标注应用层；链式端到端；未连接/非当前节点/未开混合明确失败「URL 测速失败：请先连接后测速/只能测当前链路」；不报假延迟、不影响现有连接；Xray 不支持逐跳；错误人话化并过滤 `p_...`；sing-box/Mihomo 不回退；`XrayAppUrlTesterTest`、XrayEngine urlTest 单测。
- **上一轮清理**：evidence 首行开发主机 IP+端口删除并加归档脱敏规则；ACCEPTANCE 三处 golden/解析“1.0.8 未重跑”已对齐为实际重跑。

### 1.0.9 验证状态（干净 clone）
- **单元测试**：干净 clone（commit aca2d9f，`--no-build-cache --rerun-tasks`）全量 **540** 项（core-link 104 / core-config 173 含 1 skip / core-backup 50 / app 213），0 failures/errors；日志 `evidence/2026-12-27/clean-clone-test-build-109.log`、原始输出 `clean-clone-post-109.txt`。
- **签名 Release APK（干净 clone commit aca2d9f）**：versionName 1.0.9 / versionCode 10009；arm64 64,135,699 bytes（SHA256 `da672a0cd1e6ea4e6e1e99042096fb4cb2ef0c0619b7cb6982fdca1759b93274`）、armv7 64,962,369（`1ccd898d5ef89a3a5975e520d2b7083bb78c484bf62effe28d00f8beaf856213`）、x86_64 68,117,792（`2baf25fc239350ef5eedee984fed46c59e3052a779d176c8b3f92575129e5031`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.9-arm64-v8a-release.apk`（手机 SHA 已核对）。
- **官方解析**：13 PASS / 1 FAIL（旧 `multi-protocol.json` 缺 cronet 环境库）；报告 `evidence/2026-12-27/kernel-config-validate-1.0.9.txt`。
- **真机待用户验收**：ACCEPTANCE 3.11（6 次连切内核自动恢复、通知、新图标、Xray URL 测速、1.0.8→1.0.9 覆盖安装）全部 `待用户真机验收`；本环境 `mcp__phone__android_shell` disabled，无法自动覆盖安装。覆盖安装未验证。

## 2026-12-28 1.0.10：FakeIP 直连持久化、通知拆分、节点累计流量、审计修复（真机待用户验收）

> 分支 `fix/1.0.10`（基于 1.0.9 提交）；干净 clone 验证代码 commit `3641d23a814813bdcd1e77f5b893a20aa90f5655`；**无真机通过证据**。1.0.9 真机反馈：全局/规则切直连后浏览器旧 FakeIP（198.18/15）连接因 reload 清空映射被当真实 IP 直连 5 秒超时（sing-box/Mihomo 均有，Xray 同查）。

### 1.0.10 修复摘要
- **A FakeIP 持久化/快速拒绝**：sing-box/Mihomo/Xray 直连模式保留 FakeIP（cache store/store-fake-ip/fakeDns+sniffing）；切模式/同核 reload 不清映射，旧假 IP 经映射或嗅探还原域名后继续直连；无映射假 IP 走 Xray blackhole、Mihomo/sing-box REJECT/快速拒绝，不 5 秒超时。Xray-core fakeDns 无原生持久化，重载后依赖嗅探；已如实写入文档/矩阵。
- **B 通知代理/直连拆分**：三引擎 OutboundTraffic 改为按 tag 累计（sing-box 连接+链式每跳、Mihomo /connections chains、Xray stats outbound），`TrafficSplitTracker` 产出代理/直连 bps 与总量；通知两行速度+展开各自总量；拆分不可用只显示总速度（不冒充代理速度）。
- **节点累计流量**：`NodeTrafficStore` 落盘 files/node-traffic.json；profileId 键跨会话/重启/切内核累计，改名/订阅更新不丢，删除 prune；`NodeTrafficAccumulator` 只加正增量并映射链式每跳；卡片右下角 `↑↓`（无数据「—」）；长按单节点重置、设置重置全部；格式复用 formatBytes。
- **C 审计**：通知切模式 reload 失败回滚 routeMode/bypassCn（SessionRollbackSnapshot 字段+settings/ServiceState 恢复）；引擎成功但 VPN 无 TUN 置 FAILED+失败通知、守卫保持阻断。
- **D 细节**：失败通知 VISIBILITY_PRIVATE+脱敏 publicVersion；切模式错误进 contentText；monochrome 缩进 66dp 安全圆；版本 1.0.10/10010。

### 1.0.10 验证状态（干净 clone）
- **单元测试**：干净 clone（commit `3641d23a814813bdcd1e77f5b893a20aa90f5655`，`--no-build-cache --rerun-tasks`）全量 **545** 项（core-link 104 / core-config 173 含 1 skip / core-backup 50 / app 218），0 failures/errors；日志 `evidence/2026-12-27/clean-clone-test-build-1010.log`、输出 `clean-clone-post-1010.txt`。
- **签名 Release APK**：versionName 1.0.10 / versionCode 10010；arm64 64,141,439（SHA256 `4300fc84a91bc872c5e1e2eb86318042f212032f6220b7e30d7c8dfcd8ade7b7`）、armv7 64,968,109（`16aaaf669648d393fe4ad7a73d7bc572d1f000e95f1826d869ddea357f768ecc`）、x86_64 68,123,532（`abb67fead6f6ac6e1a9735e64e70ed7935ad1ae47ec4e4cb4c3cc20031120965`）；apksigner v2 通过；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.10-arm64-v8a-release.apk`。
- **官方解析**：13 PASS / 1 FAIL（旧 multi-protocol.json 缺 cronet）；报告 `evidence/2026-12-27/kernel-config-validate-1.0.10.txt`。
- **真机待用户验收**：ACCEPTANCE 3.12（FakeIP iplark 切直连三核、通知拆分、节点累计/重置/重命名/删除/重启、审计回滚/无 TUN、图标安全圆、1.0.9→1.0.10 覆盖安装）；本环境 `mcp__phone__android_shell` disabled，覆盖安装未验证。

## 2026-12-28 1.0.11：自动恢复超时、折叠两行通知、FakeIP 快速拒绝、归因/迁移/日志（真机待验收）

> 分支 `fix/1.0.11`；干净 clone 验证代码 commit `f3a2d92a06de318fa01cd7ebfcaeb1490149e9ed`；**无真机通过证据**。1.0.10 真机反馈 Mihomo→Xray 自动恢复 8.6 秒超时/守卫 still blocking/无 auto-restore 日志。

### 1.0.11 修复摘要（并行子代理 + 集成）
- **自动恢复根因**：跳板 :restart 长期存活用 SharedPreferences 判断 restore/target 会读到上一轮旧值；:restart 未初始化 PersistentLog 导致日志丢失；旧进程等 marker 1.5s 过短、abort 先放锁再写取消有竞态、ACTION_START 异常无终态。改为 disk restore-request 文件（extra 兜底）、跳板显式 target/初始化日志、marker 等 4s、abort 先写 disabled 再放锁、服务 action 异常写 failed、failed 时 UI 不重复 connect、服务 ack 即拉 UI。
- **通知折叠两行**：DecoratedCustomViewStyle + RemoteViews；折叠/锁屏两行代理/直连（拆分不可用总速度）；展开总量/meta/chronometer/错误/节点；按钮在展开视图；publicVersion 脱敏、LOW 静默保持。
- **FakeIP 快速拒绝**：sing-box 无条件假 IP 段 reject（fakeip store 有映射先还原域名，不误伤；无映射/关闭快速拒绝）；Mihomo 三模式 mode:rule（direct REJECT+MATCH,DIRECT；global REJECT+MATCH,GLOBAL；MihomoEngine 识别 MATCH,GLOBAL 继续 PUT 选中）；Xray blackhole；golden 6 项更新。
- **归因**：TrafficSplitTracker directKnown/proxyKnown 双源才 available；仅代理数据不冒充；reload 基线保持；总量钳制保证 proxy+direct≤total。
- **迁移/TUN**：NodeTrafficStore.remapProfileIds 随订阅 refresh idMap 迁移/合并/清理；恢复旧会话路径无 TUN 置 FAILED+通知、守卫阻断。
- **日志**：LogReplayDeduplicator（连接 ID+正文，容量 512）接入 Xray tail/EngineLogSeqGate/PersistentLogCore；XrayLogParser 级别映射，Info/Debug 不标 WARN。

### 1.0.11 验证状态（干净 clone）
- 单测 **591** 项（core-link 104 / core-config 176 含 1 skip / core-backup 50 / app 261），0 failures/errors；日志 `evidence/2026-12-27/clean-clone-test-build-1011.log`。
- 签名 Release 1.0.11 / 10011：arm64 64,152,927（`fd104748aa089a9afc4c42ed7c6765dae052d06036dd753a947c22f4c7c9ee1f`）、armv7 64,979,597（`e8296c8342ffe1ecf553afb091d906b4258acef3fe50109127abd405c4bcd4b0`）、x86_64 68,135,020（`84d3def0e70cc50294c9bbb078e13f82b6f31b993e2e3a6d48a2ab454bf680b6`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.11-arm64-v8a-release.apk`。
- 官方解析 13 PASS / 1 FAIL；报告 `evidence/2026-12-27/kernel-config-validate-1.0.11.txt`。
- **真机待用户验收**：ACCEPTANCE 3.13（6 次连切自动恢复、折叠/展开通知、FakeIP 快速拒绝、归因一致性、订阅迁移/日志、1.0.10→1.0.11 覆盖安装）；`mcp__phone__android_shell` disabled，覆盖安装未验证。

## 2026-12-28 1.0.12：跳板 5 秒白等、Mihomo 2080 监听、通知对比度与折叠两行（真机待验收）

> 分支 `fix/1.0.12`（基于 1.0.11 提交）；干净 clone 验证代码 commit `63c209fd14fad644c3d70c081e83a2f0e978f269`；**无真机通过证据**。

### 1.0.12 修复摘要
- **自动恢复**：真机日志 `trampoline restore status=requested attempt=50`。修：generation 令牌、跳板仅 NEW_TASK 新实例置前台、onResume 才发 ACTION_START、onNewIntent 重置重跑、Manifest standard/去 noHistory、ack 50ms×10=500ms、服务收到 ACTION_START 即 ack 并拉 MainActivity、failed/starting/started 时 UI 不重复 connect、日志含 generation/attempt/max/elapsed。
- **Mihomo 2080 释放**：mihomo-jni teardown 关闭 controller 与 HTTP/Socks/Redir/TProxy/Mixed/ShadowSocks/VMess/TUIC/inbound/tunnel/DNS 全部监听，waitTCPClosed 校验失败明确报错；goStart 校验配置端口监听；重建 libmihomo.aar（41,181,412 bytes SHA256 f8dba27e…5875）。应用侧 LocalMixedPortPreflight 启动前检测 127.0.0.1/0.0.0.0 占用并明确提示；保留默认 2080（不覆盖用户设置）。Go 5 项测试通过（CGO_ENABLED=1 gcc）。
- **通知对比度**：总量 textColorPrimary 13sp；meta/Chronometer/节点 @color/yuy_notification_secondary 13sp（values #B3000000 / values-night #B3FFFFFF）；RemoteViews 显式应用；publicVersion 脱敏保持。
- **折叠恒两行**：TrafficSplitTracker markKnownSources 按 routeMode/finalTag 注入已知零值边（GLOBAL/RULE direct 已知；DIRECT proxy=0 已知；finalTag 无效不冒充），startEngine/reload 注入；首次采样 0；proxy=total-direct 非负且和≤total；节点累计不注入零值。

### 1.0.12 验证状态（干净 clone）
- 全量单测 **611** 项（core-link 104 / core-config 176 含 1 skip / core-backup 50 / app 281），0 failures/errors；日志 `evidence/2026-12-27/clean-clone-test-build-1012.log`、`clean-clone-post-1012.txt`。
- mihomo-jni Go 5 项测试通过（`CGO_ENABLED=1 go test -tags with_gvisor,cmfa -v`，ok 0.361s）。
- 新 libmihomo.aar：41,181,412 bytes SHA256 `f8dba27e585566c5406065af48b986322fcf5cd4abaf94483d356ae5f7845875`。
- 签名 Release 1.0.12/10012：arm64 64,158,975（`7f20d0dbe617b24559c6aea6298fe5106fdbe98dd656b839c283f4287e1408ad`）、armv7 64,984,521（`03b06c409486aec20f907f19195c637633fd52224d86cebf18710d4d2104be0c`）、x86_64 68,138,240（`329e4a5d18a3248356464ecf3d89ce1c4eb3846c7ab4436488e1a904d7deaa48`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.12-arm64-v8a-release.apk`。
- 官方解析 13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.12.txt`。
- **真机待用户验收**：ACCEPTANCE 3.14（6 次连切≤2s/无 attempt=50、Mihomo 2080 释放/预检、通知对比度与折叠恒两行、1.0.11→1.0.12 覆盖安装）；`mcp__phone__android_shell` disabled，覆盖安装未验证。

## 2026-12-28 1.0.13：通知观感、守卫看门狗、reload 端口预检、归因自检、日志（真机待验收）

> 分支 `fix/1.0.13`；干净 clone 验证代码 commit `11d32cac29d1256b00f6357908d8423e63c4b263`；**无真机通过证据**。

### 1.0.13 修复摘要（并行子代理）
- 通知：保留 DecoratedCustomViewStyle+RemoteViews；折叠标题「[分组] 节点名」15sp bold + 两行速度 14sp/3dp/padding4；展开标题16sp/正文总量14sp；主#FFFFFF/次#B3FFFFFF（values/values-night 同值，浅色底取舍待真机）；connectedGroupName/ActiveMeta.groupName 传递与回滚；publicVersion/按钮/总量保持。
- 守卫：跳板 marker 改 onResume 后写（onNewIntent 重置）；守卫 8s 超时自动重发 ACTION_START 每 8s 最多5次，耗尽保持阻断+通知；绝不自动停止守卫/直连；新引擎接管取消。
- reload 端口：LocalMixedPortPreflight.reloadFailureMessage 增量检查；失败拒绝 reload、旧配置继续；Mihomo Go 真 bind 探测/启动后校验；重建 libmihomo.aar（41,188,210 bytes SHA256 9c837b26…2fb6）。
- 归因：RULE 总流量>0/direct恒0 30s+3采样降级一行+WARN 5min限频；direct恢复；global/direct 不降级。
- 日志：Xray 出站失败提升 WARN；ANSI 剥离覆盖落盘/入库/导出/去重解析前。

### 1.0.13 验证状态（干净 clone）
- 单测 **643** 项（core-link 104 / core-config 177 含 1 skip / core-backup 50 / app 312），0 failures/errors；日志 `evidence/2026-12-27/clean-clone-test-build-1013.log`、`clean-clone-post-1013.txt`。
- mihomo-jni Go 测试全部通过（CGO_ENABLED=1 gcc，ok 0.160s）；新 libmihomo.aar 41,188,210 bytes SHA256 `9c837b26e0e3e7dda903be6e8ce8a6e205693c4b14b84135b4fe3c1887b12fb6`。
- 签名 Release 1.0.13/10013：arm64 64,165,747（`1a787ca1ab410166c9aab4a4be6ea686df8cb17b31a8d2e3b8f30f82157b500b`）、armv7 64,992,021（`548a6cfef6daa08023ee3e058e23d8b83474c6f0f1c135ff6810901a589070e0`）、x86_64 68,143,788（`2e3219e9673846c80f40b6b4cc65b749321f0150e91e01931be0a0cedbb08b7a`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.13-arm64-v8a-release.apk`。
- 官方解析 13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.13.txt`。
- **真机待用户验收**：ACCEPTANCE 3.15（通知三行截图/切内核立即锁屏/运行中改占用端口/归因自检/日志/1.0.12→1.0.13 覆盖安装）；`mcp__phone__android_shell` disabled，覆盖安装未验证。

## 2026-12-28 1.0.14：滑动窗口归因/代次、lanShare、通知字色、TCP protect、省电（真机待验收；发 GitHub Release）

> 分支 `fix/1.0.14`；干净 clone 验证代码 commit `300fc4503696c63aa9cb393bffabd7ae194f5378`；已合并 main/tag v1.0.14 触发 GitHub Actions Release。

- 归因：30s 滑动窗口（direct=0、总增量>100KiB、跨度≥30s、采样≥3）降级一行+WARN（诊断60s/WARN5min限频）；OutboundTraffic generation token 三层丢弃旧事件；引擎累计 start/stop/reload 清理；Mihomo stop/start 清空 connectionTotals/outboundCumulative。
- lanShare：LocalMixedPortPreflight 监听重叠跳过探测，不同端口仍真实 bind。
- 通知字色：values 浅色深字(#FF000000/#B3000000)、values-night 白字(#FFFFFFFF/#B3FFFFFF)。
- TCP protect：TcpTester 建连前 protectSocket；VPN 活跃 protect 失败 fail-closed；未连接直连；批量逐连接 protect。
- 省电：AdaptivePollPolicy（Mihomo connections/proxies、Xray stats 无流量退避10s，有流量1s；sing-box推送不变）；NotificationRefreshPolicy 亮屏1s/息屏10s（状态变化立即刷新）；PersistentLog 1s/64KB批写+FATAL/停止 flush；无 WakeLock。
- 验证：单测 680（104/177含1skip/50/349）；Go 测试 `mihomo-go-test-1014.log` 通过；签名 Release arm64 64,177,387（80852f03…f74b）/armv7 65,003,661（05eaa53f…6598）/x86_64 68,155,428（a33af186…a096）；日志 `clean-clone-test-build-1014.log`/`clean-clone-post-1014.txt`/`kernel-config-validate-1.0.14.txt`；真机与覆盖安装待用户验收。

## 2026-12-28 1.0.15：节点健康/故障转移、IPv6 AUTO、检查更新、geodata/体积、拖拽、订阅代理、应用选择器（真机待验收）

> 分支 `fix/1.0.15`；最终干净 clone 验证代码 commit `4467f734bbc0788ef284d1197efc563586a489dc`（HEAD=4467f73）；**状态：已合并 main（merge commit `f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft；Actions run 52301218166：redaction / build / Attach signed APKs to GitHub Release 全部 success）。

- 单测 830（core-link 104 / core-config 177 含 1 skip / core-backup 50 / app 499；0 failures / 0 errors / 1 skipped）、`BUILD SUCCESSFUL in 41m 42s`（105 tasks，含 `:app:lintDebug`）、签名 Release arm64 56,937,929（`7fa246fd…f7ed`，已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.15-arm64-v8a-release.apk`）/armv7 57,764,203（`5323c0b6…86ee`）/x86_64 60,915,970（`f6a2c8c7…55dc`）；apksigner v2 通过（证书 64181674…）；官方解析 13 PASS/1 FAIL；Go 测试 `mihomo-go-test-1015.log` 通过（ok 0.235s）；evidence 脱敏 OK。证据：`clean-clone-test-build-1015.log`（最终 HEAD 日志）、`clean-clone-post-1015.txt`、`kernel-config-validate-1.0.15.txt`、`mihomo-go-test-1015.log`、`apk-size-manifest-1015.txt`。旧的 `4d78b86 / 772 单测 / 5de1ece3…` 证据已改名 `superseded-4d78b86-*` 并作废（仅留档不引用）。
- 发版（CI 构建，GitHub Release 正式资产）：GitHub Actions run 52301218166（https://github.com/seventhrainyday/YUY-Box/actions/runs/52301218166）redaction / build / Attach signed APKs to GitHub Release 全部 success；Release https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 （非 draft）。资产已下载核对：apksigner `v2 Verified`、证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`、aapt versionCode=10015 versionName=1.0.15、不含 geodata、含 libbox/libmihomo/libxray；app-arm64-v8a-release.apk 56,939,469 bytes（`fe4ffb8162868b15764f239c40cb624bfe26937f937c257eb99d42c7e5e953e7`）、app-armeabi-v7a-release.apk 57,763,303（`8184a07da9987297636f036814dc00b817dc69bd22d767471facedb3ec2d9a6b`）、app-x86_64-release.apk 60,916,226（`4feb33a56890789299a3266eddffde7eadaf5258a8a18cd2258867315510ccf4`）。CI 构建与本地干净 clone 验证构建（arm64 56,937,929 `7fa246fd…`，830 测试验证证据）哈希/大小不同，两套均记录：本地=验证证据，GitHub Release=正式发版资产。
- 体积：geodata 移出 APK（-7.3MB）；`useLegacyPackaging=false` 实测 161MB 故保留压缩（56.9MB）；**<45MB 未达**（三内核 .so 158MB），需重建裁剪 AAR。
- 功能：NodeHealthPolicy 故障转移、Ipv6AutoFollowPolicy、UpdateChecker 严格 semver、GeoDataUpdater/首启下载、ProfileOrder 拖拽、SubscriptionUpdatePolicy 经代理+失败通知、AppPicker/AppRuleLogic。
- 第三轮 pre-tag 修复：① SubscriptionUpdatePolicy.redactSecrets 顺序修正（Authorization Bearer/Basic 整段、裸 Bearer/Basic、非 http scheme vless://uuid@ 脱 userinfo/query、http 只留 scheme://host）+ 新测试；② GeoDataProvisioner 未知 marker 分类/自愈（markerKind/recoveryFor/ensureWith，已知 marker 损坏仍 fail-closed，无内置资产在线自愈）+ 新测试；③ Mihomo LocalListenProbe `/proc/net/tcp(6)` 通配 LISTEN+属主 uid/inode 校验，`/proc` 不可读回退 loopback connect 不误回滚，UDP 仅 trace；④ CI `build` `needs: redaction`，`fix/*` push 跑单测+lint（发布/签名仅 main/tag/PR/dispatch），redaction job 全分支；⑤ failover 冷却期通知（限频 60s）、切换失败进冷却、SELECTOR 落盘/回滚失败按真实状态通知（rollbackUnavailable/previousTag）、健康通知 postHealthAlert 失败重试 1 次并 WARN；⑥ TCP 测速 fd 泄漏修复、protect 失败/超时/不可达区分；⑦ 归因自检 span 允许采样间隔（silenceSince）、代次 token 取数前捕获/emit 前复检；⑧ 脱敏脚本扩全仓+auth/bearer 凭据模式+CI；⑨ 旧 evidence 作废标注；⑩ README geodata/Baseline Profile 表述纠正（baseline-prof 为手工最小占位，非正式 profile）。
- 真机待验收：ACCEPTANCE 3.17 全部（含第三轮关注点：lanShare reload 不误回滚、冷却期通知弹出、failover 通知重试、/proc 不可读时 loopback 兜底不误回滚）；`mcp__phone__android_shell` disabled，覆盖安装 1.0.14→1.0.15 未验证；**1.0.15 没有真机通过证据**。

## 2026-12-29 1.0.16：A–H 线修复 + J/K 两轮追加审计 + M/N/O/P/Q 五轮追加审计 + R 轮（第八轮）+ S 轮（第九轮）+ T 轮（第十轮）+ U 轮（第十一轮）+ V 轮（第十二轮）+ W 轮（收尾轮）+ Y 轮（修正轮）+ 1.0.15 三残留 + 发版准备

> 分支 `fix/1.0.16`；默认 versionName `1.0.16`（versionCode 派生 `10016`）。**状态：验证完成（HEAD `2f29fb4`，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；**1.0.16 没有真机通过证据**（ACCEPTANCE 3.18 全部待用户真机验收）。分线明细、M/N/O/P/Q 摘要、R/S/T/U/V/W/Y 轮明细见 `docs/1.0.16-audit-notes.md`（§R/§S/§T/§U/§V/§W/§Y）。

- **验证（最终 HEAD `2f29fb4` 干净 clone 证据）**：全量单测 **1292 项**（core-link 105 / core-config 321 含 1 个门控 skip / core-backup 50 / app 816；0 failures / 0 errors / 1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）；官方解析 13 PASS / 1 FAIL（旧 multi-protocol 缺 cronet）；evidence 脱敏 OK；Go 测试 `mihomo-go-test-1016.log`（ok 0.158s）；签名 Release 1.0.16 / versionCode 10016（最终 HEAD 本地干净 clone 验证构建）：arm64 57,166,441 bytes（`a9cf69243e1a8de412c6f10e086873febbd4ca93a4468597e85dc67204b08404`，已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.16-arm64-v8a-release.apk`）、armv7 57,992,715（`aade86a22446744f70cb30d6f9005232c703a216d5caa89b4f608a4e9443a5cb`）、x86_64 61,144,482（`b59d20d58bb7b21f6a642ce20644f1c0c5cc3e16377efe4992119337d690cf54`）；`apksigner verify` v2 Verified，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；APK 不含 geodata、含三内核 `.so`。证据 `evidence/2026-12-29/clean-clone-test-build-1016.log`、`clean-clone-post-1016.txt`、`kernel-config-validate-1.0.16.txt`、`mihomo-go-test-1016.log`、`apk-size-manifest-1016.txt`；说明见 `evidence/2026-12-27/build-and-validation.md` §22。**旧证据（已作废，仅留档不引用）**：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s` / 57,161,365 等）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s` / 57,094,353 等）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s` / 57,059,029 等）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s` / 57,042,137 等）。
- **A 线 规则顺序与按应用**：三核统一规则顺序（FakeIP REJECT/DNS 劫持→用户规则(sortOrder)→bypassLan→bypassCn→final）；Mihomo `find-process-mode: always` + PACKAGE→UID 优先（FALLBACK PROCESS-NAME + 警告）；新规则默认插顶部；`reorderRules` 双写 + 规则拖拽 + 删除确认；运行中改分应用/allowBypass 重建 TUN；PerApp 失败不静默/ALLOWLIST 空阻止/包名 trim+distinct；`ProcFsSocketOwner` 直读 uid 列、`/proc/net/*` 去 pid 扫；guard 全阻断明示；openTun/closeTun 同锁。
- **B 线 校验器与编辑器**：三选一降级弹窗（`RuleDegradePolicy` + Xray DIRECT PACKAGE→disallowed 翻译）；编辑器按内核标兼容徽标/置灰/预检/GEODATA 一键下载/remember key；引擎校验补全（域名 LDH、包名、INBOUND、PORT 1..65535、出站 DNS 矩阵、GEOSITE/GEOIP dat 预检、非规则模式降级 warning）；规则 payload 加密 + 旧明文迁移 + unreadable 占位 + `@SerialName` + name + 规范化和 RE2 子集；`profileCapability` 与 Validator 共用判定；CHAIN 成员前缀统一。
- **C 线 三核生成器**：Xray（PROTOCOL 改写 protocol 数组、IPv6 方括号、finalTag 空、INBOUND/VMess/Reality/SNI/kcp/tcp/grpc/xhttp、SS/SOCKS/Hy2/WG reserved/allowedIPs、detour 环、只生成被引用出站、balancer log-level、domainStrategy）；Mihomo（IP-CIDR6+v4/v6 分流、裸 IP 补前缀、`no-resolve`、invert NOT(OR)、IN-TYPE 校验、值规范化、DNS policy 冲突、sniffer、strategy/cache、tag 碰撞、detour 环、mtu、lanShare 警告、密码冒号、log-level、url-test lazy、GLOBAL 组、bypassLan 收窄）；sing-box（Reality 显式、协议/传输白名单、Trojan TLS、VLESS encryption、Hy1/2 obfs、SSH host_key、Vision、透传校验、detour 缺失报错、凭据 trim、SS2022、selector `interrupt_exist_connections`、urltest `idle_timeout`、block、`yuy_auto`、ShadowTLS 明确不支持）。**部分/取舍**：sing-box 只生成被引用出站未做（为兼容现有测试/golden 保留全部节点）；Mihomo `tun.mtu` 生成期报错非夹紧；Mihomo `dns.strategy IPV6_ONLY` 为 ERROR 非 PARTIAL 警告。
- **D 线 DNS/FakeIP/IPv6**：bootstrap/domain_resolver、Xray resolveProxyRemote 明确 error、Mihomo `proxy-server-nameserver`/`direct-nameserver`/`follow-policy`、Xray final DIRECT `skipFallback`、缺 DNS 服务器报错、DNS host/port/path 规范化、sing-box `geosite-cn`→dns-direct + FakeIP 豁免、LAN 域常驻、FakeIP 下 IP 规则 resolve/警告、`fake-ip-range6`、`query_type` 裁剪、HTTPS/SVCB 空应答、`FakeIpRangeGuard` 纯字面量、IPv6 DISABLED `::/0 REJECT`、模式 DNS 语义 warning、sniff 关+FakeIP 关仍劫持 DNS、DoT 853 reject、Xray `AsIs`。**限制**：Mihomo `tun.dns-hijack` 无法排除 LAN 路由器（显式警告）；Xray fakeDns 无持久化（显式警告）；FakeIP 段 REJECT 过渡期无条件启用未加放行开关；Xray direct 保留 FakeIP 映射按 1.0.10 语义未禁用。
- **E 线 状态机**：`SessionGate`/generation、同 hash 跳过门控 + meta 提交 + applied hash、`SettingsRollback` 条件回滚、`ActiveMeta` hash/generation、`pendingRestartNotice`、`GuardRestorePolicy`、`ProcessRestart` 单飞/代次、debounce source 合并、`LocalMixedPostcheck` 三核、`TunFingerprint` sing-box 字段完备、`SingBoxEngine` 状态机修复。
- **F 线 订阅/分组**：selector 默认成员置首 + `defaultMemberId`、detour 不动点剪枝/环检测、Xray balancer `$` 精确、urltest 参数统一上限/testUrl、DIRECT 不生成 urltest、直接选中 selector/urltest 组三核一致、订阅保留本地定制/引用清理/latency 迁移/版本锁/数量骤降阈值/304 补拉/大小上限/重定向拦截/去重/导入去重/`selectProfile` 引用校验/Workers 数据变化才 reload。**部分**：硬引用口径三核统一未做；WG 跳 Xray `dialerProxy` 仅代码拦截+提示未写矩阵文档。
- **G 线 健康/通知**：reload 终态确认 + 失败通知旧节点恢复、selector active meta 同步、候选延迟新鲜度/top-N 重试/切换后验证、结构化错误码 + 底层网络 VALIDATED + skip breaker、Xray 探活路由风险、Mihomo API 异常不吞 `delay=0`、`failedProfileIds` TTL + 单调冷却、探活请求身份、监控范围说明、循环生命周期、锁外准备/锁内提交、长连接提示、通知权限运行时申请 + 投递前检查 + 失败替代横幅。**限制**：`MihomoEngine.urlTest` API 异常分支无新增单测。
- **H 线（line-h-redact-docs）**：
  - 脱敏：`ConfigRedactor.redactText` 先跑 Bearer 规则再跑 JSON/键值/冒号规则——`authorization=Bearer <token>` 等号形式不再漏真 token；`PersistentLog` 落盘/导出只走 `LogRedactor.redact`→`ConfigRedactor.redactText` 同一实现（新增 core-config 单测与 `PersistentLogCoreTest.appendRedactsAuthorizationBearerThroughSharedLogRedactor`）。
  - Mihomo lanShare 监听后验：`/proc/net/tcp(6)` 不可读仍回退 loopback connect（不误回滚），但 lanShare（requireWildcard）返回 `FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED` + `wildcardVerified=false`，detail `wildcard NOT verified`，`MihomoEngine` trace 改 `local mixed listener unverified fallback (lanShare wildcard not confirmed)`；修正 IPv4-mapped IPv6 常量（`0000000000000000FFFF000000000000` / `0000000000000000FFFF00000100007F`）与照抄错误值的旧断言。
  - 健康告警通知权限：`notificationsEnabled`（应用开关 + Alerts 渠道）为 false 时 `postHealthAlert` 返回 false（不再与 `notify` 静默 no-op 混为已投递）；`deliverHealthAlert(notificationsEnabled=…)` 返回 `fallback=IN_APP_BANNER`、attempts=0 不重试；`YuyVpnService.postHealthAlertWithRetry` 写 `ServiceState.healthAlertBanner`，主页 `InfoBanner` + “知道了”关闭（`MainViewModel.dismissHealthAlertBanner`）。
  - 版本/文档：`app/build.gradle.kts` 默认 versionName 1.0.16；README/CHANGELOG/ACCEPTANCE/FEATURE_MATRIX/PROGRESS 1.0.16 章节（最终 HEAD `2f29fb4` 1292 单测/哈希/证据）；README + FEATURE_MATRIX「模式语义矩阵、规则顺序语义」；`docs/1.0.16-audit-notes.md`（A–H + J/K + M/N/O/P/Q + R/S/T/U/V/W/Y 轮分线、集成修复、真机 10 条 + K 轮 8 条、验证数字）；`evidence/2026-12-29/` 五个文件 + `build-and-validation.md` §22。
- **J 轮追加审计（J1–J5）**：J1 守卫停止确认（`GuardStopOutcome`/`guardStopAllowsStarted`、`stopService` 返回值 + 守卫 TUN 真消失才报 `STARTED`）；user-stop marker 写入 `restore-request` disabled + 失效 generation；跳板/看门狗/排队 START/后台订阅 reload 执行前查 user-stop + generation；看门狗 gate 重排上限 + `blockedReason` UI；代理模式切核释放残留守卫。J2 规则错误码统一 `ERROR_` 前缀（`RuleDegradePolicy` 容错异码/无前缀，Mihomo PROTOCOL、Xray PACKAGE/UID 代理、invert 弹三选一）；`仅本次跳过` 按规则 id、断开/重连/切核/改规则即清、每次连接跳过必提示（`RULE_SKIPPED_THIS_SESSION`）。J3 superseded 停引擎再写终态；Xray 本地 mixed 后验失败先 `bridge.stop()` 再标失败；sing-box final 不悬空（group skipped→fallback `p_<id>` + warning；`FINAL_OUTBOUND_MISSING` 兜底）；节点字段跑 `EngineMatrix`（`mldsa65` 等 `UNSUPPORTED_FEATURE`）。J4 订阅升级首刷按连接指纹迁移旧 id 本地定制（enabled/group/tags/rename/engineOverride/sortOrder/createdAt/detour）+ `defaultMemberId` 随 remap + 新增 Test。J5 lanShare `/proc` 不可读三核统一 WARN「通配监听未校验」（`wildcardUnverified`）；`ConfigRedactor` Basic 脱敏 + 日志导出二次脱敏；bypassLan 三核统一 RFC1918+链路本地（`LanBypassRules` 单点）；文档写清局域网域名常驻 DIRECT、GLOBAL 非纯全局、私有 DNS 三核落点。
- **K 轮追加审计（K1–K4）**：K1 守卫停止加确认（`StopResult`/`GuardStopOutcome`、`stopService` 返回值 + TUN/进程消失确认、UI 才报 `STARTED`；守卫启动/看门狗查 user-stop；`userInitiated` 先清标记再 START 防迟到 START 复活；停过一次后开机自连失效语义写 README/UI/ACCEPTANCE `STOP-1016`）。K2 Xray 规则引用 SELECTOR 组降级弹窗可达（`rules[N]` 统一 `ERROR_`、组级错误降级 warning、错误去重、`candidates` 非 null）；应用锁定时降级弹窗禁跳过/禁用按钮只可取消；Xray 私有 IP:53 旁路改用 `LanBypassRules.dnsBypassRanges`（剔除 FakeIP `fc00::/18`、`198.18.0.0/15`）且 FakeIP block 排最前；撤销 c2308ec 的 `port == null` 规避、`A0XrayFakeIpTest` 恢复真实顺序断言。K3 `ConfigRedactor` 增 Mihomo `authentication` 脱敏（预览/导出/日志）；lanShare 开但 localMixed 关三核统一 WARN `LAN_SHARE_NO_INBOUND`。K4 detour 指向订阅外手动节点刷新保留；后台 reload 选中节点被删切 fallback 通知+日志（`BackgroundSelectionFallbackPolicy`/`SubscriptionNotifier`）；本地入站后验结构化解析（`configDeclaresLocalMixed`）缺失即失败不跳过；sing-box 全重启失败真正恢复旧内核（重新 `startOrReload` 旧配置，不恢复则明确失败）。集成：golden 重新生成 Xray 4 个 + sing-box 3 个（bypassLan 统一、FakeIP-first 顺序），`A0XrayFakeIpTest` 恢复顺序断言。
- **M/N/O/P/Q 五轮追加审计（第三~七轮，摘要见 `docs/1.0.16-audit-notes.md` §10–§14）**：
  - **M 轮（第三轮，M1–M2）**：停止/启动串行化（guard stop 轮询后复查 `sessionStillCurrent`/user-stop、旧 `stopEverything` 带 generation 不杀新会话、已 STOPPED 点停止仍确认守卫、守卫确认按进程/TUN 真退出）；fallback 判定 remap id、通知入口、手动更新通知；内核错误全脱敏（logcat/UI/通知）、lanShare 未校验 UI 横幅、sing-box 恢复旧内核后验、远端 detour 不覆盖本地。
  - **N 轮（第四轮，N1–N3）**：USER_STOPPED/SUPERSEDED 停引擎关 TUN、STOPPED 未确认引擎仍派发 ACTION_STOP、双停止不吞守卫确认、stop→start/onDestroy 竞态（`SessionControlQueue` FIFO）、detour 来源区分（UPSTREAM/LOCAL/CLEARED）、改名撞名叠加指纹、脱敏盲区（`password:` /`key=`/`access_token=`/`api_key=`/`headers`/转义）、Mihomo 恢复旧配置后验、lanShare banner 旧引擎校验。
  - **O 轮（第五轮，O1–O3）**：stop flow 回 `sessionMutex` 串行、reload/切模式/IPv6/fatal 入队、onDestroy drain 保留 STOP、`StopRequested` 验代次、凭据轮换（password/uuid/username/pluginOpts）仍迁移定制、LEGACY detour 解冻、logcat 异常脱敏、headers/冒号分支。
  - **P 轮（第六轮，P1–P2）**：同端点仅凭据节点改名互换防串配、`publicKey`/`hostKey` 服务端身份变化提示、Authorization 整段（Digest/自定义）、多词口令、`authToken`/`clientSecret`/`passphrase`/转义嵌套 JSON 脱敏、LEGACY「采用上游」即时生效/上游清除提示、下拉重选同目标不改 LOCAL、`StopRequested` 盖戳代次与锁内复检、onDestroy drained STOP 守卫确认、排队 STOP 上限。
  - **Q 轮（第七轮，Q1–Q2）**：停止超时清 `stopInProgress` 可重试、队列 STOP 过期出队、START 等锁有界、destroy 守卫轮询确认、普通销毁 `engine.stop` 抛错写 FAILED、采用上游后手动清除 CLEARED 不复活、未刷新节点采用上游需先刷新、歧义丢定制 warning、改名+换 publicKey 提示、`pluginOpts` 连接参数变化、多词口令核对。
  - 说明：以上为各轮 subagent 汇报的已修项摘要（以代码+单测为准）。
  - **R 轮（第八轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §R）**：先停代码补证据（`0522f6f` 上一轮 1142 单测 / `1h 4m 14s` / 13-1 / Go 0.160s / APK arm64 57,094,353 `5e8df724…`，已标注被第九轮取代）；停止超时 `StopTimeoutPolicy` 代次+`acceptSeq` 双重校验、`StopTimeoutRecoveryPolicy` 延迟清理（500ms 延迟/2s 等锁/3 次重试/500ms 间隔）真正停引擎/TUN/守卫、队列 STOP 过期出队+看门狗、START/RELOAD/CYCLE 排队有界与队列容量上限、START 等锁超时不误写健康 STARTED、延迟清理耗尽写 FAILED+重试文案、延迟清理跳过健康新会话；detour 手动选空记 LOCAL+null 刷新不复活、`known=false` 残留 `lastRemoteDetourId` 不假生效、服务端身份多候选/争抢落败 warning、warning 真到 UI（`SubscriptionRefreshReports`/`SubscriptionWarningUi` + `SubscriptionManager.lastReferenceReportFor` + 弹窗/订阅卡片）、多订阅 warning 不互相覆盖（`SubscriptionReferenceReportStore` 按订阅存）、改名+换 `publicKey` 提示、`pluginOpts` 连接参数变化不继承本地定制；plain destroy 的 `engine.stop` 带超时移出主线程（1500ms+200ms）、失败/超时不关 TUN（无直连窗口）并尝试守卫接管、守卫探测 `presenceForDestroy` 保守、守卫确认消失+引擎确认停止才 STOPPED 否则 FAILED+收尾入口；测试修复 `settleScheduler`、fake `onActionStop` 设 `stoppingFlag`、延迟清理虚拟时间、`staleStopTimeout` 断言对齐生产 stopping 生命周期。
  - **S 轮（第九轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §S）**：延迟清理 `acceptSeq` 锁内捕获、`StopRequested` null 代次锁内复检、`onRevoke` 代次推进进锁、destroy 直连窗口闭环（守卫接管等待确认/迟到 native stop 不交错）、清理内 `engine.stop` 有界化、守卫探测异常保守、`stopFlow` 失败重试、队列拒绝副作用代次+健康复检、看门狗单实例、测试 fake 改回生产 stopping 语义+`cleanupScope` 复活竞态+订阅 warning 生产 store/UI 连线、最终 HEAD 证据重跑。
  - **T 轮（第十轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §T）**：同会话停止不被 healthy-skip 吞（acceptSeq 相等/未知必须真停）、队列拒绝真传 `acceptSeqAtSubmit`、restore START 被拒绝/超时写 FAILED 终态、`PendingEngineStopRegistry` 门禁（旧引擎未确认停止不得并行启动新内核）、`EngineScopedHost.protectSocket` 按引擎身份拦截 + `TunOwnershipGate` 原子 TUN 归属、stopFlow 失败自动重试（有界/退避/去重）+ 看门狗退出补查重臂 + onDestroy 主线程预算 ≤3s / 后台 finalizer 预算 8s、`SessionCleanupProductionWiringTest` 直接驱动生产实现。
  - **U 轮（第十一轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §U）**：finalizer 代次守卫 + 预算硬上限（`FinalizeDestroyPolicy`/`FinalizeDestroyGuard`）、restore 终态信号归属校验（`RestoreSignalPolicy`）、`ControlCommandStampGate` 锁内覆盖盖戳并入队 + Stop 执行 acceptSeq 复检（`StopRequestPolicy.staleAcceptSeqReason`）、看门狗逐条过期（`SessionControlQueue.expireNext`）、`StopTimeoutFinalizer`/`DelayedStopCleanupDriver` 生产 internal 驱动器与测试驱动生产本体。
  - **V/W/Y 轮（第十二轮/收尾轮/修正轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §V/§W/§Y）**：V 轮 —— destroy finalizer 不自我推进代次、进程级共享 gen/acceptSeq、hard budget 截断 closeTun/状态写/START 重派 + 检查动作同锁原子；restore TTL/restart-in-flight/token/唯一 tmp/兜底终局；延迟清理耗尽 acceptSeq 锁内+再重试+守卫接管、`preservedActive` 删除。W 轮 —— 守卫接管 `GuardTakeoverGate` 原子化、hard budget 内层门控 stopFlow 状态写/closeTun/postError/异常、restore TTL token 随机+时效、watchdog terminal gate、跳板 TTL、abort order。Y 轮 —— onRevoke 自推进豁免与 acceptSeq 判据、回滚所有权令牌、迟到建立堵死/回滚失败不吞、预算耗尽迟到 engineStopConfirmed 不写、commitStopped 守卫确认后写 STOPPED、预算耗尽不吞排队 START、restore started 终局不可覆盖/原子写、TTL 对齐、token 脱敏、watchdog SKIP_TERMINAL blockedReason+通知、ProcessRestart import 修复、证据最终 HEAD。
- **集成修复**：`EngineContracts` 缺 `OutboundRefs` import、`FakeIpRangeGuard` 静态初始化顺序 + IPv4-mapped signed 比较、`SubscriptionManager updateLocked` return、nullable `applicationInfo`、`ProcFsSocketOwner` KDoc 嵌套注释、`RoutingScreen` `Box` import 与非 composable `tr`、`ReloadHashTracker` candidate 清除语义；golden 重新生成 14 个文件；J/K 轮后集成再重新生成 Xray 4 个 + sing-box 3 个。
- **真机待验收**：ACCEPTANCE 3.18（RD-1016/LS-1016/NF-1016/SEM-1016/UP2-1016/STOP-1016 + A–G 线 10 条重点步骤 + §3.18.2 K 轮 8 条关注点 + §3.18.3 R/S 轮关注点 + §3.18.4 T/U/V/W 轮关注点 + §3.18.5 Y 轮修正轮 6 条关注点），全部待用户真机验收；`mcp__phone__android_shell` disabled，1.0.15→1.0.16 覆盖安装未验证；**1.0.16 没有真机通过证据**。

## 2026-12-30 1.0.17 热修：修复 1.0.16 真机启动崩溃（ConfigRedactor ICU 正则）

> 分支 `fix/1.0.17`（基于 main `d1fe865`）；干净验证 commit `462d4eb`（已合并 main（`6076955`）/ 已打 tag v1.0.17 / 已发 Release（run 52589769581））。

- **根因**：`ConfigRedactor.AUTH_INLINE_REGEX` 的 `\{[^}\r\n]*}` 被 Android ICU 拒绝（JVM 接受），`YuyBoxApp.onCreate` 静态初始化 `ConfigRedactor` 时抛 `ExceptionInInitializerError` / `PatternSyntaxException near index 77`，真机启动必崩。
- **修复**：改写为 `[{][^{}\r\n]*[}]`（语义不变，脱敏单测全过）；全仓 97 生产 + 18 测试正则用 ICU 74 C API 逐条审计，仅此 1 条不兼容并改写（`docs/1.0.17-regex-icu-audit.md` 含逐条清单）；`ConfigRedactorPatterns` 安全编译（catch Throwable→记录 `patternErrors()`），失败时 `redactText`/`redactJson` 降级 `[REDACTED-REDACTOR-DEGRADED]` 整段打码，Application 启动写 PersistentLog+logcat，不闪退、不 fail-open。
- **设备等价验证**：新增 `app/src/androidTest/.../RegexIcuCompatibilityTest.kt`（3 用例：全部生产模式在 Android ICU 编译、ConfigRedactor 正常脱敏、YuyBoxApp 进程启动）；CI 新增 `instrumented` job（API 34 x86_64 emulator，`:app:connectedDebugAndroidTest`）；GitHub Actions run `52586223748`（workflow_dispatch fix/1.0.17）redaction/build/instrumented 全 success，模拟器 `Starting 3 tests` / `Finished 3 tests`；证据 `evidence/2026-12-30/android-instrumented-icu-1017.log`。
- **干净 clone 验证（commit 462d4eb）**：单测 **1294**（core-link 105 / core-config 323 含 1 skip / core-backup 50 / app 816；0 failures/errors/1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 16m 24s`（140 tasks，含 `:app:assembleDebugAndroidTest`）、官方解析 13 PASS/1 FAIL、Go `ok yuybox/mihomo-jni 0.159s`、evidence 脱敏 OK；签名 Release 1.0.17/10017：arm64 57,167,525 `ac5f449f…`、armv7 57,993,795 `96432c54…`、x86_64 61,145,566 `9af1af34…`；apksigner v2 Verified，证书 `64181674…`；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.17-arm64-v8a-release.apk`。
- **真机待验收**：CR-1017 冷启动不崩、RG-1017 脱敏正常、UP-1017 1.0.16→1.0.17 覆盖安装数据保留（ACCEPTANCE 1.0.17 清单）。
