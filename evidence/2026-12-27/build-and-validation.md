# 2026-12-27 三内核 + 链式增强构建与校验证据

> 所有构建/测试均在开发主机 yuybox-dev 容器内执行（手机 proot 只做编排与代码读写）；
> 以下证据属于**代码/配置/打包层面**，**不是** Android 真机数据面验收。真机数据面见
> `ACCEPTANCE.md`（当前全部保持“未实测”）。

## 1. 开发容器与版本

- 容器：`yuybox-dev`（开发主机上的 Docker 容器；1 vCPU / 1.5 GiB 可用内存 + swap）
- JDK 21（Gradle）、Go 1.26.12 → Xray 构建自动拉取 Go 1.27.0、Android SDK 37.1 / build-tools 37.0.0、NDK 28.0.13004108
- 内核钉版：sing-box v1.14.11、Mihomo v1.19.0（613becd8eac3bfe1f3584c186b78f77760263311）、Xray v26.9.30（b26a91de4f3294e26a0ad0a970b81a386a41f789）

## 2. 全量单元测试（main）

命令（容器内串行）：
`./gradlew --no-daemon --max-workers=1 -Dorg.gradle.jvmargs="-Xmx1200m -XX:MaxMetaspaceSize=512m" :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest`

结果（2026-12-27，BUILD SUCCESSFUL）：

| 模块 | tests | failures | errors | skipped |
|---|---:|---:|---:|---:|
| core-link | 104 | 0 | 0 | 0 |
| core-config | 142 | 0 | 0 | 0 |
| core-backup | 50 | 0 | 0 | 0 |
| app | 125 | 0 | 0 | 0 |
| **合计** | **421** | **0** | **0** | **0** |

> 测试数字说明：本节为历史基线（421 项）；1.0.8 最终干净 clone 全量结果见第 12 节。历史版本测试数按原值保留，不再统一改写。

包含：A 链式生成/订阅 remap/UI 逻辑、B Engine 抽象/热重载与完整回滚/损坏 meta 拒绝、C Mihomo Engine/Clash API、D Xray Engine/stats、E 功能矩阵/预检、F 打包版本契约、G 三内核 golden（sing-box chain、Mihomo chain/clash-import、Xray chain/xhttp-vless-encryption）、H 字段级校验/证书 pin/hop_interval/VMess security:tls/CHAIN 选中悬空回归。

## 3. 自建内核 AAR（来源均为钉版源码，脚本在 scripts/）

| 内核 | 构建入口 | 产物 | 字节数 | SHA-256 |
|---|---|---|---:|---|
| sing-box 1.14.11 | `scripts/build-libbox.sh` | `app/libs/libbox.aar`（arm64-v8a/armeabi-v7a/x86_64） | 85,780,246 | （沿用 CI/既有构建；非本轮重算） |
| Mihomo v1.19.0 | `scripts/build-mihomo.sh` + `mihomo-jni/` | `app/libs/libmihomo.aar`（三 ABI） | 41,172,660 | `f214f2ed3a16501a5b88e7bfcd9604fd7ce17f29a9645838ea2f8f404e8a07a1` |
| Xray v26.9.30 | `scripts/build-xray.sh` + `xray-jni/` | `app/libs/libxray.aar`（三 ABI） | 37,992,987 | `257ec2c9c38d06abf3fc05f1a17474bd2bff9328f0a08785a2101d024b01f20e` |

- Mihomo 三 ABI `.so`：arm64-v8a 39,999,688；armeabi-v7a 37,486,068；x86_64 42,734,152 字节。
- Xray 三 ABI `.so`：arm64-v8a 35,873,200；armeabi-v7a 34,720,576；x86_64 38,287,376 字节。
- 说明：`libbox.aar` 已包含 gomobile 的 `go/Seq` Java 类；第二个 gomobile AAR 会产生 Duplicate class `go.Seq`。因此 Mihomo/Xray 采用**自建 JNI c-shared 共享库并自行打包 AAR**（不使用来源不明预编译包，也不使用 gomobile Java 绑定）；脚本从钉版源码构建，并在脚本内校验版本/产物。

## 4. APK 分包与体积

- Debug（容器 `:app:assembleDebug`，三 ABI AAR 齐全，每个 APK 仅含对应 ABI 的 `libbox.so`/`libmihomo.so`/`libxray.so`）：
  - arm64-v8a：75,642,908 字节
  - armeabi-v7a：76,731,702 字节
  - x86_64：80,458,117 字节
- **当前正式签名 Release（版本 1.0.4 / versionCode 10004，release keystore，容器 `:app:assembleRelease`，R8/lintVital 通过）**：
  - arm64-v8a：56,003,829 字节（SHA256 `fa389fb7c23132de107f5238164079bcf7d4031b493e7d5b9c5ccacc42f1e2bb`）
  - armeabi-v7a：56,830,111 字节（SHA256 `e02e35e406cdb63f7e6c53f66a177df6ce4716be3bce4ccc71ff15193683a693`）
  - x86_64：59,985,622 字节（SHA256 `57392f9e13d1f83596711e6d18aefeb433d4b6a641d935464642b98878567a35`）
  - `apksigner verify --verbose --print-certs`：Verified using v2 scheme = true；证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`（CN=YUY-Box）
  - 每 APK 仅含对应 ABI 的 `libbox.so` + `libmihomo.so` + `libxray.so`（unzip -l 核验）；BuildConfig VERSION_NAME=1.0.4 / VERSION_CODE=10004。
- arm64 签名 Release APK 已复制到手机共享存储：`/sdcard/Download/DSH-Go/YUY-Box-1.0.4-arm64-v8a-release.apk`
  - SHA-256 `fa389fb7c23132de107f5238164079bcf7d4031b493e7d5b9c5ccacc42f1e2bb`
- 上一版 1.0.3 构建证据（历史）：arm64 56,001,241 / armv7 56,827,523 / x86_64 59,983,034 字节，件 SHA256 `b6229f5f…22c8af`，已被 1.0.4 取代

## 5. 官方内核二进制配置解析校验（开发容器 Linux amd64，不是真机数据面）

使用官方 release 二进制：sing-box 1.14.11、Xray 26.9.30 (b26a91d)、Mihomo v1.19.0；对仓库 golden 配置执行：

| 配置 | 命令 | 结果 |
|---|---|---|
| singbox/chain-two-hop.json | `sing-box check -c ...` | 通过 |
| xray/chain-two-hop.json | `xray run -test -c ...` | `Configuration OK.` |
| xray/xhttp-vless-encryption.json | `xray run -test -c ...` | `Configuration OK.`（VLESS Encryption 合法格式 `mlkem768x25519plus.native.0rtt.<base64url key>`；REALITY/Vision/XHTTP 均被接受） |
| mihomo/chain-two-hop.yaml | `mihomo -t -f ...` | `test is successful`（含 GeoSite/MMDB 加载） |
| mihomo/clash-import-ruleset.yaml | `mihomo -t -f ...` | `test is successful`（GeoSite cn 规则加载） |

说明：Xray 校验时配置的 `log.error` 指向 Android 路径 `/data/user/0/com.yuybox.app/files/xray-error.log`，在容器内创建该目录后通过；这是配置解析校验，不代表 Xray Android TUN/UDP 在真机连通。

## 5.1 打包/CI 断言脚本实跑（容器内）

- `bash scripts/assert-kernel-versions.sh` → 通过（scripts/build-{libbox,mihomo,xray}.sh、app/build.gradle.kts BuildConfig、core-model 版本常量三处一致）
- `bash scripts/assert-kernel-aars.sh` → 通过（三个 AAR 均存在且各含 arm64-v8a/armeabi-v7a/x86_64 `.so`）
- `bash scripts/verify-apk-abis.sh` → 通过（debug/release 各 3 个 ABI 分包，apksigner 验签通过，每 APK 仅含对应 ABI 三内核 `.so`，并输出 `app/build/outputs/apk-sizes.txt`）

## 6. 真机/Redroid 验收状态（阻塞，未冒充）

- 手机无障碍服务「DSH 手机操控」未开启：`mcp__phone__screen` 返回无障碍未开启；`mcp__phone__android_shell` 返回 `disabled`；多次 `mcp__phone__open` 被停止（用户取消本轮手机操作）。因此无法自动安装/操作新 APK 或在真机采集出口 IP/TCP/UDP/DNS/日志。
- 本环境无 Redroid 模拟器。
- 开发容器没有真实可用的代理服务端（尤其是 XHTTP、VLESS Encryption、REALITY ML-DSA/ML-KEM、两跳链式第二节点服务端），且 Linux 容器无法执行 Android VpnService TUN/UDP 数据面。
- 因此验收矩阵中三内核×三模式×出口/TCP/UDP/DNS、三内核两跳链式、Xray XHTTP/VLESS Encryption 连通、Mihomo Clash 导入+规则集分流、运行中切内核、分应用/FakeIP/绕过局域网、覆盖安装旧数据、真机版本展示/日志头全部保持**未实测**。

## 7. 已知限制/风险

- Mihomo/Xray 引擎目前没有 VpnService.protect(fd) 回传：YuyVpnService 对这两类会话通过 `TunRequest.excludeSelf` 把自身包名加入 disallowed，避免出站回环；这会影响应用内自身发起的出口 IP 检测/订阅更新是否走代理（它们将不走 VPN）。真机需验证并按需实现 JNI protect 回调。
- Xray 引擎不支持运行时 selectOutbound/urlTest/连接列表，调用会抛明确不支持错误；UI 需明示。
- Mihomo/Xray `validateConfig` 只做轻量结构校验，完整语义校验在内核 start/官方二进制。
- `MihomoConfigGenerator`/`XrayConfigGenerator` 由主线直接实现并已通过 golden 与官方二进制解析；C/D 原定子代理未交付生成器（记录在此以便追溯）。


## 8. 2026-12-27 审计未闭环项闭环证据（全部有代码/单测/构建证据；真机仍未实测）

1. **Mihomo GLOBAL 出站**：`MihomoEngine.startKernel` 在 API 就绪后检测 `mode: global` 并 `PUT /proxies/GLOBAL {"name": finalTag}`，失败抛错中止启动；测试 `MihomoEngineTest.globalModeSelectsFinalOutboundOnStart` 断言实际 PUT 请求。
2. **Xray 规则默认出站 proxy**：`XrayConfigGenerator.resolveRuleRef` 与 `MihomoConfigGenerator.resolveTarget` 均把 `OutboundRefs.PROXY` 解析为当前 finalTag（Xray 若 final 是 URL_TEST 则用 balancerTag）；回归 `EngineAuditRegressionTest.xrayRuleOutboundProxyUsesFinalTag` / `mihomoRuleOutboundProxyUsesFinalTag`；golden 已重新生成并用官方二进制校验通过。
3. **exclude-self ALLOWLIST/失败中止**：新增 `VpnTunPolicy`；ALLOWLIST 下自身仅不加入 allowed，绝不再 addDisallowedApplication；DENYLIST/无 perApp 才显式 disallow，失败 log.e 后抛 IllegalStateException 中止 TUN 建立；`VpnTunPolicyTest` 覆盖策略/失败中止；`RoutingScreen` 文案改为“sing-box 下自身进隧道；Mihomo/Xray 下自身流量直连、出口检测为直连出口”。
4. **文档脱敏**：evidence 删除开发主机 IP 与 SSH 端口行；全仓扫描无开发主机 IP/SSH 端口等访问地址，仅保留历史出口 IP（已脱敏，1.0.8 再次脱敏）与测试保留地址。**删除工作树中的敏感行不等于清除 git 历史**，历史提交中的旧内容仍需另行评估（重写历史/凭据轮换）；本文档不声称 git 历史已清理。
5. **版本递增再出包**：默认版本 1.0.3→1.0.4；Release 1.0.4 rebuilt（versionCode 10004），体积/哈希见第 4 节。
6. **其他生成器/文档**：Mihomo WG 多 IPv4/IPv6 本地地址生成期报 `INVALID_FIELD@profiles[i].fields.localAddress`（回归 `mihomoWireGuardWithMultipleAddressesFailsAtGenerationInsteadOfDangling`）；Mihomo reload 为 stop→start（cmfa 禁用 Clash API 热重载），在 `MihomoEngine.reload` KDoc、启动/重载 pinned WARN 与 README/PROGRESS 明确标注短暂直连窗口及 JNI hub.Parse hot reload 方案；Xray remote DNS 增加 `inboundTag=dns-remote`→final/balancer（remote detour=PROXY）与 `dns-direct`→direct 显式路由（回归 `xrayRemoteDnsIsExplicitlyRoutedThroughFinalOutbound`，golden 更新并经 Xray 26.9.30 `run -test` Configuration OK）；矩阵与 FEATURE_MATRIX 将 Mihomo/Xray 证书 pin 改为不支持、Mihomo 链式组跳改为不支持并与生成器一致（测试同步，`EngineCapabilitiesTest`）。
- 最终全量单测（yuybox-dev 容器，历史版本）：core-link 104 + core-config 142 + core-backup 50 + app 125 = **421，0 失败/错误/skip**；官方配置解析复测通过。


## 9. 1.0.4 启动闪退修复与 1.0.5 包（构建证据，真机未验证）

- 1.0.4 真机安装后闪退（用户反馈）；代码定位为 `YuyBoxApp.onCreate` 的 `EngineRegistry.initializeAll` 在三内核进程启动时同时加载 libbox/libxray/libmihomo 三个 Go runtime，改为仅注册工厂、按需 `ensureInitialized`（commit f40f909）。
- 版本 1.0.5 / versionCode 10005；容器全量单测 421 项通过，`:app:assembleRelease` 成功；Release 1.0.5：arm64-v8a 56,003,725 bytes（SHA256 `3e6cd9f465ad04e4a350bc6f247cf124ca711193f8313e7b19aed849d7a76a8d`）、armeabi-v7a 56,830,007 bytes（SHA256 `f0352428ae17ba7d36c2302425ca7da193ccacd8627051b7d7c2332888d7fb01`）、x86_64 59,985,518 bytes（SHA256 `8e87056aef27eb15f0de4c6287e5488aafcb31103f9d39c468f0feb868ea3770`）；apksigner v2 通过；arm64 包复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.5-arm64-v8a-release.apk`。
- 真机启动验证仍未完成（手机操控无障碍未开/android_shell disabled），不能标记“真机已修复”；若仍闪退需 logcat/tombstone，或将内核原生库隔离到独立进程再验证。

## 10. 2026-12-27 1.0.5 真机问题与 1.0.6 修复证据（真机待复测）

- 真机 1.0.5 反馈（用户，小米 14 Ultra）：sing-box 正常；运行中切 Mihomo App 闪退；重开 App 后开启代理可用但关闭代理闪退；Xray 启动失败日志 `xray: start instance: app/dns/fakedns: invalid fakeDNS setting`。
- 1.0.6 修复项：
  - 内核进程隔离改选「切内核强制重启 App 进程」：`EngineRegistry.loadedEngine` 强制同进程只加载一个内核；`EngineProcessPolicy`/`ProcessRestart` + `:restart` 进程 `EngineRestartActivity`；`YuyBoxApp` 在 :restart 进程跳过初始化；`MainActivity`/`MainViewModel` 自动重连；`ConnectionManager.build`/预览/启动/连接全路径避免在旧进程初始化第二个内核。
  - 日志落盘：`PersistentLogCore`（files/logs，按天/2MB 轮转保留 3 份、每行 flush、PROCESS START 边界、崩溃堆栈、导出历史进程）；`UncaughtExceptionHandler`；`EngineTrace` 覆盖三内核 start/stop/reload/switch/native 调用前后。
  - Mihomo：`mihomo-jni` 启动 `syscall.Dup` TUN fd（原 fd 由 VpnService 单次关闭）；`MihomoEngine.stop` 幂等（AtomicBoolean）+ stop 前 cancelAndJoin Clash 遥测；JNI stop 重复调用守卫；trace 日志。
  - 冷启动：`EngineStartup.ensureForStart/createForStart` 在 `YuyVpnService.startEngine` create 前 ensureInitialized；`EngineStartupTest`。
  - Xray FakeIP：`fakeDns` 改为 ipPool/poolSize 数组（IPv4 `198.18.0.0/15` 65535；IPv6 `2001:2::/48` 32768，按 queryStrategy 输出）；新增 golden `xray/fakeip-dns.json` + IPv4-only 测试；官方 `xray run -test` 对 FakeIP 开/关配置均 Configuration OK。
  - Xray 启动错误分类透传（配置解析/FakeDNS/TUN/端口/原生）+ 完整错误进 UI serviceError 与日志。
- 容器验证（yuybox-dev）：全量单测 433 项（core-link 104、core-config 145 含 1 门控 skip、core-backup 50、app 134；0 failures/errors）；Mihomo AAR 重建（SHA256 `6cd6b8c7…8cb915`；三 ABI so 40,000,360 / 37,486,852 / 42,734,952）；签名 Release 1.0.6 APK：arm64 56,010,481 bytes（SHA256 `a83fee3f…2d6c227`）、armv7 56,837,151 bytes（`54201ebf…b5911`）、x86_64 59,992,574 bytes（`aca860ea…a7847`）；copy `/sdcard/Download/DSH-Go/YUY-Box-1.0.6-arm64-v8a-release.apk`。
- 官方解析：Xray `fakeip-dns.json` Configuration OK；Xray `chain-two-hop.json`、`xhttp-vless-encryption.json` 均 Configuration OK；Mihomo/sing-box golden PASS（汇总 8 PASS/2 FAIL：旧版 sing-box golden 缺 cronet 动态库/Android ruleset 路径，与本次改动无关）。
- **真机尚未复测 1.0.6**：需用户安装后验证切内核不闪退、Mihomo 关闭不闪退、Xray FakeIP 可启动，并通过导出日志（files/logs）确认 dsh 落盘时序。

## 11. 1.0.7 A–H 修复证据（真机复测待用户）

- 用户 1.0.6 真机日志（4367 行）关键事实：首次 Mihomo 配置 mode=global 并按 GLOBAL 落地选中节点，08:59:48 reload 后为 rule/Match；sing-box 先 connect 后 startOrReload 导致 invalid argument / context canceled 重复断连；Xray 统计正常但无 access 日志；sing-box 切 Xray→sing-box 后出现 1 次 missing fakeip record，Mihomo reload 后 fake DNS record missing；`failed to search process` 15 次；AAAA 空答说明 IPv6=disabled；切内核跳板 CLEAR_TASK 造成双最近任务卡片。
- 1.0.7 修改摘要见 `PROGRESS.md` 1.0.7 节与 `CHANGELOG.md`；新增/更新文件：Mihomo/Xray 生成器（bypassCn geodata、DNS 直连、geodata-mode/profile、GEOSITE/GEOIP 规则、Xray access 日志）、`app/src/main/assets/geodata/*`、`GeoDataProvisioner.kt`、`scripts/fetch-geodata.sh`、`scripts/validate-kernel-configs.sh`、`MihomoEngine`（GLOBAL 组日志 + reload 保留 TUN + mode 日志）、`SingBoxEngine`（CommandClient 生命周期）、`XrayEngine`（access/error tail）、`CommandClientPolicy`、`NetworkLogClassifier`、`ProcFsSocketOwner`、`SessionSettingsLog`、`GuardVpnService`、`EngineRestartActivity`、`ProcessRestart`、`EngineProcessPolicy`、`GeoDataProvisioner`。
- 容器验证（yuybox-dev）：全量单测 452 项（core-link 104 / core-config 153 含 1 个门控 skip / core-backup 50 / app 145；0 failures/errors）。
- 官方二进制解析：`scripts/validate-kernel-configs.sh --golden` 13 PASS / 1 FAIL（唯一 FAIL：旧 `multi-protocol.json` 依赖 cronet 动态库环境缺失）；新增 `singbox/bypass-cn`、`mihomo/bypass-cn`、`mihomo/global-mode`、`xray/bypass-cn` 全 PASS，报告归档 `evidence/2026-12-27/kernel-config-validate-1.0.7.txt`。
- 签名 Release 1.0.7：arm64 63,348,611 bytes（SHA256 `fb07cd4287851632ac100bf81e3b4172057be34c91b418fc002f125d4de1dd05`）、armv7 64,175,281（`4dd1f23c…4fa5`）、x86_64 67,330,704（`d568a14e…440e`）；APK 含 assets/geodata/geosite.dat+geoip.dat；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.7-arm64-v8a-release.apk`。
- 仍待真机验证：A 三核绕过大陆日志（DIRECT/节点命中）、B 四路径模式/选中一致性、C 连续 6 次切内核单卡片、D Xray access/DNS/路由日志与流量增长、E 3 次冷启动+2 次 reload 零 invalid argument、F 按应用命中 found package name / 重启后无 fakeip missing、G IPv6 开/关日志与解析、H reload/切内核瞬间无本机直连 IP（守卫 VPN 生效）。

## 12. 1.0.8 修复、最终构建与验证证据（真机待用户）

> 并行子代理完成 A0–H 审计/修复，主代理在 yuybox-dev 容器完成全量单测、官方二进制解析与签名 Release 构建/验签；**仍无真机安装/通过证据**。以下记录最终状态与仍需用户真机验收项。

### 12.1 1.0.8 代码事实（非真机证据）

- **A0 Mihomo DIRECT DNS**：`MihomoConfigGenerator` 的 `BYPASS_LAN_IPV4` 排除 `198.18.0.0/15`；直连模式 `fakeIpActive=false` 并告警 `FAKEIP_DISABLED_DIRECT`；rule/direct 模式校验 `default-nameserver` 必须是纯 IP 的 UDP/TCP 直连 DNS，否则 `DNS_BOOTSTRAP_INVALID`；`proxy-server-nameserver`/`default-nameserver` 使用直连 DNS；`geo-auto-update: false`、`profile.store-selected: false`、`store-fake-ip` 随 `fakeIp && !isDirect`。
- **A0 Xray FakeIP**：直连禁用并告警；`fakeIpActive` 时 `sniffing.enabled=true`、`destOverride` 追加 `fakedns`、`metadataOnly=false`；`fakeDns` 为 `ipPool/poolSize` 数组（IPv4 `198.18.0.0/15` 65535，IPv6 `2001:2::/48` 32768，按 queryStrategy 输出）；路由把 `198.18.0.0/15`、`fc00::/18`（IPv6 开启加 `2001:2::/48`）指向 `block`，fakeIP 记录缺失不发给节点/直连。
- **A0 切内核窗口**：`ProcessRestart` 启动 `EngineRestartActivity` 时加 `NEW_TASK|CLEAR_TOP|SINGLE_TOP`（不再使用独立 taskAffinity/excludeFromRecents）；跳板等退出锁释放后以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 启动主 Activity 并 `finish()`；`EngineRestartActivity` 不再调用 `finishAndRemoveTask()` 或 `CLEAR_TASK`。
- **A 守卫/失败处理**：`GuardVpnService` 8 秒后仅 `notifyBlockedAfterTimeout()` 并写 `[guard] guard VPN still blocking after timeout; waiting for user retry/stop (no direct passthrough)`，不再自动 `stopSelf()`；`YuyVpnService.onEngineFailure` 先尝试 `GuardVpnService.startAndWait`，失败时按 `EngineSwitchGuardPolicy` 保留现有 TUN（`deferTunCloseForFailure`）；`ProcessRestart.abortRestart` 在 `guardActive=true` 时绝不停止守卫，并通过 `onFailure` 回调 UI（`MainViewModel` 写入 `actionError`）；`RestartExitLock` 用 `files/restart-old.lock` 做进程退出握手。
- **B reload/TUN**：`TunRequest.tunFingerprint()` 覆盖会话名/MTU/双栈地址/DNS/路由/排除路由/bypass/metered/per-app/excludeSelf；`MihomoEngine.reload` 在 VPN→VPN 且指纹变化时抛 `EngineReloadException(oldConfigRestored=true)` 并保留旧配置；`YuyVpnService` 对 `oldConfigRestored=true` 不再二次 reload；`mihomo-jni/main.go` 启动时 `syscall.Dup(tunFD)` 防止 sing-tun 关闭原 VpnService fd（double-close 修复证据）。
- **C 日志**：`XrayLogFiles` 单文件上限 `1_048_576` bytes，`rotateIfNeeded` 仅在 `offset == length` 后原地截断；`XrayEngine.clearLogs` 同步清 access/error；导出走 `PersistentLog.exportText`，仍经过脱敏；`files/logs` 自身 2 MiB/保留 3 份（与 Xray 源文件 1 MiB 上限不同，文档不再混写）。
- **D 防篡改**：`GeoDataProvisioner.ensure` 每次启动（即使版本标记匹配）都校验 4 个目标文件的 SHA-256，资产/目标损坏即抛错、拒绝启动；`MihomoConfigGenerator` 写 `geo-auto-update: false`；仓库根 `.gitattributes` 仅含 `*.dat binary`。
- **E GLOBAL**：`MihomoEngine.startKernel` 仍显式 `PUT /proxies/GLOBAL {"name": finalTag}` 并记录 `Mihomo GLOBAL 模式已落地选中出站`；`MainViewModel` 在 Mihomo 组内切节点时提示 `store-selected=false` 导致 reload/重启后回到配置顺序首节点；1.0.6 首启 GLOBAL 根因**未证实**：代码只能证明 mode 来自 settings.routeMode、无自动切换；日志无法反推启动与 reload 之间的设置变化，新增 active config prepared 日志用于定位。
- **F procfs**：`ProcFsSocketOwner` 全扫最小间隔 250ms（最多 4 次/秒）、查询缓存 5 秒、最多 256 项；`YuyVpnService` 命中日志 5 秒限频；`ServiceEventMapper` 对 fakeip 缺记录日志 5 秒限频。**这些只是代码/单测；现代 Android 的 /proc 可读性导致的能力未在真机证实。**
- **G IPv6**：`ConnectionManager` 检测 `hasGlobalIpv6` 并把 configured/effective 写入 `ActiveMeta`；`YuyVpnService.resolveSessionSettings` 用 effective 值构建引擎/TUN；`SessionSettingsLog` 输出 `IPv6 mode=auto (configured, effective=enabled|disabled...)` / `disabled by setting` / `enabled by setting` / `proxy-only by setting`；`[ENGINE] active config prepared: ... ipv6Configured=... ipv6Effective=...`。

### 12.2 本轮未验证与需主代理/用户补的项

- **干净 clone 复验（commit d97c43ad88f8b23035d4c485875b65f488f75910）**：全新 `git clone --branch fix/1.0.8`，构建前 `git status --porcelain` = 0；复制三个 AAR 与 local.properties（均被 gitignore，构建后 status=0）；`--no-build-cache --rerun-tasks` 全量单测 **526** 项（core-link 104 / core-config 173 含 1 个门控 skip / core-backup 50 / app 199；0 failures / 0 errors / 1 skipped）；原始日志归档 `evidence/2026-12-27/clean-clone-test-build-108.log`（`BUILD SUCCESSFUL in 8m 54s`，97 tasks executed）；测试计数/APK SHA/apksigner/官方解析原始输出归档 `evidence/2026-12-27/clean-clone-post-108.txt`。
- **APK 构建/验签（干净 clone）**：versionName 1.0.8 / versionCode 10008；arm64-v8a 63,371,943 bytes（SHA256 `69966bbe370ed6ba593b96f199aab122016785abf10070630e65de4ab862ca5a`）、armeabi-v7a 64,198,613 bytes（`f41e388d048752c49e8031d314fedf2ecac7055bffd0eb2cde2f9eb2f904efa5`）、x86_64 67,354,036 bytes（`0669368e15b49c5f16c88c8df5208315af0eaf1402204016d35d7caf484f4c8a`）；`apksigner verify` v2 通过，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.8-arm64-v8a-release.apk`（手机 SHA 已核对）。1.0.8 未重建内核 AAR（沿用既有 libbox/libmihomo/libxray）。覆盖安装未验证。
- **官方解析（干净 clone）**：`scripts/validate-kernel-configs.sh --golden` 13 PASS / 1 FAIL；唯一 FAIL 为旧 `sing-box/multi-protocol.json` 缺 cronet 动态库环境；singbox/mihomo bypass-cn、mihomo global-mode、xray fakeip-dns/bypass-cn/chain/xhttp 等全 PASS；报告归档 `evidence/2026-12-27/kernel-config-validate-1.0.8.txt`。
- **未执行真机验收**：`ACCEPTANCE.md` 3.10 的 18 格与补充项全部为 `待用户真机验收`；不得据此写成“已通过真机”。覆盖安装（1.0.7→1.0.8）未验证，仅同签名与 versionCode 10008 递增。
- 并行子代理修改了代码/测试（Xray/Mihomo 生成器、guard 生命周期、B/C/D/E/F/G 与文档），主代理集成后已跑上述回归；`docs/1.0.8-audit-notes.md` 保留审计过程与残留清单。
- **复审补修（含 1e3dd45 与 c482d11 审计）**：B 的 UI/service hash 纳入 TUN 指纹（单改 per-app/allowBypass 不再静默吞，进入服务/引擎明确拒绝并要求断开重连）；A 跳板 ready marker 未确认不杀旧进程、守卫 marker 写失败旧服务 onRevoke 置 FAILED/阻断；A0 用户 FakeIP 段 IP-CIDR DIRECT 拦截（`FAKEIP_RANGE_DIRECT`，含 FakeIP 关闭时）与残留下载兜底（Xray 无条件 blackhole；Mihomo 仅 rule 模式 FakeIP 关闭时 REJECT，global/direct 忽略 rules 无兜底；sing-box rule/global FakeIP 关闭时 reject 位于 bypassLan 之前，direct 不生成）；C 源日志 1MiB 硬上限（超限截断并记录 dropped）与异核清空清源文件；E 根因未证实；G 文案“需断开重连”；历史版本测试数保留原值；1.0.8 结果以干净 clone 最终节为准。

### 12.3 敏感行扫描（仅工作树文本，不含二进制资产）

- 扫描范围：`*.md`、`*.kt`、`*.kts`、`*.sh`、`*.yml`、`*.json` 等非二进制文本；跳过 `app/src/main/assets/geodata/*.dat` 等二进制资产。
- 结果：**未发现开发主机公网/内网 IP、SSH 端口、`root@`、`sshpass`、实际 `storePass=`/`keyPass=` 值、私钥、真实令牌或订阅 URL**。
- 历史文档中的真实节点出口 IP、第三方域名（1.0.1 真机日志）、本地 `devsh` 路径/“SSH 主机凭据”措辞已脱敏或删除（README、FEATURE_MATRIX、PROGRESS、本文件）。
- 代码中出现的 `storePass`/`keyPass` 仅是 `scripts/build-release.sh` 读取私有 properties 的字段名，`YUYBOX_KEYSTORE_PASSWORD`/`YUYBOX_KEY_PASSWORD` 是环境变量名/占位，不是凭据值；`build.gradle.kts` 仅读取环境变量。
- **删除工作树中的行不等于清除 git 历史**：已被提交过的历史内容仍存在于 git 对象中；如需彻底消除，需评估重写历史并轮换相关凭据。本轮未改写 git 历史，也未做提交/推送。

## 13. 归档脱敏规则

- 归档任何测试/构建原始日志前，先移除 SSH/连接提示中的开发主机 IP、端口、用户名、密钥路径与凭据字段（SSH 客户端输出的 known_hosts 主机提示行，含开发主机地址与端口）；`clean-clone-post-108.txt` 首行主机 IP+端口已删除。
- 本仓库 evidence 只保存已脱敏结果；删除工作树行不等于清除 git 历史。

## 14. 1.0.9：自动恢复、详细通知、新图标、Xray 应用层 URL 测速（真机待用户验收）

- **干净 clone 验证 commit**：`aca2d9ff50cbc786314b9eece92060b6288080df`（分支 `fix/1.0.9`，新目录 `/workspace/clean109`；构建前后 `git status --porcelain`=0；复制三个被 gitignore 的 AAR 与 local.properties）。强制 `--no-build-cache --rerun-tasks`；`BUILD SUCCESSFUL in 9m 8s`（97 tasks executed）。
- **全量单测 540 项**：core-link 104 / core-config 173（含 1 个门控 skip）/ core-backup 50 / app 213；0 failures / 0 errors / 1 skipped。原始日志 `evidence/2026-12-27/clean-clone-test-build-109.log`，验证输出 `clean-clone-post-109.txt`。
- **签名 Release 1.0.9 / versionCode 10009（三 ABI）**：arm64-v8a 64,135,699 bytes（SHA256 `da672a0cd1e6ea4e6e1e99042096fb4cb2ef0c0619b7cb6982fdca1759b93274`）、armeabi-v7a 64,962,369 bytes（`1ccd898d5ef89a3a5975e520d2b7083bb78c484bf62effe28d00f8beaf856213`）、x86_64 68,117,792 bytes（`2baf25fc239350ef5eedee984fed46c59e3052a779d176c8b3f92575129e5031`）；`apksigner verify` v2 通过，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.9-arm64-v8a-release.apk`（手机 SHA 已核对）。
- **官方解析（干净 clone）**：`scripts/validate-kernel-configs.sh --golden` 13 PASS / 1 FAIL；唯一 FAIL 为旧 `sing-box/multi-protocol.json` 缺 cronet 动态库（环境）；报告 `evidence/2026-12-27/kernel-config-validate-1.0.9.txt`。1.0.9 未改动配置生成器/DNS/FakeIP 逻辑，golden 与 1.0.8 一致。
- **代码变更范围（相对 1.0.8）**：自动恢复/守卫交接（ProcessRestart、EngineRestartActivity、YuyVpnService、GuardVpnService、MainActivity、MainViewModel、RestoreHandoffPolicy+测试）；详细通知（YuyNotifications+ServiceState 状态源+YuyVpnService 切模式 action+测试）；图标资源（docs/assets/icon-1024.png、drawable-*/ic_launcher_foreground.png、ic_launcher_monochrome.png、drawable/ic_launcher_background.xml、mipmap-*/ic_launcher*.png、ic_stat_yuy.xml、ic_tile.xml、README 顶部）；Xray 应用层 URL 测速（XrayAppUrlTester、XrayEngine.urlTest、MainViewModel 错误/文案、Profiles/Dashboard 应用层标注+测试）。未改配置生成/DNS/FakeIP。
- **上一轮清理**：`clean-clone-post-108.txt` 首行开发主机 IP+端口已删除；新增归档先脱敏规则；ACCEPTANCE 三处“1.0.8 未重跑 golden/官方解析”对齐为实际重跑结果。历史版本计数保留原值（231/410/421/433/452）；1.0.8 为 526；1.0.9 为 540。
- **1.0.8 真机手动证据（用户设备，2026-12-28，导出日志未入库）**：手动连接后三核数据面可通（sing-box 全局/规则/直连+绕过大陆开、Mihomo 直连/规则/全局+绕过大陆开、Xray 全局均验证国外走节点/国内直走本机出口；具体节点/本地出口 IP 不写入证据）。两次切内核（01:49:12 Xray→Mihomo，02:10:56 Mihomo→Xray）日志显示：新进程已启动、守卫 VPN `still blocking after timeout`、主窗口未回前台、无 `startEngine begin`，手动打开 App 后才 `startEngine`/恢复；根因即 1.0.8 自动连接只在 `MainActivity.onCreate` 且被 `savedInstanceState==null` 门槛挡住，已由 1.0.9 修复。
- **真机待用户验收**：ACCEPTANCE 3.11 全部 `待用户真机验收`（6 次连续切内核自动恢复/10 秒内有网/窗口自动回前台/单卡片/无直连/日志每次 startEngine 且无 guard still blocking 超时；守卫失败通知重试；通知三核详细内容/按钮/锁屏/渠道；新图标桌面/抽屉/最近任务/应用列表/通知小图标/圆形遮罩/主题；Xray URL 测速真实延迟进历史+断开明确失败+链式端到端+单测不回退；1.0.8→1.0.9 覆盖安装）。本环境 `mcp__phone__android_shell` 返回 disabled，无法自动覆盖安装；**1.0.9 没有任何真机通过证据**。

## 15. 1.0.10：FakeIP 直连持久化、通知拆分、节点累计流量、审计修复（真机待用户验收）

- **干净 clone 验证 commit**：`3641d23a814813bdcd1e77f5b893a20aa90f5655`（分支 `fix/1.0.10`；全新 clone；构建前后 `git status --porcelain`=0）；`--no-build-cache --rerun-tasks`，`BUILD SUCCESSFUL in 8m 43s`（97 tasks）。
- **全量单测 545 项**：core-link 104 / core-config 173（含 1 个门控 skip）/ core-backup 50 / app 218；0 failures / 0 errors / 1 skipped。原始日志 `evidence/2026-12-27/clean-clone-test-build-1010.log`，原始输出 `clean-clone-post-1010.txt`。
- **签名 Release 1.0.10 / versionCode 10010（三 ABI）**：arm64-v8a 64,141,439 bytes（SHA256 `4300fc84a91bc872c5e1e2eb86318042f212032f6220b7e30d7c8dfcd8ade7b7`）、armeabi-v7a 64,968,109 bytes（`16aaaf669648d393fe4ad7a73d7bc572d1f000e95f1826d869ddea357f768ecc`）、x86_64 68,123,532 bytes（`abb67fead6f6ac6e1a9735e64e70ed7935ad1ae47ec4e4cb4c3cc20031120965`）；`apksigner verify` v2 通过，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.10-arm64-v8a-release.apk`（手机 SHA 已核对）。
- **官方解析（干净 clone）**：13 PASS / 1 FAIL；唯一 FAIL 为旧 `sing-box/multi-protocol.json` 缺 cronet 动态库（环境）；报告 `evidence/2026-12-27/kernel-config-validate-1.0.10.txt`。golden `direct-proxy-only.json` 与 `mihomo/global-mode.yaml` 因 1.0.10 直连保留 FakeIP 更新并提交。
- **代码变更范围（相对 1.0.9）**：A FakeIP（ConfigGenerator/MihomoConfigGenerator/XrayConfigGenerator direct 保留 fakeIP/cache/sniffing、规则 reject/blackhole；测试与 golden）；B 通知拆分（ServiceState.TrafficSplit、TrafficSplitTracker、YuyVpnService OutboundTraffic 累计、YuyNotifications 两行速度/总量、测试）；节点流量（NodeTrafficStore 文件持久化、NodeTrafficAccumulator、引擎 OutboundTraffic 累计按 tag/链式每跳、chainHopProfiles 元数据、MainViewModel/ProfilesScreen/SettingsScreen 显示与重置、测试）；C 审计（SessionRollbackSnapshot routeMode/bypassCn 回滚、无 TUN 置 FAILED+通知、失败通知 private/public、contentText 错误、monochrome 66dp 安全圆）。
- **限制/说明**：Xray-core fakeDns 无持久化字段：direct 保留 fakeDns+强制 sniffing，重载后旧假 IP 通过 TLS/HTTP/QUIC 嗅探还原；无法嗅探的由 blackhole 快速拒绝，不 5 秒直连。Mihomo `/connections` 快照在连接关闭间隔可能丢最后一次增量（仅正增量、不重复计）。某内核拿不到拆分数据时通知只显示总速度；节点无流量数据/无法归因显示「—」。
- **1.0.9 真机反馈**：全局/规则切直连后浏览器缓存的旧 FakeIP（198.18.x）连接因 reload 清空映射被当真实 IP 直连 5 秒超时（sing-box/Mihomo 均有；Xray 同查）；已作为 A 项修复，1.0.10 真机项全部待用户验收（ACCEPTANCE 3.12）。
- **环境限制**：`mcp__phone__android_shell` disabled，无法自动覆盖安装 1.0.9→1.0.10；**1.0.10 没有任何真机通过证据**。

## 16. 1.0.11：自动恢复超时、折叠两行通知、FakeIP 快速拒绝、归因/迁移/日志（真机待验收）

- **干净 clone 验证 commit**：`f3a2d92a06de318fa01cd7ebfcaeb1490149e9ed`（分支 `fix/1.0.11`）；`--no-build-cache --rerun-tasks`；`BUILD SUCCESSFUL in 8m 49s`。
- **全量单测 591 项**：core-link 104 / core-config 176（含 1 个门控 skip）/ core-backup 50 / app 261；0 failures / 0 errors / 1 skipped。原始日志 `clean-clone-test-build-1011.log`、`clean-clone-post-1011.txt`。
- **签名 Release 1.0.11 / versionCode 10011**：arm64 64,152,927 bytes（SHA256 `fd104748aa089a9afc4c42ed7c6765dae052d06036dd753a947c22f4c7c9ee1f`）、armv7 64,979,597（`e8296c8342ffe1ecf553afb091d906b4258acef3fe50109127abd405c4bcd4b0`）、x86_64 68,135,020（`84d3def0e70cc50294c9bbb078e13f82b6f31b993e2e3a6d48a2ab454bf680b6`）；apksigner v2 通过；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.11-arm64-v8a-release.apk`。
- **官方解析**：13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.11.txt`；golden 6 项更新（sing-box 假 IP reject、Mihomo global mode:rule）。
- **内容**：自动恢复 root cause（跳板 SharedPreferences 旧值/日志未初始化/1.5s/abort 竞态/ACTION_START 异常）与修复（restore-request 文件、target 显式、日志初始化、4s、ack 拉 UI、failed 不重复 connect）；DecoratedCustomViewStyle RemoteViews 折叠两行；sing-box/Mihomo FakeIP 快速拒绝 + Mihomo mode:rule direct/global + MihomoEngine global 检测；TrafficSplitTracker 双源 available/总量钳制；NodeTrafficStore 订阅 idMap 迁移；恢复旧会话 TUN 检查；LogReplayDeduplicator + XrayLogParser 级别。
- **真机待用户验收**：ACCEPTANCE 3.13 全部项（6 次自动恢复、通知折叠/展开、FakeIP、归因、迁移/日志、1.0.10→1.0.11 覆盖安装）；`mcp__phone__android_shell` disabled，无法自动覆盖安装；**1.0.11 没有真机通过证据**。

## 17. 1.0.12：跳板 5 秒、Mihomo 2080 监听、通知对比度、折叠两行（真机待验收）

- **干净 clone 验证 commit**：`63c209fd14fad644c3d70c081e83a2f0e978f269`（分支 `fix/1.0.12`）；`--no-build-cache --rerun-tasks`；`BUILD SUCCESSFUL in 9m 3s`。
- **全量单测 611 项**：core-link 104 / core-config 176（含 1 个门控 skip）/ core-backup 50 / app 281；0 failures / 0 errors / 1 skipped；日志 `clean-clone-test-build-1012.log`、`clean-clone-post-1012.txt`。
- **Mihomo JNI 重建与 Go 测试**：`scripts/build-mihomo.sh` 在开发容器重建 `libmihomo.aar` 41,181,412 bytes（SHA256 `f8dba27e585566c5406065af48b986322fcf5cd4abaf94483d356ae5f7845875`；三 ABI `.so` 40,010,824 / 37,498,964 / 42,746,568 bytes）；`CGO_ENABLED=1 go test -tags with_gvisor,cmfa -v` 5 项全部通过（ok yuybox/mihomo-jni 0.361s）。Go 测试运行需 host gcc 与 JDK `jni.h` include。
- **签名 Release 1.0.12 / versionCode 10012**：arm64 64,158,975 bytes（SHA256 `7f20d0dbe617b24559c6aea6298fe5106fdbe98dd656b839c283f4287e1408ad`）、armv7 64,984,521（`03b06c409486aec20f907f19195c637633fd52224d86cebf18710d4d2104be0c`）、x86_64 68,138,240（`329e4a5d18a3248356464ecf3d89ce1c4eb3846c7ab4436488e1a904d7deaa48`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.12-arm64-v8a-release.apk`。
- **官方解析**：13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.12.txt`。
- **内容**：自动恢复 generation/新 Activity/onResume/500ms ack/失败不重复 connect；Mihomo 关闭全部监听+waitTCPClosed+goStart 端口校验+LocalMixedPortPreflight；通知对比度主题色 70% 13sp；TrafficSplitTracker 已知模式零值两行。
- **真机待用户验收**：ACCEPTANCE 3.14 全部；`mcp__phone__android_shell` disabled，1.0.11→1.0.12 覆盖安装未验证；**1.0.12 没有真机通过证据**。

## 18. 1.0.13：通知观感、守卫看门狗、reload 端口预检、归因自检、日志（真机待验收）

- **干净 clone 验证 commit**：`11d32cac29d1256b00f6357908d8423e63c4b263`（分支 `fix/1.0.13`）；`--no-build-cache --rerun-tasks`；`BUILD SUCCESSFUL in 9m 6s`。
- **全量单测 643 项**：core-link 104 / core-config 177（含 1 个门控 skip）/ core-backup 50 / app 312；0 failures / 0 errors / 1 skipped；日志 `clean-clone-test-build-1013.log`、`clean-clone-post-1013.txt`。
- **Mihomo AAR 重建/Go 测试**：`libmihomo.aar` 41,188,210 bytes SHA256 `9c837b26e0e3e7dda903be6e8ce8a6e205693c4b14b84135b4fe3c1887b12fb6`；Go 测试全通过（CGO_ENABLED=1 gcc，ok yuybox/mihomo-jni 0.160s）。
- **签名 Release 1.0.13 / versionCode 10013**：arm64 64,165,747 bytes（SHA256 `1a787ca1ab410166c9aab4a4be6ea686df8cb17b31a8d2e3b8f30f82157b500b`）、armv7 64,992,021（`548a6cfef6daa08023ee3e058e23d8b83474c6f0f1c135ff6810901a589070e0`）、x86_64 68,143,788（`2e3219e9673846c80f40b6b4cc65b749321f0150e91e01931be0a0cedbb08b7a`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.13-arm64-v8a-release.apk`。
- **官方解析**：13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.13.txt`。
- **内容**：通知标题/字号/颜色/padding/组名；守卫 marker onResume+watchdog 重试；reload 增量端口预检+Mihomo 真 bind 探测；规则模式归因自检降级；Xray 出站失败 WARN/ANSI 剥离。
- **真机待用户验收**：ACCEPTANCE 3.15 全部；`mcp__phone__android_shell` disabled，1.0.12→1.0.13 覆盖安装未验证；**1.0.13 没有真机通过证据**。

## 19. 1.0.14：归因滑动窗口、lanShare、通知字色、TCP protect、省电（已发 GitHub Release；真机待验收）

- **干净 clone 验证 commit**：`300fc4503696c63aa9cb393bffabd7ae194f5378`（分支 `fix/1.0.14`）；`--no-build-cache --rerun-tasks`；`BUILD SUCCESSFUL in 9m 24s`。
- **全量单测 680 项**：core-link 104 / core-config 177（含 1 个门控 skip）/ core-backup 50 / app 349；0 failures / 0 errors / 1 skipped；日志 `clean-clone-test-build-1014.log`、`clean-clone-post-1014.txt`。
- **Go 测试**：`mihomo-go-test-1014.log`（mihomo-jni v1.19.0 端口/监听测试全部通过，缓存 ok）。`libmihomo.aar` 沿用 1.0.13 重建产物：41,188,210 bytes SHA256 `9c837b26e0e3e7dda903be6e8ce8a6e205693c4b14b84135b4fe3c1887b12fb6`。
- **签名 Release 1.0.14 / versionCode 10014**：arm64 64,177,387 bytes（SHA256 `80852f03eb8f29655af97e41634a67556827f86a292aedd21abc6d1f36cdf74b`）、armv7 65,003,661（`05eaa53f95a0566911677553218402c3c956df8e54359b74d6f255576d646598`）、x86_64 68,155,428（`a33af18674c7702e4fc7a44d4e0cb676f749f4f6e31d40f9e74358f56eefa096`）；apksigner v2 通过；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.14-arm64-v8a-release.apk`。
- **官方解析**：13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.14.txt`。
- **发版前核对**：GitHub Actions secrets 名称存在（YUYBOX_KEYSTORE_BASE64/PASSWORD/ALIAS/KEY_PASSWORD）；下载既有 GitHub Release v1.0.3 arm64 APK 用 apksigner 验证证书 SHA-256 = `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`，与开发主机签名一致；已合并 fix/1.0.14 进 main 并打 tag v1.0.14 触发 Actions Release。
- **内容**：滑动窗口归因+generation token；lanShare 监听重叠跳过；通知浅深字色；TCP socket protect；省电退避/通知刷新/日志批写。
- **真机待用户验收**：ACCEPTANCE 3.16 全部（归因滑动窗口、lanShare 同端口、通知字色四组合、TCP 测速、省电息屏30分钟/亮屏1s、1.0.13→1.0.14 覆盖安装）；`mcp__phone__android_shell` disabled，覆盖安装未验证；**1.0.14 没有真机通过证据**。

## 20. 1.0.15：节点健康/故障转移、IPv6 AUTO、检查更新、geodata/体积、拖拽、订阅代理、应用选择器（已发 GitHub Release；真机待验收）

- **状态**：分支 `fix/1.0.15`；**已合并 main（merge commit `f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft；发布记录见第 21 节）。
- **最终干净 clone 验证 commit**：`4467f734bbc0788ef284d1197efc563586a489dc`（HEAD=4467f73）；`--no-build-cache --rerun-tasks`；含 `:app:lintDebug`；`BUILD SUCCESSFUL in 41m 42s`（105 tasks）。
- **全量单测 830 项**：core-link 104 / core-config 177（含 1 个门控 skip）/ core-backup 50 / app 499；0 failures / 0 errors / 1 skipped；日志 `clean-clone-test-build-1015.log`（最终 HEAD 日志）、`clean-clone-post-1015.txt`；evidence 脱敏检查 OK。
- **签名 Release 1.0.15 / versionCode 10015**：arm64 56,937,929 bytes（SHA256 `7fa246fdb499f666c0b25e94cd1245c6b77a79844d6863d6dbefacc0bda2f7ed`）、armv7 57,764,203（`5323c0b699c870857fdb95b28021eacb36a6732ae0459913bf30b722ccbb86ee`）、x86_64 60,915,970（`f6a2c8c75b84a4b85961fa1b13b02c931cb2dd751b19634e05b31d8d9cca55dc`）；不含 geodata 资源（arm64 去重 7.3MB）；apksigner v2 通过，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.15-arm64-v8a-release.apk`；体积清单 `apk-size-manifest-1015.txt`。
- **体积实测**：`useLegacyPackaging=false` 干净构建 161,607,693 bytes（.so 未压缩 158MB）；改回 `true`（压缩 .so）+ geodata 移出后 56,937,929 bytes。**<45MB 未达**；要达成需重建/裁剪三个内核 AAR（libbox 82MB、libmihomo 40MB、libxray 36MB，未压缩）。
- **Go 测试**：`mihomo-go-test-1015.log`（`go test -count=1` 全通过，ok 0.235s）。
- **官方解析**：13 PASS / 1 FAIL（multi-protocol 缺 cronet）；报告 `kernel-config-validate-1.0.15.txt`。
- **旧证据作废**：上一轮 `4d78b86 / 772 单测 / 5de1ece3…` 的证据已改名 `superseded-4d78b86-clean-clone-test-build-1015.log`、`superseded-4d78b86-clean-clone-post-1015.txt`、`superseded-4d78b86-kernel-config-validate-1.0.15.txt`，**仅留档不引用**。
- **第三轮 pre-tag 修复**：(a) `SubscriptionUpdatePolicy.redactSecrets` 顺序修正（Authorization Bearer/Basic 整段、裸 Bearer/Basic、非 http scheme `vless://uuid@` 脱 userinfo/query、http 只留 `scheme://host`）+ 新测试；(b) `GeoDataProvisioner` 未知 marker 分类/自愈（`markerKind`/`recoveryFor`/`ensureWith`，已知 marker 损坏仍 fail-closed，无内置资产时在线自愈；新增测试）；(c) Mihomo `LocalListenProbe`：`/proc/net/tcp(6)` 通配 LISTEN + 属主 uid/inode 校验，`/proc` 不可读回退 loopback connect 不误回滚，UDP 仅 trace；(d) CI：`build` `needs: redaction`，`fix/*` push 跑单测+lint（发布/签名步骤仅 main/tag/PR/dispatch），redaction job 全分支；(e) failover：冷却期通知（限频 60s）、切换失败进冷却、SELECTOR 落盘/回滚失败按真实状态通知（`rollbackUnavailable`/`previousTag`）、健康通知 `postHealthAlert` 失败重试 1 次并 WARN；(f) TCP 测速 fd 泄漏修复、protect 失败/超时/不可达区分；(g) 归因自检 span 允许采样间隔（`silenceSince`）、代次 token 取数前捕获/emit 前复检；(h) 脱敏脚本扩全仓 + auth/bearer 凭据模式 + CI；(i) 旧 evidence 作废标注；(j) README geodata/Baseline Profile 表述纠正（`baseline-prof` 为手工最小占位，非正式 profile）。
- **内容**：健康检查/故障转移、IPv6 AUTO、检查更新、GeoDataUpdater/首启下载、拖拽排序、订阅经代理/失败通知、应用选择器、baseline profile/启动计时。
- **真机待用户验收**：ACCEPTANCE 3.17 全部（含第三轮关注点：lanShare reload 不误回滚、冷却期通知弹出、failover 通知重试、`/proc` 不可读时 loopback 兜底不误回滚）；`mcp__phone__android_shell` disabled，覆盖安装未验证；**1.0.15 没有真机通过证据**。

## 21. 1.0.15 发布记录（已发 GitHub Release；真机仍待验收）

- **合并/打 tag**：`fix/1.0.15` 已合并进 `main`，merge commit `f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`（`Merge branch 'fix/1.0.15'`）；tag `v1.0.15`。
- **GitHub Actions run 52301218166**（https://github.com/seventhrainyday/YUY-Box/actions/runs/52301218166）：`redaction` / `build` / `Attach signed APKs to GitHub Release` 全部 success。
- **Release**：https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 （非 draft）。
- **GitHub Release 正式资产（CI 构建，已下载核对）**：
  - `app-arm64-v8a-release.apk` 56,939,469 bytes，SHA256 `fe4ffb8162868b15764f239c40cb624bfe26937f937c257eb99d42c7e5e953e7`
  - `app-armeabi-v7a-release.apk` 57,763,303 bytes，SHA256 `8184a07da9987297636f036814dc00b817dc69bd22d767471facedb3ec2d9a6b`
  - `app-x86_64-release.apk` 60,916,226 bytes，SHA256 `4feb33a56890789299a3266eddffde7eadaf5258a8a18cd2258867315510ccf4`
  - 核对：`apksigner verify` v2 `Verified`；证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；`aapt` versionCode=10015 / versionName=1.0.15；APK 不含 geodata；含 libbox / libmihomo / libxray。
- **与本地验证构建的区别**：开发主机干净 clone 构建（arm64 56,937,929 bytes，SHA256 `7fa246fd…`，830 项测试验证证据）与 CI 发布的 Release 资产哈希/大小不同（构建环境差异）；两套均记录——**本地构建 = 验证证据，GitHub Release 资产 = 正式发版资产**。
- **真机**：ACCEPTANCE 3.17 全部仍为 `待用户真机验收`；本发布记录不含真机通过结论。

## 22. 2026-12-29 1.0.16：A–H 线修复 + J/K 两轮追加审计 + M/N/O/P/Q 五轮追加审计 + R/S/T/U/V/W/Y 轮（含收尾轮与修正轮）最终 HEAD `2f29fb4` 验证（真机待验收）

> 证据目录：`evidence/2026-12-29/`（本节记录其说明；1.0.16 **未合并 main / 未打 tag / 未发 Release**，无 CI Release 资产）。最终 HEAD `2f29fb4` 的 commit、单测总数、构建时长、APK 体积/SHA256、官方解析与 Go 测试结果见下。

- **最终 HEAD 干净 clone 验证 commit**：`2f29fb4`（分支 `fix/1.0.16`；`--no-build-cache --rerun-tasks`，`--max-workers=1`；105 tasks；`:app:lintDebug` 通过）。
- **最终全量单测 1292 项**：core-link 105 / core-config 321（含 1 个门控 skip）/ core-backup 50 / app 816；0 failures / 0 errors / 1 skipped；`BUILD SUCCESSFUL in 15m 23s`。原始日志 `evidence/2026-12-29/clean-clone-test-build-1016.log`（最终 HEAD 日志），计数/APK/验签/解析原始输出 `clean-clone-post-1016.txt`。
- **最终 HEAD 验证**：commit `2f29fb4`；全量单测 `1292`（core-link `105` / core-config `321`（含 1 个门控 skip）/ core-backup `50` / app `816`；`0` failures / `0` errors / `1` skipped）；构建 `15m 23s`（105 tasks，含 `:app:lintDebug`）；官方解析 `13 PASS / 1 FAIL`；Go 测试 `ok yuybox/mihomo-jni 0.158s`；APK 三 ABI 体积/SHA256 见下。
- **签名 Release 1.0.16 / versionCode 10016（本地干净 clone 构建 = 验证证据）**：
  - arm64-v8a 57,166,441 bytes，SHA256 `a9cf69243e1a8de412c6f10e086873febbd4ca93a4468597e85dc67204b08404`（已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.16-arm64-v8a-release.apk`）
  - armeabi-v7a 57,992,715 bytes，SHA256 `aade86a22446744f70cb30d6f9005232c703a216d5caa89b4f608a4e9443a5cb`
  - x86_64 61,144,482 bytes，SHA256 `b59d20d58bb7b21f6a642ce20644f1c0c5cc3e16377efe4992119337d690cf54`
  - `apksigner verify` v2 `Verified`，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；`aapt` versionCode=10016 / versionName=1.0.16；APK 不含 geodata、含三内核 `.so`（libbox/libmihomo/libxray）。体积/内容事实 `evidence/2026-12-29/apk-size-manifest-1016.txt`。
- **官方解析（干净 clone）**：`scripts/validate-kernel-configs.sh --golden` 13 PASS / 1 FAIL；唯一 FAIL 为旧 `sing-box/multi-protocol.json` 缺 cronet 动态库（环境）；报告 `evidence/2026-12-29/kernel-config-validate-1.0.16.txt`。golden 相对 1.0.15 重新生成 14 个文件；J/K 两轮后集成再重新生成 Xray 4 个 + sing-box 3 个（bypassLan 统一、FakeIP-first 顺序）。
- **Go 测试**：`evidence/2026-12-29/mihomo-go-test-1016.log`（`ok yuybox/mihomo-jni 0.158s`）。
- **evidence 脱敏检查**：OK（`clean-clone-post-1016.txt` 中 `evidence-redaction: OK`）。
- **旧证据（已作废，仅留档不引用）**：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s` / 57,161,365 等）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s` / 57,094,353 等）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s` / 57,059,029 等）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s` / 57,042,137 等）。均仅留档不引用。
- **1.0.16 内容（A–H 线，明细见 `docs/1.0.16-audit-notes.md`）**：A 规则顺序与按应用（三核统一顺序、Mihomo find-process-mode + PACKAGE→UID、规则拖拽/删除确认、运行中改分应用重建 TUN、ProcFsSocketOwner 直读 uid、openTun/closeTun 同锁）；B 校验器与编辑器（三选一降级、兼容徽标/预检/GEODATA 一键下载、LDH/PORT/INBOUND/DNS 矩阵预检、payload 加密+迁移+RE2 子集）；C 三核生成器（Xray/Mihomo/sing-box 各项修复；**部分**：sing-box 只生成被引用出站未做、Mihomo mtu 报错非夹紧、IPV6_ONLY 为 ERROR）；D DNS/FakeIP/IPv6（**限制**：Mihomo dns-hijack 不能排除 LAN 路由器、Xray fakeDns 无持久化、FakeIP 段 REJECT 无条件启用、Xray direct 保留 FakeIP 映射）；E 状态机（SessionGate/generation、SettingsRollback、ProcessRestart 单飞、TunFingerprint 完备）；F 订阅/分组（selector 置首、detour 剪枝、urltest 上限、订阅刷新规则；**部分**：硬引用口径三核统一未做、WG→Xray dialerProxy 仅拦截提示）；G 健康/通知（reload 终态确认、top-N 重试、failedProfileIds TTL/冷却、通知权限运行时申请+替代横幅；**限制**：MihomoEngine.urlTest API 异常分支无新增单测）；H 脱敏 Bearer 顺序、lanShare `/proc` 兜底不假成功、通知关闭应用内横幅、模式语义矩阵/规则顺序语义文档。
- **J 轮追加审计（J1–J5，`docs/1.0.16-audit-notes.md` §7）**：J1 守卫停止确认（GuardStopOutcome/guardStopAllowsStarted、stopService 返回值+守卫 TUN 真消失才报 STARTED）、user-stop marker 写入 restore-request disabled+失效 generation、跳板/看门狗/排队 START/后台订阅 reload 执行前查 user-stop+generation、看门狗 gate 重排上限+blockedReason UI、代理模式切核释放残留守卫；J2 规则错误码统一 `ERROR_` 前缀、`仅本次跳过` 按规则 id/断开即清/每次提示 `RULE_SKIPPED_THIS_SESSION`；J3 superseded 停引擎再写终态、Xray 本地 mixed 后验失败先 bridge.stop()、sing-box final 不悬空（fallback p_<id>+warning / FINAL_OUTBOUND_MISSING）、节点字段跑 EngineMatrix（mldsa65 等 UNSUPPORTED_FEATURE）；J4 订阅升级首刷按连接指纹迁移旧 id 本地定制 + defaultMemberId 随 remap；J5 lanShare `/proc` 不可读三核统一 WARN「通配监听未校验」（wildcardUnverified）、ConfigRedactor Basic 脱敏+日志导出二次脱敏、bypassLan 三核统一 RFC1918+链路本地（LanBypassRules 单点）、文档写清局域网域名常驻 DIRECT/GLOBAL 非纯全局/私有 DNS 三核落点。
- **K 轮追加审计（K1–K4，`docs/1.0.16-audit-notes.md` §8）**：K1 StopResult/GuardStopOutcome、stopService 返回值+TUN/进程消失确认、UI 才报 STARTED；守卫启动/看门狗查 user-stop；userInitiated 先清标记再 START；停过一次后开机自连失效语义写 README/UI/ACCEPTANCE STOP-1016。K2 Xray 规则引用 SELECTOR 组降级弹窗可达（rules[N] 统一 ERROR_、组级 warning、错误去重、candidates 非 null）；应用锁定时禁跳过/只可取消；Xray 私有 IP:53 旁路改 LanBypassRules.dnsBypassRanges（剔除 FakeIP）且 FakeIP block 最前；撤销 c2308ec port==null 规避、A0XrayFakeIpTest 恢复顺序断言。K3 ConfigRedactor 增 Mihomo authentication 脱敏；lanShare 开+localMixed 关 WARN LAN_SHARE_NO_INBOUND。K4 detour 指向订阅外手动节点刷新保留；后台 reload 选中节点被删 fallback 通知+日志；本地入站后验结构化解析（configDeclaresLocalMixed）缺失即失败；sing-box 全重启失败真正恢复旧内核。
- **集成修复**：`EngineContracts` 缺 `OutboundRefs` import、`FakeIpRangeGuard` 静态初始化顺序 + IPv4-mapped signed 比较、`SubscriptionManager updateLocked` return、nullable `applicationInfo`、`ProcFsSocketOwner` KDoc 嵌套注释、`RoutingScreen` `Box` import 与非 composable `tr`、`ReloadHashTracker` candidate 清除语义；golden 重新生成 14 个文件；J/K 轮后集成再重新生成 Xray 4 个 + sing-box 3 个，A0XrayFakeIpTest 恢复顺序断言。
- **M/N/O/P/Q 五轮追加审计（`docs/1.0.16-audit-notes.md` §10–§14）**：M（第三轮）停止/启动串行化（guard stop 轮询后复查 sessionStillCurrent/user-stop、旧 stopEverything 带 generation 不杀新会话、已 STOPPED 点停止仍确认守卫、守卫确认按进程/TUN 真退出）、fallback 判定 remap id、通知入口、手动更新通知；内核错误全脱敏（logcat/UI/通知）、lanShare 未校验 UI 横幅、sing-box 恢复旧内核后验、远端 detour 不覆盖本地。N（第四轮）USER_STOPPED/SUPERSEDED 停引擎关 TUN、STOPPED 未确认引擎仍派发 ACTION_STOP、双停止不吞守卫确认、stop→start/onDestroy 竞态（SessionControlQueue FIFO）、detour 来源区分（UPSTREAM/LOCAL/CLEARED）、改名撞名叠加指纹、脱敏盲区（password:/key/access_token/api_key/headers 转义）、Mihomo 恢复旧配置后验、lanShare banner 旧引擎校验。O（第五轮）stop flow 回 sessionMutex 串行、reload/切模式/IPv6/fatal 入队、onDestroy drain 保留 STOP、StopRequested 验代次、凭据轮换（password/uuid/username/pluginOpts）仍迁移定制、LEGACY detour 解冻、logcat 异常脱敏、headers/冒号分支。P（第六轮）同端点仅凭据节点改名互换防串配、publicKey/hostKey 服务端身份变化提示、Authorization 整段（Digest/自定义）、多词口令、authToken/clientSecret/passphrase/转义嵌套 JSON 脱敏、LEGACY「采用上游」即时生效/上游清除提示、下拉重选同目标不改 LOCAL、StopRequested 盖戳代次与锁内复检、onDestroy drained STOP 守卫确认、排队 STOP 上限。Q（第七轮）停止超时清 stopInProgress 可重试、队列 STOP 过期出队、START 等锁有界、destroy 守卫轮询确认、普通销毁 engine.stop 抛错写 FAILED、采用上游后手动清除 CLEARED 不复活、未刷新节点采用上游需先刷新、歧义丢定制 warning、改名+换 publicKey 提示、pluginOpts 连接参数变化、多词口令核对。
- **R 轮（第八轮）追加审计（`docs/1.0.16-audit-notes.md` §R，R1–R5；已完成代码+单测，已并入最终 HEAD `2f29fb4` 验证）**：R1 先停代码补证据（`0522f6f` 历史 1142 单测 / `1h 4m 14s` / 13-1 / Go 0.160s / APK arm64 57,094,353 `5e8df724…`，已作废留档）；R2 停止超时与延迟清理（`StopTimeoutPolicy` 代次+`acceptSeq` 双重校验、`StopTimeoutRecoveryPolicy` 500ms 延迟/2s 等锁/3 次重试/500ms 间隔真正停引擎/TUN/守卫、队列 STOP 过期出队+看门狗、START/RELOAD/CYCLE 排队有界与队列容量上限、START 等锁超时不误写健康 STARTED、延迟清理耗尽写 FAILED+重试文案、延迟清理跳过健康新会话）；R3 detour 与订阅 warning（手动选空记 LOCAL+null 刷新不复活、`known=false` 残留 `lastRemoteDetourId` 不假生效、服务端身份多候选/争抢落败 warning、warning 真到 UI（`SubscriptionRefreshReports`/`SubscriptionWarningUi` + `SubscriptionManager.lastReferenceReportFor` + 手动/全部更新弹窗/订阅卡片）、多订阅 warning 不互相覆盖（`SubscriptionReferenceReportStore` 按订阅存）、改名+换 `publicKey` 提示、`pluginOpts` 连接参数变化不继承本地定制）；R4 plain destroy（`engine.stop` 带超时移出主线程 1500ms+200ms、失败/超时不关 TUN（无直连窗口）并尝试守卫接管、守卫探测 `presenceForDestroy` 保守、守卫确认消失+引擎确认停止才 STOPPED 否则 FAILED+收尾入口）；R5 测试修复（`settleScheduler`、fake `onActionStop` 设 `stoppingFlag`、延迟清理测试虚拟时间推进、`staleStopTimeout` 断言对齐生产 stopping 生命周期）。
- **S 轮（第九轮）追加审计（已完成代码+单测，已并入最终 HEAD `2f29fb4` 验证，`docs/1.0.16-audit-notes.md` §S）**：延迟清理 `acceptSeq` 锁内捕获、`StopRequested` null 代次锁内复检、`onRevoke` 代次推进进锁、destroy 直连窗口闭环（守卫接管等待确认/迟到 native stop 不交错）、清理内 `engine.stop` 有界化、守卫探测异常保守、`stopFlow` 失败重试、队列拒绝副作用代次+健康复检、看门狗单实例、测试 fake 改回生产 stopping 语义+`cleanupScope` 复活竞态+订阅 warning 生产 store/UI 连线。
- **T 轮（第十轮）追加审计（`docs/1.0.16-audit-notes.md` §T；已完成代码+单测，已并入最终 HEAD `2f29fb4` 验证）**：同会话停止不被 healthy-skip 吞（`StopTimeoutPolicy.decideActiveSession` / `mustSkipHealthyStarted` 要求 acceptSeq 已前进；同会话健康 STARTED 也真正停引擎/TUN/守卫）；队列拒绝真传 `acceptSeqAtSubmit`（不再硬编码 -1）；restore START 被拒绝/超时写 FAILED 终态（不永远 STARTING）；`PendingEngineStopRegistry` 门禁（旧引擎未确认停止不得并行启动新内核）；`EngineScopedHost.protectSocket` 按引擎身份拦截 + `TunOwnershipGate` 原子 TUN 归属；stopFlow 失败自动重试（有界/退避/去重）+ 看门狗退出补查重臂 + onDestroy 主线程预算 ≤3s / 后台 finalizer 预算 8s；`SessionCleanupProductionWiringTest` 直接驱动生产实现。
- **U 轮（第十一轮）追加审计（已完成代码+单测，已并入最终 HEAD `2f29fb4` 验证，`docs/1.0.16-audit-notes.md` §U）**：finalizer 代次守卫 + 预算硬上限（`FinalizeDestroyPolicy`/`FinalizeDestroyGuard`）；restore 终态信号归属校验（`RestoreSignalPolicy`）；`ControlCommandStampGate` 锁内覆盖盖戳并入队 + Stop 执行 acceptSeq 复检（`StopRequestPolicy.staleAcceptSeqReason`）；看门狗逐条过期（`SessionControlQueue.expireNext`）；`StopTimeoutFinalizer`/`DelayedStopCleanupDriver` 生产 internal 驱动器与测试驱动生产本体。
- **V/W/Y 轮（第十二轮/收尾轮/修正轮，已完成代码+单测，已并入最终 HEAD `2f29fb4` 验证，`docs/1.0.16-audit-notes.md` §V/§W/§Y）**：V 轮 —— destroy finalizer 不自我推进代次、进程级共享 gen/acceptSeq、hard budget 截断 closeTun/状态写/START 重派 + 检查动作同锁原子；restore TTL/restart-in-flight/token/唯一 tmp/兜底终局；延迟清理耗尽 acceptSeq 锁内+再重试+守卫接管、`preservedActive` 删除。W 轮 —— 守卫接管 `GuardTakeoverGate` 原子化、hard budget 内层门控 stopFlow 状态写/closeTun/postError/异常、restore TTL token 随机+时效、watchdog terminal gate、跳板 TTL、abort order。Y 轮 —— onRevoke 自推进豁免与 acceptSeq 判据、回滚所有权令牌、迟到建立堵死/回滚失败不吞、预算耗尽迟到 engineStopConfirmed 不写、commitStopped 守卫确认后写 STOPPED、预算耗尽不吞排队 START、restore started 终局不可覆盖/原子写、TTL 对齐、token 脱敏、watchdog SKIP_TERMINAL blockedReason+通知、ProcessRestart import 修复、证据最终 HEAD。
- **真机待验收**：ACCEPTANCE 3.18 全部 `待用户真机验收`（6 条骨架条目 + A–G 线 10 条重点步骤与日志关键字 + §3.18.2 K 轮 8 条关注点 + §3.18.3 R/S 轮 8 条关注点 + §3.18.4 T/U 轮 6 条关注点）；`mcp__phone__android_shell` disabled，1.0.15→1.0.16 覆盖安装未验证；**1.0.16 没有真机通过证据**。

## 21. 1.0.16 发布记录（v1.0.16）

- 合并 main：`c7a2bdb2b97f53b75b30f9ffb57df007abac1c14`（Merge branch 'fix/1.0.16'）；tag `v1.0.16`；验证证据代码 HEAD `2f29fb4`（1292 单测 / 15m23s / 三 ABI 本地签名包）。
- GitHub Actions run 52535694674（https://github.com/seventhrainyday/YUY-Box/actions/runs/52535694674）：redaction / build / Attach signed APKs to GitHub Release 全部 success。
- Release：https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.16 （非 draft，tag v1.0.16）。
- GitHub Release 资产（CI 构建，已下载 apksigner 核对 v2 Verified、证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`、aapt versionCode=10016 versionName=1.0.16、APK 不含 geodata、含 libbox/libmihomo/libxray）：
  - app-arm64-v8a-release.apk 57,167,981 bytes SHA256 `3cb9974885e55616b161d97cd44c530f118321391134bd60c745e5f6c078b268`
  - app-armeabi-v7a-release.apk 57,991,815 bytes SHA256 `ba13ac1636eebcad199454ff77661ff0a196d41ec7c1d3b91b5050a452a211d6`
  - app-x86_64-release.apk 61,144,738 bytes SHA256 `e03d9533dc7bc14dcb71f4f697e7182db6aba3a6f670c8be633c6dc0f01771b3`
- CI 构建与开发主机干净 clone 构建（arm64 57,166,441 `a9cf6924…`）哈希/大小略有差异属正常；本地包为验证证据，Release 资产为正式发版包。
- 真机与 1.0.15→1.0.16 覆盖安装仍 `待用户真机验收`（ACCEPTANCE 3.18）。

## 23. 2026-12-30 1.0.17 热修：ConfigRedactor ICU 正则导致真机启动崩溃

- 根因：`ConfigRedactor.AUTH_INLINE_REGEX` 的 `\{[^}\r\n]*}` 被 Android ICU 拒绝；修复为 `[{][^{}\r\n]*[}]`。
- 全仓审计：`docs/1.0.17-regex-icu-audit.md`（ICU 74 C API 逐条编译全部 97 条生产模式 + 18 条测试模式；仅 1 条不兼容并改写）。
- 静态初始化防崩：`ConfigRedactorPatterns` 编译失败记录 `patternErrors()`；`redactText`/`redactJson` 降级 `[REDACTED-REDACTOR-DEGRADED]`；`YuyBoxApp` 写 PersistentLog/logcat，不闪退不 fail-open。
- 设备等价验证：`app/src/androidTest/java/com/yuybox/app/RegexIcuCompatibilityTest.kt` + CI `instrumented` job（API 34 x86_64 emulator）；GitHub Actions run `52586223748`（workflow_dispatch on fix/1.0.17）：redaction/build/instrumented 全 success，模拟器 3 tests started/finished，证据 `evidence/2026-12-30/android-instrumented-icu-1017.log`。
- 干净 clone 验证 HEAD `462d4eb`：单测 1294（105/323 含 1 skip/50/816；0 failures/0 errors/1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 16m 24s`（140 tasks，含 androidTest APK）、官方解析 13 PASS/1 FAIL、Go `ok yuybox/mihomo-jni 0.159s`；签名 APK arm64 57,167,525 `ac5f449f8729444c3d222c831e7ada4c616754d809e18b3302b6a3b783e58055`、armv7 57,993,795 `96432c5404f95cbc0cc8e0abfffce121d9bf98ca347f497c94f00e0be3b1ec57`、x86_64 61,145,566 `9af1af34e3a7ca74dd11825b1d8cf92444ff380c9d1ee09e6069568cac0c5d0f`；apksigner v2 Verified（证书 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`）；versionCode 10017 / 1.0.17；证据 `evidence/2026-12-30/`。
- 真机与 1.0.16→1.0.17 覆盖安装待用户验收。

## 24. 2026-12-30 1.0.17 发布记录（v1.0.17）

- `main` 合并提交：`6076955`（fast-forward 自 `fix/1.0.17`，代码验证 HEAD `462d4eb`）；tag `v1.0.17`（annotated tag 指向 6076955）。
- GitHub Actions run **52589769581**（https://github.com/seventhrainyday/YUY-Box/actions/runs/52589769581）：redaction / instrumented（API 34 x86_64 模拟器 3 个 instrumented 测试）/ build / Attach signed APKs to GitHub Release 全部 success。
- Release：https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.17 （非 draft）。
- CI 资产（已下载 apksigner 核对 v2 Verified、证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`、aapt versionCode=10017 versionName=1.0.17、无 geodata、含 libbox/libmihomo/libxray）：
  - app-arm64-v8a-release.apk 57,169,061 bytes SHA256 `f75ba9182ac5a929db3dee1c63bf24a95171275c5218b897733341816eb42001`
  - app-armeabi-v7a-release.apk 57,992,899 bytes SHA256 `ac02c5c275f10adc38a64257b237a2e94a70944c59c1e1e1ed794bf67d98bed3`
  - app-x86_64-release.apk 61,145,822 bytes SHA256 `e0bb5c9766574b5e16fdcdf965d2a01970ff96853f7fb4030f05179b8b678c02`
- 本地干净 clone 验证包（arm64 57,167,525 `ac5f449f…`）与 CI 资产哈希/大小略有差异属正常；本地包为验证证据，Release 资产为正式发版包。
- 真机与 1.0.16→1.0.17 覆盖安装仍 `待用户真机验收`。
