<p align="center"><img src="docs/assets/icon-1024.png" width="128" alt="YUY-Box icon"></p>

# YUY-Box

> 支持 **sing-box 1.14.12 / Mihomo v1.19.36 / Xray v26.12.22** 三内核的 Android 代理客户端，从零实现的全新项目（不基于 NekoBox 代码）。
> 外观信息结构参考 NekoBox，界面与实现全部重写；使用 Kotlin + Jetpack Compose + Material 3。

[![Android CI](https://github.com/seventhrainyday/YUY-Box/actions/workflows/android.yml/badge.svg)](https://github.com/seventhrainyday/YUY-Box/actions/workflows/android.yml)
[![License: GPL-3.0-or-later](https://img.shields.io/badge/License-GPL--3.0--or--later-blue.svg)](LICENSE)
![minSdk](https://img.shields.io/badge/minSdk-26-3DDC84)
![targetSdk](https://img.shields.io/badge/targetSdk-37-3DDC84)
![kernels](https://img.shields.io/badge/kernels-sing--box%201.14.12%20%7C%20Mihomo%20v1.19.36%20%7C%20Xray%20v26.12.22-5E5E5E)

## 目录

- [功能概览](#功能概览)
- [1.0.16 变更摘要（代码+单测；验证完成，待合并 main / 待打 tag v1.0.16）](#1016-变更摘要代码单测验证完成待合并-main--待打-tag-v1016)
- [模式语义矩阵与规则顺序语义](#模式语义矩阵与规则顺序语义)
- [1.0.15 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#1015-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.14 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#1014-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.13 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#1013-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.12 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#1012-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.11 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#1011-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.10 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#1010-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.9 变更摘要（代码+单测；真机待用户验收，不是通过记录）](#109-变更摘要代码单测真机待用户验收不是通过记录)
- [1.0.8 变更摘要（代码+单测；真机待验收，不是通过记录）](#108-变更摘要代码单测真机待验收不是通过记录)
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

1.0.18 开发版的底部导航为「首页、节点、规则、我的」。真机复验项目见 [验证清单](docs/1.0.18-validation.md)。

| 在「我的」里找功能 | 入口 |
|---|---|
| 顶部快捷操作 | 外观、日志、检查更新 |
| 连接与节点 | 服务模式与内核、TUN 与入站、测速与健康检查、节点管理、链式构建 |
| 路由与规则 | 分流规则与分应用、DNS 设置 |
| 外观与主题 | 外观、界面语言 |
| 数据与更新 | Geo 数据与规则集、订阅管理、订阅更新与通知、检查更新 |
| 日志与诊断 | 日志、日志级别、活动连接、配置预览 |
| 备份与恢复 | 备份、恢复与同步，安全与隐私 |
| 关于 | 关于 YUY-Box |

| 类别 | 内容 |
|---|---|
| 内核 | **sing-box 1.14.12**（`libbox.aar`，官方源码 gomobile 构建）、**Mihomo v1.19.36**（`libmihomo.aar`，自建 JNI c-shared）、**Xray v26.12.22**（`libxray.aar`，自建 JNI c-shared）；设置页/关于页展示三内核版本，启动与导出日志头带 `engine=<wire> version=<version>` |
| 内核选择 | 全局默认内核（设置页）+ 节点级覆盖（跟随全局 / sing-box / Mihomo / Xray）；CHAIN 链式组取末跳节点的覆盖值；`EngineSelection` 统一解析 |
| 协议（按内核能力校验） | sing-box：Shadowsocks（含 2022 / 插件 / UDP over TCP）、VMess、VLESS（Reality / Vision / WS / gRPC / HTTPUpgrade / HTTP）、Trojan、Hysteria、Hysteria2、TUIC、WireGuard（endpoint）、AnyTLS、Naive、SSH、SOCKS、HTTP；Mihomo：SS/VMess/VLESS/Trojan/Hysteria/Hysteria2/TUIC/WireGuard/SSH/SOCKS5/HTTP（无 AnyTLS/Naive/XHTTP）；Xray：VLESS（Vision / **XHTTP** / **VLESS Encryption** / REALITY）、VMess、Trojan、SS（无 SIP003 插件）、SOCKS5、HTTP、WireGuard、Hysteria2（无 TUIC/AnyTLS/Naive/SSH/Hysteria1）。**不支持组合在配置生成前由矩阵校验明确报错，不静默丢弃或回退直连** |
| 路由出站 | `direct`、`block`、DNS 劫持、**Selector**（手动选择组）、**URLTest**（自动测速组）、**CHAIN**（链式组，有序跳，末跳为出口）；Xray 无原生 selector（固定为当前选中成员）、URLTest 用 balancer+observatory 近似 |
| 出站能力 | 链式代理（sing-box `detour` / Mihomo `dialer-proxy` / Xray `streamSettings.sockopt.dialerProxy`）、多路复用（sing-box/Mihomo smux/yamux/h2mux；Xray mux.cool）、uTLS 指纹、ECH（sing-box/Xray）、Reality（Xray 支持后量子参数）、mux padding |
| 链式构建器 | 独立「链式构建」页：创建/多跳编辑/长按拖拽重排/保存/设为当前/整链与逐跳测速；主页链路全貌；链组任一跳缺失/重复/成环/自引用/禁用/非法组跳均在生成期报错 |
| 节点管理 | 手动添加/编辑/删除/克隆；节点级内核覆盖；分组（文件夹 / 选择组 / 自动测速组 / 链式组）与标签；搜索（后台线程 + 防抖）；排序；多选批量测速/重命名/删除；去重；二维码生成与扫码导入；剪贴板/文件导入 |
| 订阅 | URL 订阅；自动识别 **base64 / Clash YAML / sing-box JSON / 纯链接 / SIP008**；手动与定时更新（WorkManager）；更新失败保留旧节点；解析 `subscription-userinfo`（已用/总量/到期）；订阅节点与手动节点完全隔离 |
| 测速 | TCP 测速（单节点/批量/可调并发）；URL 测速（通过运行中内核，不打断已有连接）；结果排序；延迟历史小图 |
| 路由 | 全局 / 规则 / 直连三种模式；域名、域名后缀、关键词、正则、IP CIDR、端口/端口范围、协议（嗅探）、入站、geosite/geoip、应用包名、UID 规则；可排序、启停、指定任意出站或分组；**三内核按功能矩阵校验**（如 Xray 不支持 invert，Mihomo 无 PROTOCOL，均生成期报错） |
| 按应用代理 | ① **VPN 分应用**（`VpnService` 的允许/排除列表，决定哪些 App 进隧道，三内核通用）② **路由规则按应用**（PACKAGE/UID 指定出站；三核均通过 Android VPN 连接归属查询选择节点、直连或阻断）——界面分两处明确区分 |
| DNS | 远程/直连双 DNS；DoH / DoT / DoQ / UDP / TCP；FakeIP（三内核：fakeip / fake-ip / fakeDns）；DNS 规则；缓存；IP 策略；域名解析走指定出站；按内核矩阵校验限制 |
| TUN 与入站 | `VpnService` TUN（system / gvisor / mixed 栈可选）；MTU 可调；IPv6 开 / 关 / 仅代理；sniff；本地 SOCKS/HTTP 混合入站；局域网共享与鉴权；绕过局域网；sing-box 经 libbox、Mihomo 经 fd + JNI、Xray 经原生 `tun` inbound（`xray.tun.fd`，无 tun2socks） |
| 状态与统计 | 连接状态、当前节点/内核、实时上下行速率、会话流量、按出站/分组流量统计、连接列表（sing-box/Mihomo 经 Clash API；Xray 原生无连接列表，UI 明示仅流量统计）、出口 IP 与地区检测、延迟历史 |
| 日志 | 实时日志；级别可选；暂停/清空/导出；**导出与界面显示自动脱敏**（密码、UUID、私钥、订阅链接、令牌） |
| 备份同步 | 本地和 WebDAV 恢复前预览差异。Geo 备用镜像、下载通道、本地入站、订阅地址与 WebDAV 连接信息默认不导入。可在预览中勾选导入安全字段。WebDAV 上传必须加密，本地明文备份也含凭据，请妥善保管 |
| 系统集成 | 通知栏状态与快捷断开；快速设置磁贴；桌面小部件；开机自启；应用快捷方式；深链接 `yuybox://` |
| 设置 | 六种主题（含透明主题）、照片背景、定时深浅切换、可选动态强调色；语言（中文/英文/跟随系统）；日志级别；测速参数；订阅间隔；检查更新（只查本仓库正式版，只提示严格更新，不降级） |
| 配置预览 | 按当前内核查看生成的完整配置（sing-box JSON / Mihomo YAML / Xray JSON，脱敏版）；校验失败给出字段路径与可读原因 |
| 功能矩阵 | 三内核 × 协议/传输/规则/DNS/能力矩阵（`EngineCapabilities`），生成前逐节点/逐规则/逐组校验；error 阻断生成，禁止静默丢弃/改语义/回退直连 |
| 安全 | 凭据/订阅 URL/口令 AES-GCM 加密存储（优先 Android Keystore）；应用锁 PIN（PBKDF2）；可选禁止截屏；备份加密；`allowBackup=false` |

更细的逐项状态与验收证据见 [FEATURE_MATRIX.md](FEATURE_MATRIX.md)（含三内核能力矩阵章节）与 [ACCEPTANCE.md](ACCEPTANCE.md)。

> **重要声明**：三内核与链式增强的**真机数据面验收尚未执行**（`ACCEPTANCE.md` 全部数据面条目为「未实测」）。
> 历史只验证到代码 + 单元测试 + golden/配置解析（容器内 `:core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest :app:assembleDebug` 通过）；
> 不把单测/golden/配置解析当作真机通过。

> **1.0.15 状态（2026-12-28，已发布）**：分支 `fix/1.0.15`，**已合并 main（merge commit `f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft）；GitHub Actions run [52301218166](https://github.com/seventhrainyday/YUY-Box/actions/runs/52301218166)：redaction / build / Attach signed APKs to GitHub Release 全部 success。干净 clone 验证代码 commit `4467f734bbc0788ef284d1197efc563586a489dc`（HEAD=4467f73；`--no-build-cache --rerun-tasks`，含 `:app:lintDebug`）：全量单测 **830 项**（core-link 104 / core-config 177 含 1 个门控 skip / core-backup 50 / app 499；0 failures / 0 errors / 1 skipped），`BUILD SUCCESSFUL in 41m 42s`（105 tasks）；签名 Release 1.0.15 / versionCode 10015 构建与 `apksigner verify` v2 通过（证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`），官方解析 13 PASS/1 FAIL（旧 multi-protocol 缺 cronet），evidence 脱敏检查 OK。APK 移除 27MB geodata：arm64-v8a 56,937,929 bytes（SHA256 `7fa246fdb499f666c0b25e94cd1245c6b77a79844d6863d6dbefacc0bda2f7ed`，已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.15-arm64-v8a-release.apk`）、armeabi-v7a 57,764,203 bytes（`5323c0b699c870857fdb95b28021eacb36a6732ae0459913bf30b722ccbb86ee`）、x86_64 60,915,970 bytes（`f6a2c8c75b84a4b85961fa1b13b02c931cb2dd751b19634e05b31d8d9cca55dc`）；`useLegacyPackaging=false` 实测 161MB 故保持压缩打包。**<45MB 目标未达（56.9MB），需重建/裁剪内核 AAR**。最终证据 `evidence/2026-12-27/clean-clone-test-build-1015.log`（最终 HEAD 日志）、`clean-clone-post-1015.txt`、`kernel-config-validate-1.0.15.txt`、`mihomo-go-test-1015.log`（Go 测试 ok 0.235s）、`apk-size-manifest-1015.txt`；旧的 `4d78b86 / 772 单测 / 5de1ece3…` 证据已改名 `superseded-4d78b86-*` 并作废（仅留档不引用）。**发版资产（CI 构建，GitHub Release 正式包）**：app-arm64-v8a-release.apk 56,939,469 bytes（SHA256 `fe4ffb8162868b15764f239c40cb624bfe26937f937c257eb99d42c7e5e953e7`）、app-armeabi-v7a-release.apk 57,763,303 bytes（`8184a07da9987297636f036814dc00b817dc69bd22d767471facedb3ec2d9a6b`）、app-x86_64-release.apk 60,916,226 bytes（`4feb33a56890789299a3266eddffde7eadaf5258a8a18cd2258867315510ccf4`）；已下载 apksigner 核对 v2 Verified、证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`、aapt versionCode=10015 versionName=1.0.15、APK 不含 geodata、含 libbox/libmihomo/libxray。**CI 构建与上面开发主机干净 clone 构建（arm64 56,937,929 bytes `7fa246fd…`，830 测试验证证据）哈希/大小不同，两套均记录：本地=验证证据，GitHub Release=正式发版资产。**
> **1.0.15 没有真机通过证据**：节点健康检查/故障转移、IPv6 AUTO 跟随、检查更新、geodata 更新/首启下载、节点拖拽、订阅经代理/失败通知、应用选择器、覆盖安装 1.0.14→1.0.15 均待用户真机验收（`ACCEPTANCE.md` 3.17）；第三轮真机关注点：lanShare reload 不误回滚、故障转移冷却期通知弹出、failover 通知失败重试、`/proc` 不可读时 loopback 兜底不误回滚。

> **1.0.17 状态（2026-12-30，热修）**：1.0.16 真机冷启动崩溃（`ExceptionInInitializerError` / `PatternSyntaxException near index 77`，`ConfigRedactor.AUTH_INLINE_REGEX` 的 `\{[^}\r\n]*}` 被 Android ICU 拒绝）已修复：改用 `[{][^{}\r\n]*[}]`，脱敏语义不变；全仓 ICU 审计见 `docs/1.0.17-regex-icu-audit.md`（仅此 1 条不兼容）；`ConfigRedactor` 所有模式改为安全编译，任一失败记录 `patternErrors()` 并降级整段打码（`DEGRADED_MASK`），绝不闪退/绝不漏明文；新增 Android instrumented test（全部生产模式在设备 ICU 编译 + Application 启动冒烟）并在 GitHub Actions API 34 x86_64 模拟器实测通过（run 52586223748，3 tests started/finished）。干净 clone 验证 HEAD `462d4eb`：单测 **1294 项**（core-link 105 / core-config 323 含 1 skip / core-backup 50 / app 816；0 failures/0 errors/1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 16m 24s`（140 tasks，含 androidTest APK）、官方解析 13 PASS/1 FAIL、Go ok 0.159s；签名 APK arm64 57,167,525 `ac5f449f…` / armv7 57,993,795 `96432c54…` / x86_64 61,145,566 `9af1af34…`，apksigner v2 Verified，证书 `64181674…`，versionCode 10017 / 1.0.17；证据 `evidence/2026-12-30/`；旧 1.0.16 证据 `evidence/2026-12-29/*` 保留为历史。**真机/覆盖安装 1.0.16→1.0.17 待用户验收**。

> **1.0.16 状态（2026-12-29；验证完成，待合并 main / 待打 tag v1.0.16）**：分支 `fix/1.0.16`，默认 versionName `1.0.16`（versionCode 派生 `10016`）。**最终 HEAD 干净 clone 验证（commit `2f29fb4`）**：`--no-build-cache --rerun-tasks`，`--max-workers=1`；全量单测 **1292 项**（core-link 105 / core-config 321 含 1 个门控 skip / core-backup 50 / app 816；0 failures / 0 errors / 1 skipped），`:app:lintDebug` 通过，`BUILD SUCCESSFUL in 15m 23s`（105 tasks）；官方解析 13 PASS / 1 FAIL（旧 multi-protocol 缺 cronet）；evidence 脱敏 OK；Go 测试 `ok yuybox/mihomo-jni 0.158s`。本地干净 clone 签名 Release 1.0.16 / versionCode 10016（验证证据，非 Release 资产）：arm64-v8a 57,166,441 bytes（SHA256 `a9cf69243e1a8de412c6f10e086873febbd4ca93a4468597e85dc67204b08404`，已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.16-arm64-v8a-release.apk`）、armeabi-v7a 57,992,715 bytes（`aade86a22446744f70cb30d6f9005232c703a216d5caa89b4f608a4e9443a5cb`）、x86_64 61,144,482 bytes（`b59d20d58bb7b21f6a642ce20644f1c0c5cc3e16377efe4992119337d690cf54`）；`apksigner verify` v2 Verified，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；APK 不含 geodata、含三内核 `.so`。证据 `evidence/2026-12-29/clean-clone-test-build-1016.log`、`clean-clone-post-1016.txt`、`kernel-config-validate-1.0.16.txt`、`mihomo-go-test-1016.log`、`apk-size-manifest-1016.txt`。**状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）（没有 CI Release 资产）**；**1.0.16 没有真机通过证据**（ACCEPTANCE 3.18 全部待用户真机验收）。旧证据（已作废，仅留档不引用）：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s` / 旧 APK 57,161,365 `c2eb6f02…` 等）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s` / 旧 APK 57,094,353 `5e8df724…` 等）、`superseded-8a59c36-*`（旧 HEAD `8a59c36` / 1068 单测 / `14m 8s` / 旧 APK 57,059,029 等）、`superseded-fdb7ae9-*`（更早的 `fdb7ae9` / 1012 单测 / `1h 1m 36s`）。

## 1.0.16 变更摘要（代码+单测；验证完成，待合并 main / 待打 tag v1.0.16）

> 分线 A–H 与 J/K 两轮追加审计明细（含“未做/部分”）、集成修复、真机 10 条 + K 轮 8 条关注点见 `docs/1.0.16-audit-notes.md`；M/N/O/P/Q 五轮追加审计摘要见同文件 §10–§14，R 轮（第八轮）见 §R，S 轮（第九轮）见 §S，T 轮（第十轮）见 §T，U 轮（第十一轮）见 §U，V 轮（第十二轮）见 §V，W 轮（收尾轮）见 §W，Y 轮（修正轮）见 §Y。状态：**验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；真机待用户验收，本摘要不代表真机通过。

- **A 线 规则顺序与按应用**：三核统一规则顺序（FakeIP REJECT/DNS 劫持→用户规则(sortOrder)→bypassLan→bypassCn→final）；Mihomo `find-process-mode: always` + PACKAGE→UID 优先（FALLBACK PROCESS-NAME + 警告）；新规则默认插顶部；`reorderRules` 双写 + 规则拖拽 + 删除确认；运行中改分应用/allowBypass 重建 TUN；PerApp 失败不静默/ALLOWLIST 空阻止/包名 trim+distinct；`ProcFsSocketOwner` 直读 uid 列、`/proc/net/*` 去 pid 扫；guard 全阻断明示；openTun/closeTun 同锁。
- **B 线 校验器与编辑器**：三选一降级弹窗（`RuleDegradePolicy` + Xray DIRECT PACKAGE→disallowed 翻译）；编辑器按内核标兼容徽标/置灰/预检/GEODATA 一键下载/remember key；引擎校验补全（域名 LDH、包名、INBOUND、PORT 1..65535、出站 DNS 矩阵、GEOSITE/GEOIP dat 预检、非规则模式降级 warning）；规则 payload 加密 + 旧明文迁移 + unreadable 占位 + `@SerialName` + name + 规范化和 RE2 子集；`profileCapability` 与 Validator 共用判定；CHAIN 成员前缀统一。
- **C 线 三核生成器**：Xray（PROTOCOL 改写 protocol 数组、IPv6 方括号、finalTag 空、INBOUND/VMess/Reality/SNI/kcp/tcp/grpc/xhttp、SS/SOCKS/Hy2/WG reserved/allowedIPs、detour 环、只生成被引用出站、balancer log-level、domainStrategy）；Mihomo（IP-CIDR6+v4/v6 分流、裸 IP 补前缀、`no-resolve`、invert NOT(OR)、IN-TYPE 校验、值规范化、DNS policy 冲突、sniffer、strategy/cache、tag 碰撞、detour 环、mtu、lanShare 警告、密码冒号、log-level、url-test lazy、GLOBAL 组、bypassLan 收窄）；sing-box（Reality 显式、协议/传输白名单、Trojan TLS、VLESS encryption、Hy1/2 obfs、SSH host_key、Vision、透传校验、detour 缺失报错、凭据 trim、SS2022、selector `interrupt_exist_connections`、urltest `idle_timeout`、block、`yuy_auto`、ShadowTLS 明确不支持）。**部分/取舍**：sing-box「只生成被引用出站」未做（为兼容现有测试/golden 保留全部节点）；Mihomo `tun.mtu` 生成期报错非夹紧；Mihomo `dns.strategy IPV6_ONLY` 为 ERROR 非 PARTIAL 警告。
- **D 线 DNS/FakeIP/IPv6**：bootstrap/domain_resolver、Xray resolveProxyRemote 明确 error、Mihomo `proxy-server-nameserver`/`direct-nameserver`/`follow-policy`、Xray final DIRECT `skipFallback`、缺 DNS 服务器报错、DNS host/port/path 规范化、sing-box `geosite-cn`→dns-direct + FakeIP 豁免、LAN 域常驻、FakeIP 下 IP 规则 resolve/警告、`fake-ip-range6`、`query_type` 裁剪、HTTPS/SVCB 空应答、`FakeIpRangeGuard` 纯字面量（裸 IP/mapped/invert 按内核段）、IPv6 DISABLED `::/0 REJECT`、模式 DNS 语义 warning、sniff 关+FakeIP 关仍劫持 DNS、DoT 853 reject、Xray `AsIs`。**限制**：Mihomo `tun.dns-hijack` 无法排除 LAN 路由器（显式警告）；Xray fakeDns 无持久化（显式警告）；FakeIP 段 REJECT 过渡期无条件启用未加放行开关；Xray direct 保留 FakeIP 映射按 1.0.10 语义未禁用。
- **E 线 状态机与并发**：`SessionGate`/generation、同 hash 跳过门控 + meta 提交 + applied hash、`SettingsRollback` 条件回滚、`ActiveMeta` hash/generation、`pendingRestartNotice`、`GuardRestorePolicy`、`ProcessRestart` 单飞/代次、debounce source 合并、`LocalMixedPostcheck` 三核、`TunFingerprint` sing-box 字段完备、`SingBoxEngine` 状态机修复。
- **F 线 订阅/分组**：selector 默认成员置首 + `defaultMemberId`、detour 不动点剪枝/环检测、Xray balancer `$` 精确、urltest 参数统一上限/testUrl、DIRECT 不生成 urltest、直接选中 selector/urltest 组三核一致、订阅保留本地定制/引用清理/latency 迁移/版本锁/数量骤降阈值/304 补拉/大小上限/重定向拦截/去重/导入去重/`selectProfile` 引用校验/Workers 数据变化才 reload。**部分**：硬引用口径三核统一未做；WG 跳 Xray `dialerProxy` 仅代码拦截+提示未写矩阵文档。
- **G 线 健康/通知**：reload 终态确认 + 失败通知旧节点恢复、selector active meta 同步、候选延迟新鲜度/top-N 重试/切换后验证、结构化错误码 + 底层网络 VALIDATED + skip breaker、Xray 探活路由风险、Mihomo API 异常不吞 `delay=0`、`failedProfileIds` TTL + 单调冷却、探活请求身份、监控范围说明、循环生命周期、锁外准备/锁内提交、长连接提示、通知权限运行时申请 + 投递前检查 + 失败替代横幅。**限制**：`MihomoEngine.urlTest` API 异常分支无新增单测。
- **脱敏（H 线）**：`ConfigRedactor` 的 Bearer 规则提前到 JSON/键值/冒号规则之前——`authorization=Bearer <token>` 等号形式不再因 KV 规则先吃成 `authorization=*** <token>` 而漏真 token；`PersistentLog` 落盘/导出只走 `LogRedactor.redact`→`ConfigRedactor.redactText` 同一实现（新增单测，不维护第二套正则）。
- **Mihomo lanShare 监听后验（H 线）**：`/proc/net/tcp(6)` 不可读时仍回退 loopback connect（不误回滚），但**不再把兜底当作“已校验通配”**：lanShare 返回 `FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED` + `wildcardVerified=false`，detail/trace 明确写 `wildcard NOT verified`；修正 IPv4-mapped IPv6 十六进制常量与照抄错误值的旧测试（`0000000000000000FFFF0000…`）。
- **健康告警通知权限（H 线）**：系统通知权限关闭 / Alerts 渠道被禁用时 `postHealthAlert` 不再返回成功（Android 的 `notify` 此时静默 no-op）；`deliverHealthAlert` 返回 `fallback=IN_APP_BANNER`（不重试）；服务写 `ServiceState.healthAlertBanner`，主页渲染应用内横幅并可“知道了”关闭——不静默丢失、不误报已投递。
- **守卫停止确认与手动停止语义（1.0.16 K1 / 第二轮追加审计）**：`GuardVpnService.stopInternal` 查 `stopService` 返回值并实测 `isBlocking()==false && isGuardProcessAlive()==false`（不再提前删 marker 制造假 stop），只有确认守卫 TUN 真消失后才允许 `YuyVpnService` 把状态报 `STARTED`（未确认→FAILED+错误）；`GuardVpnService.onCreate/onStartCommand/establishGuard/startAndWait` 与看门狗重排都查 user-stop marker，用户停止后跨进程迟到的守卫启动/看门狗重排不再建黑洞；`ACTION_START`/`ProcessRestart.restartForEngineSwitch`/跳板入口按 `decideStartRequest` 先判定/先清 user-stop 再处理 START（UI 不再提前清 marker），非用户发起的迟到 START 一律拒绝；**手动停止一次后不会自动恢复：开机自连与后台自动恢复都失效，需要用户手动连接**（README/设置页/连接栏/断开提示已写明）。
- **J 轮追加审计（J1–J5）**：J1 守卫停止确认（`GuardStopOutcome`/`guardStopAllowsStarted`；`stopService` 返回值 + 守卫 TUN 真消失才报 `STARTED`）；user-stop marker 写入 `restore-request` 的 disabled + 失效 generation，跳板/看门狗/排队 START/后台订阅 reload 执行前查 user-stop + generation；看门狗 gate 重排上限 + `blockedReason` UI；代理模式切核释放残留守卫。J2 规则错误码统一 `ERROR_` 前缀（`RuleDegradePolicy` 容错异码/无前缀，Mihomo PROTOCOL、Xray PACKAGE/UID 代理、invert 弹三选一）；`仅本次跳过` 按规则 id、断开/重连/切核/改规则即清、每次连接跳过必提示（`RULE_SKIPPED_THIS_SESSION`）。J3 superseded 必须停引擎再写终态；Xray 本地 mixed 后验失败先 `bridge.stop()` 再标失败；sing-box final 不悬空（group skipped→fallback `p_<id>` + warning；`FINAL_OUTBOUND_MISSING` 兜底）；sing-box 节点字段跑 `EngineMatrix`（`mldsa65` 等 `UNSUPPORTED_FEATURE` 报错）。J4 订阅升级首刷按连接指纹迁移旧 id 本地定制（enabled/group/tags/rename/engineOverride/sortOrder/createdAt/detour）+ `defaultMemberId` 随 remap 更新 + 新增 Test。J5 lanShare `/proc` 不可读三核统一 WARN「通配监听未校验」（`wildcardUnverified`）；`ConfigRedactor` Basic 脱敏 + 日志导出二次脱敏；bypassLan 三核统一 RFC1918+链路本地（`LanBypassRules` 单点）；文档写清局域网域名常驻 DIRECT、GLOBAL 非纯全局、私有 DNS 三核落点（明细见 `docs/1.0.16-audit-notes.md` §7）。
- **K 轮追加审计（K1–K4）**：K1 守卫停止加确认（`StopResult`/`GuardStopOutcome`、`stopService` 返回值 + TUN/进程消失确认、UI 才报 `STARTED`；守卫启动/看门狗查 user-stop；`userInitiated` 先清标记再 START 防迟到 START 复活；停过一次后开机自连失效语义写入 README/UI/ACCEPTANCE `STOP-1016`）。K2 Xray 规则引用 SELECTOR 组降级弹窗可达（`rules[N]` 统一 `ERROR_`、组级错误降级 warning、错误去重、`candidates` 非 null）；应用锁定时降级弹窗禁跳过/禁用按钮只可取消；Xray 私有 IP:53 旁路改用 `LanBypassRules.dnsBypassRanges`（剔除 FakeIP `fc00::/18`、`198.18.0.0/15`）且 FakeIP block 排最前；撤销 c2308ec 的 `port == null` 规避、`A0XrayFakeIpTest` 恢复真实顺序断言。K3 `ConfigRedactor` 增 Mihomo `authentication` 脱敏（YAML block/内联/JSON/日志，预览/导出/日志全覆盖）；lanShare 开但 localMixed 关三核统一 WARN `LAN_SHARE_NO_INBOUND`。K4 detour 指向订阅外手动节点刷新保留；后台 reload 选中节点被删切 fallback 通知+日志（`BackgroundSelectionFallbackPolicy`/`SubscriptionNotifier`）；本地入站后验结构化解析（`configDeclaresLocalMixed`）缺失即失败不跳过；sing-box 全重启失败真正恢复旧内核（重新 `startOrReload` 旧配置，不恢复则明确失败）。
- **集成修复**：`EngineContracts` 缺 `OutboundRefs` import、`FakeIpRangeGuard` 静态初始化顺序 + IPv4-mapped signed 比较、`SubscriptionManager updateLocked` return、nullable `applicationInfo`、`ProcFsSocketOwner` KDoc 嵌套注释、`RoutingScreen` `Box` import 与非 composable `tr`、`ReloadHashTracker` candidate 清除语义；golden 重新生成 14 个文件；J/K 轮后集成再重新生成 Xray 4 个 + sing-box 3 个（bypassLan 统一、FakeIP-first 顺序），`A0XrayFakeIpTest` 恢复顺序断言。
- **追加审计（M/N/O/P/Q 五轮，摘要见 `docs/1.0.16-audit-notes.md` §10–§14）**：M 轮（第三轮）停止/启动串行化、fallback 判定 remap id、内核错误全脱敏、lanShare 未校验 UI 横幅、sing-box 恢复旧内核后验、远端 detour 不覆盖本地；N 轮（第四轮）USER_STOPPED/SUPERSEDED 停引擎关 TUN、STOPPED 未确认引擎仍派发 ACTION_STOP、双停止不吞守卫确认、`SessionControlQueue` FIFO 串行、detour 来源区分、改名撞名叠加指纹、脱敏盲区、Mihomo 恢复旧配置后验、lanShare banner 旧引擎校验；O 轮（第五轮）stop flow 回 `sessionMutex` 串行、reload/切模式/IPv6/fatal 入队、onDestroy drain 保留 STOP、StopRequested 验代次、凭据轮换仍迁移定制、LEGACY detour 解冻、logcat 异常脱敏、headers/冒号分支；P 轮（第六轮）同端点仅凭据节点改名互换防串配、publicKey/hostKey 服务端身份变化提示、Authorization 整段、多词口令与 authToken/clientSecret/passphrase/转义嵌套 JSON 脱敏、LEGACY「采用上游」即时生效/清除提示、下拉重选同目标不改 LOCAL、StopRequested 盖戳代次与锁内复检、onDestroy drained STOP 守卫确认、排队 STOP 上限；Q 轮（第七轮）停止超时清 stopInProgress 可重试、队列 STOP 过期出队、START 等锁有界、destroy 守卫轮询确认、普通销毁 engine.stop 抛错写 FAILED、采用上游后手动清除 CLEARED 不复活、未刷新节点采用上游需先刷新、歧义丢定制 warning、改名+换 publicKey 提示、pluginOpts 连接参数变化、多词口令核对。
- **R 轮（第八轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §R）**：先停代码补证据（当时补的干净 clone 证据已作废，仅留档 `superseded-0522f6f-*`）；停止超时 `StopTimeoutPolicy` 代次+`acceptSeq` 双重校验、`StopTimeoutRecoveryPolicy` 延迟清理（500ms/2s 等锁/3 次重试/500ms 间隔）真正停引擎/TUN/守卫、队列 STOP 过期出队+看门狗、START/RELOAD/CYCLE 排队有界与队列容量上限、START 等锁超时不误写健康 STARTED、延迟清理耗尽写 FAILED+重试文案、延迟清理跳过健康新会话；detour 手动选空记 LOCAL+null 刷新不复活、`known=false` 残留不假生效、服务端身份多候选/争抢落败 warning、warning 真到 UI（`SubscriptionRefreshReports`/`SubscriptionWarningUi`/`SubscriptionManager.lastReferenceReportFor` + 弹窗/订阅卡片）、多订阅 warning 不互相覆盖（`SubscriptionReferenceReportStore` 按订阅存）、改名+换 `publicKey` 提示、`pluginOpts` 连接参数变化不继承本地定制；plain destroy 的 `engine.stop` 带超时移出主线程（1500ms+200ms）、失败/超时不关 TUN（无直连窗口）并尝试守卫接管、守卫探测 `presenceForDestroy` 保守、守卫确认消失+引擎确认停止才 STOPPED 否则 FAILED+收尾入口；测试修复 `settleScheduler`、fake `onActionStop` 设 `stoppingFlag`、延迟清理虚拟时间、`staleStopTimeout` 断言对齐生产 stopping 生命周期。
- **S 轮（第九轮，已完成代码+单测）**：延迟清理 `acceptSeq` 锁内捕获、`StopRequested` null 代次锁内复检、`onRevoke` 代次推进进锁、destroy 直连窗口闭环（守卫接管等待确认/迟到 native stop 不交错）、清理内 `engine.stop` 有界化、守卫探测异常保守、`stopFlow` 失败重试、队列拒绝副作用代次+健康复检、看门狗单实例、测试 fake 改回生产 stopping 语义+`cleanupScope` 复活竞态+订阅 warning 生产 store/UI 连线（见 `docs/1.0.16-audit-notes.md` §S）。
- **T 轮（第十轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §T）**：同会话停止不被 healthy-skip 吞（`StopTimeoutPolicy.decideActiveSession` / `mustSkipHealthyStarted` 要求 acceptSeq 已前进；同会话健康 STARTED 也真正停引擎/TUN/守卫）；队列拒绝真传 `acceptSeqAtSubmit`（不再硬编码 -1）；restore START 被拒绝/超时写 FAILED 终态（不永远 STARTING）；`PendingEngineStopRegistry` 门禁（旧引擎未确认停止不得并行启动新内核）；`EngineScopedHost.protectSocket` 按引擎身份拦截 + `TunOwnershipGate` 原子 TUN 归属；stopFlow 失败自动重试（有界/退避/去重）+ 看门狗退出补查重臂 + onDestroy 主线程预算 ≤3s / 后台 finalizer 预算 8s；`SessionCleanupProductionWiringTest` 直接驱动生产实现。
- **U 轮（第十一轮，已完成代码+单测）**：finalizer 代次守卫 + 预算硬上限（`FinalizeDestroyPolicy`/`FinalizeDestroyGuard`）；restore 终态信号归属校验（`RestoreSignalPolicy`）；`ControlCommandStampGate` 锁内覆盖盖戳并入队 + Stop 执行 acceptSeq 复检（`StopRequestPolicy.staleAcceptSeqReason`）；看门狗逐条过期（`SessionControlQueue.expireNext`）；`StopTimeoutFinalizer`/`DelayedStopCleanupDriver` 生产 internal 驱动器与测试驱动生产本体（见 `docs/1.0.16-audit-notes.md` §U）。
W 轮（收尾轮）已完成：守卫接管 GuardTakeoverGate 原子化、hard budget 内层门控（stopFlow 状态写/closeTun/postError/异常）、restore TTL token 随机+时效、watchdog terminal gate、跳板 TTL、abort order（明细见 `docs/1.0.16-audit-notes.md` §W）。
- **V 轮（第十二轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §V）**：destroy finalizer 排空 StopRequested 不自我推进代次、进程级共享 generation/acceptSeq（`SessionGeneration` companion shared）、hard budget 真截断 closeTun/状态写/START 重派 + 检查动作同锁原子；restore 执行期 TTL 终局、restart-in-flight 不假成功、终局判定与重派原子、`restartToken` 随机+时效校验、状态文件唯一 tmp 原子写、跳板被杀/代理模式失败兜底终局；延迟清理耗尽锁内 acceptSeq 复检 + 再重试一轮 + 守卫接管、`preservedActive` 死分支删除。
- **W 轮（收尾轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §W）**：守卫接管检查-启动原子化（`GuardTakeoverGate`：启动前锁内复检、启动后锁内复检被取代则回滚停守卫）；hard budget 门控内层（`SessionStopFlow` 预算耗尽不写状态/不关 TUN/不写 postError/异常不写 FAILED、`cleanupSession`/`stopEngineInternal` 预算贯穿、迟到 closeTun 拒绝）；restore TTL 真终局（看门狗查 restore-status 终局不重发、跳板启动段/ack TTL、`abortRestart` 先写终局再清标志、token 随机+TTL、过期 token 拒绝）。
- **验证（最终 HEAD `2f29fb4` 干净 clone 证据）**：全量单测 **1292 项**（105 / 321 含 1 skip / 50 / 816；0 failures / 0 errors / 1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）、官方解析 13 PASS/1 FAIL、evidence 脱敏 OK、Go 测试 ok 0.158s；签名 Release 1.0.16/10016 三 ABI（arm64 57,166,441 `a9cf6924…` / armv7 57,992,715 `aade86a2…` / x86_64 61,144,482 `b59d20d5…`）、apksigner v2 Verified（证书 `64181674…`）、不含 geodata、含三内核 `.so`；证据 `evidence/2026-12-29/`。**状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）。** **旧证据（已作废，仅留档不引用）**：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s` / 57,161,365 等）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s` / 57,094,353 等）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s`）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s`）。

## 模式语义矩阵与规则顺序语义

> 1.0.16 文档化章节（以 `fix/1.0.16` 当前 `core-config` 生成器代码为准；只描述**生成的配置语义**，不代表真机通过）。
> 生成器：sing-box `ConfigGenerator` ｜ Mihomo `MihomoConfigGenerator` ｜ Xray `XrayConfigGenerator`。

### 模式语义矩阵（GLOBAL / RULE / DIRECT）

| 行为 | 模式 | sing-box | Mihomo | Xray |
|---|---|---|---|---|
| 用户路由规则 | RULE | 生成（按 `sortOrder`） | 生成（按 `sortOrder`） | 生成（按 `sortOrder`） |
| | GLOBAL / DIRECT | 不生成（警告 `RULES_IGNORED_ROUTE_MODE`） | 不生成（同左警告） | 不生成（同左警告） |
| bypassLan（局域网直连） | RULE | 生成（`ip_cidr` 私网段→direct，1.0.16 J5 起不用内置 `ip_is_private`） | 生成（`IP-CIDR` 私网段→DIRECT，带 `no-resolve`） | 生成（`ip` 私网段→direct） |
| | GLOBAL / DIRECT | 不生成 | 不生成 | 不生成 |
| bypassCn（绕过大陆） | RULE | 生成（需已缓存 `.srs` 规则集；`rule_set` geosite-cn/geoip-cn→direct） | 生成（`GEOSITE,cn` + `GEOIP,cn`→DIRECT，用本地 geodata：1.0.15 起不随 APK 打包，首启下载/12h 更新） | 生成（`geosite:cn` + `geoip:cn`→direct；同一套 geodata） |
| | GLOBAL / DIRECT | 不生成 | 不生成 | 不生成 |
| DNS（远程/直连/FakeIP 服务器） | RULE / GLOBAL | 远程+直连 DNS 按设置生成，`dns.rules`（按 `sortOrder`）生效；FakeIP 开时 `A/AAAA`→fakeip；`final` 按 `dns.finalTarget`；RULE+bypassCn 额外 `rule_set geosite-cn`→dns-direct | `nameserver` 按 `finalTarget`；`nameserver-policy` 用户 DNS 规则；RULE+bypassCn 时 `nameserver-policy geosite:cn`→直连 DNS 且 `fake-ip-filter` 含 `geosite:cn`；`default-nameserver`/`proxy-server-nameserver` 必须纯 IP UDP/TCP 直连 DNS | 生成 `dns-remote`/`dns-direct` 服务器（`inboundTag dns-remote/dns-direct` 显式路由上游，remote detour PROXY 且非直连时走 `finalTag`），53 端口劫持到内置 DNS；RULE+bypassCn 时 `geosite:cn` 进直连 DNS domains；FakeIP 开时强制 sniffing（`destOverride` 含 fakedns） |
| | DIRECT | 只生成 `dns-direct`（`final=dns-direct`），不生成用户 DNS 规则；FakeIP 开时仍保留 fakeip 服务与 A/AAAA→fakeip（用于旧缓存假 IP 还原） | `nameserver`=直连 DNS；用户 DNS 规则的 REMOTE 目标落到直连 DNS；`enhanced-mode` 仍按 `dns.fakeIp`（fake-ip / redir-host） | 只生成 `dns-direct`（finalQuery）；`dns-remote` 服务器不生成、REMOTE 目标 DNS 规则失效；`domainStrategy=AsIs`；FakeIP 开时仍生成 `fakeDns` + 强制 sniffing |
| final 出站 | RULE | `final` = 选中节点/组 tag | `MATCH,<选中 tag>` | 最后一条 `network tcp,udp`→选中 tag/balancer |
| | GLOBAL | `final` = 选中节点/组 tag | `mode: rule` + 显式 `GLOBAL` select 组（首位=选中出站）+ `MATCH,GLOBAL` | final = 选中节点/组 tag |
| | DIRECT | `final=direct` | `MATCH,DIRECT` | final = `direct` |
| FakeIP 段兜底 | 三模式都生成且最优先 | `ip_cidr 198.18.0.0/15 + fc00::/18 + 2001:2::/48 → reject` | `IP-CIDR,198.18.0.0/15,REJECT,no-resolve`；IPv6 未关时加 `IP-CIDR6 fc00::/18`、`2001:2::/48` | `ip 198.18.0.0/15 + fc00::/18 (+2001:2::/48)`→`block` |

要点（如实）：

- **Mihomo 的 `mode: global` / `mode: direct` 内核语义会完全忽略 `rules`**。本应用 1.0.11 起三模式统一写 `mode: rule`，用 `MATCH,DIRECT` / `MATCH,GLOBAL` 表达直连/全局，因此 FakeIP 段 REJECT 在 GLOBAL/DIRECT 也参与匹配；但 GLOBAL/DIRECT 下不生成用户规则/bypassLan/bypassCn（与 RULE 一致地“只在规则模式生效”）。另：Mihomo `store-selected: false` → reload/重启后组内手动选择回到配置首项，属已知限制。
- 三个内核的 bypassLan/bypassCn 都**只在 RULE 模式生成**（1.0.16 统一）；GLOBAL 全部流量走选中节点/组，DIRECT 全部直连。
- **bypassLan 私网段三核同一常量**（1.0.16 J5，`LanBypassRules`）：IPv4 = RFC1918 `10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16` + 链路本地 `169.254.0.0/16`；IPv6 = ULA `fc00::/7` + 链路本地 `fe80::/10`（IPv6 关闭时不输出 IPv6 段）。**不含** `0.0.0.0/8`、`127.0.0.0/8`、`100.64.0.0/10`（CGNAT）、`198.18.0.0/15`（FakeIP 段，由 FakeIP 段 REJECT/block 在 bypassLan 之前处理，绝不 DIRECT）、文档/组播段。sing-box 不再用内置 `ip_is_private`（其集合与另两核不一致且含 FakeIP 段）。
- `bypassCn` 需要直连 DNS 可用：Mihomo 缺直连 DNS 报 `UNSUPPORTED_DNS`、Xray 报 `UNSUPPORTED_DNS`、sing-box 缺缓存规则集报 `RULESET_MISSING`。
- 直连模式仍保留 FakeIP 服务与假 IP 段兜底（1.0.10 起），避免切模式后客户端缓存的旧假 IP 直连拨号超时或被发给节点。
- sing-box 的 DNS 服务器/规则在直连模式完全不同（只有 `dns-direct`），其余两核按上表；GLOBAL 与 RULE 的 DNS 行为基本相同（仅 bypassCn 的 DNS 配套规则只在 RULE 生成）。

#### 局域网域名常驻 DIRECT 与用户规则的顺序（三核一致）

- 局域网域名后缀 `lan`、`local`、`home.arpa`、`internal`、`localhost`（`DnsServerRules.LAN_DOMAIN_SUFFIXES` 同一常量）在三核、规则/全局/直连**三种模式**都生成直连规则：
  - sing-box：`domain_suffix` → `direct`（FakeIP 段 `reject` 之后、用户规则之前；IPv6 DISABLED 的 `::/0` reject 在其后）；
  - Mihomo：`DOMAIN-SUFFIX,<suffix>,DIRECT`（FakeIP 段 `REJECT` 之后、用户规则之前）；
  - Xray：`domain: <suffix>` → `direct`（FakeIP 段 `block` 之后、用户规则之前）。
- **顺序语义**：这条常驻规则在用户规则**之前**，因此用户规则无法把 `.lan`/`.local` 等域名改走代理或假 IP（常驻直连优先）；而 bypassLan（私有 IP 直连）排在用户规则**之后**，用户“私有 IP → 代理”规则可以先命中。这是 1.0.16 的刻意口径，不是遗漏。
- sing-box 在 FakeIP 开启时另有 DNS 层的同后缀规则（`domain_suffix`→`dns-direct`，位于用户 DNS 规则/bypassCn 之后、FakeIP 路由之前），Mihomo/Xray 的 LAN 域直连只在路由层。

#### GLOBAL 不是“纯全局”

三核 GLOBAL 模式都**仍会生成**：FakeIP 段 REJECT/block（最前）、局域网域名常驻 DIRECT、IPv6 DISABLED 时 `::/0` REJECT、DNS 配置（含 FakeIP 服务/规则）以及各核的 DNS 劫持（sing-box `hijack-dns` 规则 / Xray `port 53 → dns` 路由 / Mihomo `tun.dns-hijack: any:53`）；Mihomo 另保留显式 `GLOBAL` select 组（首项=选中出站）+ `MATCH,GLOBAL`，sing-box/Xray 的 `final` 指向选中节点/组 tag。**不生成**：用户路由规则、bypassLan、bypassCn（并给 `RULES_IGNORED_ROUTE_MODE` 警告）。因此 GLOBAL 表示“用户流量默认走选中出口”，不是“所有规则都不生效”。

#### 私有 DNS 三核落点（1.0.16 J5 统一私网段后）

| 内核 | 私有 IP:53（含 LAN 路由器 DNS） | LAN 域后缀 DNS |
|---|---|---|
| sing-box | `protocol=dns` + `ip_is_private=false` 的 `hijack-dns` 规则不劫持发往私有 IP 的 53 查询（RULE 模式下交给 bypassLan 直连；GLOBAL/DIRECT 没有 bypassLan，按 final 走） | FakeIP 开启时 DNS 规则 `domain_suffix [lan…]` → `dns-direct`（用户 DNS 规则/bypassCn 之后、FakeIP 路由之前） |
| Mihomo | `tun.dns-hijack: any:53` 无排除项，私有 IP 的 53 也会被劫持；生成期 `DNS_HIJACK_LAN_LIMITATION` 警告（不静默） | 无 DNS 层规则；由路由层 `DOMAIN-SUFFIX,<suffix>,DIRECT` 直连 |
| Xray | 路由规则 `ip <LanBypassRules.dnsBypassRanges> + port 53 → direct`（K2：剔除 FakeIP `fc00::/18`、`198.18.0.0/15`；在 `port 53 → dns` 劫持之前），FakeIP 段 `block` 排最前（FakeIP 段不被私有 DNS 旁路吞） | 无 DNS 层规则；由路由层 `domain:<suffix> → direct` 直连 |

### 规则顺序语义

统一口径（1.0.16 起三核一致）：

**FakeIP 段 REJECT / DNS 劫持 → 局域网域名常驻 DIRECT → 用户规则（`sortOrder`）→ bypassLan → bypassCn → final（MATCH/选中出站）**

| 内核 | 生成顺序（从上到下匹配） |
|---|---|
| sing-box | `sniff`（无条件生成）→ `protocol=dns` + `ip_is_private=false` hijack-dns → FakeIP 段 `reject` → 局域网域名常驻 `direct` → 用户规则 → bypassLan（`ip_cidr` 私网段→direct）→ bypassCn（`rule_set`→direct）→ `final` |
| Mihomo | FakeIP 段 `REJECT` → 局域网域名 `DOMAIN-SUFFIX` 常驻 `DIRECT` → 用户规则 → bypassLan → bypassCn → `MATCH`（DNS 劫持不在 rules 里：`tun.dns-hijack: any:53` + DNS 配置；无 sniff 规则，由 sniffer 配置承担） |
| Xray | `inboundTag dns-remote` 路由 → `inboundTag dns-direct` 路由 → `ip 私网段 + port 53 → direct`（DNS 不劫持私有 IP）→ `port 53 → dns` 劫持 → FakeIP 段 `block` → 局域网域名常驻 `direct` → 用户规则 → bypassLan → bypassCn → `final`（`network tcp,udp`） |

语义边界（如实记录）：

1. FakeIP 段 REJECT/block 永远最先匹配（sing-box 在 `sniff`/`hijack-dns` 之后、用户规则与 bypassLan 之前），三种路由模式都生成，FakeIP 开/关都生效。
2. 用户规则在 bypassLan/bypassCn **之前**（1.0.16 统一）：一条“私有 IP/国内域名 → 代理”的用户规则会先命中，不再被内置直连规则抢先。
3. Mihomo 原生 `mode: global/direct` 忽略 rules（见上）；本应用统一写 `mode: rule`。
4. `no-resolve`：Mihomo 的私有段/FakeIP IP 规则带 `no-resolve`；Xray `domainStrategy=IPIfNonMatch`（DIRECT 为 `AsIs`）。
5. 规则顺序描述的是**生成的配置顺序**；实际行为还受内核自身匹配语义影响，真机数据面仍待验收。

> 1.0.16 J5 补：lanShare 开启时本地混合入站要求通配监听（0.0.0.0/::）。`/proc/net/tcp(6)` 可读时按通配 LISTEN 判定；读不到（Android 10+ 常态）回退 loopback connect 仍判通过（不误回滚），但**不视为通配已校验**：三核统一写 trace + WARN「通配监听未校验」（Mihomo 例外路径 `FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED` / `wildcardVerified=false`；Xray/sing-box 经 `LocalMixedPostcheck` 同口径），绝不无痕报成功。

> 1.0.16 第二轮追加审计（K1 / 守卫停止加确认 / 手动停止语义）：停止守卫必须查 `stopService` 返回值并实测 `isBlocking()==false && isGuardProcessAlive()==false` 确认 TUN 真消失后才允许报 `STARTED`；守卫 `onCreate/onStartCommand/establishGuard/startAndWait` 和看门狗重排都会查 user-stop marker，用户停止后跨进程不再建守卫黑洞；显式用户 START 才先清 user-stop 再处理（非用户迟到的跳板/看门狗/后台/开机自连 START 一律拒绝）。**手动停止（断开）过一次后，开机自连与后台自动恢复都会失效，需要用户手动点击连接**（设置页「开机自动连接」文案、连接栏 STOPPED 提示、断开 Snackbar 已写明）。

> 1.0.16 K 轮追加审计（K2–K4）：Xray 规则引用 SELECTOR 组降级弹窗可达（`rules[N]` 统一 `ERROR_`、组级错误降级 warning、错误去重、`candidates` 非 null），应用锁定时降级弹窗禁跳过/禁用按钮只可取消；Xray 私有 IP:53 旁路改用 `LanBypassRules.dnsBypassRanges` 且 FakeIP block 排最前；`ConfigRedactor` 增 Mihomo `authentication` 脱敏（预览/导出/日志）；lanShare 开但 localMixed 关三核统一 WARN `LAN_SHARE_NO_INBOUND`；订阅刷新保留指向订阅外手动节点的 detour；后台 reload 选中节点被删切 fallback 通知+日志；本地入站后验结构化解析缺失即失败；sing-box 全重启失败真正恢复旧内核。详见 `docs/1.0.16-audit-notes.md` §8。

## 1.0.15 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **节点健康检查+自动故障转移**：`NodeHealthPolicy`/`NodeHealthTracker`；单节点模式默认每 60s URL 探活（息屏×3），连续失败 3 次自动切同 SELECTOR/FOLDER/订阅内延迟最低可用节点（SELECTOR 走 `selectOutbound`，其余经 `ConnectionManager.build`+reload）；通知明确旧节点/失败次数/新节点；无候选或切换失败保持旧连接并通知；`URL_TEST`/`CHAIN` 组不接管；设置可关/调间隔（15–600s）。第三轮补：冷却期通知（限频 60s）、切换失败进冷却、SELECTOR 落盘/回滚失败按真实状态通知（`rollbackUnavailable`/`previousTag`）、健康通知 `postHealthAlert` 失败重试 1 次并 WARN。
- **IPv6 AUTO 自动跟随**：`Ipv6AutoFollowPolicy` 检测非 VPN 底层网络全局 IPv6 能力变化（去抖 1.5s）自动 `ConnectionManager.build`+校验+`requestReload(IPV6_AUTO_FOLLOW)` 重建 TUN；失败保留旧会话并明确报错；仅 AUTO 生效，DISABLED/ENABLED 不重建；回调风暴合并一次。
- **App 内检查更新**：`UpdateChecker` 读 GitHub Releases（过滤 draft/prerelease，严格 semver 仅提示新版本，禁降级/预发布误判），显示更新日志；ABI 匹配 APK 走系统浏览器/下载器，另有释放页按钮；自动检查失败静默、手动检查给结果；`UpdateCheckPolicy`。
- **geodata 更新与体积/启动**：`GeoDataProvisioner` 改 12h 更新通道（`GeoDataUpdater`：SHA256 边车、结构校验、staging 校验、4 目标原子替换、失败回滚保留旧版、数据日期）；设置显示日期/手动更新；APK 用 `ignoreAssetsPatterns` 排除 geodata（arm64 64.18→56.94MB）；首启无 geodata 自动下载，失败 fail-closed 明确提示；`useLegacyPackaging` 实测 false=161MB / true=56.9MB，保留压缩打包（`-Pyuybox.legacyJniPackaging=false` 可切）；加 `baseline-prof.txt`+`profileinstaller 1.4.1`（当前仅为手工最小占位 profile，**不是**真机 macrobenchmark 采集的正式 Baseline Profile，属未完成项）；启动阶段计时 `StartupTimeline`/`StartupTrace` 日志。第三轮补：`GeoDataProvisioner` 未知 marker 分类/自愈（`markerKind`/`recoveryFor`/`ensureWith`；已知 marker 损坏仍 fail-closed，无内置资产时在线自愈；新增测试）。**<45MB 未达，需重建裁剪三个内核 AAR（libbox 82MB+libmihomo 40MB+libxray 36MB 未压缩）**。
- **节点拖拽排序**：`ProfileOrder`+`Reorderable` 复用链式拖拽：仅 MANUAL 排序显示手柄，搜索/分组过滤下按可见子集移动并合并回全量顺序（不误写其他组），松手 `reorderProfiles` 持久化 sortOrder；非手动排序提示先切回手动。
- **订阅失败通知/经代理更新**：`SubscriptionUpdatePolicy`/`SubscriptionUpdateNotificationPolicy`/`SubscriptionNotifier`：更新失败通知（原因+旧数据保留+跳订阅页）；每订阅/全局「经代理更新」（需已连接+本地混合入站，失败明确报错不回退直连）；日志/UI 标注 direct/proxy 路径与上次结果；定时 Worker 同步尊重。第三轮补：`SubscriptionUpdatePolicy.redactSecrets` 顺序修正（Authorization Bearer/Basic 整段、裸 Bearer/Basic、非 http scheme `vless://uuid@` 脱 userinfo/query、http 只留 `scheme://host`）+ 新测试。
- **路由规则应用选择器**：`AppPicker`（图标/应用名/包名/UID/搜索/多选/失败重试）+ `AppRuleLogic`（选择结果格式化、手动 token 保留、规则列表应用名+图标回退）；PACKAGE/UID 规则可点选应用自动填入；VPN 分应用页可搜索多选/清除；读取在 IO 线程。
- **验证/版本**：1.0.15 / 10015；**已合并 main（`f2a62d2`）/ 已打 tag v1.0.15 / 已发 Release**（非 draft；Actions run [52301218166](https://github.com/seventhrainyday/YUY-Box/actions/runs/52301218166) 的 redaction / build / Attach signed APKs to GitHub Release 全部 success；Release https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ）；干净 clone 最终验证（commit `4467f73`）全量单测 830 项（core-link 104 / core-config 177 含 1 个门控 skip / core-backup 50 / app 499；0 failures / 0 errors / 1 skipped）、`BUILD SUCCESSFUL in 41m 42s`（105 tasks，含 `:app:lintDebug`）、签名三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL、Go 测试通过（ok 0.235s）、evidence 脱敏 OK；GitHub Release 正式资产（CI 构建）：arm64 56,939,469 `fe4ffb81…` / armv7 57,763,303 `8184a07d…` / x86_64 60,916,226 `4feb33a5…`（v2 Verified、证书 64181674…、versionCode=10015/versionName=1.0.15、不含 geodata、含 libbox/libmihomo/libxray）；与本地干净 clone 验证构建（arm64 56,937,929 `7fa246fd…`）哈希/大小不同，本地=验证证据、Release=正式发版资产；真机与 1.0.14→1.0.15 覆盖安装待验收。
- **第三轮 pre-tag 修复**：① `SubscriptionUpdatePolicy.redactSecrets` 顺序修正（见上）+ 新测试；② `GeoDataProvisioner` 未知 marker 分类/自愈（见上）+ 新测试；③ Mihomo `LocalListenProbe`：`/proc/net/tcp(6)` 通配 LISTEN + 属主 uid/inode 校验，`/proc` 不可读回退 loopback connect（不误回滚），UDP 仅 trace；④ CI：`build` `needs: redaction`，`fix/*` push 跑单测+lint（发布/签名步骤仅 main/tag/PR/dispatch），redaction job 全分支；⑤ failover：冷却期通知（限频 60s）、切换失败进冷却、SELECTOR 落盘/回滚失败按真实状态通知（`rollbackUnavailable`/`previousTag`）、健康通知 `postHealthAlert` 失败重试 1 次并 WARN；⑥ TCP 测速 fd 泄漏修复、protect 失败/超时/不可达区分；⑦ 归因自检 span 允许采样间隔（`silenceSince`）、代次 token 取数前捕获/emit 前复检；⑧ 脱敏脚本扩全仓 + auth/bearer 凭据模式 + CI；⑨ 旧 evidence 作废标注（`superseded-4d78b86-*` 仅留档不引用）；⑩ README geodata/Baseline Profile 表述纠正（`baseline-prof` 为手工最小占位，非正式 profile）。

## 1.0.14 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **归因自检滑动窗口/引擎代次**：`TrafficSplitTracker` 改 30s 滑动窗口（窗口内 direct 增量=0 且总流量增量>100KiB、跨度≥30s、采样≥3 才降级一行+WARN；窗口滚动续期，direct 有增量临时恢复，旧样本滑出后新窗口仍会降级，修复“涨 1 字节整代解除武装”）；诊断日志（窗口起点/跨度/总增量/direct 增量/采样/降级，60s 限频）与 WARN 5min 限频。`EngineEvent.OutboundTraffic` 带 generation token，Engine 接口 generation/advanceGeneration，service/tracker/accumulator 丢弃旧代次事件；Mihomo/Sing-box/Xray 累计在 start/stop/reload 清理并按当前代次打戳；sing-box 事件推送不变。
- **lanShare 同端口 reload**：`LocalMixedPortPreflight` 增加 ListenerScope/listenersOverlap，旧/新监听重叠（同端口、回环与通配重叠）时跳过探测，不误撞自身旧监听；不重叠的新端口仍 connect+bind 预检，占用拒绝 reload 且旧配置继续运行。
- **通知字色深浅分离**：values 浅色主 #FF000000/次 #B3000000，values-night 深色主 #FFFFFFFF/次 #B3FFFFFF；布局字号/行距/padding 保持 1.0.13；锁屏 publicVersion/按钮不变。
- **TCP 测速 protect**：新增 `VpnSocketProtector`/`TcpSocketGuard`/`ProbeSocket` seam；`TcpTester` 建连前读取 socket fd，VPN 活跃（STARTING/STARTED/STOPPING）时必须 `YuyVpnService.protectSocket(fd)==true` 才 connect，protect 失败/异常/无 fd 直接失败关闭 socket（fail-closed，不让 TUN 代答）；未连接/PROXY_ONLY 照常直连；批量每个连接独立 protect；超时/结果历史不变。
- **省电**：`AdaptivePollPolicy` 让 Mihomo connections/proxies 与 Xray stats 在无流量增量时线性退避到 10s，有流量/操作立即恢复 1s（sing-box 推送不变）；`NotificationRefreshPolicy` 亮屏 1s、息屏 10s（状态/节点/引擎/路由/错误变化立即刷新，屏幕广播唤醒）；`PersistentLogCore` 1s 或 64KB 批写、FATAL/崩溃立即 flush、停止/切换 flush；全程不持 WakeLock；新增 `power: screen on|off` / 退避日志。
- **验证/版本**：1.0.14 / 10014；干净 clone 单测 680 项；Go 测试通过；签名三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；真机与 1.0.13→1.0.14 覆盖安装待验收。

## 1.0.13 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **通知栏观感/标题**：保留 DecoratedCustomViewStyle + RemoteViews（评估标准 BigTextStyle 折叠态无法保证「标题+代理/直连两行」及显式 15/14/16sp/颜色，故不采用）。折叠：标题「[分组] 节点名」15sp bold 单行省略 + 两行速度 14sp/lineSpacingExtra 3dp/上下 padding 4dp；展开：标题 16sp bold，正文/总量 14sp，行距 3dp；主文字显式 #FFFFFF、次要 #B3FFFFFF（values/values-night 同值；取舍：深色通知底清晰，浅色系统通知底对比度待真机确认）。新增 `connectedGroupName`/`ActiveMeta.groupName` 最小传递，启动/重载/回滚同步；脱敏 publicVersion、按钮、总量行为不变。
- **守卫无限黑洞看门狗**：跳板 ready marker 从 onCreate 改到 onResume 后写（onNewIntent 重置重跑）；`EngineSwitchGuardPolicy` 增加 trampoline marker 时机与守卫 watchdog 动作（8s 超时，每 8s 重试，最多 5 次，耗尽保持阻断+通知）；`GuardVpnService` 超时自动重发 `YuyVpnService ACTION_START`+restore extra（幂等），绝不自动停止守卫/放行直连；新引擎接管/用户停止/撤销取消看门狗。
- **reload 增量端口预检**：`LocalMixedPortPreflight.reloadFailureMessage(old,new)` 仅在新旧监听不重合（改端口、localMixed false→true、lanShare 变化）时对新监听 connect+真实 bind 探测；reload 前拒绝则回滚 active/模式、旧配置继续运行并明确报错。Mihomo Go 侧 `goStart` 在 `hub.Parse` 前做真实 `net.Listen` bind 探测、失败关闭 dup TUN 并返回错误，启动后校验 listener registry+TCP 可连接；`MihomoEngine` reload 失败保留旧会话。重建 `libmihomo.aar`。
- **通知归因自检**：`TrafficSplitTracker` 规则模式从首个有流量采样起，满足 30s 窗口+至少 3 次采样且总流量>0、direct 无新增时降级 available=false（只显示总速度）并输出 WARN（5 分钟限频）；direct 后续上报立即恢复；global/direct 模式仍按已知零值两行；自检状态在 reset/resetBaseline 清理，不影响节点累计。
- **日志**：Xray `failed to process outbound` 在级别映射/分类中从 Info/Debug 提升 WARN（不降级已有 WARN+）；`LogRedactor`/`ConfigRedactor` 新增 ANSI 剥离（CSI/SGR/256/真彩/OSC/8-bit），PersistentLog 落盘与导出、ServiceState 入库、LogReplayDeduplicator 解析前统一剥 ANSI，导出无 ESC 彩色码；普通中文/换行/脱敏保持。
- **验证/版本**：1.0.13 / versionCode 10013；干净 clone 单测 643 项、新 Mihomo AAR、Go 测试通过、签名三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；真机与 1.0.12→1.0.13 覆盖安装待用户验收。

## 1.0.12 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **切内核白等 5 秒根因修复**：`:restart` 跳板在任务中被 `CLEAR_TOP|SINGLE_TOP` 复用，只走 `onNewIntent` 未重置状态；服务在 `:restart` 未 RESUMED 时发 `startForegroundService` 受后台限制；等待 50×100ms 才兜底；`noHistory` 使跳板等待旧进程时被销毁。1.0.12：每次切核生成 generation 令牌、跳板仅 `NEW_TASK` 确保新 Activity 实例置前台、`onResume` 才发 `ACTION_START`、`onNewIntent` 重置并重跑；Manifest 显式 `launchMode=standard` 去掉 `noHistory`；ack 轮询 50ms×10=500ms 预算，服务收到 ACTION_START 即 ack 并立即拉 MainActivity；失败/starting/started 时 UI 不再自动 connect；日志带 generation/attempt/maxAttempts/elapsedMs，不再出现 attempt=50。
- **Mihomo 停机释放监听端口**：`mihomo-jni/main.go` `teardownLocked` 关闭 controller 与全部代理监听（HTTP/Socks/Redir/TProxy/Mixed/ShadowSocks/VMess/TUIC/inbound/tunnel/DNS），`waitTCPClosed` 校验并返回错误，`goStart` 将 teardown/监听校验错误上抛；新增 `verifyConfiguredProxyPorts` 让配置端口绑定失败不再静默。重建 `libmihomo.aar`（41,181,412 bytes，SHA256 `f8dba27e585566c5406065af48b986322fcf5cd4abaf94483d356ae5f7845875`）。应用侧新增 `LocalMixedPortPreflight`：启动前检测本地混合端口（含 0.0.0.0 局域网共享），占用时明确失败并提示；保留默认 2080（不做端口迁移，避免覆盖用户手动设置）。
- **通知展开次要文字对比度**：总量行用 `?android:attr/textColorPrimary` 13sp；meta/Chronometer/节点行使用 `@color/yuy_notification_secondary`（values `#B3000000` / values-night `#B3FFFFFF`，约 70% 不透明），字号 12→13sp；YuyNotifications 对三个 RemoteViews 显式应用主题色；锁屏 publicVersion 脱敏保持。
- **折叠恒两行**：`TrafficSplitTracker` 增加 `markKnownSources(routeMode, finalTag)` 已知零值基线：GLOBAL/RULE 标记 direct 已知（finalTag 有效则 proxy 已知），DIRECT 标记 proxy=0 已知；`YuyVpnService` 在冷启动/切内核 startEngine 和同引擎 reload 成功时注入；`available=total.available && directKnown && proxyKnown`；首次采样不把总速度算代理；proxy=total-direct 且钳制非负、proxy+direct≤total；节点累计不注入零值事件。
- **验证/版本**：1.0.12 / versionCode 10012；干净 clone 单测 611 项；新 Mihomo AAR 重建；golden 无变化（沿用 1.0.11）；真机与 1.0.11→1.0.12 覆盖安装待用户验收。

## 1.0.11 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **切内核自动恢复根因（Mihomo→Xray 8.6 秒超时）**：`:restart` 跳板长期存活，用 SharedPreferences 判断恢复/目标内核会读到上一轮旧值；跳板进程未初始化 PersistentLog，auto-restore/跳板日志全丢；旧进程等 marker 仅 1.5 秒；abort 先释放锁再写取消状态有竞态；ACTION_START 异常未写终态。1.0.11 改为 `files/restore-request` 原子文件（extra 仅回退）、每次读磁盘、跳板显式 target、初始化 :restart 日志、marker 等待 4 秒、abort 先写 disabled 再放锁、服务 action 异常写 failed；MainActivity 在 restore failed 时不再自动 connect 重复 startEngine；等待服务 ack 即拉 UI，不固定等 8 秒。
- **通知折叠两行自定义布局**：`DecoratedCustomViewStyle` + `notification_collapsed.xml`/`notification_expanded.xml`；折叠/锁屏直接显示「代理 ↑↓ / 直连 ↑↓」（拆分不可用只显示总速度）；展开显示各自总量、内核/路由/绕过大陆/时长、节点/错误；按钮（断开/切换模式/重试）在展开 RemoteViews 内；chronometer 用 elapsedRealtime 基准；publicVersion 脱敏、LOW/静默不变。
- **FakeIP 快速拒绝补齐**：sing-box 取消 FakeIP 豁免，改为无条件 `ip_cidr 198.18/15+fc00::/18+2001:2::/48 → reject`（在 sniff/hijack-dns 后、用户规则/bypassLan 前；内核 FakeIP store 有映射先还原域名不命中、无映射/关闭/残留快速拒绝）；Mihomo 三模式统一 `mode: rule`：direct=假 IP REJECT×3 + `MATCH,DIRECT`，global=假 IP REJECT×3 + `MATCH,GLOBAL`（保留显式 GLOBAL 组/finalTag；`MihomoEngine` 识别 `MATCH,GLOBAL` 继续 PUT 选中出站），rule 模式不变；Xray 1.0.10 已无条件 blackhole。
- **通知归因修正**：`TrafficSplitTracker` 分开 `directKnown/proxyKnown`，available 需两者+total 可用；只有代理数据时不再把总量算作代理（字段归零、只显示总速度）；`resetBaseline` 清 per-tag 基线保留会话累计，reload 由计数回退识别新代；snapshot 以总流量钳制 direct，proxy=total-direct，保证非负且 proxy+direct≤total。
- **订阅 id 迁移/恢复路径 TUN 检查**：`NodeTrafficStore.migrateNodeTrafficRecords/remapProfileIds` 随订阅刷新 `idMap` 迁移累计（合并/删除旧键/清理下架），`YuyRepository.replaceSubscriptionProfiles` 调用；`deleteProfiles/dedupe/deleteSubscription` prune。恢复旧引擎/旧配置两条路径补 VPN 无 TUN 检查（`RestoredSessionTunPolicy`），无 TUN 走 FAILED+通知，守卫保持阻断。
- **日志**：`LogReplayDeduplicator` 按“连接 ID+正文”去重（同连接同内容只记一次，容量 512，保留不同连接/不同内容/无 ID 周期日志），接入 Xray tail、EngineLogSeqGate、PersistentLogCore；`XrayLogParser` 按 `[Debug]/[Info]/[Warning]/[Warn]/[Error]/[Fatal]/[Panic]` 映射级别，普通 Info/Debug 不再标 WARN，access 默认 INFO。
- **验证/版本**：版本 1.0.11 / versionCode 10011；干净 clone 单测 591 项；golden 6 项更新（sing-box 假 IP reject、Mihomo global mode:rule）。真机与 1.0.10→1.0.11 覆盖安装待用户验收。

## 1.0.10 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **A. FakeIP 跨 reload/切模式持久化与快速拒绝**：三核直连模式不再强制关闭 FakeIP——sing-box `cache_file.store_fakeip=true`（及 direct 模式保留 fakeip DNS 服务/嗅探规则）、Mihomo `enhanced-mode: fake-ip` + `store-fake-ip: true`（direct 也保留）、Xray direct 也保留 `fakeDns` + 强制 sniffing；切模式/同核 reload 不清映射表，旧 198.18/15 假 IP 连接经映射/嗅探还原域名后继续直连。无映射假 IP：Xray 恒有 FakeIP 段 blackhole、Mihomo 规则模式 `IP-CIDR,198.18.0.0/15,REJECT`、sing-box FakeIP 关闭时 reject 规则（直连模式同样生成）；已知限制：Xray-core fakeDns 无原生持久化配置字段，重载后映射表会重建，旧假 IP 依赖嗅探恢复，无法嗅探的仍靠 blackhole 快速拒绝（不 5 秒直连拨号）；真机待验证。
- **B. 通知栏对齐 NekoBox**：正文拆「代理 ↑↓ / 直连 ↑↓」两行速度，展开增加代理/直连各自会话总量；拆分来源为三引擎 OutboundTraffic 按出站类型（direct vs 代理链路）汇总的增量；某内核/场景拿不到拆分数据（如流量遥测不可用、尚无出站数据）时只显示总速度，绝不把总速度冒充代理速度。
- **C. 审计修复**：①通知栏切模式 reload 失败时把 `routeMode/bypassCn` 纳入 `SessionRollbackSnapshot` 并回滚设置/服务显示，不再“设置显示新模式、旧模式在跑”的假成功；②引擎启动/重载成功但 VPN 模式下未建立 TUN 时不再报已连接：置 FAILED+错误通知、守卫保持阻断；③失败通知加 `VISIBILITY_PRIVATE`+脱敏 `publicVersion`；monochrome 图标缩进 66dp 安全圆；切模式失败原因进入通知 `contentText`（不只展开）。
- **节点流量累计（对齐 NekoBox）**：每节点右下角显示累计 `↑ xx ↓ xx`（无数据/拿不到拆分显示「—」），落盘 `files/node-traffic.json`（profileId 为键；跨会话/重启/切内核累加，改名/订阅更新不丢，删节点时 prune，长按菜单「重置流量统计」单个、设置「重置全部节点流量统计」全部）；三引擎 `OutboundTraffic` 改为按本进程累计值上报（sing-box 按连接+链式每跳、Mihomo `/connections` 按 chains、Xray stats outbound），服务正增量归因到节点并只加正增量（计数器归零/重启不清零、不重复计）；Mihomo `/connections` 快照在连接关闭间隔可能丢失最后一次增量，属数据源限制，详见功能矩阵。
- **验证/版本**：版本 `1.0.10` / versionCode `10010`；干净 clone 单测 545 项、签名包/apksigner/官方解析见下；1.0.9→1.0.10 覆盖安装和全部真机项待用户验收。

## 1.0.9 变更摘要（代码+单测；真机待用户验收，不是通过记录）

- **切内核自动恢复（真机 1.0.8 根因修复）**：1.0.8 真机日志显示新进程已启动、守卫 VPN 持续黑洞、主窗口未回前台、手动打开 App 才 `startEngine`。1.0.9 将自动恢复与 UI 解耦：`:restart` 跳板（可见 Activity）确认旧进程退出后直接启动 `YuyVpnService` 的 `ACTION_START`（带目标引擎与切换前连接状态 extra），不依赖 `MainActivity` 创建；服务验证目标与 active meta 一致，成功启动 TUN/引擎后才撤守卫，失败保持守卫阻断+通知（点通知/重试按钮可打开 App 或重试），绝不静默直连；主窗口以 `CLEAR_TOP|SINGLE_TOP` 拉起，拉起失败不影响已恢复连接；`MainActivity` 不再以 `savedInstanceState==null` 为自动重连门槛，服务状态运行中/恢复中时 UI 同步真实状态、不误报 FAILED；`ACTION_START` 幂等防并发重复 `startEngine`；守卫提示延迟 1.2s 判定，避免恢复期间误报。
- **通知栏详细版（NekoBox 风格）**：标题=当前节点（无节点 YUY-Box）；正文第一行速度 `↑/↓`；展开 BigText 追加会话总量、`内核 · 路由模式 · 绕过大陆开/关 · 连接时长`；连接时长用 `setUsesChronometer(true)+setWhen(startedAt)` 由系统计时，速度/总量保持约 1 秒刷新与 conflate；按钮保留「断开」并新增「切换模式」（全局→规则→直连，走 `ConnectionManager.build` + `persistActive` + `requestReload` 现有 reload 路径；构建失败回滚模式并显示原因，reload 失败也显示错误摘要，不静默假成功）；FAILED 显示错误摘要+「重试」「断开」；守卫阻断通知显示「切换内核中，已阻断防直连」+重试；STOPPED 停前端并移除常驻通知；`VISIBILITY_PRIVATE` + 脱敏 publicVersion，锁屏不露节点名；渠道保持 `IMPORTANCE_LOW` 不响铃不震动；`formatBytes` 补齐 B/KB/MB/GB 单测。
- **应用图标替换**：使用随附 `yuy-box-icon-1024.png`（原图存 `docs/assets/icon-1024.png`），adaptive icon 前景 80dp 安全缩放（108dp 画布透明留白，脸和盒子在圆形/圆角/水滴遮罩安全区），背景上紫下蓝线性渐变（取样 `#6A2EEB`→`#1269F4`），`ic_launcher_round` 同步；旧版 `mipmap-mdpi~xxxhdpi` 从原图生成（无拉伸糊图、清理原图黑角）；monochrome 主题图标为猫耳+耳机+人物抱盒剪影；通知小图标与快捷方式 tile 改为盒子+Y 简洁单色剪影；默认启动窗口/Android 12 splash 使用新 launcher 图标；README 顶部加入新图标。
- **Xray 应用层 URL 测速**：Xray 无内核 URL 测速 API，不再直接报不支持：已连接且目标为当前链路时，经本地 mixed 入口对与 sing-box/Mihomo 相同的测速 URL 发 HEAD，测首字节耗时（超时与其它内核一致），延迟事件 `type="app"` 进入同一 `ServiceState.outboundDelays`/延迟历史/曲线并在 UI 标注“应用层”；链式代理时 HEAD 经整条链路，测端到端末跳延迟（文案写明）；未连接或测非当前节点明确失败「URL 测速失败：请先连接后测速/只能测当前链路」，不报假延迟、不启动临时出站影响当前连接；Xray 不支持逐跳 URL 测速（整链测速走端到端）；错误文案人话化并过滤 `p_...` 内部 ID；sing-box/Mihomo 走原内核测速不回退；Xray 需开启本地混合入站（默认开启；未开启明确报错）。
- **证据/文档**：删除上一轮 evidence 首行开发主机 IP+端口并加入归档前脱敏规则（`clean-clone-post-108.txt` 已清理；1.0.9 新日志仅存脱敏产物）；`ACCEPTANCE.md` 三处“1.0.8 未重跑 golden/官方解析”已对齐为 1.0.8/1.0.9 实际重跑结果（13 PASS/1 FAIL，唯一 FAIL 为 multi-protocol 缺 cronet）；历史版本测试数保留原值（231/410/421/433/452），当前 1.0.9 为 540。
- 版本 `1.0.9` / versionCode `10009`；**真机验收待用户执行**：6 次连续切内核自动恢复/10 秒内有网/窗口回前台/单卡片/无直连/日志每次 `startEngine` 且无 guard still blocking 超时、通知三核展示与按钮、新图标各入口、Xray URL 测速真机结果、1.0.8→1.0.9 覆盖安装。

## 1.0.8 变更摘要（代码+单测；真机待验收，不是通过记录）

- **A0 Mihomo DIRECT DNS**：`bypassLan` 私有网段排除 `198.18.0.0/15`（FakeIP 段不被 DIRECT 抢走）；直连模式关闭 FakeIP、改用直连 DNS；`default-nameserver` 必须是纯 IP 的 UDP/TCP 直连 DNS 作 bootstrap（否则 `DNS_BOOTSTRAP_INVALID`）；解析代理域名固定走直连 DNS；`geo-auto-update: false`。
- **A0 Xray FakeIP**：直连模式禁用 FakeIP 并告警 `FAKEIP_DISABLED_DIRECT`；FakeIP 强制 sniffing、`destOverride` 含 `fakedns`、`routeOnly=false`、`metadataOnly=false`（未开 sniff 则告警 `FAKEIP_FORCES_SNIFF` 并自动启用）；`fakeDns` 用 `ipPool/poolSize` 数组；Xray 对 FakeIP 段（`198.18.0.0/15`、`fc00::/18`、IPv6 开时 `2001:2::/48`）无条件路由到 blackhole（FakeIP 开时若 sniffing 未还原也丢弃；关/直连时兜底残留假 IP）。Mihomo 仅 rule 模式 FakeIP 关闭时对假 IP 段 REJECT；global/direct 模式内核不评价/忽略 rules，**无规则兜底**（global 下残留假 IP 可能交给 GLOBAL 节点，direct 下拨号失败）；FakeIP 开启且记录缺失时也不能保证不发假 IP。**不宣称三内核兜底/绝不发假 IP**。用户 IP-CIDR 规则若与 FakeIP 段重叠且出站为 DIRECT，无论 FakeIP 开关，生成期报 `FAKEIP_RANGE_DIRECT` 拦截（sing-box FakeIP 关时同样拦截）。
- **A0 切内核窗口**：`:restart` 跳板用 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 置顶原主任务（不再使用独立 `taskAffinity` 或 `excludeFromRecents`），跳板在 onCreate 写 `restart-trampoline-ready` marker，旧进程确认 marker 后才杀自己（未确认则取消且不杀旧进程）；新主 Activity 用 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 复用任务，跳板 `finish()` 而非 `finishAndRemoveTask()`（不再 `CLEAR_TASK`）。守卫 marker 写失败时保留黑洞 TUN 且旧服务 `onRevoke` 置 FAILED/阻断（不显示已连接）；最近任务单卡片仍待真机验证，切换期间仍有短暂断网。
- **A 守卫与失败处理**：`:guard` 不再 30 秒自动停止；8 秒后只更新通知并继续黑洞阻断，须用户重试/手动停止或新引擎替换。服务失败时先启守卫 VPN；守卫失败则保留现有 TUN 继续阻断（不关闭唯一 TUN 造成静默直连），并通过 UI 失败回调提示。旧进程退出改为 `files/restart-old.lock` 文件锁握手，替代 PID 轮询。
- **B reload/TUN**：reload 前比较 TUN 参数指纹，MTU/IPv6/DNS/路由/分应用/allowBypass 等变化明确拒绝 reload、要求断开重连，旧配置继续运行；UI/service 的幂等 hash 已纳入 TUN 指纹，**单独改 per-app/allowBypass 不再被 hash 去重静默吞掉**（会进入服务/引擎并明确提示 `TUN 参数已变化...请断开后重新连接`）；`EngineReloadException(oldConfigRestored=true)` 防服务层二次 reload；`mihomo-jni` 启动时 `syscall.Dup` TUN fd 的 double-close 修复证据保留。
- **C 日志**：Xray access/error 源文件单文件**硬上限 1 MiB**（合计最多 2 MiB），超过即截断，未读尾部丢弃会计入 WARN（`droppedBytes`）；清空日志同步清源文件（**异核/停服清空也按 filesDir 清 Xray 源文件**）；导出含历史进程日志与 `LOG FILE` 边界并脱敏（导出的是已 tail 入应用日志的行，不是源文件原文），导出前确认提示可能含域名/IP。应用 `files/logs/` 仍为 2 MiB/份、按天/大小轮转、保留 3 份。
- **D 防篡改/离线更新**：离线 geodata 每次启动前校验 SHA-256（随包资产与解压目标），损坏/缺失拒绝启动；Mihomo `geo-auto-update: false`；`.gitattributes` 将 `*.dat` 标为 binary。
- **E GLOBAL 根因（未证实）**：代码路径证明 `mode` 只来自 `settings.routeMode`，应用没有自动把 GLOBAL 改成 RULE 的逻辑；但 1.0.6 日志无法反推启动与 reload 之间设置是否被用户改动，**根因未证实**。剩余假设：启动时设置为 GLOBAL，随后被改为 RULE。新增 `[ENGINE] active config prepared: ... routeMode=...` 日志用于下次定位；保留显式 GLOBAL 组与 `PUT /proxies/GLOBAL`。`store-selected: false` 使 Mihomo 组内手动选择在 reload/重启后回到配置顺序首节点，UI 已提示。
- **F procfs/边界**：procfs 回退最多 4 次/秒全扫、查询缓存 5 秒、命中日志 5 秒限频；现代 Android 的 `/proc` 可读性受限，**能力未在真机证实**。跨内核（尤其 Xray 无持久化）FakeIP 记录可能缺失，日志限频，不静默改错出站。
- **G IPv6 自动**：关闭/自动/开启三档日志明确；自动模式按当前网络是否有全局 IPv6 解析为 enabled/disabled，configured/effective 固化到 active meta，服务按 effective 构建配置与 TUN；切换 IPv6 模式/网络导致 TUN 指纹变化时明确拒绝并提示**断开重连**（UI 文案已同步）。
- 版本 `1.0.8`；同签名、versionCode 递增，**1.0.8 覆盖安装未真机验证**（1.0.6/1.0.7 同样未验证覆盖安装）。

## 安装

- 要求：Android 8.0+（API 26），arm64-v8a / armeabi-v7a / x86 / x86_64 四套 ABI 分包。
- 从 [Releases](https://github.com/seventhrainyday/YUY-Box/releases) 或 [Actions](https://github.com/seventhrainyday/YUY-Box/actions/workflows/android.yml) 的 Artifacts 下载与设备架构对应的 APK 安装。
- 首次连接 VPN 会弹出系统「VPN 连接请求」，需允许。

## 使用说明

1. **添加节点**：节点页右上角「更多」→「导入 / 添加节点」 → 从剪贴板 / 文件 / 扫码 / 手动添加，或添加订阅。链接、Clash YAML、sing-box JSON、base64 会自动识别；解析失败会按行号提示，不会静默丢节点。
2. **选择节点**：点击节点卡片设为当前节点。分组可选择「选择组」「自动测速组」并作为出站。
3. **选择模式**：主页或「路由与分应用」里选 全局 / 规则 / 直连。**全局模式自定义规则不生效**（界面有明确提示），直连模式全部直出。
4. **连接**：底部圆形按钮。连接状态、实时速率、会话流量显示在底栏；失败会给出可读原因，校验失败时旧连接保持不动。
5. **配置和测试路由规则**时，在「规则」打开「分流分类与模板」，从 16 个模板或 24 个分类开始，预览顺序和出站后确认。可撤销本次应用。另一个入口「分流规则测试」可按应用、域名或 IP 模拟三核匹配，也可粘贴最多 100 个不同目标。离线模拟按 TCP 443 和 TLS 计算。规则模式连接后，自检通过独立认证的回环通道拨测固定样本。可以保持本地 SOCKS/HTTP 关闭。旧连接缺少通道时请断开并重连。
   规则按顺序匹配，可指定任意节点/分组/direct/block/DNS 劫持。规则引用的出站不存在会在生成配置阶段直接拦截报错。
6. **按应用**：
   - 「路由与分应用」下方 **VPN 分应用**：只决定哪些 App 进入 VPN（白名单/黑名单）。
   - 同一页的 **PACKAGE / UID 规则**：决定已进入隧道的流量走哪个出站。
7. **DNS**：远程/直连服务器、协议（DoH/DoT/DoQ/UDP/TCP）、FakeIP、缓存、策略、规则都可配置；在路由中使用 `dns` 出站即劫持 DNS。
8. **测速**：单节点点 TCP / URL 测速；节点页「多选」可批量测速。URL 测速通过运行中的内核完成，需要先连接。
9. **诊断**：日志页可暂停、清空、导出（自动脱敏）；连接页可看每条连接的进程归属、命中规则与出站；「我的 → 关于」可看内核版本，「我的 → 日志与诊断」可看配置预览（脱敏）。
10. **切换内核**：「我的 → 连接与节点 → 服务模式与内核」选择全局默认内核（sing-box / Mihomo / Xray），或在节点编辑页为单节点指定内核覆盖；选中链式组时使用末跳节点的覆盖值（否则用全局默认）。运行中切换内核会重建会话/隧道，失败按快照回滚。
11. **链式代理**：抽屉进入「链式构建」，新建 CHAIN 组，按顺序添加节点跳（首跳→…→末跳，末跳为出口），可长按拖拽重排、设为当前、整链/逐跳测速；规则出站可选 `group:<链组>`。
12. **内核差异**：Xray 支持 XHTTP / VLESS Encryption / REALITY 后量子参数但无 TUIC/AnyTLS/Naive/SSH/Hysteria1、无原生 selector/连接列表；Mihomo 支持 Clash YAML 导入与 dialer-proxy 链式但无 AnyTLS/Naive/XHTTP/ECH。不支持的组合会在连接前明确报错。

## 构建

### 环境要求

| 工具 | 版本 |
|---|---|
| JDK（Gradle） | 21 |
| JDK（内核脚本；gomobile / jni.h） | 17 |
| Android SDK | `platforms;android-37.0`、`platforms;android-37.1`、`platforms;android-24`、`build-tools;37.0.0`、`platform-tools` |
| Android NDK | `28.0.13004108` |
| Go | sing-box/Mihomo ≥ 1.26（本项目用 1.26.12）；Xray 脚本要求 Go 1.27（`GOTOOLCHAIN=auto` 自动拉取） |
| gomobile / gobind | `github.com/sagernet/gomobile@v0.1.13`（仅 sing-box libbox 使用；Mihomo/Xray 走自建 JNI c-shared） |

### 1. 构建内核 `libbox.aar`（必需，不入库）

`app/libs/libbox.aar` 不提交进 Git，需要从官方 sing-box 源码生成：

```bash
# 按 scripts/build-libbox.sh 的说明准备 Go / Android SDK / NDK / gomobile 后：
GOOS=linux go install github.com/sagernet/gomobile/cmd/gomobile@v0.1.13
GOOS=linux go install github.com/sagernet/gomobile/cmd/gobind@v0.1.13
scripts/build-libbox.sh
# 产物：app/libs/libbox.aar（默认构建 android/arm64,android/arm,android/amd64）
```

脚本等价于官方 `build_libbox` 流程：克隆 `SagerNet/sing-box v1.14.12`，用 `gomobile bind` 生成带 `with_gvisor,with_quic,with_wireguard,with_utls,with_naive_outbound,with_clash_api,...` 标签的 AAR。arm64 Linux 宿主机上 NDK 只提供 x86_64 宿主工具链，本项目构建时使用了「宿主原生 clang-19 + NDK sysroot」的 `prebuilt/linux-aarch64` 包装目录与打过最小补丁的 gomobile；x86_64 宿主机（如 GitHub Runner）无需补丁，直接使用官方流程即可（CI 已验证）。

### 2. 构建 Mihomo `libmihomo.aar` 与 Xray `libxray.aar`（必需，不入库）

三个内核 AAR 都由仓库内脚本从**钉版源码**自建，仓库不提交二进制，也**不使用来源不明的预编译包**（`scripts/build-mihomo.sh` 会拒绝 `mihomo-jni/` 中混入 `.so/.a/.o`；`scripts/build-xray.sh` 同理从 `XTLS/Xray-core` 源码编译）。

为什么 Mihomo/Xray 不用 gomobile Java 绑定：`libbox.aar`（sing-box）已经打包了 `go/Seq` 等 Go runtime Java 类；再引入 gomobile 生成的 Java 绑定会与 `libbox.aar` 重复类冲突。因此 Mihomo/Xray 采用**自建 JNI c-shared AAR**（`-buildmode=c-shared`，只含 `jni/<abi>/lib*.so` 与最小 `AndroidManifest.xml`、空 `classes.jar`），Kotlin 侧通过 `MihomoNative`/`XrayNative` 的 JNI 入口调用，从而与 sing-box 的 gomobile 产物共存。

```bash
# Mihomo v1.19.36（钉版 commit d3dadabf36a8bc9b957f3b023e2b41d47cc17cd0）：
#   scripts/build-mihomo.sh + mihomo-jni/（Go c-shared，NDK clang 交叉编译四 ABI）
bash scripts/build-mihomo.sh
# 产物：app/libs/libmihomo.aar（jni/arm64-v8a、jni/armeabi-v7a、jni/x86、jni/x86_64 的 libmihomo.so）

# Xray-core v26.12.22：
#   scripts/build-xray.sh + xray-jni/（Go module，Go 1.27 GOTOOLCHAIN=auto，-buildmode=c-shared）
bash scripts/build-xray.sh
# 产物：app/libs/libxray.aar（jni/<abi>/libxray.so；原生 TUN 由 Xray tun inbound 读取 xray.tun.fd）

# 断言：版本一致 + 三个 AAR 都含四 ABI 的 .so（CI 与本地共用）
bash scripts/assert-kernel-versions.sh
bash scripts/assert-kernel-aars.sh
```

依赖：Go（sing-box gomobile 需 1.26；Mihomo ≥1.20；Xray 需 Go 1.27，脚本自动用 `GOTOOLCHAIN=auto` 拉取）、Android SDK/NDK 28（`ANDROID_NDK_HOME` 或探测 SDK 下 `ndk/28*`）、JDK 17 的 `jni.h`（`JAVA17_HOME`/`JAVA_HOME` 或 NDK sysroot）。脚本支持 `TARGETS` 只构建单 ABI（如容器内 `TARGETS=arm64-v8a`），CI 构建四 ABI。

### 3. 构建 APK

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

### 4. 测试

```bash
./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest
```

三内核 golden 测试（生成器/链式合并后已不再 skipped；仅人工复核 diff 后才更新 golden）：

```bash
./gradlew :core-config:test --tests '*EngineGoldenTest*' --tests '*EngineSelectionTest*'
# 生成/更新 golden（当前已生成 5 个新 golden）：
YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
# 导出示例配置供官方二进制解析校验（不是真机验收）：
YUYBOX_DUMP_KERNEL_CONFIGS=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'
```

官方二进制配置解析校验（可选，需自行下载钉版二进制到 `/tmp`，缺失时明确 SKIP 且退出码非 0，不伪造通过）：

```bash
SINGBOX_BIN=/tmp/sing-box-1.14.12/sing-box \
MIHOMO_BIN=/tmp/mihomo-v1.19.36/mihomo \
XRAY_BIN=/tmp/xray-v26.12.22/xray \
  scripts/validate-kernel-configs.sh --golden --report evidence/<run-id>/kernel-config-validate.txt
```

## GitHub Actions 云端构建

工作流：[`.github/workflows/android.yml`](.github/workflows/android.yml)

- 触发：push 到 `main` / `fix/*` / PR / 手动 `workflow_dispatch`；推送 `v*` 标签时自动创建 GitHub Release 并附上 APK。
- 1.0.15 起 CI 结构：`redaction` job（脱敏扫描，全分支运行）→ `build`（`needs: redaction`）；`fix/*` push 跑单元测试 + lint，发布/签名步骤仅在 main / tag / PR / dispatch 触发。
- 每次流程：安装 Android SDK/NDK 28 + Go 1.27.5 + gomobile → `scripts/assert-kernel-versions.sh` 断言三内核脚本/版本一致 → **分别缓存并构建**三内核 AAR：`libbox.aar`（sing-box 1.14.12，`scripts/build-libbox.sh`）、`libmihomo.aar`（Mihomo v1.19.36，`scripts/build-mihomo.sh`，cache key 含脚本与 `mihomo-jni/**` hash）、`libxray.aar`（Xray v26.12.22，`scripts/build-xray.sh`，cache key 含脚本与 `xray-jni/**` hash）；任一构建失败 job 直接失败，不 continue-on-error → `scripts/assert-kernel-aars.sh` 断言三个 AAR 都含 arm64-v8a/armeabi-v7a/x86/x86_64 的 `.so` → 跑全部单元测试 → lint → 构建 APK（按 ABI 分包）→ 断言 tag 版本与 BuildConfig 三内核版本 → `scripts/verify-apk-abis.sh` 验签、断言每 ABI APK 只含对应 ABI 的三内核 so 并输出 `apk-sizes.txt` → 上传 Artifacts。
- 已配置仓库 Secrets（`YUYBOX_KEYSTORE_BASE64`、`YUYBOX_KEYSTORE_PASSWORD`、`YUYBOX_KEY_ALIAS`、`YUYBOX_KEY_PASSWORD`）时产出**签名 Release APK**；未配置时只产出 debug APK。
- 注意：libbox 编译约 8–10 分钟；三个内核均固定使用 NDK `28.0.13004108`（`libcronet.a` 需要 NDK 28）。Mihomo/Xray 自建 JNI AAR 编译时间以 CI 为准。

## 项目结构

```
YUY-Box/
├── app/                     Android 应用（Compose UI、Service、Room、Engine 抽象与三内核集成）
│   ├── libs/                本地 libbox.aar / libmihomo.aar / libxray.aar（不入库，脚本自建）
│   └── src/main/java/com/yuybox/app/
│       ├── data/            Room、DataStore 设置、加密存储（SecretCipher）
│       ├── engine/          Engine 接口/EngineHost/EngineRegistry；singbox/（libbox）、mihomo/（JNI+Clash API）、xray/（JNI+stats）
│       ├── service/         YuyVpnService（VpnService + EngineHost）、连接编排、会话切换/回滚、状态
│       ├── sub/             订阅更新、规则集下载、WorkManager Worker
│       ├── system/          磁贴、小部件、开机自启、无界面开关
│       ├── test/            TCP 测速、出口 IP 检测
│       ├── security/        应用锁 PIN（PBKDF2）
│       ├── ui/              主题、组件、各功能页面、MainViewModel
│       └── util/            更新检查
├── core-model/              共享数据模型（ProxyProfile、ProxyGroup、RouteRule、AppSettings…）
├── core-link/               链接/订阅解析与生成
├── core-config/             三内核配置生成（sing-box JSON / Mihomo YAML / Xray JSON）、矩阵校验、脱敏
├── mihomo-jni/              Mihomo 自建 JNI c-shared 封装（Go 源码）
├── xray-jni/                Xray 自建 JNI c-shared 封装（Go 源码 + JNI C shim）
├── core-backup/             备份加密、差异预览、WebDAV 客户端
├── scripts/                 build-libbox.sh、build-mihomo.sh、build-xray.sh、assert-kernel-versions.sh、assert-kernel-aars.sh、verify-apk-abis.sh、build-release.sh、validate-kernel-configs.sh、acceptance/
├── evidence/                验收证据目录约定（模板，不预置伪造证据）
├── ARCHITECTURE.md          模块划分、数据流、配置生成管线、接口契约
├── FEATURE_MATRIX.md        功能矩阵 + 三内核能力矩阵（含状态与证据）
├── ACCEPTANCE.md            三内核/链式验收矩阵与证据要求（真机项当前全部未实测）
├── THIRD_PARTY_NOTICES.md   第三方声明
└── LICENSE                  GPL-3.0-or-later
```

## 架构与设计

### 配置生成管线（三内核）

```
链接/订阅/二维码/文件/深链接
        │ core-link（逐行解析，带行号错误）
        ▼
ProxyProfile / ProxyGroup / RouteRule / Subscription
        │ Room（payload 加密）+ DataStore（AppSettings JSON）
        ▼
Repository（StateFlow，后台线程）
        ├── UI（LazyColumn 稳定 key、后台防抖搜索、链式构建器）
        └── EngineSelection.resolve（节点覆盖 > 链末跳覆盖 > 全局默认内核）
                 ▼
     EngineConfigs.generate(request, engine)（core-config，后台线程）
        ├── EngineCapabilities.validate（矩阵：协议/传输/规则/组/链式/DNS；error 阻断）
        ├── SingBoxConfigGenerator → JSON
        ├── MihomoConfigGenerator → YAML
        └── XrayConfigGenerator → JSON
                 │ 生成期校验：唯一 tag、引用存在、链式展开/环/重复/缺失、规则值、端口、MTU…
                 ▼
     对应内核工厂 validateConfig（sing-box 用 libbox.checkConfig；Mihomo/Xray 当前为轻量结构校验，完整语义由内核启动/官方二进制保证）
                 ▼
     Engine.start(session, EngineHost) → YuyVpnService（VpnService/EngineHost）
        ├── SingBoxEngine：libbox CommandServer/CommandClient（状态/流量/日志/连接/延迟）
        ├── MihomoEngine：JNI 启动 + 127.0.0.1 随机端口/随机 secret Clash API 四路遥测
        └── XrayEngine：JNI 启动 + 原生 TUN fd（xray.tun.fd）+ stats 轮询；无连接列表/selectOutbound/urlTest 明确抛错
                 ▼
     ServiceState（engine/engineVersion/profileTags/groupTags/chainHopTags/traffic/logs/connections…）
```

关键设计：

- 出站 tag 为 `p_<节点id>`、分组 tag 为 `g_<分组id>`，全局唯一；规则引用不存在的出站（`MISSING_OUTBOUND`）、FOLDER 分组当出站（`GROUP_NOT_OUTBOUND`）、detour 环（`DETOUR_CYCLE`）在生成阶段报错，附带字段路径。
- **已知坑落实**：TUN 固定使用 `172.19.0.1/30` 与 `fdfe:dcba:9876::1/126`，`openTun` 原样加入 `VpnService.Builder`；Android 默认网络在 VPN 运行期间是 VPN 自身，`YuyVpnService` 会跳过 `TRANSPORT_VPN` 网络、只把 Wi-Fi/蜂窝/以太网底层接口交给内核，避免出站回环。
- **reload 与断线重连**：`CommandClient.disconnected()` **只重连 CommandClient**，不调用 `startOrReloadService`；主动 `disconnect()` 前设置标志位忽略其回调，避免「disconnected → 重连 → reload → disconnected」自激循环。服务 reload 只来自 `ACTION_RELOAD` 与 `serviceReload()`。reload 失败会恢复旧配置。
- **三内核引擎抽象**：UI 不感知内核；`Engine` 统一 `start/reload/stop/selectOutbound/urlTest/closeConnection(s)/clearLogs` 与 `EngineEvent` 流；`EngineHost` 提供 TUN/网络/进程查找；`EngineRegistry` 隔离单内核初始化失败。运行中切内核重建会话，同内核 reload 优先热重载保留 TUN；切内核/reload 失败通过 `SessionRollbackSnapshot` 回滚内存与磁盘 active meta/config，损坏/缺失 active meta 明确报错拒绝静默回退。
- **链式代理**：`GroupType.CHAIN` + `ProxyGroup.members` 有序跳（节点或组 id）；生成时展开为显式出站链（合成 tag `c_<group>_<index>`，末跳为 final/规则目标；sing-box `detour`、Mihomo `dialer-proxy`、Xray `streamSettings.sockopt.dialerProxy`）；缺失/重复/成环/自引用/禁用/节点 detour 冲突/非法组跳在生成期报错，不回退直连。
- **内核差异与校验**：`EngineCapabilities` 按钉版上游源码给出支持/部分/不支持矩阵，生成器先校验；例如 Xray 不支持 invert/TUIC/AnyTLS，Mihomo 不支持 PROTOCOL 规则/XHTTP/ECH/AnyTLS，sing-box 不支持 XHTTP/VLESS Encryption/REALITY 后量子参数；任何不支持组合明确报错。
- 规则集：sing-box 只引用 `files/rulesets/*.srs` 本地缓存；缺失时生成期报错；下载先写 `.tmp` 再原子替换，失败保留旧缓存。Mihomo 使用 `GEOSITE/GEOIP` 内置数据规则（不读 `.srs`），Xray 使用 geodata；`.srs` 规则集在 Mihomo/Xray 由矩阵明确报错。
- 日志：服务生命周期事件（start/reload 来源、tun 注册、disconnected 消息等）与内核日志都进入 `ServiceState` 的 2000 行环形缓冲；导出时自动脱敏并移除 ANSI 颜色码。
- 脱敏：配置预览把 `password/uuid/private_key/pre_shared_key/auth/auth_str/token/secret/plugin_opts` 与敏感请求头替换为 `***`；文本脱敏覆盖 UUID、各类分享/订阅链接、`key=value` 凭据、Bearer 令牌、长 base64 串。

### sing-box 1.14.12 适配要点

- `dns` 使用新格式（`servers[].type = udp|tcp|tls|quic|https|fakeip`），已无顶层 `fakeip` 与旧格式服务器。
- TUN 入站的 legacy `sniff` 字段在 1.13 移除，嗅探改为路由首条 `{"action":"sniff"}`。
- DNS 出站 `type: dns` 已移除，规则引用 `dns` 时生成 `{"action":"hijack-dns"}`。
- ECH `config` 必须是 PEM 行数组（裸 base64 自动包装成 `ECH CONFIGS` PEM）。
- Hysteria/Hysteria2 端口跳跃写成 `start:end` 数组；WireGuard 为 endpoint（支持 `detour`）。
- 历史 sing-box golden 配置曾用真实 `sing-box 1.14.11 check` 校验通过（`core-config/src/test/resources/golden/`）；**三内核改造新增的 Mihomo/Xray/singbox 链式 golden 当前只有 `EngineGoldenTest`/单测证据，尚未在本环境运行官方二进制解析校验**（脚本见上，未跑不写成通过）。

## 测试与验证

### 单元测试（以 CI 为准）

测试命令：

```bash
./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest
```

| 模块 | 数量（1.0.16 最终 HEAD `2f29fb4` 干净 clone） | 覆盖 |
|---|---:|---|
| core-link | 105 | 逐协议链接解析/生成、Clash YAML/sing-box JSON/SIP008/base64 订阅、subscription-userinfo、链式订阅回填/重映射、订阅解析/迁移等 |
| core-config | 321（含 1 个门控 skip） | sing-box/Mihomo/Xray 三内核配置生成与矩阵校验（`EngineCapabilitiesTest`）、`EngineGoldenTest`/`EngineSelectionTest`、旧 sing-box golden、错误码/GLOBAL/DIRECT/DNS/FakeIP/按应用/ECH/脱敏/性能、1.0.16 规则顺序/校验器/生成器/DNS/FakeIP 回归、J/K 与 M–Q 追加审计回归等 |
| core-backup | 50 | AES-GCM 信封加密/篡改/错口令、备份编解码、恢复差异、WebDAV（本地 HTTP 测试服务器） |
| app | 816 | 更新检查、清单安全、订阅 ID/恢复策略、日志 id/pinned、三内核 Engine 抽象/工厂/遥测/切换/回滚、链式 UI 逻辑、内核版本契约、1.0.16 会话门控/健康通知/规则编辑/按应用/状态机、守卫停止确认/user-stop、降级弹窗、订阅 detour 迁移、M–Q 与 R/S/T/U/V/W/Y 轮追加审计回归等 |
| **合计** | **1292** | 最终 HEAD 干净 clone（commit `2f29fb4`）`--no-build-cache --rerun-tasks`（`--max-workers=1`）：core-link 105 / core-config 321（含 1 个门控 skip）/ core-backup 50 / app 816；0 failures / 0 errors / 1 skipped；`:app:lintDebug` 通过；`BUILD SUCCESSFUL in 15m 23s`（105 tasks）；原始日志 `evidence/2026-12-29/clean-clone-test-build-1016.log`、`clean-clone-post-1016.txt`。 |

> 记录来源：`evidence/2026-12-27/build-and-validation.md`（§22 为 2026-12-29 的 1.0.16 验证）；**最终 HEAD `2f29fb4` 的 1292 项单测与日志为准**。不得沿用旧版本计数（1.0.15 830、1.0.14 680、1.0.13 643、1.0.12 611 等，以及已作废的 772、`0522f6f`/1142、`7a73a8c`/1274、旧 1012/`fdb7ae9` 与旧 1068/`8a59c36`）。
> 注意：这些是单测/编译证据，不是真机数据面验收；真机证据见 `ACCEPTANCE.md`（当前全部未实测）。

### 三内核 golden、配置解析与构建证据

- **已生成并提交的三内核 golden**：`core-config/src/test/resources/golden/{singbox/chain-two-hop.json, mihomo/chain-two-hop.yaml, mihomo/clash-import-ruleset.yaml, xray/chain-two-hop.json, xray/xhttp-vless-encryption.json}`；旧 sing-box golden 仍由 `ConfigGeneratorTest` 覆盖，`EngineGoldenTest.goldenSingboxReusesLegacyGolden` 验证 `EngineConfigs` 新旧入口输出逐字节一致。`EngineGoldenTest` 在容器内通过（C/D/A 生成器合并后已无待生成项）。
- **生成器**：`MihomoConfigGenerator`（YAML，链式 `dialer-proxy`、规则映射、DNS/FakeIP/TUN 占位）与 `XrayConfigGenerator`（JSON，XHTTP/VLESS Encryption/REALITY、`sockopt.dialerProxy`、原生 TUN `tun-in`）已合并；`EngineCapabilities` 矩阵校验（最终 HEAD `2f29fb4` 实测 1292 项单测）已合并。
- **官方二进制配置解析校验（`scripts/validate-kernel-configs.sh`）**：脚本已提供（`sing-box check -c` / `mihomo -t -f` / `xray run -test -c`，缺失二进制明确 SKIP 且退出码非 0）。
  **最终 HEAD 干净 clone 已执行**（非真机，`2f29fb4`）：`scripts/validate-kernel-configs.sh --golden` 13 PASS / 1 FAIL；唯一 FAIL 为旧 `sing-box/multi-protocol.json` 缺 cronet 动态库（环境问题）；报告 `evidence/2026-12-29/kernel-config-validate-1.0.16.txt`、原始日志 `evidence/2026-12-29/clean-clone-test-build-1016.log`。**这只能证明配置可被官方二进制解析，不是连通性/真机通过**。
- **AAR 构建（yuybox-dev 容器，三 ABI 全部成功）**：
  - `libbox.aar` 85,780,246 bytes（arm64-v8a / armeabi-v7a / x86_64，原有）；
  - `libmihomo.aar` 41,172,660 bytes，SHA256 `f214f2ed3a16501a5b88e7bfcd9604fd7ce17f29a9645838ea2f8f404e8a07a1`；三个 ABI 的 `libmihomo.so` 分别为 39,999,688 / 37,486,068 / 42,734,152 bytes；
  - `libxray.aar` 37,992,987 bytes，SHA256 `257ec2c9c38d06abf3fc05f1a17474bd2bff9328f0a08785a2101d024b01f20e`；三个 ABI 的 `libxray.so` 分别为 35,873,200 / 34,720,576 / 38,287,376 bytes。
- **APK 构建（yuybox-dev 容器，非真机）**：
  - Debug 分包：arm64-v8a 75,642,908 bytes、armeabi-v7a 76,731,702 bytes、x86_64 80,458,117 bytes；每个 APK 仅含对应 ABI 的 libbox/libmihomo/libxray `.so`；
              - **1.0.16 签名 Release（最终 HEAD `2f29fb4` 干净 clone 构建；验证证据，非 Release 资产）**：arm64-v8a 57,166,441 bytes（SHA256 `a9cf69243e1a8de412c6f10e086873febbd4ca93a4468597e85dc67204b08404`）、armeabi-v7a 57,992,715 bytes（SHA256 `aade86a22446744f70cb30d6f9005232c703a216d5caa89b4f608a4e9443a5cb`）、x86_64 61,144,482 bytes（SHA256 `b59d20d58bb7b21f6a642ce20644f1c0c5cc3e16377efe4992119337d690cf54`）；APK 不含 geodata、含三内核 `.so`（libbox/libmihomo/libxray）；`apksigner verify` v2 Verified，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；versionCode=10016 / versionName=1.0.16；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.16-arm64-v8a-release.apk`；体积说明 `evidence/2026-12-29/apk-size-manifest-1016.txt`。**状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；**APK 尚未在真机安装，覆盖安装 1.0.15→1.0.16 未验证。**
  - **历史 1.0.15 签名 Release（干净 clone 最终 commit 4467f73）**：arm64-v8a 56,937,929 bytes（SHA256 `7fa246fdb499f666c0b25e94cd1245c6b77a79844d6863d6dbefacc0bda2f7ed`）、armeabi-v7a 57,764,203 bytes（`5323c0b699c870857fdb95b28021eacb36a6732ae0459913bf30b722ccbb86ee`）、x86_64 60,915,970 bytes（`f6a2c8c75b84a4b85961fa1b13b02c931cb2dd751b19634e05b31d8d9cca55dc`）；体积清单 `evidence/2026-12-27/apk-size-manifest-1015.txt`；**1.0.15 已合并 main（`f2a62d2`）/ 已打 tag `v1.0.15` / 已发 Release**（CI 正式资产 arm64 56,939,469 `fe4ffb81…` / armv7 57,763,303 `8184a07d…` / x86_64 60,916,226 `4feb33a5…`，与本地构建哈希/大小不同，本地=验证证据、Release=正式发版资产）。
  - **历史 1.0.7 / versionCode 10007** 签名 Release 分包（含随包 geodata）：arm64-v8a 63,348,611 bytes、armeabi-v7a 64,175,281 bytes、x86_64 67,330,704 bytes；`apksigner verify` v2 通过，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；每个 APK 仅含对应 ABI 三内核 `.so`（并含 assets/geodata/geosite.dat + geoip.dat）；历史 arm64 包位于 `/sdcard/Download/DSH-Go/YUY-Box-1.0.7-arm64-v8a-release.apk`。
  - **以上只是构建/打包/签名证据；1.0.16 APK 尚未在真机安装/运行；1.0.6~1.0.16 仅同签名、versionCode 递增，覆盖安装未真机验证。**
- **单元测试/配置解析/构建 ≠ 真机验收**：以上仅证明实现、配置可生成/解析、包可构建，不证明三内核在真机上可连通。
- 完整证据记录：`evidence/2026-12-27/build-and-validation.md`（容器版本、单测、AAR/APK、官方解析、阻塞原因、1.0.8/1.0.9 审计；**§22 为 2026-12-29 的 1.0.16 验证**，原始文件在 `evidence/2026-12-29/`）。

### 真机验证（历史：Xiaomi 24031PN0DC / Android SDK 37，v1.0.1 sing-box）

- 覆盖安装签名 Release APK（v1.0.0 → v1.0.1，数据保留）。
- 直连模式静置 60 秒（v1.0.1，导出日志 21:34:13–21:36:52）：`sing-box started: source=ACTION_START` 仅 1 次、`tun interface registered: tun0`、`tunnel started: tun=tun0`、无 reload、无 tun1；508 条 TUN inbound、799 条进程命中；浏览器打开 example.com 正常。
- 规则模式走「日本大阪」VLESS：浏览器 `ipwho.is` 返回节点出口（公网出口 IP 已脱敏，不复述）；日志 430 条 TUN inbound、691 条进程命中、68 条 `outbound/vless`、362 条 `outbound/direct`。
- 切模式触发 reload：日志 `reload requested: source=ACTION_RELOAD`、`sing-box reload finished: source=ACTION_RELOAD, tunnel=(tun1)`，隧道保持、计时与流量连续。
- FakeIP 开启后日志出现 `route(dns-fakeip)`、`198.18.0.2`、`found fakeip domain: ...`。
- 第三方 App 广播与 detour 失效真机验证未完成（工具/环境限制），仅有清单与配置生成单测覆盖，详见 `PROGRESS.md`。
- **以上均为三内核改造之前的 sing-box 历史证据，不适用于三内核/链式新数据面。**
- **真机数据面状态**：1.0.11 修复 1.0.10 真机反馈的 Mihomo→Xray 自动恢复 8.6 秒超时根因（跳板 SharedPreferences 旧值/日志未初始化/等待过短/abort 竞态），补齐通知折叠两行自定义布局、sing-box/Mihomo FakeIP 快速拒绝、归因/迁移/日志去重与 Xray 日志级别；1.0.11 全部真机项与覆盖安装 1.0.10→1.0.11 均**待用户真机验收**（ACCEPTANCE 3.13），1.0.11 没有真机通过证据，不把单测/golden/构建当成真机通过。

## 发版检查清单

每次发版（打 `v*` 标签）时请同步：
1. 更新 `README.md` 功能/版本说明；
2. 更新 `FEATURE_MATRIX.md` 的完成度与证据；
3. 更新 `PROGRESS.md` 的当前状态与实测记录；
4. 确认 CI 通过（三内核 AAR 构建/缓存 + 断言 + 单测 + lint + 签名 Release + 按 ABI 验签/ABI 断言）；
5. 下载 Release APK 做覆盖安装验证（保留数据）。

## 绕过大陆（bypassCn）三核语义（1.0.7）

| 项目 | sing-box | Mihomo | Xray |
|---|---|---|---|
| 开启后的路由规则 | `geosite-cn`/`geoip-cn` 本地 `.srs` rule_set → `direct` | `GEOSITE,cn,DIRECT` + `GEOIP,cn,DIRECT,no-resolve` | `geosite:cn`/`geoip:cn` → `direct` |
| 规则顺序（1.0.7） | sniff/DNS hijack/FakeIP → 用户规则 → bypassLan → bypassCn → MATCH | bypassLan → GEOSITE,cn → GEOIP,cn → 用户规则 → MATCH | DNS 来源路由/DNS 劫持/FakeIP → bypassLan → bypassCn → 用户规则 → MATCH |
| 国内域名 DNS | 既不泄漏也不强制；由 sing-box DNS 规则/缓存决定（保持既有行为） | `nameserver-policy["geosite:cn"]` 走直连 DNS；FakeIP 时 `fake-ip-filter: [geosite:cn]`（不分配 FakeIP，避免直连域名 DNS 走代理） | 直连 DNS server 的 `domains` 加入 `geosite:cn`（走直连 DNS 解析） |
| 关闭后的行为 | 不生成 bypassCn 规则（其余规则照旧） | 不生成 GEOSITE/geoip bypass 规则 | 不生成 geosite/geoip bypass 规则 |
| 默认出站 | 最后 `MATCH` → 选中出站/组 | 最后 `MATCH` → 选中出站（规则模式）；`GLOBAL` 模式显式 GLOBAL 组首项即选中节点 | 最后 `network: tcp,udp` → 选中出站/balancer |
| geodata / 规则集来源 | `RuleSetUpdater` 下载 `.srs` 到 `files/rulesets`（缺失生成期报错，失败保留旧缓存） | **1.0.15 起不再随 APK 打包**：`geosite.dat`/`geoip.dat` 由首启按需下载 + 12h 更新通道（`GeoDataUpdater`，SHA256/结构校验、原子替换、失败保留旧版；解压到 `files/mihomo/`）；已有旧版解压数据继续可用；无 geo 规则时不强制下载；下载失败 fail-closed 明确提示 | **1.0.15 起不随 APK 打包**同一套 `geosite.dat`/`geoip.dat`（首启下载/12h 更新到 `files/`；`xray.location.asset=filesDir`；离线首启明确提示） |

**geodata 策略（1.0.15 起）**：`app/src/main/assets/geodata/{geosite.dat,geoip.dat}` 仍保留在仓库供 `scripts/fetch-geodata.sh`、`scripts/validate-kernel-configs.sh` 与单测使用，但 `app/build.gradle.kts` 的 `ignoreAssetsPatterns` 使其**不再进入 APK**（APK 体积减少约 7.3MB）。已安装数据由 `GeoDataProvisioner` 每次启动校验 SHA-256（`files/.geodata-version`/`files/.geodata-meta`），缺失/损坏 fail-closed 明确提示；新安装由 `GeoDataUpdater` 首启按需下载（可经代理）、之后 12h 定期更新，失败保留旧版；设置页显示数据日期并可手动更新。`.gitattributes` 将 `*.dat` 标为 binary。升级 Xray 版本时执行 `bash scripts/fetch-geodata.sh` 并递增 `GeoDataProvisioner.VERSION`。

### 1.0.8 DNS / FakeIP / 切内核边界

- **Mihomo DIRECT DNS**：`bypassLan` 的私有网段不包含 `198.18.0.0/15`；直连模式关闭 FakeIP（`FAKEIP_DISABLED_DIRECT`）并使用直连 DNS；`default-nameserver` 必须为纯 IP 的 UDP/TCP 直连 DNS（否则生成期 `DNS_BOOTSTRAP_INVALID`）；代理服务器域名解析固定走直连 DNS，`resolveProxyDomainsVia=REMOTE` 只对普通 DNS 生效并有 `DNS_PROXY_RESOLVE_DIRECT` 提示。
- **Xray FakeIP**：直连模式禁用；FakeIP 启用时强制 sniffing（未开则 `FAKEIP_FORCES_SNIFF` 并自动启用）、`destOverride` 含 `fakedns`、`metadataOnly=false`；`fakeDns` 为 `ipPool/poolSize` 数组；FakeIP 段（`198.18.0.0/15`、`fc00::/18`，IPv6 开时含 `2001:2::/48`）**无条件**路由到 blackhole，记录缺失时丢弃；用户 IP-CIDR 指 FakeIP 段且 DIRECT 会被 `FAKEIP_RANGE_DIRECT` 拦截。Mihomo 仅 rule 模式且 FakeIP 关闭时在 rules 中 REJECT 残留假 IP；global/direct 模式内核忽略 rules，**无规则兜底**（global 下可能交给 GLOBAL/节点，direct 下拨号失败；FakeIP 开启且记录缺失也不保证不发假 IP）。sing-box 在 rule/global 模式且 FakeIP 关闭时把 reject 放在 bypassLan 之前（FakeIP 开启不生成该兜底）。真机尚未验证。
- **切内核窗口**：1.0.8 改变的是任务复用、守卫持续阻断与失败处理（见上），不能据此声称“零直连窗口”。VpnService 接管/替换时序由 Android 决定，切内核仍有短暂断网；1.0.8 守卫 8 秒仅通知继续阻断，由用户重试/手动停止或新引擎替换。

### 1.0.16 边界与限制

- 状态：**验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；这些仅证明代码/配置/打包，**1.0.16 没有真机通过证据**（ACCEPTANCE 3.18 全部待用户真机验收）。
- 生成器取舍：sing-box「只生成被引用出站」未做（与现有测试/golden 兼容性选择保留全部节点）；Mihomo `tun.mtu` 为生成期报错而非夹紧；Mihomo `dns.strategy IPV6_ONLY` 为 ERROR 而非 PARTIAL 警告。
- DNS/FakeIP 限制：Mihomo `tun.dns-hijack` 无法排除 LAN 路由器（显式警告）；Xray `fakeDns` 无持久化（显式警告）；FakeIP 段 REJECT 过渡期无条件启用、未加放行开关；Xray direct 保留 FakeIP 映射按 1.0.10 语义未禁用。
- 订阅/分组：硬引用口径三核统一未做；WG 跳 Xray `dialerProxy` 仅代码拦截+提示，未写入能力矩阵文档。
- 健康/通知：`MihomoEngine.urlTest` API 异常分支无新增单测；健康检查/切换/通知权限替代横幅需真机验收（ACCEPTANCE 3.18 ⑩ / NF-1016）。
- 体积：1.0.16 未改打包策略（仍压缩 .so + APK 不含 geodata），最终 HEAD `2f29fb4` 构建 arm64 57,166,441 bytes（`a9cf6924…`）；**<45MB 目标仍未达**（三内核 `.so` 未压缩合计约 158MB，需重建/裁剪 AAR）。
- 手动停止语义（K1 / 第二轮追加审计）：用户主动停止（断开）/权限撤销后写 user-stop marker，**开机自连与后台自动恢复均失效，必须用户手动点连接**；这是刻意设计（防停止后跨进程被跳板/看门狗/开机广播复活连接），不是缺陷。停止守卫未确认（守卫仍阻断/进程仍存活）时状态明确为 FAILED，不会假报 STOPPED/STARTED。
- J/K 两轮、M/N/O/P/Q 五轮与 R/S/T/U/V/W/Y 轮追加审计：均为代码+单测+golden 证据（最终 HEAD `2f29fb4` 的 1292 项单测与 13/1 官方解析），**不代表真机通过**；守卫停止确认依赖 2s 内服务停止回调（系统冻结 `:guard` 时按设计 FAILED，极端卡顿未真机实测）。
- 真机待验收重点（10 条 + K 轮 8 条 + R/S 轮 8 条 + T/U/V/W 轮 10 条）：见 `docs/1.0.16-audit-notes.md` §4 与 ACCEPTANCE 3.18 / §3.18.2 / §3.18.3 / §3.18.4；`mcp__phone__android_shell` disabled，1.0.15→1.0.16 覆盖安装未验证。

### 1.0.15 边界与限制

- 体积：geodata 移出 APK 后 arm64 56.9MB（原 64.18MB）；**未达 <45MB**，因为三内核未压缩 .so 合计 158MB（libbox 82MB + libmihomo 40MB + libxray 36MB），压缩后也 53MB；要 <45MB 必须重建/裁剪内核 AAR（strip/去符号/拆内核包），本版未做。`useLegacyPackaging=false` 实测 161MB，故默认改回 true（压缩 .so、安装时解压）。
- 首启/离线：新安装 APK 不含 geodata，Mihomo/Xray 首启无数据时会按需下载；离线/下载失败 fail-closed 并提示去设置更新（sing-box 不受影响）；已有 1.0.14 及以前解压数据继续可用。需真机验收首启联网下载/离线提示。
- geodata marker（第三轮）：未知 marker 分类/自愈（`markerKind`/`recoveryFor`/`ensureWith`），已知 marker 损坏仍 fail-closed；无内置资产时在线自愈。需真机验收。
- 节点健康检查：默认开启 60s（息屏×3），连续 3 次失败切同组/订阅最低延迟节点，通知说明原因；切换失败进入冷却、冷却期通知限频 60s；SELECTOR 落盘/回滚失败按真实状态通知（`rollbackUnavailable`/`previousTag`）；健康通知 `postHealthAlert` 失败重试 1 次并 WARN；Xray 只能应用层测当前链路，候选无持久化延迟时可能无候选保持旧连接并通知。
- lanShare/端口探测（第三轮）：Mihomo `LocalListenProbe` 用 `/proc/net/tcp(6)` 通配 LISTEN + 属主 uid/inode 校验；`/proc` 不可读时回退 loopback connect（不误回滚），UDP 仅 trace。
- IPv6 AUTO 跟随仅 AUTO 模式、1.5s 去抖、构建失败旧会话保留；12h geodata 更新与 .srs 节奏一致。
- 检查更新仅提示严格更新的正式版；下载走系统浏览器/下载器，不内置安装。
- 1.0.14→1.0.15 覆盖安装未验证；`mcp__phone__android_shell` disabled。

### 1.0.14 边界与说明

- 归因自检滑动窗口 30s+100KiB+3 采样；direct 在窗口内有增量即恢复两行，旧样本滑出后新窗口可重新降级；诊断日志 60s 限频、WARN 5min 限频；OutboundTraffic 代次 token 三层丢弃旧事件。
- lanShare 同端口旧/新监听重叠时跳过预检（避免撞自身旧监听）；不同端口/新开监听仍真实探测。
- 通知颜色按系统 uiMode 取 values/values-night（系统浅色深字、深色白字），若 App 内主题与系统不一致以系统通知栏为准；布局字号/行距/padding 不变。
- TCP 测速在 VPN 活跃时必须 protect 成功才 connect，失败/异常/无 fd fail-closed；未连接/PROXY_ONLY 直连；批量逐连接 protect。
- 省电：亮屏 1s/息屏 10s（状态变化立即刷新）、Mihomo/Xray 无流量退避到 10s（Xray 无事件推送，新流量最多等一个退避周期）；日志 1s/64KB 批写/FATAL/停止 flush；无 WakeLock。息屏 30 分钟与亮屏 1s 需真机验收。
- 1.0.13→1.0.14 覆盖安装未验证；`mcp__phone__android_shell` disabled。

### 1.0.13 边界与说明

- 通知保留 RemoteViews（BigTextStyle 折叠态无法保证标题+两行速度与显式字号/颜色）；显式 #FFFFFF/#B3FFFFFF 针对深色通知底，浅色系统通知栏对比度待真机确认；折叠三行高度接近系统限制，若被裁剪优先降 lineSpacingExtra/padding，正文不降回 13sp。
- 守卫 watchdog 只重发 ACTION_START 尝试恢复，绝不停止守卫/放行直连；最多 5 次重试后保持阻断+通知；跳板 marker 仅 onResume 后写，未 resume 时旧进程不应自杀。
- reload 预检只对不重合的新监听检查；同端口切换 lanShare 时可能被旧监听自身占用误判（旧配置继续运行），本次未做排除自身旧监听（限制）；Mihomo Go 真实 bind 探测 + 启动后 listener registry/TCP 校验失败明确上抛。
- 规则模式归因自检 30s+3 次采样、direct 恒 0 时降级一行并 WARN（5 分钟限频）；global/direct 模式不降级；direct 一有数据恢复两行。
- 日志 ANSI 剥离覆盖落盘/入库/导出/解析前；Xray 出站失败提升 WARN；普通 Info/Debug 保持。
- 1.0.12→1.0.13 覆盖安装未验证；`mcp__phone__android_shell` disabled。

### 1.0.12 边界与说明

- 自动恢复：每次切核 generation 令牌 + 跳板 `NEW_TASK` 新实例 + `onResume` 后才发 `ACTION_START`；ack 预算 500ms（50ms×10），服务收到 ACTION_START 即 ack 并立即拉 MainActivity；失败/starting/started 时 UI 不重复 connect。6 次连切三核 ≤2 秒与日志无 attempt=50 需真机验收。
- Mihomo 停机释放所有监听（controller + HTTP/Socks/Redir/TProxy/Mixed/ShadowSocks/VMess/TUIC/inbound/tunnel/DNS），`waitTCPClosed` 失败明确报错；默认本地端口保留 2080，新增启动前占用预检（127.0.0.1 与 0.0.0.0）明确失败提示；未做 2081 迁移。三核启停后立即 bind 2080 需真机验收。
- 通知对比度：总量 `textColorPrimary` 13sp；meta/Chronometer/节点 `yuy_notification_secondary`（浅色 `#B3000000` / 深色 `#B3FFFFFF`）13sp；四组合截图（锁屏/下拉 × 浅色/深色）待真机验收。折叠恒两行依赖已知模式零值基线（GLOBAL/RULE direct 已知、DIRECT proxy 已知；finalTag 无效时不冒充）；首次拆分速率为 0，下一次刷新输出；仅一侧有流量时另一侧显示 0。
- 重建 libmihomo.aar 来源为仓库 mihomo-jni（v1.19.0 钉版源码）；mihomo-jni Go 侧新增 5 个监听/端口测试已在开发容器（安装 gcc 后 `CGO_ENABLED=1 go test -tags with_gvisor,cmfa`）通过（ok yuybox/mihomo-jni 0.361s）；Gradle 全量单测已含 Java 侧端口预检/MihomoEngine stop 错误上报测试。
- 真机覆盖安装 1.0.11→1.0.12 未验证；`mcp__phone__android_shell` disabled。

### 1.0.11 边界与说明

- 自动恢复改为磁盘 `restore-request` 文件读取恢复参数（跳板长期存活不再缓存旧 SharedPreferences），跳板进程初始化日志，等待服务 ack 即拉 UI（最多 5 秒兜底），旧进程等 marker 4 秒；6 次连续切三核不手动/10 秒内恢复与日志 `auto-restore→started` 仍需真机验收。
- 通知使用 DecoratedCustomViewStyle + RemoteViews；折叠两行/展开总量+meta+Chronometer+按钮（断开/切换模式/重试）；折叠高度/按钮可点/锁屏 publicVersion 脱敏需真机验收。
- FakeIP 快速拒绝：sing-box 无条件 reject 规则（fakeip store 有映射先还原域名，不误伤；无映射/关闭快速拒绝）；Mihomo 三模式改 mode:rule（direct=假 IP REJECT+MATCH,DIRECT；global=假 IP REJECT+MATCH,GLOBAL；显式 GLOBAL 组保留、应用按 MATCH,GLOBAL 继续 PUT 选中出站）；Xray 无条件 blackhole。**不宣称“三核都有应用层持久映射”**：Xray-core fakeDns 无原生持久化字段。
- 通知归因：只有代理/直连双方数据+总流量可用才显示拆分，任何一方缺失只显示总速度；reload/重启后总量以总流量为上限钳制，保证 proxy+direct≤total。
- 节点流量订阅 id 迁移按 `replaceSubscriptionProfiles` 的 idMap 合并/清理；恢复旧会话路径无 TUN 走 FAILED+通知；Mihomo `/connections` 快照丢最终增量限制仍在。
- 日志去重仅针对可解析连接 ID 的重复行（Xray access 无连接 ID 行不强行去重），容量 512；Xray 级别按日志头映射，无头回退 access INFO/error WARN。
- `mcp__phone__android_shell` disabled，1.0.10→1.0.11 覆盖安装未验证。

### 1.0.10 边界与限制

- 直连模式保留 FakeIP 映射/缓存（1.0.10 起，覆盖 1.0.8/1.0.9 的“直连关闭 FakeIP”策略）；sing-box/Mihomo 以 cache/store-fake-ip 持久化；Xray-core fakeDns 无原生持久化字段，重载后映射表会重建，旧假 IP 连接依赖 sniffing（TLS/HTTP/QUIC）还原域名，无法嗅探的由 blackhole 规则快速拒绝。无映射假 IP 不保证所有引擎都能在应用层区分映射是否存在，Xray/Mihomo/sing-box 的快速拒绝路径偶有差异，需真机验证。
- 通知拆分数据来自引擎 OutboundTraffic（按 direct vs 其它出站增量）；若某引擎/场景拿不到拆分（遥测不可用、尚无出站事件）则只显示总速度/总量，不冒充代理速度。
- 节点流量累计：sing-box/Mihomo 链式每跳按连接 chain 累计；Mihomo `/connections` 是快照，连接在两次 poll 间关闭可能丢最后一次增量（仅正增量、不重复计）；Xray 用 stats outbound（需 stats 配置，否则该节点显示「—」或无法归因）；删除节点会 prune，改名/订阅更新保留；Mihomo/Xray 无永久节点流量统计来源时显示「—」，不用会话总流量冒充。
- 通知栏切模式失败会回滚 routeMode/bypassCn（仅通知栏切模式来源）；引擎启动/重载成功但无 TUN 置 FAILED+通知并保持守卫阻断（不再误报已连接）；失败通知锁屏脱敏；monochrome 图标限制在 66dp 安全圆内。
- 真机覆盖安装 1.0.9→1.0.10 未验证；`mcp__phone__android_shell` disabled，无法自动安装。

### 1.0.9 边界与新功能限制

- 自动恢复依赖 `:restart` 跳板作为可见 Activity 在前台启动 `YuyVpnService` 前台服务；若系统/厂商额外限制后台启动，跳板会保留守卫阻断、通知可重试，主窗口拉起失败不影响已启动的服务；6 次连续切内核、单卡片、10 秒内恢复仍需用户真机验收。
- 详细通知的连接时长由系统 chronometer 走秒；速度/总量仍约 1 秒刷新（conflate）；切换模式会触发 reload（连接时长可能随新会话重置）；Xray 切换模式走同一 reload，失败原因显示在展开行，不静默假成功。
- 新图标：adaptive foreground 以 80/108dp 居中缩放，脸/盒子避开圆形等遮罩安全区；背景为取样蓝紫渐变；monochrome 为剪影（人物+耳机+盒子+Y）；旧版 mipmap 由原图生成。真机各桌面遮罩、主题图标、最近任务、设置应用列表和通知小图标待验收。
- Xray URL 测速：已连接仅支持当前链路（链式=整链端到端），需本地混合入站（默认开启）；未连接/非当前节点/本地混合关闭明确报「URL 测速失败：…」，不报假延迟；Xray 不支持逐跳 URL 测速；sing-box/Mihomo 仍走内核测速。
- 真机覆盖安装 1.0.8→1.0.9 未验证；`mcp__phone__android_shell` 在本环境返回 disabled，无法自动安装。

## 已知限制

- **XHTTP / SplitHTTP 传输**：Xray v26.12.22 支持（配置生成+golden `xray/xhttp-vless-encryption.json`）；**sing-box 1.14.12 不支持，Mihomo v1.19.36 尚未接入**。sing-box 链接解析会保留节点并标注 `unsupportedReason`，生成配置时明确报错（不会伪装成其他传输）；Mihomo 由矩阵校验报错。
- **tsubasa endpoint**：仅预留类型，尚未从私有分支移植；解析后标记不支持。
- **Naive 出站 / AnyTLS**：应用当前只为 sing-box 接入，Mihomo v1.19.36 与 Xray v26.12.22 未接入这些出站（矩阵/生成期明确报错）。
- **规则集**：sing-box 依赖 SagerNet 规则集仓库在线下载 `.srs`，无网络时仅使用本地缓存；**Mihomo 使用 geosite.dat/geoip.dat（1.0.15 起不再随 APK 打包，首启下载/12h 更新，见上；不读取 `.srs`，`.srs` 规则集由矩阵报错）**；Xray 使用同一套 geodata（`geosite:`/`geoip:`），同样不读取 `.srs`。
- **出口 IP 实测**：本机无法在没有节点凭据的情况下验证「出口 IP = 节点 IP」；应用内提供「出口 IP 与地区」检测按钮（`https://ipwho.is/`）。
- **按应用规则命中** 在 VPN 规则模式中，三核对进入 TUN 的 TCP/UDP 流量按用户规则选择出站。API 29+ 使用活动 VPN 的系统查询，API 26–28 需要可读的 /proc/net。共享 UID 必须明确选 UID 规则，未知归属阻断。详情与真机步骤见 [1.0.18 验收表](docs/1.0.18-validation.md)。
- **通知栏 PendingIntent 在 Android 12+**：S+ 上 `PendingIntent` 可变性已按 `IMMUTABLE` 处理，部分系统可能不显示快捷断开。
- **WebDAV** 仅实现了基本 GET/PUT/PROPFIND/MKCOL；未实现断点续传与冲突合并。
- **应用锁** 为 PIN（PBKDF2）而非生物识别。
- **按内核能力差异**：Xray 无原生 selector（生成时固定为当前选中成员）、URLTest 用 balancer+observatory 近似、无连接列表/连接级出站信息（stats 只有流量计数）、不支持 invert/TUIC/AnyTLS/Naive/SSH/Hysteria1；Mihomo 无 PROTOCOL 规则、无 XHTTP/ECH/AnyTLS/Naive、`.srs` 规则集；sing-box 无 XHTTP/VLESS Encryption/REALITY 后量子。完整差异见 [FEATURE_MATRIX.md](FEATURE_MATRIX.md) 三内核能力矩阵与 `core-config/src/test/resources/engine-capability-matrix.md`。
- **三内核真实数据面未验证**：Mihomo/Xray 引擎与配置生成、链式展开、会话切换/回滚目前只有容器内单测/配置解析/golden 证据；**真机上的 TUN/出口 IP/TCP/UDP/DNS、Xray 原生 TUN 的 UDP、Mihomo Clash API 遥测、切换内核流量连续性均未实测**。
- **Xray/Mihomo 构建状态**：三 ABI 的 `libmihomo.aar`/`libxray.aar` 已历史构建成功（体积/SHA-256 见上）；仓库不存 AAR；**1.0.9 签名 Release 三 ABI APK 已在干净 clone 构建/验签并复制手机；真机待验收。**
- 原生库 `libbox.aar` / `libmihomo.aar` / `libxray.aar` 需在构建前由脚本从钉版源码生成（CI 分别缓存并重新编译），仓库不存二进制，不接受来源不明的预编译包。
- **Xray 原生 TUN 已取代 tun2socks**：Xray 通过原生 `tun` inbound + `xray.tun.fd` 接线；tun2socks 不再使用。
- **Mihomo/Xray 自身流量**：宿主 `excludeSelf` 在 ALLOWLIST 下仅不把自身加入 allowed（不混用 allowed/disallowed），在 DENYLIST/无 perApp 下显式 addDisallowedApplication，失败即中止 TUN 建立并记录错误；因此应用内自身发起的出口 IP 检测/订阅更新等流量不走 VPN，出口检测显示直连出口。原生 JNI protect(fd) 回调未实现，真机待验证并按需补齐。
- **FakeIP 持久化与跨内核限制（1.0.7/1.0.8）**：sing-box `experimental.cache_file`（`store_fakeip=true`，`files/cache.db`）；Mihomo `profile.store-fake-ip: true`（`files/mihomo/` 缓存）；Xray 的 fakeDns 无持久化字段（原生限制），重启/重载或跨内核切换后旧 fakeip 记录可能缺失（日志 5 秒限频，内核按丢弃/失败处理，不静默改走错误出站）；矩阵如实标注，不静默降级。真机未验证。
- **日志与可观测性（1.0.7）**：`files/logs` 实时落盘/轮转/进程边界/UncaughtExceptionHandler + 三内核时序日志；Xray `log.access/xray-access.log` 与 `xray-error.log` 被 XrayEngine 实时 tail 进应用日志（脱敏），stats 流量计数保留；sing-box CommandClient 生命周期收敛（先启动服务再订阅、重载先 retire、忽略旧/重复断连，仅重连 client 不重载隧道）；`FindConnectionOwner` 增加 procfs fallback；`connection refused`/超时分类带 outbound/target；IPv6 模式启动日志显式打印（关闭=用户设置，AAAA 空答）。
- **Mihomo reload / 切内核防直连（1.0.7/1.0.8，非零窗口）**：Mihomo v1.19.0 cmfa 仍禁用 Clash API 热重载，reload 为 stop→start，但 **VPN 模式保留同一 TUN fd**（stop 只停内核不关 VpnService TUN），间隔期间新连接失败/丢弃而不绕过 TUN 直连；sing-box/Xray reload 本身保留 TUN/热重载。1.0.8 增加 TUN 参数指纹比较：reload 时若 MTU/IPv6/DNS/路由/分应用等改变，明确拒绝并要求断开重连，旧配置继续运行，服务层不再做第二次 reload。切内核由 `:guard` 守卫 VPN 黑洞 TUN 承接，新引擎建立 VPN 后替换守卫；1.0.8 守卫不再 30 秒自动退出，8 秒未接替时仅通知并持续阻断。真机仍需验证出口 IP 不出现本机直连；不能声称零直连窗口。
- **Mihomo GLOBAL / Xray DNS 路由**：GLOBAL 模式启动后显式 `PUT /proxies/GLOBAL {"name": finalTag}` 落地选中节点；Xray remote DNS 通过 `inboundTag=dns-remote/dns-direct` 显式路由到最终出站/直连，防 DNS 泄漏。
- **证书 pin 与链式组跳**：Mihomo/Xray 的 SPKI pin 语义与内核 DER pin 不兼容，矩阵标不支持且生成期报错；Mihomo 生成器链式组跳仅接受节点（矩阵同步标不支持）。
- **内核进程隔离（1.0.6/1.0.7/1.0.8）**：同一进程只加载一个内核原生库（`EngineRegistry` 强制）；切内核采用「保存 active 配置 → 启动独立 `:guard` 进程守卫 VPN（短暂黑洞 TUN，fail-closed）→ 启动独立 `:restart` 跳板 Activity → 结束旧进程 → 新进程只加载目标内核并自动恢复连接 → 新 VPN 替换守卫」的进程重启方案；跳板 `noHistory`（1.0.8 起不再使用独立 taskAffinity/excludeFromRecents）。1.0.8 用 `files/restart-old.lock` 文件锁握手确认旧进程退出（不再 PID 轮询），跳板以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 置顶原任务、`finish()` 而非 `finishAndRemoveTask()`；新主 Activity 以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 复用原任务。是否只保留一张最近任务卡片待真机验证；切内核仍有短暂断网（期间流量被守卫 TUN 丢弃，不直连），之后自动重连；守卫失败或新引擎失败时按 fail-closed 阻断并提示，不会自动放行直连。
- **日志（1.0.6）**：所有服务/内核日志实时落盘 `files/logs/`（每行 flush、按天/大小轮转、保留最近 3 份），每次进程启动写 `PROCESS START` 边界；Java 未捕获异常由 `UncaughtExceptionHandler` 写入完整堆栈；导出日志包含历史进程日志与进程边界。内核 start/stop/reload/switch 及 native 调用前后均有 `[ENGINE]` 时序日志。
- **Mihomo stop/TUN fd（1.0.6/1.0.8 证据）**：`mihomo-jni/main.go` 启动时 `syscall.Dup` TUN fd 交给 sing-tun（原 fd 只由 VpnService 关闭，避免 double-close），stop 幂等（Kotlin AtomicBoolean + JNI running 守卫），停 Clash API 遥测并等待退出后再 native stop；真机复测仍以用户导出日志为准。
- **Xray FakeIP（1.0.6/1.0.8）**：`fakeDns` 改为 Xray 26.9.30 合法格式（`ipPool`/`poolSize` 对象数组，按 queryStrategy 输出 IPv4/IPv6 池）；新增 `golden/xray/fakeip-dns.json` 并纳入官方 `xray run -test`（历史通过）。1.0.8 追加 sniffing 强制、metadataOnly=false（源码证明 metadataOnly 只影响是否读取 payload，不阻止 destOverride 覆盖；选 false 保留 TLS/HTTP 内容嗅探）、直连禁用、fakeIP 段无条件 blackhole 与用户 IP-CIDR DIRECT 拦截（详见 1.0.8 摘要）；真机未验证。Xray 启动失败会分类显示配置解析/FakeDNS/TUN/端口等原因并写入日志。
- **真机 1.0.5 观察（用户反馈）**：sing-box 可正常启动；运行中切 Mihomo 闪退；重开 App 后 Mihomo 可启动但关闭代理闪退；Xray 启动失败（fakeDNS 配置错误）。1.0.6 已针对这些路径修复，真机复测由用户进行，尚不能标记通过。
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

**Q：为什么 `app/libs/` 下的三个内核 AAR 不在仓库里？**
体积大且可由 `scripts/build-libbox.sh`、`scripts/build-mihomo.sh`、`scripts/build-xray.sh` 与 CI 分别从钉版源码复现构建；不使用来源不明的预编译包。

**Q：三内核到底该选哪个？**
默认 sing-box；需要 XHTTP / VLESS Encryption / REALITY 后量子等特性选 Xray，需要 Clash 规则生态/Clash API 遥测选 Mihomo。各内核支持范围不同，不支持的节点/规则/组在连接前会明确报错，详见 [FEATURE_MATRIX.md](FEATURE_MATRIX.md)。

## 安全说明

- 本地凭据（节点 payload、订阅 URL、WebDAV/局域网友口令）使用 **AES-256-GCM** 加密，密钥优先放 Android Keystore；Keystore 不可用时回退到应用私有目录随机密钥（关于页/设置会提示）。
- 应用锁 PIN 使用 PBKDF2-HMAC-SHA256（8 万次迭代 + 随机盐）保存哈希。
- 备份文件可选口令加密（PBKDF2-HMAC-SHA256 12 万次 + AES-256-GCM），口令不写入文件。
- `allowBackup=false`、`dataExtractionRules` 排除全部数据。
- 签名 keystore 不提交进仓库；发布前用 `apksigner verify` 校验，并做覆盖安装验证。
- 三个内核 AAR（libbox/libmihomo/libxray）只从钉版源码自建，均不入库；`scripts/assert-kernel-versions.sh` 断言脚本、BuildConfig 与 core-model 常量版本一致；CI 检查 AAR 四 ABI 与 APK 按 ABI 分包内容，禁止静默使用占位/未知二进制。
- 仓库测试/文档只使用假地址（`example.com`、`198.51.100.x`）与假凭据。

## 许可证与致谢

- 本项目以 **GNU General Public License v3.0 or later** 发布，见 [LICENSE](LICENSE)。
- 集成 / 链接 **sing-box v1.14.12**（GPL-3.0-or-later，SagerNet）。详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 集成 **Mihomo v1.19.36**（GPL-3.0，MetaCubeX）与 **Xray-core v26.12.22**（MPL-2.0，XTLS）；均由 `scripts/build-*.sh` 从钉版源码构建，仓库不存 AAR。详见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
- 界面布局与交互结构**仅参考** NekoBox 的公开信息架构；不包含其代码、图标、素材或商标。
- 依赖：AndroidX / Jetpack Compose / Material 3 / Room / WorkManager / DataStore、OkHttp、kotlinx.serialization、SnakeYAML、ZXing。

---

*本项目仍在持续开发，功能矩阵与实测证据见 [FEATURE_MATRIX.md](FEATURE_MATRIX.md)、[ACCEPTANCE.md](ACCEPTANCE.md) 与 [ARCHITECTURE.md](ARCHITECTURE.md)。*
