# 进度（PROGRESS）

> 每次发版请同步更新本文件、`FEATURE_MATRIX.md` 与 `README.md`。

## 当前状态（v1.0.3，含 2026-12 全仓审计修复 + 残留修复 + 启动闪退修复）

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
  - 规则模式走「日本大阪」VLESS：浏览器 `ipwho.is` 返回出口 `103.204.172.80`（此前一版日志：TUN TCP 294、DNS 86、outbound/vless 180、进程命中 555）。
  - FakeIP 开启：日志 `route(dns-fakeip)`、`198.18.0.2`、`found fakeip domain: stun.hitv.com`。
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
- 状态：已与 main 的 B 线 Engine 抽象、E 矩阵、H 校验合并并消除冲突；yuybox-dev 容器 `:core-config:test :app:testDebugUnitTest` 通过（59402d5）；待主线合并 main 后全量回归与真机验收。
- **core-config sing-box 链式生成**：
  - CHAIN 组展开为显式出站链：节点跳生成独立合成出站 `ChainTags.hopTag(groupId, index)`，不修改原节点自身出站；首跳无 detour，之后每跳 detour 指向前一跳；链组对外 tag=末跳 tag（`groupTags[chainId]`、选中链 `finalTag` 同类）。
  - 组跳：SELECTOR/URL_TEST 与嵌套 CHAIN（取嵌套链末跳 tag）只能作为首跳，作为后续跳的 detour 目标；分组/嵌套链放在中间或末尾会静默跳过前一跳，生成期报 `CHAIN_HOP_UNSUPPORTED`；FOLDER 不可作跳。
  - 生成期错误（path 定位到 `groups[i].members[j]`）：`CHAIN_EMPTY`、`CHAIN_HOP_MISSING`、`CHAIN_HOP_DISABLED`、`CHAIN_HOP_INVALID`、`CHAIN_HOP_UNSUPPORTED`、`CHAIN_DUPLICATE_HOP`、`CHAIN_SELF_REFERENCE`、`CHAIN_CYCLE`、`CHAIN_TOO_SHORT`、`CHAIN_HOP_DETOUR_CONFLICT`、`CHAIN_NOT_READY`。被选中或被规则引用的链整链 error（不降级直连，链跳节点纳入 `hardReferencedIds`）；未被引用的坏链 warning + `CHAIN_SKIPPED` 跳过。
  - 选中节点 `groupId` 指向 CHAIN 组时不再产出悬空 `g_<chainId>`：生成期报 `CHAIN_SELECTED_BY_MEMBER`（path `profiles[selectedIndex].groupId`），只允许 `selectedProfileId=链组 id` 选中链（成功时 finalTag=末跳 tag）。
  - 规则 `group:<chainId>` 解析到末跳 tag；`ConfigResult.Success` / `EngineConfigResult.Success` 输出 `chainHopTags` 供 UI 逐跳测速。
  - 测试：`ChainConfigGeneratorTest`（两跳/多跳 detour 方向、组跳、嵌套、环、重复、缺失、禁用、节点 detour 冲突、规则引用、选中链 finalTag、`CHAIN_SELECTED_BY_MEMBER` 回归、chainHopTags、不直连回退、未引用坏链 warning+跳过）；既有 4 个 golden 未变化。
- **订阅刷新链引用**：新增 core-model `SubscriptionRemap`；`YuyRepository.replaceSubscriptionProfiles` 落库事务内重映射 CHAIN 组 `members`（节点旧 id→新确定性 id，保留 `profile:`/`group:` 前缀）、规则 `profile:<old>`、其他节点 detour，并重映射 `selectedProfileId`（选中项为链组 id 时保持不变）；`SubscriptionManager` 移除会覆盖该重映射的旧 selected 重置。测试 `ChainSubscriptionRefreshTest`（JSON payload 编码/解码往返模拟落库读回，JVM 单测无 Robolectric/Room，已注释说明）。
- **UI/VM**：新增 `AppScreen.CHAIN` 抽屉入口与节点页「链式构建器」管理入口；`ChainBuilderScreen` 支持选择/新建 CHAIN 组、有序跳列表、添加节点/分组、删除、长按拖拽重排、保存、保存并设为当前链路、整链/逐跳测速与每跳延迟；`MainViewModel` 新增 `saveChainGroup`/`selectProfile` 识别链组/`testChainUrl`（整链测末跳，走 `EngineCommands.urlTest(tag, url, timeoutMs)`），逐跳测速复用 B 线 `testChain(chainId)`（用生成器 `chainHopTags`），并收集 `chainHopTags`；`ServiceState`/`ActiveMeta`/`ConnectionManager`/`YuyVpnService` 保留 main 的 `groupTags`/`engine`/`format`/`version` 并传递 `chainHopTags`，在进程重建后由 `applyMetaToState` 恢复；主页在选中 CHAIN 时展示首跳→…→末跳名称/延迟/状态与整链/逐跳测速按钮，不再因 selected profile 为空而误报未选节点。合并后无 `BoxCommands` 残留，统一使用 `EngineCommands`/`EngineSelection`。
- **测试**：`ChainConfigGeneratorTest`、`ChainSubscriptionRefreshTest`、`ChainUiLogicTest`（ChainDraft 增删/拖拽移动、ChainTagsResolver、ChainView）。真机/Redroid 未在本环境实测。

### B 线（line-b-engine）Engine 抽象 + SingBoxEngine
- 状态：代码完成并合并 main（454a718；测试加固 22d7812），待 yuybox-dev 容器复测与真机复测。分支验证：`core-config:test`、`app:testDebugUnitTest` 通过（见 14cfd8f 提交前）。
- 审计回归修复（③④，待容器复测）：
  - ③ ACTION_START 热重载：服务已在运行（`currentEngine != null`）时 ACTION_START / SYSTEM_RESTART / ACTION_RELOAD 统一走 `reloadSessionLocked`（`SessionEntryPolicy.mode` 判定），同引擎 `engine.reload` 保留旧 TUN/旧会话、失败恢复旧配置；仅内核变化才拆建；同 hash 幂等仍在锁内跳过。`startSessionLocked` 增加锁内兜底：已有引擎时转热重载，绝不冷启动拆 TUN。
  - ④ 失败回滚完整：进入 reload/切内核前捕获 `SessionRollbackSnapshot`（ActiveMeta + config + settings + hash + `SessionStateSnapshot` 的 engine/engineVersion/profileTags/tagProfiles/groupTags/chainHopTags/profileName）；成功才 `SessionRollback.applyMetaToState` 提交；失败时 `SessionRollback.restoreDisk` 写回旧 active meta/config（`ActiveSessionStore`，先 config 后 meta）并恢复 ServiceState/内存配置/hash；切内核失败重建旧引擎会话，重建失败则明确失败并 cleanup（`ServiceState.resetSessionMetadata`）。`ConnectionManager.startService` 不再在服务动作前提交会话元数据，`persistActive` 改用 `ActiveSessionStore.write`。
  - 损坏 active 不再静默回退：`ActiveSessionStore.load()` 对 meta.json 缺失/解析失败/缺 finalTag/engine-format 不一致、配置缺失/为空返回 `ActiveLoadResult.Unavailable`；服务运行中时只报错保留现有连接，未运行时明确失败并拒绝启动（不再读 profile_name.txt 或 LEGACY 顶替）。
  - 新增测试：`ActiveSessionStoreTest`、`SessionRollbackTest`，扩展 `ActiveMetaCompatTest`（validate）、`EngineSessionSwitchTest`（ACTION_START 热重载不拆 TUN、reload 失败恢复旧配置、切内核失败回滚磁盘/ServiceState/旧引擎会话）。
- 契约（08115d4）：`app/engine/` 下 Engine/EngineHost/EngineHost 数据类/EngineEvent 统一事件流/EngineFactory+EngineRegistry；`YuyBoxApp` 按需注册并隔离各内核初始化失败（`SingBoxFactory` 接管 Libbox.setup 与 1.14.11 版本校验）。
- 迁移（14cfd8f）：`SingBoxEngine` 承接 libbox 会话/命令/遥测/日志/流量/连接/延迟/TUN 回调，`YuyVpnService` 仅保留 VpnService/通知/EngineHost/会话编排；保留 epoch、300ms 防抖、同 hash 幂等、失败恢复旧配置、client 断开只重连遥测、pinned 日志、底层网络与非 VPN 优先、per-app 策略。`BoxCommands` 删除，改 `EngineCommands`（suspend）；`ServiceEventMapper` 事件→ServiceState；ActiveMeta 增 engine/format/version/groupTags/chainHopTags（旧文件缺省 SING_BOX）；哈希纳入 engine+format。
- 运行时内核选择：`ConnectionManager` 走 `EngineSelection` + `EngineRegistry` + `EngineConfigs`，不可用内核明确失败不回退；切内核停旧引擎→closeTun→清非 pinned 日志/重置会话→建新引擎启动，保留会话总流量；配置预览按目标内核生成并用对应工厂校验。
- UI：设置页默认内核选择（含可用性/版本/initError）、节点编辑内核覆盖、测速/选节点使用生成器 tag、链式逐跳测速接口 `testChain`（A 线接入）。
- 验证：分支 `:core-config:test :app:testDebugUnitTest` 通过；main 合并后回归见下。真机数据面（直连静置 60s/规则模式/TUN/UDP/DNS/切内核）**未实测**，需有可用 APK 与真机后补。

### C 线（line-c-mihomo）Mihomo
- 状态：进行中。仅有 `MihomoYaml.kt`（633e0f0）；`MihomoConfigGenerator`、`engine/mihomo/*`、Clash API 客户端、测试尚未落盘。构建帮手 c-build-helper 在 worktree `/root/workspace/wt/c-mihomo-build` 写 `mihomo-jni/` 与 `scripts/build-mihomo.sh`（尚未落盘）。主线已实证本机（开发容器待测）Go 1.26 + NDK28 可用 JNI c-shared 交叉编译 Mihomo v1.19.0；不能使用 gomobile Java 绑定（与 libbox.aar 的 go.Seq 冲突，AAR 产物改为自建 JNI AAR）。

### D 线（line-d-xray）Xray
- 状态：进行中（尚未落盘代码）。`XrayConfigGenerator`、`engine/xray/*`、测试待写；构建帮手 d-build-helper 在 worktree `/root/workspace/wt/d-xray-build` 写 `xray-jni/` 与 `scripts/build-xray.sh`。Xray v26.9.30 自带原生 TUN inbound（env xray.tun.fd，TCP/UDP/ICMP，替代 tun2socks），Go 1.27 可 GOTOOLCHAIN=auto 获取，JNI c-shared 路线已实证可编译。

### E 线（line-e-matrix）功能矩阵与生成前校验
- 状态：已合并 main（e0c8af5）；yuybox-dev 容器 `:core-config:test` 通过（修复 Mihomo DNS 断言后）。真机无直接矩阵测试。
- 单元 1（能力矩阵 API）：替换 `core-config/.../EngineCapabilities.kt` 桩，公开稳定 API：`validate(request, engine)` / `preflight`、`errorsOf` / `warningsOf`、`isError`；error code 统一 `ERROR_` 前缀，warning 用 `PROFILE_SKIPPED` / `ENGINE_PARTIAL_FEATURE` / `EMPTY_GROUP_SKIPPED` 等不带前缀的 code。另有 `protocol/transport/rule/ruleType/ruleInvert/ruleSetSrs/dns/dnsProtocol/fakeIp/perApp/perAppRule/chain/chainHopGroup/selector/urlTest/tun/clashApi/stats/connectionList/vlessEncryption/realityMlkem/ech/certPin/mux/udpOverTcp/hopInterval/profile/group/matrixMarkdown/matrixFor`。C/D 生成器开头取 `errorsOf(validate)` 非空即 Failure，否则把 `warningsOf` 并入 Success.warnings。
- 单元 2（矩阵数据 + 校验器）：新增 `EngineCapabilityMatrix.kt`（按协议/传输/TLS/规则/能力/DNS 分列的 `CapabilityEntry`，含 detail/evidence，基于 sing-box 1.14.11、Mihomo v1.19.0、Xray v26.9.30 上游源码/文档）与 `EngineValidator.kt`（逐节点字段级、逐规则、逐组/CHAIN 成员、detour 链与环、选中项/规则引用、DNS 设置与规则、FakeIP、分应用 PACKAGE/UID；未引用节点降级为 `PROFILE_SKIPPED` warning，被选中/链跳/规则引用不支持则 error，绝不 fail-open）。已与 H 线 `ConfigGenerator.validateProfile` 对齐 URL_TEST interval<10 / tolerance<0 的 path 与 code（`ERROR_INVALID_FIELD`）；SS2022 密钥、WG reserved=3、UUID 等字段完整性仍由各生成器负责。sing-box 保留 `unsupportedReason` 语义；Mihomo/Xray 按字段+能力判定（XHTTP 等带解析期 sing-box 视图的节点不会被误拒）。
- 单元 3（测试 + 文档）：新增 `core-config/src/test/.../EngineCapabilitiesTest.kt`（覆盖 XHTTP、VLESS Encryption、REALITY ML-DSA/ML-KEM、ECH、cert pin、SS 插件、TUIC/AnyTLS/SSH/Naive、链式 detour/CHAIN 组/组作跳、selector/urltest、规则取反/PROTOCOL 子集/规则 outbound、DNS 五种协议与规则、FakeIP、分应用 PACKAGE/UID、直连模式、矩阵 Markdown 与 fail-open 断言）；矩阵摘要文档放在 `core-config/src/test/resources/engine-capability-matrix.md`（供主线同步 FEATURE_MATRIX.md，未改 FEATURE_MATRIX/README）。

### F 线（line-f-packaging）打包/CI
- 状态：改动已提交分支 line-f-packaging（0ba979c），未合入 main；依赖 C/D 的 `scripts/build-mihomo.sh`/`build-xray.sh` 与本机 AAR 才能编译验证。CI 三内核缓存/构建/版本与 AAR/ABI 断言、设置页/关于页版本展示、日志头内核字段已写（F 线改动）；容器验证待做。`scripts/assert-kernel-versions.sh` 等语法已通过。

### G 线（line-g-tests）测试与验收
- 状态：分支 line-g-tests（179d348）已提交 golden 测试基础设施（`EngineGoldenTest` 等）、fixtures、验收计划 `ACCEPTANCE.md`/证据目录与 `scripts/validate-kernel-configs.sh`；未合入 main；依赖 C/D 生成器后生成 golden 并在容器验证。真机/Redroid 验收未做。

### H 线（line-h-residuals）残留收尾
- 状态：单元 1-4 与两项回归修复均已合并 main（9fffc4b 已在 yuybox-dev 容器通过 core-link/core-config/core-backup 测试）。
- 单元 1（8e9c1b0）：恢复预览列出订阅 URL 旧→新差异（脱敏 scheme+host，默认不导入时标“保留旧值”，勾选敏感字段后标“替换/导入”）；core-backup 测试 50 项通过、app 编译通过。
- 单元 2（eb4d598）：TUIC/AnyTLS 证书 pin 解析（pinSHA256/pcs/hex 转 base64 SPKI）与 LinkBuilder 导出；core-link 测试通过。
- 单元 3+4（5de9b61）：validateProfile 字段级兜底（UUID、SS method/2022 密钥、VMess alterId、hysteria 带宽、hopInterval、TUIC 枚举/heartbeat、布尔/指纹/Reality/证书 pin/ECH/WireGuard/SSH/HTTP header、SOCKS 版本、URL_TEST 组与 settings.testUrl 校验，精确 path）；core-model 共享 normalizeHopInterval，Hysteria/Hysteria2 hop_interval 与 TUIC heartbeat 输出前归一化；表示必须提供 serverPorts 否则报错不静默丢弃。`core-link:test`、`core-config:test` 通过。
- H 线完成；真机数据面未实测（本环境无可用节点/Redroid；结果以单测与日志为准，未冒充）。
- 回归修复（9fffc4b）：
  - Clash VMess `security: tls/reality` 且无 `cipher` 不再被字段校验误杀：`validateProfile` 只校验显式 `cipher` 字段，`security` 仅在为合法 VMess 加密方式时回退，`tls/reality/none` 不是 cipher；`buildOutbound` 抽出 `vmessCipher()` 与校验一致（无 cipher 输出 `security=auto`，TLS 仍开启），显式非法 `cipher` 仍报 `INVALID_FIELD`。
  - 链式组 finalTag 悬空：选中节点 `groupId` 指向 `CHAIN` 组时 `resolveFinalTag` 生成期报 `CHAIN_SELECTED_BY_MEMBER`（path `profiles[<selectedIndex>].groupId`），不再把 `final` 设为不存在的 `g_<chainId>`，也不静默落到节点自身出站；正常链式激活仍走 `selectedProfileId=<链组 id>`。
  - `ConfigGeneratorTest` 新增 `vmessSecurityTlsWithoutCipherFallsBackToAutoAndKeepsTls`、`selectedProfileBelongingToChainGroupIsRejectedInsteadOfDanglingFinalTag`。

### 构建纪律与环境（重启后必读）
- 所有 Gradle/Go/gomobile 构建与测试**只在开发主机 yuybox-dev 容器执行**，手机 proot 本地禁止构建（手机只做编排、读写代码、git 提交推送）。
- 连接方式：手机执行 `/root/workspace/devsh <<'EOF' ... EOF`（脚本读取 DSH 已保存的“开发专用”SSH 主机凭据，进入 `yuybox-dev` 容器；容器内 `/workspace/repo` 为从 GitHub 拉取的最新仓库，`app/libs/libbox.aar` 已从 `/workspace/libbox.aar` 复制）。
- 容器资源：1 vCPU、约 1.5GB 可用内存 + 6GB swap、约 5GB 磁盘。构建必须**串行**：一次只跑一个 Gradle 或 Go 进程；Gradle 用 `--no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1200m -XX:MaxMetaspaceSize=512m"`；Go AAR 三内核逐个（每内核三 ABI 内逐个）构建；构建前 `free -m`/`df -h`，不足先降并行/清理生成目录（不要乱删源码）。
- 流程：手机提交分支并 push → 容器 `git fetch origin` 后 checkout 分支或主线的指定 commit → 容器构建/测试 → 失败日志回传对应子代理修复 → 通过后主线合并 main 并更新 PROGRESS。
