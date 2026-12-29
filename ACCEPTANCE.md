# 三内核 + 链式增强验收矩阵（ACCEPTANCE）

> 本文件由 G 线（line-g-tests）维护，定义三内核（sing-box **1.14.11** / Mihomo **v1.19.0** / Xray **v26.9.30**）
> 与链式代理增强的**硬性验收矩阵、逐项步骤/期望/取证要求、状态与证据路径**。
> 主线最终会把结论同步到 `PROGRESS.md` / `FEATURE_MATRIX.md` / `README.md`；本文件是验收口径与证据索引。
>
> **状态规则（硬性）**
> - 所有真机条目初始状态均为 `未实测`。只有**真机实测 + 可复核证据 + 步骤/期望逐条满足**，才允许改为 `通过`。
> - **禁止**把只有代码路径、单元测试、golden 文件、官方二进制配置解析（`sing-box check` / `xray run -test` / `mihomo -t`）、
>   AAR/APK 构建或“理论上支持”的条目写成 `通过`；这些只能作为补充证据，写在“补充验证”列，不能替代真机连通性/界面验收。
> - 缺少真实节点、服务端、设备或权限导致无法实测的，状态写 `未实测` 并登记阻塞原因（第 5 节），不得伪造通过。
> - 失败/部分完成如实写 `失败` / `部分`，不得回退成“通过”或留空。
> - 证据中不得出现真实密码、UUID、私钥、订阅 URL、真实节点地址/域名、WebDAV 凭据、设备唯一标识；用脱敏别名（节点 A、节点 B）。
>
> **状态取值**：`未实测`（默认） / `通过` / `部分` / `失败` / `环境限制`
>
> **当前结论（2026-12-28，1.0.15）**：1.0.15 新增节点健康检查/故障转移、IPv6 AUTO 跟随、应用内检查更新、geodata 12h 更新/APK 去 geodata、节点拖拽排序、订阅失败通知/经代理更新、路由规则应用选择器，以及第三轮 pre-tag 修复（订阅脱敏顺序、geodata marker 分类/自愈、Mihomo LocalListenProbe、failover 冷却/通知重试、TCP 测速 fd 泄漏、归因 span/代次、脱敏脚本+CI）；最终干净 clone（commit `4467f73`）单测 830（0 failures / 0 errors / 1 skipped）、`BUILD SUCCESSFUL in 41m 42s`（105 tasks，含 lint）、签名构建/验签通过、官方解析 13 PASS/1 FAIL、Go 测试 ok 0.235s、evidence 脱敏 OK。**状态：已合并 main（merge commit `f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft；Actions run 52301218166：redaction / build / Attach signed APKs to GitHub Release 全部 success）；**1.0.15 全部真机项与覆盖安装 1.0.14→1.0.15 仍保持 `待用户真机验收`**（3.17）。

> **1.0.17 状态（2026-12-30，热修）**：修复 1.0.16 真机启动 `PatternSyntaxException`（ConfigRedactor ICU 正则）；全仓正则 ICU 审计见 `docs/1.0.17-regex-icu-audit.md`；静态初始化安全降级；新增 Android instrumented 测试并在模拟器实测通过（CI run 52586223748）。干净 clone HEAD `462d4eb`：单测 1294（105/323 含 1 skip/50/816）、lintDebug 通过、BUILD SUCCESSFUL 16m24s（140 tasks）、官方解析 13/1、Go ok 0.159s；签名 APK arm64 57,167,525 `ac5f449f…` / armv7 57,993,795 `96432c54…` / x86_64 61,145,566 `9af1af34…`，versionCode 10017。**真机与 1.0.16→1.0.17 覆盖安装待用户真机验收**。

### 1.0.17 用户真机验收清单（全部 `待用户真机验收`）
| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| CR-1017 | 冷启动不崩 | 安装 1.0.17 后冷启动，Application 正常进入主界面（无 `ExceptionInInitializerError`/`PatternSyntaxException`） | 待用户真机验收 |
| RG-1017 | 脱敏正常 | 配置预览/日志导出/通知中 `authentication: ["user:pass"]`、`password: ...` 等被替换为 `***`，不出现 `DEGRADED_MASK` 整段降级 | 待用户真机验收 |
| UP-1017 | 覆盖安装 | 1.0.16→1.0.17 同签名覆盖安装，节点/订阅/规则/设置/累计流量保留，可连接 | 待用户真机验收 |

> **1.0.16 状态（2026-12-29；验证完成，待合并 main / 待打 tag v1.0.16）**：分支 `fix/1.0.16`，默认 versionName `1.0.16`（versionCode 派生 `10016`）；**最终 HEAD 干净 clone 验证 commit `2f29fb4`**：全量单测 **1292 项**（core-link 105 / core-config 321 含 1 个门控 skip / core-backup 50 / app 816；0 failures / 0 errors / 1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）、官方解析 13 PASS/1 FAIL（旧 multi-protocol 缺 cronet）、evidence 脱敏 OK、Go 测试 ok 0.158s；签名 Release 1.0.16/10016 最终 HEAD 本地干净 clone 验证构建（arm64 57,166,441 `a9cf6924…` / armv7 57,992,715 `aade86a2…` / x86_64 61,144,482 `b59d20d5…`；apksigner v2 Verified、证书 `64181674…`；不含 geodata、含三内核 `.so`）；证据 `evidence/2026-12-29/`。**状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；A–H + J/K 两轮追加审计明细、M/N/O/P/Q 五轮摘要、R/S/T/U/V/W/Y 轮明细见 `docs/1.0.16-audit-notes.md`；**全部真机项（3.18）与覆盖安装 1.0.15→1.0.16 保持 `待用户真机验收`，1.0.16 没有真机通过证据**。旧证据（已作废，仅留档不引用）：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s`）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s`）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s`）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s`）。

## 1. 基线、构建与运行入口

| 项目 | 值 / 命令 |
|---|---|
| 钉版内核 | sing-box `1.14.11`、Mihomo `v1.19.0`、Xray `v26.9.30` |
| 当前工作树 | 分支 `fix/1.0.16`；验证完成（HEAD `2f29fb4`，1292 单测），待合并 main / 待打 tag v1.0.16；构建/测试只在开发主机 `yuybox-dev` 容器执行，手机 proot 不构建；**干净 clone 已运行全量 Gradle 单测/构建（见 1.1）**；**未合并 main / 未打 tag / 已发 Release（run 52589769581）** |
| 单元测试（全量） | `./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest` |
| Debug 构建 | `./gradlew :app:assembleDebug` |
| 三内核 golden 测试 | `./gradlew :core-config:test --tests '*EngineGoldenTest*' --tests '*EngineSelectionTest*'` |
| 生成/更新 golden（仅人工复核 diff 后提交） | `YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'` |
| 导出示例配置（供官方二进制解析） | `YUYBOX_DUMP_KERNEL_CONFIGS=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'` |
| 官方二进制解析校验 | `SINGBOX_BIN=… MIHOMO_BIN=… XRAY_BIN=… scripts/validate-kernel-configs.sh --report evidence/<run-id>/kernel-config-validate.txt` |
| 三 AAR 构建 | `scripts/build-libbox.sh` / `scripts/build-mihomo.sh` / `scripts/build-xray.sh`；断言 `scripts/assert-kernel-versions.sh`、`scripts/assert-kernel-aars.sh` |
| APK 事实清单 | `scripts/acceptance/apk-inventory.sh app/build/outputs/apk/release/*.apk` |
| 日志计数辅助 | `scripts/acceptance/log-evidence-summary.sh evidence/<run-id>/**/log-export-*.txt` |
| 验收清单 | `scripts/acceptance/checklist.md`（与本文档 item-id 一致） |
| 证据目录 | `evidence/<run-id>/<device-slug>/<item-id>/`（结构见 `evidence/README.md`） |
| 单项记录模板 | `scripts/acceptance/evidence-template.md` |

### 1.1 当前已获得的实现/构建/解析证据（均非真机验收）

| 验证项 | 结果 | 边界 |
|---|---|---|
| A/B/C/D/E/F/H 合并 | 历史（1.0.7 前）已合入 main；Mihomo/Xray 生成器、三内核引擎、矩阵校验、打包/CI 已合并；1.0.8 修复在本分支 | 不代表真机数据面 |
| 单元测试 + Debug 构建 | **最终 HEAD 干净 clone（commit `2f29fb4`，含 `:app:lintDebug`）全量单测 1292 项**（core-link 105 / core-config 321 含 1 个门控 skip / core-backup 50 / app 816；0 failures / 0 errors / 1 skipped）；`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）；日志 `evidence/2026-12-29/clean-clone-test-build-1016.log`、`clean-clone-post-1016.txt`；Go 测试 `mihomo-go-test-1016.log`（ok 0.158s）；evidence 脱敏 OK（**1.0.15 历史：830 项，commit `4467f73`**，日志 `clean-clone-test-build-1015.log`；**旧 `7a73a8c`/1274、`0522f6f`/1142、1068/`8a59c36` 与 1012/`fdb7ae9` 已作废**） | 仅证明代码/单测/lint/编译；不代表真机 |
| 1.0.8 历史干净 clone | 1.0.8 commit d97c43a：全量单测 526 项（104/173 含 1 skip/50/199）；日志 `clean-clone-test-build-108.log` | 历史证据；1.0.9 为 540、1.0.10 为 545 |
| 三内核 golden | **1.0.9 已在干净 clone（commit aca2d9f）重跑并通过**（1.0.8 commit d97c43a 亦已重跑）：已生成 `golden/singbox/chain-two-hop.json`、`golden/mihomo/chain-two-hop.yaml`、`golden/mihomo/clash-import-ruleset.yaml`、`golden/xray/chain-two-hop.json`、`golden/xray/xhttp-vless-encryption.json`、`golden/xray/fakeip-dns.json`、`golden/{singbox,mihomo,xray}/bypass-cn.*`、`golden/mihomo/global-mode.yaml`；`EngineGoldenTest` 与 `ConfigGeneratorTest.golden*` 在干净 clone 通过；1.0.9 官方解析见下 | 配置结构/golden 证据，不是连通性；1.0.8/1.0.9 均已重新 golden/官方解析（13 PASS/1 FAIL，唯一 FAIL 为旧 multi-protocol 缺 cronet） |
| 三 ABI 内核 AAR | **历史构建（1.0.6/1.0.7）**：`libbox.aar` 85,780,246 bytes；`libmihomo.aar` 41,172,108 bytes（SHA256 `6cd6b8c727110c80e1ec238763506564875205fd0fc61f30f6a8b5bfaf8cb915`；三 ABI `.so` 40,000,360 / 37,486,852 / 42,734,952 bytes，1.0.6 TUN fd dup 修复后重建）；`libxray.aar` 37,992,987 bytes（SHA256 `257ec2c9c38d06abf3fc05f1a17474bd2bff9328f0a08785a2101d024b01f20e`；三 ABI `.so` 35,873,200 / 34,720,576 / 38,287,376 bytes） | 历史构建证据；不证明运行可用；**1.0.8 沿用既有三内核 AAR（未重新构建）** |
| Debug 分包 APK | **历史构建（1.0.6/1.0.7）**：arm64-v8a 75,642,908 bytes、armeabi-v7a 76,731,702 bytes、x86_64 80,458,117 bytes；每个 APK 仅含对应 ABI 的 libbox/libmihomo/libxray `.so` | 历史构建/打包证据；未安装真机；**1.0.8 未单独构建 Debug APK，1.0.8 签名 Release 见本表下一行** |
| 签名 Release 分包 APK | **1.0.16 / versionCode 10016（最终 HEAD 干净 clone commit `2f29fb4` 构建；验证证据）**：arm64 57,166,441 bytes（`a9cf69243e1a8de412c6f10e086873febbd4ca93a4468597e85dc67204b08404`）、armv7 57,992,715（`aade86a22446744f70cb30d6f9005232c703a216d5caa89b4f608a4e9443a5cb`）、x86_64 61,144,482（`b59d20d58bb7b21f6a642ce20644f1c0c5cc3e16377efe4992119337d690cf54`）；不含 geodata、含三内核 `.so`；apksigner v2 Verified（证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`）；arm64 已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.16-arm64-v8a-release.apk`；体积说明 `evidence/2026-12-29/apk-size-manifest-1016.txt` | **<45MB 未达（57.2MB，三内核 .so 158MB）；未真机安装，覆盖安装 1.0.15→1.0.16 未验证；1.0.16 状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）；1.0.15 历史构建：arm64 56,937,929 `7fa246fd…`（`apk-size-manifest-1015.txt`），已发 Release（CI 资产 56,939,469 `fe4ffb81…`）** |
| 官方二进制配置解析（开发容器，非真机） | **1.0.16 已在最终 HEAD 干净 clone（commit `2f29fb4`）重跑**：`scripts/validate-kernel-configs.sh --golden` 13 PASS / 1 FAIL；`sing-box check` 对 `chain-two-hop.json`、`bypass-cn.json`、`vless-reality-rule.json` 等通过；`xray run -test` 对 `chain-two-hop.json`、`xhttp-vless-encryption.json`、`fakeip-dns.json`、`bypass-cn.json` 均 `Configuration OK`；Mihomo 4 个 golden 均 `test is successful`；唯一 FAIL 为旧 `sing-box/multi-protocol.json` 缺 cronet 动态库（环境问题）。报告 `evidence/2026-12-29/kernel-config-validate-1.0.16.txt`，原始日志 `clean-clone-test-build-1016.log`；1.0.8~1.0.15 报告保留 | 配置能被官方二进制解析；**不是连通性/真机通过**；1.0.8~1.0.15 均已重跑（1.0.16 最终 HEAD 为 `2f29fb4`） |
| 真机数据面 | **未执行** | 阻塞原因见第 5 节；下表所有真机条目保持 `未实测` |

## 2. 证据要求（所有条目通用）

每条 `通过` 项的证据目录必须至少包含：

1. `run-meta.md`：设备型号、Android API、应用 versionName/versionCode、APK 路径/ABI/SHA-256、commit/tag、内核与版本、路由模式、节点/链式组脱敏标识、日期时间（时区）、操作人；
2. **内核证据**：当前内核与版本；启动日志头（`engine=<wire> version=…`）；切换动作（如适用）；
3. **网络证据**：
   - 出口 IP：`ipwho.is` 页面截图或命令输出（节点出口 IP 与直连/本地出口 IP 对比；链式必须等于**末跳**节点出口）；
   - TCP：访问成功截图/命令输出（如 `curl -sS -o /dev/null -w '%{http_code}' https://example.com` 经 VPN 或本地入站），以及日志中的入站/出站命中行；
   - UDP：UDP 探测成功（如 QUIC 访问、DNS over UDP 查询、UDP echo 工具），以及日志中的 UDP 出站/转发行；
   - DNS：域名解析成功与解析路径（`nslookup`/应用内解析测试），以及日志中的 DNS 入站/规则/出站行；
4. **日志**：应用内导出的脱敏日志文件（`log-export-*.txt`）与可选的 `logcat` 片段；关键行需能在日志原文中定位；
5. **配置预览**：应用内“查看生成配置（脱敏）”导出 `config-preview-*.txt`（用于核对模式/出站/链式结构，不能单独作为连通性证据）；
6. **负向证据**：错误弹窗/错误码/错误路径（`ConfigMessage.code@path`）截图或文本 + 未启动/无流量/无 started 日志的证据；
7. **版本展示**：设置/关于页截图 + 各内核启动日志头行；
8. **补充证据（可选，不替代上述）**：`EngineGoldenTest` 输出、官方二进制解析报告、AAR/APK 清单（`apk-inventory.sh`）。

证据路径占位统一写 `evidence/TBD/<item-id>/`（`TBD` = run-id 待填；完成后替换为 `evidence/<run-id>/<device-slug>/<item-id>/` 并同步本文档）。

## 3. 验收矩阵

### 3.1 三内核 × 三模式 × 四探测（36 项）

统一步骤模板（每个 item-id 按对应内核/模式/探测执行并保存证据）：

- **T-IP（出口 IP）**
  1. 选择对应内核（节点级覆盖 `engineOverride` 或全局默认 `defaultEngine`），路由模式设为该项模式（全局/规则/直连）；
  2. 记录连接前本地直连出口 IP（关闭 VPN 或直连对照）；
  3. 启动连接，确认日志头 `engine=<wire> version=<钉版版本>`；等待连接稳定；
  4. 打开 `https://ipwho.is` 或经 VPN 的本地入站执行出口 IP 查询，截图/保存输出；
  5. 导出日志，定位该次连接与出站行。
- **T-TCP**
  1. 同 T-IP 的连接状态；
  2. 经 VPN/本地入站访问 `https://example.com`（或同受控 HTTPS 目标），记录 HTTP 状态与耗时；
  3. 导出日志，确认存在对应 TCP 入站与出站（或直连）记录。
- **T-UDP**
  1. 同 T-IP 的连接状态；
  2. 经 VPN/本地入站做 UDP 探测（优先 QUIC/HTTP3 访问，或 UDP echo/DNS over UDP 到受控目标），记录结果；
  3. 导出日志，确认 UDP 流量被转发/直连。**Xray 使用原生 `tun` inbound（Android 传 `xray.tun.fd`，非 tun2socks），需确认 UDP 转发行**；Mihomo 使用宿主 TUN fd。
- **T-DNS**
  1. 同 T-IP 的连接状态；
  2. 经 VPN 解析测试域名（`nslookup example.com` 或应用内 DNS 测试），记录解析结果与使用的 DNS；
  3. 导出日志，确认 DNS 被劫持/转发路径（远程 DNS 或直连 DNS）与规则命中。

期望（按模式区分）：

- **全局（GL）**：代理流量经选中节点（出口 IP = 节点出口）；自定义规则、bypassLan、bypassCn 不生效（界面有提示、生成期 `RULES_IGNORED_ROUTE_MODE` 警告），但 FakeIP 段 REJECT/block、局域网域名常驻 DIRECT、DNS 劫持等安全/局域网规则仍生成（GLOBAL 非“纯全局”，见 README 模式语义矩阵）；TCP/UDP/DNS 均可用。
- **规则（RU）**：命中规则按规则出站，未命中走选中节点/默认出站；出口 IP 与规则预期一致；TCP/UDP/DNS 均可用。
- **直连（DI）**：不生成代理出站/不依赖节点；出口 IP = 本地公网出口；TCP/UDP/DNS 直连可用（DNS 仍被接管但走直连 DNS 配置）。

> 补充：三内核生成器、链式、矩阵校验已合并并通过容器单测/golden；以下每项**仍须真机实测**才能改状态。三内核真机数据面（尤其 Mihomo/Xray 的 TUN/UDP/DNS 路径）当前全部未测。

| item-id | 内核 | 模式 | 探测 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证（不能替代实测） |
|---|---|---|---|---|---|---|---|---|---|
| SB-GL-IP | sing-box 1.14.11 | 全局 | 出口 IP | T-IP | 出口 IP=选中节点；自定义规则不生效（有提示） | 截图/输出 + 日志头 + 日志 | 未实测 | `evidence/TBD/SB-GL-IP/` | sing-box 单测/旧 golden；解析校验通过 |
| SB-GL-TCP | sing-box 1.14.11 | 全局 | TCP | T-TCP | 经节点 TCP 成功 | 访问输出 + 日志入站/出站 | 未实测 | `evidence/TBD/SB-GL-TCP/` | 单测/配置生成 |
| SB-GL-UDP | sing-box 1.14.11 | 全局 | UDP | T-UDP | 经节点 UDP 成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/SB-GL-UDP/` | 单测/配置生成 |
| SB-GL-DNS | sing-box 1.14.11 | 全局 | DNS | T-DNS | 解析成功；DNS 路径符合配置 | 解析输出 + 日志 | 未实测 | `evidence/TBD/SB-GL-DNS/` | 单测/配置生成 |
| SB-RU-IP | sing-box 1.14.11 | 规则 | 出口 IP | T-IP | 规则命中按规则出站，默认走选中节点 | 截图/输出 + 日志 + 配置预览 | 未实测 | `evidence/TBD/SB-RU-IP/` | 单测 + golden |
| SB-RU-TCP | sing-box 1.14.11 | 规则 | TCP | T-TCP | 规则/默认出站 TCP 成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/SB-RU-TCP/` | 单测 |
| SB-RU-UDP | sing-box 1.14.11 | 规则 | UDP | T-UDP | UDP 按规则/默认出站成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/SB-RU-UDP/` | 单测 |
| SB-RU-DNS | sing-box 1.14.11 | 规则 | DNS | T-DNS | 解析成功；DNS 规则/路径符合预期 | 解析输出 + 日志 | 未实测 | `evidence/TBD/SB-RU-DNS/` | 单测 |
| SB-DI-IP | sing-box 1.14.11 | 直连 | 出口 IP | T-IP | 出口 IP=本地直连出口；无代理出站依赖 | 截图/输出 + 日志 | 未实测 | `evidence/TBD/SB-DI-IP/` | 单测/golden |
| SB-DI-TCP | sing-box 1.14.11 | 直连 | TCP | T-TCP | TCP 直连成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/SB-DI-TCP/` | 单测 |
| SB-DI-UDP | sing-box 1.14.11 | 直连 | UDP | T-UDP | UDP 直连成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/SB-DI-UDP/` | 单测 |
| SB-DI-DNS | sing-box 1.14.11 | 直连 | DNS | T-DNS | DNS 解析成功（直连 DNS 路径） | 解析输出 + 日志 | 未实测 | `evidence/TBD/SB-DI-DNS/` | 单测 |
| MH-GL-IP | Mihomo v1.19.0 | 全局 | 出口 IP | T-IP | 出口 IP=选中节点；规则不生效（有提示） | 截图/输出 + 日志头 + 日志 | 未实测 | `evidence/TBD/MH-GL-IP/` | C 线已合并；单测/golden |
| MH-GL-TCP | Mihomo v1.19.0 | 全局 | TCP | T-TCP | 经节点 TCP 成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/MH-GL-TCP/` | 单测/配置生成 |
| MH-GL-UDP | Mihomo v1.19.0 | 全局 | UDP | T-UDP | 经节点 UDP 成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/MH-GL-UDP/` | 单测/配置生成 |
| MH-GL-DNS | Mihomo v1.19.0 | 全局 | DNS | T-DNS | 解析成功；DNS 路径符合配置 | 解析输出 + 日志 | 未实测 | `evidence/TBD/MH-GL-DNS/` | 单测/配置生成 |
| MH-RU-IP | Mihomo v1.19.0 | 规则 | 出口 IP | T-IP | 规则命中按规则出站，默认走选中节点 | 截图/输出 + 日志 + 配置预览 | 未实测 | `evidence/TBD/MH-RU-IP/` | 单测 + golden |
| MH-RU-TCP | Mihomo v1.19.0 | 规则 | TCP | T-TCP | 规则/默认出站 TCP 成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/MH-RU-TCP/` | 单测 |
| MH-RU-UDP | Mihomo v1.19.0 | 规则 | UDP | T-UDP | UDP 按规则/默认出站成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/MH-RU-UDP/` | 单测 |
| MH-RU-DNS | Mihomo v1.19.0 | 规则 | DNS | T-DNS | 解析成功；DNS 规则/路径符合预期 | 解析输出 + 日志 | 未实测 | `evidence/TBD/MH-RU-DNS/` | 单测 |
| MH-DI-IP | Mihomo v1.19.0 | 直连 | 出口 IP | T-IP | 出口 IP=本地直连出口；无代理出站依赖 | 截图/输出 + 日志 | 未实测 | `evidence/TBD/MH-DI-IP/` | 单测/golden |
| MH-DI-TCP | Mihomo v1.19.0 | 直连 | TCP | T-TCP | TCP 直连成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/MH-DI-TCP/` | 单测 |
| MH-DI-UDP | Mihomo v1.19.0 | 直连 | UDP | T-UDP | UDP 直连成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/MH-DI-UDP/` | 单测 |
| MH-DI-DNS | Mihomo v1.19.0 | 直连 | DNS | T-DNS | DNS 解析成功（直连 DNS 路径） | 解析输出 + 日志 | 未实测 | `evidence/TBD/MH-DI-DNS/` | 单测 |
| XR-GL-IP | Xray v26.9.30 | 全局 | 出口 IP | T-IP | 出口 IP=选中节点；规则不生效（有提示） | 截图/输出 + 日志头 + 日志 | 未实测 | `evidence/TBD/XR-GL-IP/` | D 线已合并；单测/golden |
| XR-GL-TCP | Xray v26.9.30 | 全局 | TCP | T-TCP | 经节点 TCP 成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/XR-GL-TCP/` | 单测/配置生成 |
| XR-GL-UDP | Xray v26.9.30 | 全局 | UDP | T-UDP | 经节点 UDP 成功（Xray 原生 `tun` inbound + `xray.tun.fd` 路径） | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/XR-GL-UDP/` | 单测/配置生成；真机 UDP 未测 |
| XR-GL-DNS | Xray v26.9.30 | 全局 | DNS | T-DNS | 解析成功；DNS 路径符合配置 | 解析输出 + 日志 | 未实测 | `evidence/TBD/XR-GL-DNS/` | 单测/配置生成 |
| XR-RU-IP | Xray v26.9.30 | 规则 | 出口 IP | T-IP | 规则命中按规则出站，默认走选中节点 | 截图/输出 + 日志 + 配置预览 | 未实测 | `evidence/TBD/XR-RU-IP/` | 单测/golden |
| XR-RU-TCP | Xray v26.9.30 | 规则 | TCP | T-TCP | 规则/默认出站 TCP 成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/XR-RU-TCP/` | 单测 |
| XR-RU-UDP | Xray v26.9.30 | 规则 | UDP | T-UDP | UDP 按规则/默认出站成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/XR-RU-UDP/` | 单测 |
| XR-RU-DNS | Xray v26.9.30 | 规则 | DNS | T-DNS | 解析成功；DNS 规则/路径符合预期 | 解析输出 + 日志 | 未实测 | `evidence/TBD/XR-RU-DNS/` | 单测 |
| XR-DI-IP | Xray v26.9.30 | 直连 | 出口 IP | T-IP | 出口 IP=本地直连出口；无代理出站依赖 | 截图/输出 + 日志 | 未实测 | `evidence/TBD/XR-DI-IP/` | 单测/golden |
| XR-DI-TCP | Xray v26.9.30 | 直连 | TCP | T-TCP | TCP 直连成功 | 访问输出 + 日志 | 未实测 | `evidence/TBD/XR-DI-TCP/` | 单测 |
| XR-DI-UDP | Xray v26.9.30 | 直连 | UDP | T-UDP | UDP 直连成功 | UDP 探测输出 + 日志 | 未实测 | `evidence/TBD/XR-DI-UDP/` | 单测 |
| XR-DI-DNS | Xray v26.9.30 | 直连 | DNS | T-DNS | DNS 解析成功（直连 DNS 路径） | 解析输出 + 日志 | 未实测 | `evidence/TBD/XR-DI-DNS/` | 单测 |

### 3.2 三内核 × 两跳链式（出口为末跳）

**场景构造**：链式组 `CHAIN` 有序成员 `[节点 A, 节点 B]`，首跳 A、末跳 B（出口）。节点 A 与节点 B 的落地/出口 IP 不同，
以便证明最终出口是末跳 B 而不是首跳 A 或直连。规则引用 `group:chain`（或选中 CHAIN 组）。

**步骤（CH-<engine>-IP / TCP / UDP / DNS）**
1. 在节点页/主页创建两跳 CHAIN 组，顺序 A（首跳）→ B（末跳），确认 UI 展示顺序与“末跳为出口”；
2. 选中该链式组（或规则 `group:chain` 指向它），路由模式设规则模式（结构项可另测全局/直连）；
3. 启动连接，记录内核与版本日志头；
4. 导出脱敏配置预览，核对链式展开为显式出站链、末跳为出口且带正确链式字段
   （sing-box：末跳 `detour` 指向前一跳；Mihomo：末跳 `dialer-proxy` 指向首跳；
   **Xray：末跳 `streamSettings.sockopt.dialerProxy` 指向首跳（v26.9.30 已移除 `proxySettings`）**；
   各跳 tag 与 `chainHopTags` 一致）；
5. 按 T-IP/T-TCP/T-UDP/T-DNS 执行探测：出口 IP 必须等于**末跳 B**的出口 IP（而非 A 或本地）；日志中能定位首跳→末跳的链式出站/连接行；
6. 记录首跳/末跳失败时的表现（不属于本项通过条件，但需观察是否回退直连——禁止回退直连）。

**期望**
- 三内核均支持两跳 CHAIN（当前矩阵均为 ✅；sing-box 支持首跳组跳，Mihomo/Xray 生成器只接受节点跳，组跳明确报 `CHAIN_HOP_UNSUPPORTED`）；
- 出口 IP/出口行为 = 末跳 B；TCP/UDP/DNS 经链可用；规则引用 `group:chain` 命中末跳出站；
- 链式任一跳失效/缺失/重复/成环时生成期明确报错（见 3.7 UN-ANY-CHAIN），运行中不得静默回退直连。

> 补充验证：`golden/singbox/chain-two-hop.json`、`golden/mihomo/chain-two-hop.yaml`、`golden/xray/chain-two-hop.json` 均已生成并通过容器 `EngineGoldenTest`；官方二进制 `xray run -test`/`mihomo -t` 对上述链式配置解析通过（开发容器，非真机）。真机链式出口/TCP/UDP/DNS 仍未实测。

| item-id | 内核 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| CH-SB-IP | sing-box 1.14.11 | CH 步骤 + T-IP | 出口 IP=末跳 B | 出口 IP 截图 + 日志 + 配置预览 | 未实测 | `evidence/TBD/CH-SB-IP/` | `EngineGoldenTest` singbox/chain-two-hop（已生成） |
| CH-SB-TCP | sing-box 1.14.11 | CH 步骤 + T-TCP | 经链 TCP 成功；末跳为出口 | 访问输出 + 日志 | 未实测 | `evidence/TBD/CH-SB-TCP/` | 单测/配置生成 |
| CH-SB-UDP | sing-box 1.14.11 | CH 步骤 + T-UDP | 经链 UDP 成功；末跳为出口 | UDP 输出 + 日志 | 未实测 | `evidence/TBD/CH-SB-UDP/` | 单测/配置生成 |
| CH-SB-DNS | sing-box 1.14.11 | CH 步骤 + T-DNS | DNS 经链/按配置解析成功 | 解析输出 + 日志 | 未实测 | `evidence/TBD/CH-SB-DNS/` | 单测/配置生成 |
| CH-SB-STRUCT | sing-box 1.14.11 | 配置预览核对链式展开与 `chainHopTags` | 显式出站链；末跳 detour=首跳；规则引用末跳 tag；无回退直连 | 配置预览 + 应用日志/调试输出 | 未实测 | `evidence/TBD/CH-SB-STRUCT/` | 单测 + golden（已生成） |
| CH-MH-IP | Mihomo v1.19.0 | CH 步骤 + T-IP | 出口 IP=末跳 B | 出口 IP 截图 + 日志 + 配置预览 | 未实测 | `evidence/TBD/CH-MH-IP/` | `EngineGoldenTest` mihomo/chain-two-hop（已生成） |
| CH-MH-TCP | Mihomo v1.19.0 | CH 步骤 + T-TCP | 经链 TCP 成功；末跳为出口 | 访问输出 + 日志 | 未实测 | `evidence/TBD/CH-MH-TCP/` | 单测/配置生成 |
| CH-MH-UDP | Mihomo v1.19.0 | CH 步骤 + T-UDP | 经链 UDP 成功；末跳为出口 | UDP 输出 + 日志 | 未实测 | `evidence/TBD/CH-MH-UDP/` | 单测/配置生成 |
| CH-MH-DNS | Mihomo v1.19.0 | CH 步骤 + T-DNS | DNS 经链/按配置解析成功 | 解析输出 + 日志 | 未实测 | `evidence/TBD/CH-MH-DNS/` | 单测/配置生成 |
| CH-MH-STRUCT | Mihomo v1.19.0 | 配置预览核对链式展开与 `chainHopTags` | 末跳 `dialer-proxy` 指向前一跳；末跳 tag 为 final/规则目标 | 配置预览 + 调试输出 | 未实测 | `evidence/TBD/CH-MH-STRUCT/` | 单测 + golden（已生成） |
| CH-XR-IP | Xray v26.9.30 | CH 步骤 + T-IP | 出口 IP=末跳 B | 出口 IP 截图 + 日志 + 配置预览 | 未实测 | `evidence/TBD/CH-XR-IP/` | `EngineGoldenTest` xray/chain-two-hop（已生成） |
| CH-XR-TCP | Xray v26.9.30 | CH 步骤 + T-TCP | 经链 TCP 成功；末跳为出口 | 访问输出 + 日志 | 未实测 | `evidence/TBD/CH-XR-TCP/` | 单测/配置生成 |
| CH-XR-UDP | Xray v26.9.30 | CH 步骤 + T-UDP | 经链 UDP 成功；末跳为出口 | UDP 输出 + 日志 | 未实测 | `evidence/TBD/CH-XR-UDP/` | 单测/配置生成 |
| CH-XR-DNS | Xray v26.9.30 | CH 步骤 + T-DNS | DNS 经链/按配置解析成功 | 解析输出 + 日志 | 未实测 | `evidence/TBD/CH-XR-DNS/` | 单测/配置生成 |
| CH-XR-STRUCT | Xray v26.9.30 | 配置预览核对链式展开与 `chainHopTags` | 末跳 `streamSettings.sockopt.dialerProxy` 指向前一跳；末跳 tag 为 final/规则目标 | 配置预览 + 调试输出 | 未实测 | `evidence/TBD/CH-XR-STRUCT/` | 单测 + golden（已生成）；官方二进制解析通过 |

### 3.3 Xray 专有：XHTTP 与 VLESS Encryption 连通

**说明**：XHTTP 与 VLESS Encryption（如 `mlkem768x25519plus`）是 Xray 相对 sing-box 1.14.11 的关键差异能力；
Xray 生成器与 golden 已实现/生成；**需真实 Xray 服务端节点才能做连通性验收**。若服务端缺失，状态保持 `未实测`
并登记第 5 节阻塞原因；不得以“配置生成成功/官方二进制解析通过”代替连通性通过。

| item-id | 场景 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| XR-XHTTP | Xray + VLESS XHTTP | 1) 配置真实 VLESS+XHTTP 服务端节点（host/path/mode 与 TLS 对齐）；2) 节点/全局内核选 Xray（`engineOverride=XRAY` 或默认 Xray）；3) 规则/全局模式启动；4) 按 T-IP/T-TCP/T-UDP/T-DNS 探测；5) 导出配置预览与日志，确认 `network=xhttp`/XHTTP 参数保留且实际走 Xray 内核 | 连接成功；出口 IP/TCP/UDP/DNS 全部可用；日志/配置显示 XHTTP 参数，未退化为 WS/TCP 或报不支持 | 出口 IP 截图 + 访问输出 + UDP/DNS 输出 + 配置预览 + 日志 | 未实测 | `evidence/TBD/XR-XHTTP/` | 生成器+golden `xray/xhttp-vless-encryption.json` 已生成；`xray run -test` Configuration OK（开发容器）；sing-box/Mihomo 应报不支持（UN-*-XHTTP） |
| XR-VLESSENC | Xray + VLESS Encryption | 1) 配置真实 VLESS Encryption 服务端节点（合法格式如 `mlkem768x25519plus.native.0rtt.<base64url key>`；golden 夹具使用占位 key）；2) 内核选 Xray；3) 启动并按 T-IP/T-TCP/T-UDP/T-DNS 探测；4) 核对配置预览保留 encryption 参数、日志确认内核为 Xray 且连接成功；5) 对照：同节点切到 sing-box 应明确报不支持（见 UN-SB-VLESSENC） | 连接成功；出口 IP/TCP/UDP/DNS 可用；Encryption 参数未丢失；sing-box 明确拒绝而非静默降级 | 出口 IP 截图 + 访问输出 + 配置预览 + 日志 + sing-box 对照报错 | 未实测 | `evidence/TBD/XR-VLESSENC/` | 生成器+golden 已生成；`xray run -test` 解析通过（非真机） |
| XR-REALITY | Xray + VLESS REALITY（+Vision，适用时 MLKEM 参数） | 1) 配置真实 VLESS REALITY 服务端节点（Xray ≥26.9.8 兼容性按 R3 要求；如同时含 Vision/MLKEM 参数一并核对）；2) 内核选 Xray；3) 启动并按 T-IP/T-TCP/T-UDP/T-DNS 探测；4) 核对配置预览的 reality 公钥/shortId/fingerprint/flow/encryption；5) 导出日志 | 连接成功；出口 IP/TCP/UDP/DNS 可用；REALITY 参数与 flow 完整保留 | 出口 IP 截图 + 访问输出 + 配置预览 + 日志 | 未实测 | `evidence/TBD/XR-REALITY/` | Xray 生成器已支持生成（REALITY/MLKEM/Vision 字段见 `xhttp-vless-encryption` 夹具/golden）；官方解析通过（非真机）；真实服务端缺失 |

### 3.4 Mihomo 专有：Clash 订阅原样导入 + 规则集分流

**口径说明**：当前 `SubscriptionParser` 导入 Clash 订阅的 `proxies` 列表（节点字段保留）；Clash 的 `proxy-groups`/`rules`
不随订阅导入，由应用内分组/规则重建（等价分流需在应用内配置）。不得把“仅节点导入”写成“Clash 全量配置原样导入”。

| item-id | 场景 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| MH-CLASH-IMPORT | Clash 订阅原样导入（proxies） | 1) 准备真实 Clash 订阅（含 ss/vmess/vless/trojan/hysteria2 等 proxies 与常见字段）；2) 应用内订阅导入（URL/剪贴板/文件），记录解析错误数；3) 逐节点核对：名称、类型、服务器、端口、UUID/密码/加密、TLS/SNI/ALPN/fingerprint、reality-opts、ws/grpc/h2/httpupgrade 参数、udp 等字段是否保留；4) 以 Mihomo 内核启动并验证至少一个导入节点可连通（IP/TCP/UDP/DNS）；5) 导出配置预览，核对 proxies 与导入节点一致（无静默丢弃/改语义）；6) 刷新订阅后验证节点去重/更新不产生重复或丢失 | 导入成功（无解析错误或错误可定位）；节点字段保留（含 `dialer-proxy` 回填）；Mihomo 配置包含全部导入节点；可连通；应用内重建的分组/规则引用正确 | 导入结果截图 + 节点字段对比表/配置预览 + 出口 IP 截图 + 日志 | 未实测 | `evidence/TBD/MH-CLASH-IMPORT/` | core-link `SubscriptionParserTest`；G 线夹具 `fixtures/clash-subscription.example.yaml`；golden `mihomo/clash-import-ruleset.yaml` 已生成；`mihomo -t` 解析通过（非真机） |
| MH-RULESET | Mihomo 规则集分流（GEOSITE/GEOIP 内置数据） | 1) 在 Mihomo 模式下配置规则分流：**GEOSITE/GEOIP 使用内核内置数据（`GEOSITE,cn,...` / `GEOIP,cn,...`），不是 `.srs` 规则集**；参考 golden `mihomo/clash-import-ruleset.yaml`；2) 准备两条可区分的测试域名/IP（一条应直连、一条应走代理/指定组）；3) 规则模式启动，分别访问并核对出口/直连结果与日志规则命中；4) 导出配置预览核对规则顺序/组/`MATCH` 兜底；5) 对照验证：给 Mihomo 配置 `.srs` 规则集应被矩阵/生成期明确报错，不静默忽略；6) 如使用外部规则提供者，需单独确认可实现性与预置数据 | 规则分流按配置生效；直连/代理命中可区分；日志可定位规则命中；`.srs` 等不支持形式明确报错而非静默丢弃 | 两条探测结果 + 出口 IP 对比 + 配置预览 + 日志 + 错误截图 | 未实测 | `evidence/TBD/MH-RULESET/` | 生成器 + golden `mihomo/clash-import-ruleset.yaml`（含 `GEOSITE,cn,DIRECT`/`GEOIP,cn,DIRECT`/`MATCH`）；`mihomo -t` 解析通过（v1.19.0 含 GeoSite/MMDB，非真机） |

### 3.5 运行中切换内核：会话重建、流量继续增长、日志不重复

**覆盖所有有序切换**（三内核两两切换，共 6 项）。**步骤（以 SW-A-B 表示从内核 A 切到内核 B）**
1. 先在内核 A 下连接并保持（记录开始时间、会话流量、日志已导出一份基线）；
2. 运行中切换内核到 B（通过节点级覆盖/全局默认内核/选中另一节点等真实 UI 路径，记录切换动作与时间）；
3. 观察连接状态：旧会话停止/新会话建立（会话计时/状态重建），不出现“仍显示旧内核/旧节点”；
4. 等待并确认日志头显示内核 B 名称+钉版版本，且切换后流量持续增长（上下行会话流量/速率变化，多次采样截图或记录）；
5. 观察日志 60 秒以上：无重复启动风暴、无 reload 自激循环、无旧内核日志重复回放（同一条日志行不重复出现；`started` 等生命周期行次数合理）；
6. 导出切换前后日志与截图；必要时再切回验证可重复。

**期望**
- 切换触发旧会话干净停止与新会话建立（隧道重建，UI 状态/节点/内核展示一致）；
- 流量继续增长（切换后仍有新的上下行计数），连接不永久中断/不闪退；
- 日志不重复：无同一批日志重放、无重复 `started`/无意义 `reload` 循环；每行带时间与自增 id 规则保持；
- 任一方向失败时给出可读错误并恢复旧连接/停止，不静默失败或回退直连。

**补充验证（非真机）**：B 线运行中热重载/完整回滚单测（`EngineSessionSwitchTest`、`SessionRollbackTest`、`ActiveSessionStoreTest`、`ActiveMetaCompatTest`）已合并并通过容器单测；日志头为 `engine=<wire> version=<version>`。真机切换流量/日志验收未执行。

| item-id | 切换 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| SW-SB-MH | sing-box → Mihomo | 步骤 1–6 | 会话重建；流量继续增长；日志不重复；日志头 Mihomo v1.19.0 | 前后截图 + 流量采样 + 导出日志 | 未实测 | `evidence/TBD/SW-SB-MH/` | 引擎切换/回滚单测；非真机 |
| SW-MH-XR | Mihomo → Xray | 步骤 1–6 | 同上（Xray v26.9.30） | 同上 | 未实测 | `evidence/TBD/SW-MH-XR/` | 引擎切换/回滚单测 |
| SW-XR-SB | Xray → sing-box | 步骤 1–6 | 同上（sing-box 1.14.11） | 同上 | 未实测 | `evidence/TBD/SW-XR-SB/` | 引擎切换/回滚单测 |
| SW-SB-XR | sing-box → Xray | 步骤 1–6 | 同上（Xray v26.9.30） | 同上 | 未实测 | `evidence/TBD/SW-SB-XR/` | 引擎切换/回滚单测 |
| SW-XR-MH | Xray → Mihomo | 步骤 1–6 | 同上（Mihomo v1.19.0） | 同上 | 未实测 | `evidence/TBD/SW-XR-MH/` | 引擎切换/回滚单测 |
| SW-MH-SB | Mihomo → sing-box | 步骤 1–6 | 同上（sing-box 1.14.11） | 同上 | 未实测 | `evidence/TBD/SW-MH-SB/` | 引擎切换/回滚单测 |

> 备注：切换若走“选中节点有不同 `engineOverride`”或“全局默认内核变更”，需在 `run-meta.md` 写明具体触发路径；
> 仅改全局默认但选中节点仍带旧覆盖值不构成内核切换（记录为无效操作，重新执行）。

### 3.6 分应用 / FakeIP 域名规则 / 绕过局域网（三内核各验一次）

**共同前置**：准备测试用包名（如本应用或测试 App）与测试局域网主机（如路由器/受控 `http://192.168.x.x` 或 `10.x` 主机）。

**按内核能力说明**：按应用路由规则（PACKAGE/UID）并非三内核都支持——sing-box 两者支持；Mihomo UID 支持、PACKAGE 为 PROCESS-NAME 近似；
**Xray 不支持 PACKAGE/UID 路由规则（仅 VpnService 分应用白名单/黑名单可用）**。Xray 的 PA-XR 验收应验证“不支持组合明确报错不启动”，
而不是期待 PACKAGE/UID 分流成功；VPN 分应用（PV）三内核通用。

| item-id | 项目 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| PA-SB | sing-box 按应用路由规则 | 1) 规则模式添加 `PACKAGE`/`UID` 规则，指定测试包名到明确出站；2) 分别用命中包与未命中包访问出口 IP 检测（或看日志/连接列表进程）；3) 核对命中包走指定出站、未命中走默认；4) 导出日志定位包名命中/出站行 | 规则命中包出站正确，未命中走默认；日志可定位包名/UID 规则命中 | 两个应用出口对比截图 + 日志 + 配置预览 | 未实测 | `evidence/TBD/PA-SB/` | 单测（PACKAGE/UID 规则生成）；旧真机日志仅 sing-box 包名命中 |
| PA-MH | Mihomo 按应用路由规则 | 1) 规则模式添加 UID 规则到明确出站；2) 如需测试 PACKAGE→PROCESS-NAME 近似映射，单独记录其限制与命中结果；3) 分别用命中/未命中包访问并核对出口或日志 | UID 分流正确；PACKAGE 近似行为按矩阵 PARTIAL 明确记录，不把近似当成完整支持；日志可定位 | 两个应用出口对比截图 + 日志 + 配置预览 | 未实测 | `evidence/TBD/PA-MH/` | 矩阵单测；Mihomo 引擎单测；真机未测 |
| PA-XR | Xray 按应用路由规则（负向） | 1) 在 Xray 内核下添加 PACKAGE/UID 规则并尝试连接；2) 记录生成期明确错误（矩阵 `rule.package`/`rule.uid` 不支持）；3) 确认不启动、不回退直连；4) 分应用需求改用 PV-XR 的 VpnService 分应用验证 | Xray PACKAGE/UID 规则生成期明确报错、不启动；不得静默丢弃规则；VPN 分应用另行验证 | 错误截图/文本 + 日志无启动 + 配置预览 | 未实测 | `evidence/TBD/PA-XR/` | 矩阵单测；Xray 生成器单测；真机未测 |
| PV-SB / PV-MH / PV-XR | VPN 分应用白名单/黑名单（三内核各一次） | 1) 设置→分应用 VPN 选白名单或黑名单，勾选测试 App；2) 连接并分别验证勾选/未勾选 App 是否进入隧道（出口 IP 或日志有无该 UID/包名流量）；3) 各内核重复 | 白名单仅勾选 App 进隧道；黑名单勾选 App 绕过；与“按应用路由规则”互不混淆（VpnService 层，与内核无关） | 设置页截图 + 两 App 出口对比/日志 | 未实测 | `evidence/TBD/PV-SB/`、`PV-MH/`、`PV-XR/` | 单测/清单检查；三内核真机未测 |
| FK-SB / FK-MH / FK-XR | FakeIP 域名规则（三内核各一次） | 1) 开启 FakeIP（sing-box dns fakeip / Mihomo enhanced-mode fake-ip / Xray fakeDns+sniffing destOverride）；2) 添加域名规则（如 `DOMAIN-SUFFIX example.com` 指定出站）并确保该域名需经 FakeIP 解析；3) 访问该域名，核对规则按域名命中而非按假 IP 落入 `ip_is_private`/错误出站；4) 导出日志定位 fakeip/域名规则命中（如 `198.18.x.x`、fakeip domain 还原） | 域名规则生效；FakeIP 地址不导致规则误判/绕过；解析与出站符合预期 | 访问结果 + 日志 fakeip/规则行 + 配置预览 | 未实测 | `evidence/TBD/FK-SB/`、`FK-MH/`、`FK-XR/` | 单测（FakeIP 豁免顺序/配置生成）；真机未测 |
| BL-SB / BL-MH / BL-XR | 绕过局域网（三内核各一次） | 1) 开启“绕过局域网”（bypassLan）并保持代理连接；2) 从设备访问局域网受控主机（私有 IP），确认直连成功且不走代理；3) 对照关闭 bypassLan 时行为；4) 日志定位私有地址直连规则（sing-box `ip_cidr` 私网段 / Mihomo `IP-CIDR` / Xray `ip` 列表，三核同一 `LanBypassRules`：RFC1918 + 链路本地） | 私有地址直连成功、不经过代理节点；**仅规则模式生效**（全局/直连不生成 bypassLan） | 局域网访问结果截图/输出 + 日志 + 配置预览 | 未实测 | `evidence/TBD/BL-SB/`、`BL-MH/`、`BL-XR/` | 单测（私网段生成/顺序）；真机未测 |

### 3.7 不支持组合：明确报错、不启动（负向）

**步骤（通用）**
1. 在应用内构造/选择目标不支持组合（节点/传输/协议/链式/规则/规则集/出站引用）；
2. 尝试连接/生成配置；
3. 记录 UI 报错内容（`ConfigMessage.code@path`、message/hint），确认可读且**不泄露凭据**；
4. 确认应用**未启动内核/未建立隧道**：连接状态仍为停止/失败，无 started 日志，无新增网络流量；
5. 导出日志与截图（配置预览/错误页），确认没有静默丢弃节点、改语义或回退直连。

> 代码侧现状：E 线 `EngineCapabilities` 矩阵校验（矩阵单测，数量以 1.0.8 测试结果为准）已合并；Mihomo/Xray 生成器先跑矩阵并返回 Failure；sing-box 由既有 `ConfigGenerator.validateProfile` 等字段校验兜底（sing-box 生成器尚未直接改动为矩阵调用，行为仍需真机逐项验证）。
> 真实设备上的“不启动”证据仍需按上述步骤采集，不能只引用单测。

| item-id | 不支持组合 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| UN-SB-XHTTP | sing-box + XHTTP 节点 | 选择 XHTTP 节点并以 sing-box 连接 | 明确报错（不支持传输），不启动，不回退其他传输/直连 | 错误截图 + 日志无 started + 配置预览/错误文本 | 未实测 | `evidence/TBD/UN-SB-XHTTP/` | 单测 `unsupportedXhttpIsRejectedOnlyWhenUsed`；矩阵标注 sing-box ❌ |
| UN-SB-VLESSENC | sing-box + VLESS Encryption 节点 | 选择 VLESS encryption 非 none 节点并以 sing-box 连接 | 明确报错，不启动，不静默把 encryption 当 none | 错误截图 + 日志 | 未实测 | `evidence/TBD/UN-SB-VLESSENC/` | core-link 单测；矩阵 sing-box ❌ |
| UN-SB-TSUBASA | sing-box + tsubasa 预留节点 | 选择 tsubasa 节点并连接 | 明确报错（预留协议不支持），不启动 | 错误截图 + 日志 | 未实测 | `evidence/TBD/UN-SB-TSUBASA/` | 单测；`EngineGoldenTest` 三内核拒绝用例 |
| UN-MH-MATRIX | Mihomo + 矩阵不支持的组合（例：AnyTLS/Naive/XHTTP/ECH、PROTOCOL 规则、`.srs` 规则集、链式组跳等） | 按 `EngineCapabilities` 矩阵逐条构造 Mihomo 不支持项，逐条连接/生成 | 每条都返回带 path 的明确错误；不启动；不静默丢弃/改语义/回退直连；错误不泄凭据 | 每条错误截图/文本 + 日志 + 矩阵对照清单 | 未实测 | `evidence/TBD/UN-MH-MATRIX/` | `EngineCapabilitiesTest`（已合并）；Mihomo 生成器单测；真机未测 |
| UN-XR-MATRIX | Xray + 矩阵不支持的组合（例：Hysteria1/TUIC/AnyTLS/Naive/SSH、PACKAGE/UID、invert、`.srs` 规则集、链式组跳、HTTP/H2/QUIC 传输等） | 同 UN-MH-MATRIX（Xray 列） | 同上 | 同上 | 未实测 | `evidence/TBD/UN-XR-MATRIX/` | `EngineCapabilitiesTest`；Xray 生成器单测；真机未测 |
| UN-ANY-CHAIN | 三内核链式非法组合：少于两跳 / 缺失跳 / 重复跳 / 自引用 / 环 / 分组跳位置非法 / 节点禁用 / 节点 detour 冲突 | 分别构造并选中/引用该链式组连接 | 生成期报错（`CHAIN_*`、`DETOUR_*` 等），不启动，不回退直连/不截断链 | 每种错误截图/文本 + 日志 | 未实测 | `evidence/TBD/UN-ANY-CHAIN/` | A 线 + 三内核生成器单测（已合并）；真机未测 |
| UN-ANY-RULESET | 三内核规则集缺失 / 非法规则值（CIDR/端口/UID/协议/正则/空值等）/ `.srs` 在不支持内核上 | 配置引用未缓存 `.srs`（sing-box）或 `.srs`（Mihomo/Xray 应报不支持）、非法规则值并连接；Mihomo/Xray 内置 GEOSITE/GEOIP 场景按 3.4 单独验证 | 生成期明确报错（`RULESET_MISSING`/`INVALID_RULE`/`ERROR_UNSUPPORTED_*` 等），不启动；不静默跳过规则 | 错误截图/文本 + 日志 | 未实测 | `evidence/TBD/UN-ANY-RULESET/` | 单测（三内核生成器与矩阵已合并）；真机未测 |
| UN-ANY-OUTBOUND | 三内核规则引用不存在/被禁用节点或分组、文件夹组作规则出站、标签冲突 | 配置后连接 | 生成期明确报错（`MISSING_OUTBOUND`/`GROUP_NOT_OUTBOUND`/`DUPLICATE_TAG` 等），不启动 | 错误截图/文本 + 日志 | 未实测 | `evidence/TBD/UN-ANY-OUTBOUND/` | 单测 |

### 3.8 覆盖安装旧数据完整保留

| item-id | 场景 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| UP-1 | 旧版本 → 1.0.8 覆盖安装 | 1) 设备先安装旧版签名 APK（1.0.6 或 1.0.7），构造并记录数据：节点（含凭据）、分组、CHAIN（如有）、规则、DNS、设置、订阅、应用锁 PIN、备份文件、日志/统计；2) 记录旧版 versionName/versionCode/APK SHA-256；3) 用**同签名** 1.0.8 APK 执行覆盖安装（`adb install -r` 或系统安装器，记录命令输出/截图）；4) 启动新版，逐项核对数据完整保留；5) 升级后可正常连接并生成配置；6) 记录升级前后版本与 APK 路径/ABI | 覆盖安装成功（签名校验通过、versionCode 递增）；旧数据完整保留；应用启动正常、连接可用（**目前未验证**） | 安装命令输出 + 升级前后数据页面截图 + 日志 + APK 清单（`apk-inventory.sh`） | 待用户真机验收 | `evidence/TBD/UP-1/` | 1.0.7 三 ABI APK 为历史已构建/验签包；1.0.8 APK 已由干净 clone（commit d97c43a）构建并复制手机（`/sdcard/Download/DSH-Go/YUY-Box-1.0.8-arm64-v8a-release.apk`），但未做真机覆盖安装；1.0.6/1.0.7/1.0.8 仅同签名、versionCode 递增，**覆盖安装未真机验证**；旧版数据与签名历史来自 v1.0.1 记录 |
| UP-2 | 旧版备份 → 新版恢复 | 1) 用旧版导出加密备份文件（记录路径/校验和）；2) 新版应用内执行恢复预览，核对差异与安全字段默认不导入策略；3) 确认恢复后节点/分组/规则/设置/订阅可用且备份文件未损坏 | 恢复预览准确列出差异；安全字段默认不导入；恢复后数据完整可用；不崩溃 | 恢复预览截图 + 恢复后数据截图 + 日志 | 未实测 | `evidence/TBD/UP-2/` | core-backup 单测；真机未测 |

### 3.9 三内核版本展示与日志头

| item-id | 场景 | 步骤 | 期望 | 取证方式 | 当前状态 | 证据路径占位 | 补充验证 |
|---|---|---|---|---|---|---|---|
| VER-UI | 三内核版本展示 | 打开设置/关于页，记录展示的内核版本与当前选择；逐个切换内核后复核展示更新 | 展示三内核钉版版本（sing-box 1.14.11、Mihomo v1.19.0、Xray v26.9.30）与当前选择一致；不串版本/不写死错误版本 | 各页面截图（含版本号文本） | 未实测 | `evidence/TBD/VER-UI/` | F 线已实现设置页/关于页展示与默认内核；`KernelVersionContractTest`；真机截图未取 |
| VER-LOG | 三内核启动日志头 | 分别以三内核启动连接，导出日志，检查启动日志头 | 日志头包含内核标识与钉版版本（`engine=<wire> version=<version>`），与实际运行内核一致；切换内核后日志头随之更新；不出现旧内核版本/重复头 | 三份日志导出（标出日志头行）+ 截图 | 未实测 | `evidence/TBD/VER-LOG/` | 代码/单测：`ServiceState.engineTag`/`pinnedVersion`、`EngineTrafficAndLogTest` 等；真机日志未取 |
| VER-CI | 构建/CI 三内核版本断言 | 运行版本断言/CI 构建步骤，记录输出；版本断言脚本与 CI 工作流已实现 | 构建脚本/CI 断言三内核钉版版本通过，并记录产物校验和 | 命令输出/CI 日志/构建产物信息 | 未实测 | `evidence/TBD/VER-CI/` | 仓库有 `scripts/assert-kernel-versions.sh`、`assert-kernel-aars.sh`、`verify-apk-abis.sh` 与 workflow；**本次未提供 CI 完整运行/断言输出**；容器内构建记录见 1.1，但未归档为验收证据 |

### 3.10 1.0.8 用户真机验收清单（18 格 + 关键修复项，全部 `待用户真机验收`）

> **本节不是通过记录**。当前没有任何 1.0.8 真机证据，以下状态全部为 `待用户真机验收`。
> 每个 item 的证据仍按第 2 节要求放入 `evidence/TBD/<item-id>/`，并填写 `run-meta.md`（APK SHA-256、versionName/versionCode、设备、Android API、commit）。
> 未做或无法复现的项写 `未实测`/`环境限制`，禁止用单测/golden/构建代替。

#### 3.10.1 18 格核心矩阵（三内核 × 6 场景）

**统一前置**：安装同一份同签名 1.0.8 APK；准备真实 sing-box/Mihomo/Xray 节点各至少 1 个、可控国内/国外域名或 IP、局域网主机、测试包名；每项导出应用内脱敏日志与配置预览。

**场景步骤与预期日志关键字**：

| 场景 | 步骤 | 预期（日志/界面关键字） |
|---|---|---|
| 1. 冷启动 | 强制停止应用后打开并连接；保持 60 秒不改配置；导出日志 | 有 `===== PROCESS START pid=` 与 `engine=<wire> version=<version>`；有 `tunnel started: tun=`；60 秒内无重复 `reload requested`/`sing-box reload finished` 风暴；**无 `invalid fakeDNS setting`、无 `get default log level: invalid argument`**（详见补充项） |
| 2. 绕过大陆 开/关 | 规则模式先开 bypassCn 连接，再关 bypassCn 重载；分别访问国内直连目标与国外代理目标；查看配置预览 | 开启时配置预览/命中日志出现 `geosite:cn`/`GEOSITE,cn`/`GEOIP,cn` 与 `bypass-cn` 语义；关闭后不再生成这些绕过规则；大陆流量直连、国外流量走节点；无回退直连 |
| 3. 国内直连 / 国外代理 | 开启 bypassCn，分别用国内直连域名和国外域名对比出口 IP（ipwho.is/受控探测）；记录日志出站 | 国内目标出口=本地直连、国外目标出口=节点；规则命中/出站行可定位；配置预览没有把 FakeIP 或国内域名误送代理 |
| 4. DNS 不泄漏 | 开启 FakeIP 与 bypassCn，访问国外域名与国内域名；导出日志与配置预览 | 国外域名经代理 DNS/按配置，国内域名走直连 DNS；直接域名 DNS 不出现走代理泄漏；Mihomo 无 `DNS_BOOTSTRAP_INVALID`，`default-nameserver` 为纯 IP UDP/TCP；Xray FakeIP 配置有 `sniffing`、`metadataOnly=false`、`routeOnly=false`；出现 `route(dns-fakeip)` 属正常，缺失 FakeIP 不应把 `198.18/2001:2` 发给节点 |
| 5. UDP | 经 VPN 做 QUIC/HTTP3 或 DNS over UDP 探测；导出日志 | UDP 转发/直连成功；有对应 UDP 入站与出站日志；Xray 原生 `tun` inbound 路径下仍可用 |
| 6. 按应用路由 | 按内核能力配置 PACKAGE/UID 或 PROCESS-NAME 规则；用命中/未命中 App 访问并对比；Xray 额外测试“不支持组合” | sing-box 日志 `found package name`/命中出站正确；Mihomo UID 生效、PACKAGE 近似标注 PARTIAL；**Xray 生成期明确报错 `UNSUPPORTED_RULE`（PACKAGE/UID），不启动、不回退直连**；若 `procfs` 回退未命中，应记录“能力未证实”，不得写成通过 |

**18 格清单（逐格状态均为待用户真机验收）**：

| # | 场景 | sing-box 1.14.11 | Mihomo v1.19.0 | Xray v26.9.30 |
|---|---|---|---|---|
| 1 | 冷启动 | CS-SB，待用户真机验收 | CS-MH，待用户真机验收 | CS-XR，待用户真机验收 |
| 2 | 绕过大陆开/关 | BC-SB，待用户真机验收 | BC-MH，待用户真机验收 | BC-XR，待用户真机验收 |
| 3 | 国内直连/国外代理 | CN-SB，待用户真机验收 | CN-MH，待用户真机验收 | CN-XR，待用户真机验收 |
| 4 | DNS 不泄漏 | DNS-SB，待用户真机验收 | DNS-MH，待用户真机验收 | DNS-XR，待用户真机验收 |
| 5 | UDP | UDP-SB，待用户真机验收 | UDP-MH，待用户真机验收 | UDP-XR，待用户真机验收 |
| 6 | 按应用路由 | PA-SB，待用户真机验收 | PA-MH，待用户真机验收 | PA-XR，待用户真机验收 |

#### 3.10.2 1.0.8 关键修复补充项（同样待用户真机验收）

| item-id | 场景 | 步骤 | 预期日志关键字 / 结果 | 状态 |
|---|---|---|---|---|
| G-ABORT | 守卫启动失败/超时 abort | 在旧连接运行中触发切内核，使守卫无法就绪（例如临时限制应用后台启动/通知权限后切内核；无法稳定复现则记 `环境限制`） | UI 出现 `切内核失败：...`；日志 `[ENGINE] engine switch aborted: 守卫 VPN 未在 2.5 秒内就绪...` 或 `无法启动防泄漏守卫 VPN`；旧连接保留、不直连；`[guard]` 不得被主动停止后放行 | 待用户真机验收 |
| G-TIMEOUT | 守卫 8 秒后持续阻断 | 守卫已建立但新进程/新引擎未接替（可在开发构建或系统限制下复现；不可复现记 `环境限制`） | 8 秒后日志 `[guard] guard VPN still blocking after timeout; waiting for user retry/stop (no direct passthrough)`；通知“YUY-Box 已阻断网络以防直连”；守卫**不自动退出**，出口探测失败/无直连；用户手动停止或重试后恢复 | 待用户真机验收 |
| G-SWITCH | 切内核守卫/文件锁/单卡片 | 运行中在 sing-box/Mihomo/Xray 间切换两次以上，记录最近任务与日志 | `[ENGINE] guard VPN ready; proceeding with process restart`、`[ENGINE] process restart requested...`、`[ENGINE] killing old process...`、新进程 `===== PROCESS START`、`tunnel started`；`[guard] guard VPN established`；最近任务只保留一张 YUY-Box 卡片（`finish()` 路径）；无闪退 | 待用户真机验收 |
| E-SELECT | 切节点 | 三内核下分别切换不同节点；组内切换后再 reload/重启核对选中项 | sing-box/Mihomo 组内切换走 `selectOutbound`，不重建隧道；Xray 无 selector 时固定当前成员并说明；Mihomo 出现 `store-selected=false` 回退提示；无闪退、无旧节点残留出站 | 待用户真机验收 |
| E-RELOAD | 同内核 reload | 保持连接切路由模式/规则/DNS（TUN 参数不变）触发 reload；记录隧道/流量/日志 | `reload requested: source=ACTION_RELOAD`、`reload finished: source=ACTION_RELOAD, tunnel=(tun...)`；TUN 保持、会话流量连续、无 reload 自激/日志重复；Mihomo reload 期间不出现本机直连出口 | 待用户真机验收 |
| E-STOP | 停止代理 | 三内核各连接后手动停止，再重新连接；查看通知/最近任务/日志 | 状态 `STOPPED`、TUN/守卫/前台通知释放、无闪退；无残留 `guard` 阻断；再次连接可恢复且不使用旧 TUN | 待用户真机验收 |
| B-FP | TUN 参数变化明确拒绝 reload | 保持 VPN 连接，修改 MTU、IPv6 模式、分应用或 DNS 后触发 reload | 日志/UI 出现 `TUN 参数已变化...本次 reload 已拒绝，旧配置继续运行。请断开后重新连接以重建 TUN`；旧连接仍可用；**无第二轮 reload**；断开重连后新参数生效 | 待用户真机验收 |
| XR-ACCEPT | Xray 启动/access 日志 | 用 Xray 连接并访问受控目标，导出日志 | 无 `invalid fakeDNS setting`；access tail 出现 `accepted` 或 `[tun-in >>` 路由/连接行；stats 流量增长；FakeIP 开时配置含 `metadataOnly=false` | 待用户真机验收 |
| SB-NOINVAL | sing-box 控制通道零 `invalid argument` | sing-box 连续 3 次冷启动 + 2 次 reload，导出日志 | `get default log level: invalid argument` 出现 0 次；`context canceled` 不再触发重新连接/重复 reload；每次启动 `tunnel started` 合理出现，无 reload 风暴 | 待用户真机验收 |
| GEO-OFFLINE | 断网/飞行模式无 geodata 下载 | 飞行模式下（或阻断网络）冷启动/重载 Mihomo/Xray 并开 bypassCn；另检查配置预览 | 不尝试在线下载 geodata；首次日志 `[geodata] provisioned offline geodata`，后续不再需要下载；配置含 `geo-auto-update: false`；若资产损坏则 `[geodata] failed to provision bundled geodata` 并拒绝启动、不静默直连 | 待用户真机验收 |
| GEO-WRONG | geodata 损坏 fail-closed | 在开发构建/受控环境篡改 `files/geosite.dat` 后启动 | 日志 `离线 geodata SHA256 校验失败：...拒绝以损坏数据启动...`；Mihomo/Xray 不启动；不得回退直连 | 待用户真机验收 |
| XR-FAKEIP | Xray FakeIP 与缺失记录 | 开启 FakeIP 连续连接；再切到其他内核/重启后观察旧 fakeIP 域名访问；导出日志 | 配置：`fakeDns` 的 `ipPool/poolSize`、sniffing、`metadataOnly=false`、fakeIP 段 blackhole；缺记录日志限频（5 秒）；用户 IP-CIDR 指 FakeIP 段 DIRECT 应被 `FAKEIP_RANGE_DIRECT` 拦截；Mihomo 开启 FakeIP 时记录缺失不保证不发假 IP；无 `invalid fakeDNS setting`；**未证实项不得写通过** | 待用户真机验收 |
| F-PROCFS | procfs 能力未证实 | 在目标 Android 版本上启用 sing-box 按应用规则，制造 getConnectionOwnerUid 失败；观察 owner 日志与路由命中 | 有 `[owner] procfs fallback matched uid=...` 或明确未命中；按应用命中与日志一致；若 /proc 受限则记为“能力未证实/环境限制”，不得据此宣称通过 | 待用户真机验收 |
| F-FAKEIP-X | FakeIP 跨内核限制 | FakeIP 开启下 Xray→sing-box/Mihomo 切换后访问旧域名，导出日志 | 旧 fakeIP 缺记录日志 5 秒限频（带 `suppressed=`），不静默改走错误出站、不直连；连接失败可重试；Xray 无持久化如实记录 | 待用户真机验收 |
| G-IPV6 | IPv6 关/自动/开 | 分别在 IPv6 关、自动（在仅有 IPv4 的 Wi-Fi 与有全局 IPv6 的网络各一次）、开三档连接并导出日志/配置预览 | 关闭：`IPv6 mode=disabled by setting...AAAA queries return empty NOERROR`；自动：`IPv6 mode=auto (configured, effective=enabled 或 disabled...)`，`[ENGINE] active config prepared: ... ipv6Configured=auto ipv6Effective=...`；开启：`IPv6 mode=enabled by setting...`；TUN 地址/路由与 effective 一致 | 待用户真机验收 |
| E-STORE | GLOBAL/store-selected 提示 | 在 Mihomo 模式下切全局/规则，组内手动选节点后 reload/重启；导出日志与 UI 提示 | GLOBAL 首启日志 `Mihomo GLOBAL 模式已落地选中出站：...`；规则模式 `Mihomo 规则/直连模式已生效...`；UI 出现 `store-selected=false：reload/重启后组内手动选择会回到配置顺序首节点` 提示；组内选择行为与提示一致 | 待用户真机验收 |
| C-LOG | 1 MiB 轮转/清空/导出 | 让 Xray 产生 >1 MiB access/error（或开发构建注入），执行清空与导出 | Xray access/error 每文件 ≤1 MiB（完整消费后截断）；清空后源文件被清；导出含历史进程日志、`LOG FILE` 边界与脱敏后内容；应用 `files/logs` 仍 ≤3 份 | 待用户真机验收 |
| UP-108 | 1.0.8 覆盖安装 | 从 1.0.6/1.0.7 同签名覆盖安装 1.0.8，核对节点/分组/规则/订阅/设置/应用锁/备份 | 安装成功、versionCode 递增、数据保留、可连接；**未验证前不得写通过** | 待用户真机验收 |

### 3.11 1.0.9 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。`mcp__phone__android_shell` 在本环境返回 disabled，无法自动覆盖安装；以下全部需用户真机安装 1.0.9 后验收。

**1.0.8 真机手动证据（用户设备，2026-12-28）**：三核手动连接后数据面可通；两次切内核（Xray→Mihomo、Mihomo→Xray）新进程已启动、守卫 VPN 持续黑洞、主窗口未回前台、手动打开 App 才 `startEngine`。本记录仅作为 1.0.9 根因与修复输入，不把 1.0.8 写成通过。

| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| AR-109 | 切内核自动恢复 | 连续切 sing-box→Mihomo→Xray→sing-box… 共 6 次，全程不手动打开 App；每次 10 秒内自动恢复有网、窗口自动弹回、最近任务单卡片、出口不直连（守卫阻断期间无直连）；每次日志有 `startEngine` 且无 `guard VPN still blocking after timeout` | 待用户真机验收 |
| AR-109-FAIL | 守卫失败/通知重试 | 构造引擎启动失败：守卫保持阻断+通知「切换内核中，已阻断防直连」，点通知/重试按钮可打开 App 或重试；不静默直连、不无限黑洞无提示 | 待用户真机验收 |
| NT-109 | 详细通知 | 三核各连接一次：标题当前节点（无节点 YUY-Box）、第一行速度、展开三行（总量/内核·路由·绕过大陆·时长/失败原因）、系统计时递增、按钮断开/切换模式/重试、切模式真生效或显示原因、断开真断开、STOPPED 无通知、锁屏不露节点名、LOW 不响铃不震动 | 待用户真机验收 |
| NT-109-GUARD | 切内核期间通知 | 切内核期间通知显示「切换内核中，已阻断防直连」；恢复后自动变回详细版 | 待用户真机验收 |
| IC-109 | 新图标 | 桌面/应用抽屉/最近任务/设置应用列表/通知栏小图标均为新图标；圆形、圆角、水滴遮罩下脸和盒子不被裁；主题 monochrome 可辨认；旧盾牌不再出现 | 待用户真机验收 |
| XR-URL-109 | Xray URL 测速 | Xray 连接日本大阪点 URL 测速出真实延迟并进延迟历史/曲线并标注应用层；链式显示端到端；断开后测速明确失败「请先连接后测速」不报假数；非当前节点明确失败；Xray 不支持逐跳提示；sing-box/Mihomo 测速不回退；错误不露 `p_...` | 待用户真机验收 |
| UP-109 | 1.0.8→1.0.9 覆盖安装 | 从已安装 1.0.8 同签名覆盖安装 1.0.9（versionCode 10009），旧数据/节点/设置/应用锁保留、启动正常、可连接 | 待用户真机验收 |

### 3.12 1.0.10 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。1.0.9 真机反馈：全局/规则切直连后旧 FakeIP 连接 5 秒超时；1.0.10 已按 A 项修复。`mcp__phone__android_shell` disabled，无法自动覆盖安装。

| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| FP-1010 | FakeIP 切直连持久化 | 三核各测：全局打开 iplark.com，切直连不刷新页面继续能加载/刷新能开；规则切直连同理；旧 198.18/15 连接不再 5 秒直连超时；无映射假 IP 快速拒绝（浏览器重查 DNS）；Xray 重载后嗅探/blackhole 行为符合预期 | 待用户真机验收 |
| NT-1010 | 通知代理/直连拆分 | 三核连接产生代理+直连流量：通知正文两行「代理 ↑↓ / 直连 ↑↓」，展开有各自会话总量；某内核拿不到拆分数据时只显示总速度，不冒充代理速度；切模式失败原因进 contentText | 待用户真机验收 |
| TR-1010 | 节点累计流量 | 连节点跑一段流量卡片右下角数字增长；断开重连/切内核/重启 App 后累计不清零；换节点旧数字保留、新节点独立；链式每跳计入各自节点；改名/订阅更新不丢；删节点清理；长按单节点重置、设置重置全部；无数据节点显示「—」；通知格式与卡片一致 | 待用户真机验收 |
| AU-1010 | 审计修复 | 通知栏切模式 reload 失败时设置/通知/实际运行模式均回滚（不假成功）；引擎起来但无 TUN 时置 FAILED+失败通知且守卫保持阻断；失败通知锁屏不露详情；monochrome 图标在 66dp 安全圆内 | 待用户真机验收 |
| IC-1010 | 图标/主题补充 | 圆形/圆角/水滴遮罩下脸和盒子不被裁；主题 monochrome 轮廓可辨；桌面/抽屉/最近任务/设置列表/通知小图标均为新图标 | 待用户真机验收 |
| UP-1010 | 1.0.9→1.0.10 覆盖安装 | 从已安装 1.0.9 同签名覆盖安装 1.0.10（versionCode 10010），旧数据/节点/设置/应用锁/节点累计流量保留、启动正常、可连接 | 待用户真机验收 |

### 3.13 1.0.11 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。1.0.10 真机反馈：Mihomo→Xray 切内核自动恢复 8.6 秒超时/守卫 still blocking/无 auto-restore 日志；1.0.11 已修复。`mcp__phone__android_shell` disabled，无法自动覆盖安装。

| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| AR-1011 | 连续切内核自动恢复 | 连切 sing-box→Mihomo→Xray→sing-box… 共 6 次，全程不手动打开 App；每次 10 秒内自动恢复有网、窗口自动弹回、单卡片、无直连；日志每次有 trampoline auto-restore ACTION_START→auto-restore status=started，无 guard still blocking 超时 | 待用户真机验收 |
| NT-1011 | 折叠两行/展开通知 | 三核各连一次：折叠/锁屏直接显示代理/直连两行速度（拆分不可用只显示总速度）；展开显示总量/meta/时长/节点/错误；断开/切换模式/重试按钮可点；锁屏 publicVersion 不露节点名/详情；LOW 静默 | 待用户真机验收 |
| FP-1011 | FakeIP 快速拒绝 | 三核：全局/规则打开 iplark.com 切直连旧页面继续加载/刷新；无映射 198.18/15 快速拒绝（不 5 秒直连）；Mihomo direct/global 也拒绝不存在映射；sing-box reject 规则不误伤有映射连接 | 待用户真机验收 |
| AT-1011 | 通知归因/拆分一致性 | 仅代理流量/直连无流量时只显示总速度（不把总流量算代理）；双方都有数据才显示两行；reload/切内核后代理+直连总量≤会话总量且无负值/跳变 | 待用户真机验收 |
| TR-1011 | 订阅换 ID 迁移/日志 | 订阅刷新导致节点 ID 变化后累计流量随 idMap 保留/合并，旧 ID 清理；恢复旧会话路径无 TUN 置 FAILED+通知且守卫阻断；Xray 日志 Info/Debug 不标 WARN；同连接同内容重放只记一次，不同连接/内容保留 | 待用户真机验收 |
| UP-1011 | 1.0.10→1.0.11 覆盖安装 | 从已安装 1.0.10 同签名覆盖安装 1.0.11（versionCode 10011），旧数据/节点/设置/应用锁/节点累计流量保留、启动正常、可连接 | 待用户真机验收 |

### 3.14 1.0.12 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。1.0.11 真机日志：跳板等待 5 秒（restore status=requested attempt=50）、Mihomo 停机未释放 2080、通知展开次要文字对比度、全局/直连折叠仍一行；1.0.12 已修复。`mcp__phone__android_shell` disabled，无法自动覆盖安装。

| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| AR-1012 | 连切三核自动恢复 | 连切 sing-box→Mihomo→Xray→sing-box… 共 6 次，每次发起→started ≤2 秒、不手动打开、窗口自动弹回、单卡片、无直连、日志无 attempt=50（应 ≤attempt=9 或 direct service-ack），有 auto-restore→started | 待用户真机验收 |
| MP-1012 | Mihomo 释放 2080/端口预检 | 三核各启停一次后立刻 bind 2080 成功（或开 NekoBox 成功）；若 2080 被占用则启动失败并明确提示端口/占用方/处理建议，不静默；Mihomo stop 错误上抛 | 待用户真机验收 |
| NT-1012 | 通知对比度/折叠两行 | 锁屏+下拉、浅色+深色四组合：总量 textColorPrimary 13sp，meta/Chronometer/节点 70% 主题色 13sp；折叠恒两行代理/直连（global/direct/rule 仅一侧有流量时另一侧 0）；publicVersion 脱敏 | 待用户真机验收 |
| UP-1012 | 1.0.11→1.0.12 覆盖安装 | 从已安装 1.0.11 同签名覆盖安装 1.0.12（versionCode 10012），旧数据/节点/设置/应用锁/节点累计流量保留、启动正常、可连接 | 待用户真机验收 |

### 3.15 1.0.13 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。`mcp__phone__android_shell` disabled，无法自动覆盖安装；1.0.13 重点真机项待用户截图/复测。

| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| NT-1013 | 通知折叠加标题/对比度 | 锁屏+下拉各一张真机截图（深色+浅色）：折叠「[分组] 节点名」15sp bold + 两行速度 14sp/3dp/padding 4dp 不裁剪；展开标题16sp/正文总量14sp；#FFFFFF/#B3FFFFFF；按钮/总量/脱敏不变；被裁先降行距/padding，正文不降回13sp | 待用户真机验收 |
| GD-1013 | 守卫无限黑洞与看门狗 | 切内核后立即锁屏（跳板未 resume）：旧进程不自杀/解锁恢复；守卫 8s 超时自动重发 ACTION_START 每 8s 最多 5 次，耗尽保持阻断+通知；绝不自动放行直连；新引擎接管取消看门狗 | 待用户真机验收 |
| RP-1013 | reload 端口预检 | 运行中改 localSocksPort 到占用端口：reload 拒绝、错误明确、旧配置/隧道继续运行；改空闲端口成功；localMixed 开关/lanShare 变化预检；Mihomo 真实 bind 失败上抛 | 待用户真机验收 |
| AT-1013 | 归因自检 | 规则模式运行>30s、总流量>0 且 direct 恒 0：降级一行总速度并打 WARN（限频）；direct 有数据后恢复两行；global/direct 仍两行 | 待用户真机验收 |
| LG-1013 | 日志级别/ANSI | Xray 出站失败显示 WARN，普通 Info/Debug 不变；导出日志无 ESC 彩色码、中文/换行/脱敏正常 | 待用户真机验收 |
| UP-1013 | 1.0.12→1.0.13 覆盖安装 | 从已安装 1.0.12 同签名覆盖安装 1.0.13（versionCode 10013），旧数据/节点/设置/应用锁/节点累计流量保留、启动正常、可连接 | 待用户真机验收 |

### 3.16 1.0.14 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

| item-id | 项目 | 步骤/期望 | 状态 |
|---|---|---|---|
| AT-1014 | 滑动窗口归因 | 关绕过大陆规则模式只刷国外站>30s：direct=0、总增量>100KiB、窗口30s 应降级一行+WARN；访问直连站后恢复两行；诊断日志含窗口总/direct/采样；旧代次事件不串入 | 待用户真机验收 |
| LS-1014 | lanShare 同端口 reload | 运行中同端口切 lanShare false↔true 成功不误拒；改占用端口拒绝且旧配置不断；改空闲端口成功 | 待用户真机验收 |
| NC-1014 | 通知浅深字色 | 系统浅色下拉深字、系统深色白字；锁屏+下拉四组合；锁屏 publicVersion 脱敏 | 待用户真机验收 |
| TCP-1014 | TCP 测速 protect | sing-box 连接大阪节点 TCP 测速为几十 ms 量级、与断开接近；批量有区分度；protect 失败显示失败而非假低延迟 | 待用户真机验收 |
| PW-1014 | 省电 | 息屏30分钟日志 power/notification/poll interval 符合 1s→10s/退避；亮屏速度1s；无 WakeLock；停止/切换日志无丢失 | 待用户真机验收 |
| UP-1014 | 1.0.13→1.0.14 覆盖安装 | 同签名覆盖安装 v1.0.14，数据/节点/设置/累计流量保留、可连接 | 待用户真机验收 |

### 3.17 1.0.15 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。1.0.15 当前状态：**已合并 main（`f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft；Actions run 52301218166：redaction / build / Attach signed APKs to GitHub Release 全部 success）；干净 clone 最终验证（commit `4467f73`）单测 830、构建成功、签名/验签通过，但**没有任何 1.0.15 真机通过证据**。`mcp__phone__android_shell` disabled，无法自动覆盖安装。

| item-id | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| HL-1015 | 节点健康检查/故障转移 | 连接单节点（SELECTOR/未分组）→关闭节点端口→等 3 次探活（间隔设 15s）→自动切最低延迟节点+通知；日志 `[health]`/`node health` 含失败计数/新节点；`URL_TEST`/`CHAIN` 不接管；切换失败进入冷却并弹出冷却期通知（限频 60s，不刷屏） | 待用户真机验收 |
| HL-1015-COOL | 故障转移冷却/回滚通知/通知重试 | 连续制造切换失败：进入冷却、冷却期通知只出现一次（60s 限频）；SELECTOR 落盘/回滚失败按真实状态通知（`rollbackUnavailable`/`previousTag`，不假报切成功）；健康通知 `postHealthAlert` 失败重试 1 次并 WARN；通知不误报新节点 | 待用户真机验收 |
| LS-1015 | lanShare reload 不误回滚（Mihomo LocalListenProbe） | 运行中同端口切 lanShare false↔true：`/proc/net/tcp(6)` 通配 LISTEN + 属主 uid/inode 命中自身监听，不误判占用、不误回滚；`/proc` 不可读时回退 loopback connect 兜底仍不误回滚；UDP listener 仅 trace 不参与判定 | 待用户真机验收 |
| LG-1015 | 订阅脱敏顺序 | 订阅含 `Authorization: Bearer/Basic`、裸 Bearer/Basic、非 http scheme（`vless://uuid@host?...`）与 http(s) 链接：日志/导出/通知只留 `scheme://host` 或整段 `***`，无 uuid/凭据残留 | 待用户真机验收 |
| IP6-1015 | IPv6 AUTO 跟随 | AUTO 模式切 Wi-Fi/移动网络 IPv6 能力变化→自动重建 TUN；日志 `IPV6_AUTO_FOLLOW`/reload 结果；失败旧会话保留并报错；非 AUTO 不重建 | 待用户真机验收 |
| UP-1015 | App 检查更新 | 低版本包提示发现 1.0.15 并显示更新日志/下载按钮；当前版不提示；断开网络手动检查显示失败原因、自动检查静默 | 待用户真机验收 |
| GD-1015 | geodata 更新/首启下载 | 全新安装无 geodata 首启 Mihomo/Xray 自动下载或离线明确提示 fail-closed；设置显示日期/手动更新；模拟失败旧数据保留；12h Worker；APK 实测 56.9MB；未知 marker 可分类/自愈，已知 marker 损坏仍 fail-closed | 待用户真机验收 |
| SR-1015 | 节点拖拽/应用选择器 | 手动排序长按拖拽松手落盘重启保持；规则选 PACKAGE/UID 从应用列表勾选保存；连接后该应用命中日志 `found package name`/`match`；VPN 分应用搜索多选/清除 | 待用户真机验收 |
| SB-1015 | 订阅失败通知/经代理 | 断网更新失败通知+点击进订阅页+旧节点保留；设置经代理更新需连接+本地入站，关闭时明确失败不回退直连；日志标注 direct/proxy | 待用户真机验收 |
| UP2-1015 | 1.0.14→1.0.15 覆盖安装 | 同签名覆盖安装 v1.0.15，数据/节点/设置/累计流量保留、可连接；已有 geodata 仍可用（1.0.15 已发 Release：https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，可下载 CI 构建的签名 Release 包） | 待用户真机验收 |

### 3.18 1.0.16 用户真机验收清单（全部 `待用户真机验收`，不得写成通过）

> **本节不是通过记录**。1.0.16 最终 HEAD `2f29fb4` 证据（干净 clone 单测 1292；状态：验证完成，已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）），**没有真机通过证据**。下列 6 条骨架条目 + 10 条 A–G 线重点步骤 + §3.18.2 的 K 轮 8 条关注点 + §3.18.3 的 R/S 轮关注点 + §3.18.4 的 T/U/V/W 轮关注点 + §3.18.5 的 Y 轮修正轮关注点均为 `待用户真机验收`。

| item-id | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| RD-1016 | Bearer 脱敏顺序（ConfigRedactor / PersistentLog） | 日志/导出出现 `authorization=Bearer <token>`、`Authorization: Bearer <token>` 或裸 `Bearer <token>` 时：导出文件与界面日志不含真 token（只剩 `***`/`Bearer ***`）；`password=`/`uuid=` 等既有规则无回归 | 待用户真机验收 |
| LS-1016 | lanShare `/proc` 不可读兜底不误报通配 | 运行中同端口开 lanShare 且 `/proc/net/tcp(6)` 不可读：reload 不误回滚；日志/trace 写 `wildcard NOT verified` / `unverified fallback`，不得写 `local mixed listener verified`；`/proc` 可读且通配 LISTEN 时才写 verified | 待用户真机验收 |
| NF-1016 | 通知权限关闭时健康告警替代提示 | 系统关闭 App 通知（或禁用 Alerts 渠道）后触发一次健康检查切换/失败告警：不出现“已投递”日志；主页出现应用内横幅（含标题+告警正文）可“知道了”关闭；日志 WARN 记 `fallback=in-app banner`；重新授权后恢复通知 | 待用户真机验收 |
| SEM-1016 | 模式语义与规则顺序 | RULE 模式下用户规则（如“私有 IP/国内域名→代理”）先于 bypassLan/bypassCn 命中；GLOBAL/DIRECT 不生成用户规则/bypassLan/bypassCn（有 `RULES_IGNORED_ROUTE_MODE` 警告）；三核 final 与 FakeIP 段兜底符合 README「模式语义矩阵与规则顺序语义」；真机日志核对 | 待用户真机验收 |
| UP2-1016 | 1.0.15→1.0.16 覆盖安装 | 同签名覆盖安装 v1.0.16（构建后由主代理提供 APK/Release 链接），数据/节点/设置/累计流量保留、可连接 | 待用户真机验收 |
| STOP-1016 | 守卫停止确认 + 手动停止后开机自连失效 | 运行中手动断开后：日志有 `[guard] stop confirmed (user-stop)` 或 `stopService returned false but guard verified gone`；不出现 STOPPED 但网络仍被守卫黑洞阻断；再开机/后台刷新不会自动恢复连接（日志 `user-stop marker present`），必须手动点连接才恢复；设置页「开机自动连接」文案注明手动停止后需手动连接。若守卫停止未确认（`stop not confirmed`），状态必须是 FAILED 而不是 STARTED/STOPPED | 待用户真机验收 |

#### 3.18.1 A–G 线重点步骤（10 条，日志关键字）

| # | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| 1 | 三核 PACKAGE 规则命中 | 规则模式加 PACKAGE/UID 规则到指定出站，用命中/未命中包分别验证；sing-box 日志 `found package`、Mihomo 进程命中（`find-process-mode: always`，fallback 时警告）、Xray DIRECT 规则翻译为 disallowed 或三选一弹窗 | 待用户真机验收 |
| 2 | bypassCn 开启时分应用不被截胡 | bypassCn 开 + 分应用代理规则：用户规则先于 bypassLan/bypassCn 命中，日志可见规则命中顺序 | 待用户真机验收 |
| 3 | Xray 带 PACKAGE 代理规则降级 | Xray 下 PACKAGE→代理规则：弹三选一降级弹窗（不整份失败），按所选策略生效；取消/不降级应明确报错不启动 | 待用户真机验收 |
| 4 | 规则拖拽排序三核生效 | 规则页拖拽重排落盘（`reorderRules` 双写），重开/重启保持；新规则默认在顶部；三核生成的规则顺序与界面一致 | 待用户真机验收 |
| 5 | 局域网域名可达 / 国内域名直连解析 | LAN 域常驻 + `geosite-cn`→直连 DNS：局域网域名可达，国内域名直连解析（不走代理 DNS） | 待用户真机验收 |
| 6 | IPv6 禁用不泄漏 | IPv6 DISABLED：`::/0 REJECT`、AAAA 空答（HTTPS/SVCB 亦空）、FakeIP range6 不分配/不泄漏 | 待用户真机验收 |
| 7 | 运行中改分应用 / allowBypass | 运行中改分应用或 allowBypass：触发 TUN 重建生效，或明确提示需断开重连（TunFingerprint 拒绝并保留旧配置） | 待用户真机验收 |
| 8 | 停止 / reload 并发不复活 | 快速连续停止/reload：SessionGate/generation 丢弃旧代次，openTun/closeTun 同锁，不出现已停止会话复活 | 待用户真机验收 |
| 9 | 订阅刷新引用不悬空、本地定制保留 | 刷新订阅：节点删除后组/规则引用被清理（无悬空），本地定制/手动排序保留，去重生效 | 待用户真机验收 |
| 10 | 健康切换失败通知 + 不假冷却；lanShare reload 不误回滚 | 制造健康切换失败：通知说明失败、不假报冷却；冷却期通知弹出且限频；lanShare reload 不误回滚；`fallback=in-app banner` 路径在通知关闭时出现 | 待用户真机验收 |

#### 3.18.2 K 轮追加审计关注点（8 条，日志关键字）

| # | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| K1-1016 | 守卫停止确认 | 手动断开：日志 `[guard] stop confirmed (user-stop)` 或 `stopService returned false but guard verified gone`；不出现 STOPPED 但网络仍被守卫黑洞阻断；未确认（`stop not confirmed`）时状态必须 FAILED，不报 STARTED/STOPPED | 待用户真机验收 |
| K2-1016 | user-stop 防复活 | 用户停止后跳板/看门狗/排队/后台/开机自连 START 被拒（`user-stop marker present` / `guard start refused: user-stop marker present`）；必须手动点击连接才清标记并恢复；守卫停止后不再出现跨进程新黑洞 TUN | 待用户真机验收 |
| K3-1016 | 降级弹窗应用锁定时不可绕过 | 开启应用锁后，Xray 规则引用 SELECTOR 组触发降级弹窗：跳过按钮禁用、只可取消；规则错误码统一 `ERROR_`、组级错误为 warning、错误去重、`candidates` 非空 | 待用户真机验收 |
| K4-1016 | FakeIP 段不被私有 DNS 旁路吞 | Xray 私有 IP:53 直连旁路不含 `fc00::/18`、`198.18.0.0/15`；FakeIP `block` 在旁路之前匹配；访问 FakeIP 域名/旧假 IP 不被 direct 吞掉 | 待用户真机验收 |
| K5-1016 | Mihomo `authentication` 不泄漏 | Mihomo 入站开启鉴权后：配置预览、日志导出、界面日志均不含明文用户名/口令（YAML block/内联/JSON 全覆盖，显示 `***`）；`Basic`/Bearer 既有脱敏无回归 | 待用户真机验收 |
| K6-1016 | 订阅刷新 detour 保留 | 规则/detour 指向订阅外手动节点，刷新订阅后仍保留该跳；本地定制（enabled/group/tags/rename/engineOverride/sortOrder/createdAt/detour）随 id remap 迁移，`defaultMemberId` 不悬空 | 待用户真机验收 |
| K7-1016 | 后台 fallback 通知 | 后台 reload 时选中节点被删：切 fallback 并弹出通知 + 日志（`BackgroundSelectionFallbackPolicy`/`SubscriptionNotifier`），不静默切节点 | 待用户真机验收 |
| K8-1016 | 本地入站缺失报失败 | 配置声明 localMixed 但后验缺失（`configDeclaresLocalMixed`）直接失败、不跳过；sing-box 全重启失败时真正恢复旧内核（重新 `startOrReload` 旧配置），恢复不了则明确失败 | 待用户真机验收 |

#### 3.18.3 R/S 轮追加审计关注点（8 条，日志关键字）

> R 轮（第八轮）与 S 轮（第九轮）均为已完成代码+单测；下列均为 `待用户真机验收`，不得写成通过。

| # | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| S1-1016 | 停止超时不误清新会话（R 轮） | 停止超时与新会话接受竞态：`StopTimeoutPolicy` 代次+`acceptSeq` 双重校验，同代次新会话被接受后旧停止超时不得清理新会话；日志可见代次/接受序拒绝旧超时 | 待用户真机验收 |
| S2-1016 | 延迟清理真正收尾（R 轮） | 停止超时后 `StopTimeoutRecoveryPolicy`（500ms 延迟/2s 等锁/3 次重试/500ms 间隔）真正停引擎、关 TUN、确认守卫；重试耗尽写 FAILED + 重试文案；健康新会话被跳过不误杀 | 待用户真机验收 |
| S3-1016 | 队列有界与 STOP 过期（R 轮） | 连续快速操作：队列 STOP 过期出队并由看门狗兜底；START/RELOAD/CYCLE 排队有界、队列容量上限生效；START 等锁超时不把健康 STARTED 误写 FAILED | 待用户真机验收 |
| S4-1016 | detour 不假生效与 warning 到 UI（R 轮） | 手动清空 detour 后刷新订阅不复活；`known=false` 残留 `lastRemoteDetourId` 不假生效（采用上游需先刷新）；服务端身份多候选/争抢落败 warning 出现在手动/全部更新弹窗与订阅卡片；多订阅 warning 各自保留不互相覆盖；改名+换 `publicKey`、`pluginOpts` 变化提示 | 待用户真机验收 |
| S5-1016 | plain destroy 无直连窗口（R 轮） | 普通销毁时 `engine.stop` 带超时（1500ms+200ms）移出主线程；失败/超时不关 TUN 并尝试守卫接管；守卫探测保守；只有守卫确认消失+引擎确认停止才 STOPPED，否则 FAILED+收尾入口；期间不出现直连窗口 | 待用户真机验收 |
| S6-1016 | S 轮代次/锁竞态（S 轮） | 延迟清理 `acceptSeq` 锁内捕获、`StopRequested` null 代次锁内复检、`onRevoke` 代次推进进锁、队列拒绝副作用按代次隔离+健康复检；并发停止/撤销/新会话下不误停、不复活 | 待用户真机验收 |
| S7-1016 | destroy 闭环与守卫探测异常（S 轮） | 守卫接管等待确认、迟到 native stop 不交错；守卫探测异常按保守处理；清理内 `engine.stop` 有界化；`stopFlow` 失败可重试；看门狗单实例不重复清理 | 待用户真机验收 |
| S8-1016 | 订阅 warning 生产 store/UI 连线（S 轮） | 订阅 warning 走生产 `SubscriptionReferenceReportStore` 与 UI 连线（非测试 fake）；多订阅/多次刷新 warning 不丢失、不互相覆盖；`cleanupScope` 复活竞态无回归 | 待用户真机验收 |

#### 3.18.4 T/U/V/W 轮追加审计关注点（10 条，日志关键字）

> T/U/V/W 四轮均为已完成代码+单测；下列均为 `待用户真机验收`，不得写成通过。

| # | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| T1-1016 | 同会话停止不被吞（T 轮） | 健康 STARTED 时点停止：停止超时/延迟清理必须真正停引擎/TUN/守卫（`stop timeout delayed cleanup executed`），状态 FAILED→STOPPED；只有确认的新会话（acceptSeq 已前进）才保留，不出现“已停止但引擎仍在跑” | 待用户真机验收 |
| T2-1016 | 旧引擎未停完不得并行启动（T 轮） | 停止失败/超时后立刻重连：日志出现 `仍有 N 个旧引擎未确认停止` / `未启动/重载新引擎`，不会出现两个内核并行占用端口/TUN；重试确认停止后才允许新 START | 待用户真机验收 |
| T3-1016 | 旧引擎 protectSocket/TUN 隔离（T 轮） | 切核/重载竞态：旧引擎迟到的 `protectSocket`/`closeTun` 被拒绝（`stale engine protectSocket refused` / `stale engine closeTun ignored`），新会话 TUN 不被旧引擎关闭 | 待用户真机验收 |
| T4-1016 | 停止失败自动重试与销毁有界（T 轮） | 停止失败日志 `stop auto retry scheduled` / `stop auto retry exhausted`；服务销毁不 ANR（主线程预算 ≤3s），后台 finalizer 超预算转异步并保留收尾入口 | 待用户真机验收 |
| U1-1016 | finalizer 代次守卫/预算（U 轮） | 销毁后台收尾期间新会话被接受：日志 `stale onDestroy finalize step skipped`，旧 finalizer 不写状态/不停旧会话/不重派 START；预算耗尽 `预算耗尽` 且保留 `engineStopConfirmed=false` | 待用户真机验收 |
| U2-1016 | restore 终态与 Stop acceptSeq 复检（U 轮） | 自动恢复被拒绝/超时/销毁后跳板/UI 等到明确 failed（不悬挂 STARTING）；同代次新会话被接受后旧 Stop 被丢弃（`stale acceptSeq`），新会话不被误停 | 待用户真机验收 |
| V1-1016 | finalizer/延迟清理代次与预算（V 轮） | 销毁后台收尾排空 StopRequested 时不自我推进代次；进程级共享 generation/acceptSeq；hard budget 真截断 closeTun/状态写/START 重派且检查动作同锁原子；延迟清理耗尽锁内 acceptSeq 复检 + 再重试一轮 + 守卫接管；不出现旧 finalizer 写状态/误派 START | 待用户真机验收 |
| V2-1016 | restore 执行期 TTL 终局（V 轮） | 自动恢复执行期 TTL 终局、restart-in-flight 不假成功、终局判定与重派原子、`restartToken` 随机+时效校验、状态文件唯一 tmp 原子写、跳板被杀/代理模式失败兜底终局（不悬挂 STARTING） | 待用户真机验收 |
| W1-1016 | 守卫接管原子化（W 轮） | 守卫接管检查-启动原子化（`GuardTakeoverGate`）：启动前锁内复检、启动后锁内复检被取代则回滚停守卫；不出现被取代的守卫继续阻断或新会话已起仍留旧守卫 | 待用户真机验收 |
| W2-1016 | hard budget 门控内层 + restore TTL 真终局（W 轮） | 预算耗尽时 `SessionStopFlow` 不写状态/不关 TUN/不写 postError、异常不写 FAILED；`cleanupSession`/`stopEngineInternal` 预算贯穿；迟到 closeTun 被拒；看门狗查 restore-status 终局不重发、跳板启动段/ack TTL、`abortRestart` 先写终局再清标志、过期 token 拒绝 | 待用户真机验收 |

#### 3.18.5 Y 轮（修正轮）追加审计关注点（6 条，日志关键字）

> Y 轮（修正轮）为已完成代码+单测；下列均为 `待用户真机验收`，不得写成通过。明细见 `docs/1.0.16-audit-notes.md` §Y。

| # | 项目 | 步骤/期望（日志关键字） | 状态 |
|---|---|---|---|
| Y1-1016 | onRevoke 代次/acceptSeq 判据（Y 轮） | 权限撤销与停止/新会话并发：`onRevoke` 仅在自推进代次路径获豁免、以 acceptSeq 判据决定是否清理；不误停新会话、不假终态 | 待用户真机验收 |
| Y2-1016 | 回滚所有权令牌（Y 轮） | 回滚携带所有权令牌：被新会话接管的旧会话不可回滚覆盖新会话状态；不出现旧回滚写状态/误关新 TUN | 待用户真机验收 |
| Y3-1016 | 迟到建立堵死/回滚失败不吞（Y 轮） | 迟到的引擎建立被堵死（不并行启动）；回滚失败不吞错误、明确 FAILED+收尾入口 | 待用户真机验收 |
| Y4-1016 | 预算耗尽迟到的 engineStopConfirmed 不写 / 排队 START 不吞（Y 轮） | 预算耗尽后迟到的 `engineStopConfirmed` 不写回状态；预算耗尽不吞排队 START（仍按预算/终态处理，不丢命令） | 待用户真机验收 |
| Y5-1016 | commitStopped 守卫确认后写 STOPPED / restore started 终局（Y 轮） | `commitStopped` 仅在守卫确认后才写 STOPPED；restore started 终局不可覆盖、原子写；TTL 对齐、token 脱敏 | 待用户真机验收 |
| Y6-1016 | watchdog SKIP_TERMINAL 通知（Y 轮） | watchdog 命中 `SKIP_TERMINAL` 时写 `blockedReason` 并通知（不静默）；`ProcessRestart` import 修复后切核路径无回归 | 待用户真机验收 |

## 4. 补充验证（不能替代真机实测）

以下结果可作为合并门禁与回归证据，但**不得**用于把上表状态改为 `通过`：

- **1.0.16 最终 HEAD 干净 clone（commit `2f29fb4`）**：全量单测 **1292 项**（core-link 105 / core-config 321 含 1 个门控 skip / core-backup 50 / app 816；0 failures / 0 errors / 1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）；官方解析 13 PASS / 1 FAIL；evidence 脱敏 OK；Go 测试 ok 0.158s；签名 Release 1.0.16/10016 本地干净 clone 构建（三 ABI，apksigner v2 Verified）。日志 `evidence/2026-12-29/clean-clone-test-build-1016.log`、`clean-clone-post-1016.txt`、`kernel-config-validate-1.0.16.txt`、`mihomo-go-test-1016.log`、`apk-size-manifest-1016.txt`。旧证据（已作废，仅留档不引用）：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s`）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s`）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s`）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s`）。**这些只是代码/单测/构建证据，不改变 3.18 全部 `待用户真机验收`；状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）。**
- 单元测试全量（1.0.8 干净 clone commit d97c43a，`--no-build-cache --rerun-tasks`，526 项全通过；日志 `evidence/2026-12-27/clean-clone-test-build-108.log`）：`./gradlew :core-link:test :core-config:test :core-backup:test :app:testDebugUnitTest`；1.0.8 未单独运行 `:app:assembleDebug`（Release 已构建）；
  **526 项单测：0 failures / 0 errors / 1 skipped（core-config 的 LinuxSmokeConfigDumpTest 门控跳过）**（来源 `evidence/2026-12-27/clean-clone-test-build-108.log`）。
  `core-config` 含 `EngineCapabilitiesTest` + `EngineGoldenTest` + `EngineSelectionTest`；`app` 含 Mihomo/Xray 引擎、工厂、切换/回滚、链式 UI 等单测。
- G 线 golden：`EngineGoldenTest`；sing-box 旧 golden 由 `ConfigGeneratorTest` 覆盖，`EngineGoldenTest.goldenSingboxReusesLegacyGolden` 验证新旧入口输出一致；Mihomo/Xray/链式新 golden 已生成（清单见 1.1）。
- `EngineSelectionTest`（内核选择路由）。
- **官方二进制配置解析（开发容器，非真机；1.0.8 已重跑，13 PASS / 1 FAIL，报告 `evidence/2026-12-27/kernel-config-validate-1.0.8.txt`）**：

| 内核 | 版本 | 命令 | 配置 | 结果（仅配置解析） |
|---|---|---|---|---|
| sing-box | 1.14.11 | `sing-box check -c` | `singbox/chain-two-hop.json` | 通过（开发容器；见 `evidence/2026-12-27/build-and-validation.md`） |
| Xray | 26.9.30 b26a91d | `xray run -test -c` | `xray/chain-two-hop.json`、`xray/xhttp-vless-encryption.json` | 均 `Configuration OK` |
| Mihomo | v1.19.0（含 GeoSite/MMDB） | `mihomo -t -f` | `mihomo/chain-two-hop.yaml`、`mihomo/clash-import-ruleset.yaml` | 均 `test is successful` |

- **AAR/APK 构建证据**：三 ABI AAR 与 Debug/签名 Release 分包 APK 的**历史**容器构建记录见 1.1（1.0.7 及之前）；`scripts/assert-kernel-aars.sh`、`verify-apk-abis.sh` 与 apksigner 历史校验通过；**1.0.8 签名 Release 已构建、验签并复制手机（1.0.8 AAR 沿用既有三内核 AAR）**。
  这些都只证明“可构建/打包/验签”，不代表真机运行通过。
- 真机验收前应先满足：三内核 APK 在真机安装并可启动；真实测试节点/服务端与测试订阅/局域网主机可用；然后按第 3 节逐项执行并归档证据。

## 5. 环境限制 / 无法实测项与当前阻塞

**当前统一阻塞（2026-12-27，如实记录）**

| 阻塞项 | 具体状态 | 影响范围 | 复测条件 |
|---|---|---|---|
| 真机安装/自动化操作 | 手机无障碍“DSH 手机操控”未开启；`mcp__phone__android_shell` disabled；`mcp__phone__open` 被停止，无法自动安装/启动/操作 APK；无本地终端 App 可替代。历史用户反馈：1.0.5 上 sing-box 正常、切 Mihomo/关闭代理闪退、Xray `invalid fakeDNS setting`；1.0.6 真机日志已回传但未完成全清单；1.0.7/1.0.8 尚无完整真机验收证据 | 所有真机条目需人工验收 | 由用户在真机安装同签名 1.0.8 APK（`/sdcard/Download/DSH-Go/YUY-Box-1.0.8-arm64-v8a-release.apk`，已构建复制）并按 3.10 回传日志/证据；或先开启“DSH 手机操控”相关权限 |
| 设备/模拟器 | 无可用 Redroid；容器无 Android 运行环境 | 容器内无法替代真机做数据面 | 提供可用真机或 Redroid 环境 |
| 真实测试节点/服务端 | 开发容器无可用真实代理节点/服务端；尤其缺 XHTTP、VLESS Encryption、REALITY 服务端与两跳链式第二落地节点；无真实 Clash 订阅、无可控局域网主机 | 无法验证出口 IP/TCP/UDP/DNS、链式末跳出口、Xray 专有能力、Mihomo 规则集分流、按应用/FakeIP/绕过局域网 | 按要求准备三类真实服务端/订阅/局域网环境后，按第 3 节逐项执行 |
| 官方二进制证据归档 | 解析已在开发容器执行通过，但命令行输出/脚本报告尚未保存到 `evidence/` | VER-CI 与补充证据完整性 | 运行 `scripts/validate-kernel-configs.sh --report evidence/<run-id>/kernel-config-validate.txt` 并提交报告 |

> 任何无法在真机完成的条目，复制以下模板填到该项证据目录的 `record.md` 并同步到本表（状态 `未实测` 或 `环境限制`）。禁止用“代码路径存在/单测通过/golden 通过/官方二进制解析通过/AAR·APK 构建成功”写成 `通过`。

| 字段 | 填写要求 |
|---|---|
| item-id | 对应 3.x 表中 item-id |
| 无法实测原因 | 缺真实节点/缺 XHTTP/VLESS Encryption/REALITY 服务端/无第二落地节点/设备或手机操控不可用/权限不可得 等具体原因 |
| 已做替代验证 | 单测名称、golden 路径、官方二进制解析结果、AAR/APK 构建信息（**仅作参考，不算通过**） |
| 仍缺证据 | 例如：真实出口 IP 截图、UDP 转发日志、XHTTP 服务端握手成功、真机日志头、覆盖安装数据保留截图 |
| 环境/设备/时间 | 设备、Android、APK、commit、时间 |
| 复测条件 | 需要准备什么（节点/服务端/设备/权限）以及复测步骤 |
| 状态 | `未实测` 或 `环境限制`（不得写成通过；可另注“替代验证已过”但不改变状态） |

示例（仅格式示例，不代表任何条目已通过）：

```markdown
### 未实测 / 环境限制：XR-XHTTP（示例模板）
- 原因：缺少支持 VLESS+XHTTP 的真实服务端与可登录节点；手机操控工具未开启，无法安装/操作 APK。
- 已做替代验证：生成器 + golden `xray/xhttp-vless-encryption.json`；`EngineGoldenTest` 通过；开发容器 `xray run -test` 对配置返回 Configuration OK；AAR/Release APK 已构建。
- 仍缺证据：真机上安装运行后的出口 IP 截图、TCP/UDP/DNS 连通输出、日志中 XHTTP 连接成功行。
- 复测条件：开放手机操控/人工在真机安装签名 APK，提供 XHTTP 服务端节点后按 3.3 步骤执行并补 `evidence/<run-id>/<device>/XR-XHTTP/`。
```

## 6. 证据路径约定与脚本

- 证据目录结构、隐私规则：`evidence/README.md`；
- 执行清单：`scripts/acceptance/checklist.md`；
- 单项记录模板：`scripts/acceptance/evidence-template.md`；
- APK 清单：`scripts/acceptance/apk-inventory.sh <apk>`（缺失 aapt2/apksigner/unzip 时对应字段输出 SKIP）；
- 日志计数辅助：`scripts/acceptance/log-evidence-summary.sh <log.txt>`（仅人工核对辅助，不判定通过）；
- 配置外部解析：`scripts/validate-kernel-configs.sh`（退出码 0=全部 PASS；1=FAIL；2=无可校验项/存在 SKIP；用法见脚本头部）；
  当前结果（开发容器）见第 4 节；1.0.16 报告已归档 `evidence/2026-12-29/kernel-config-validate-1.0.16.txt`（13 PASS / 1 FAIL），1.0.15 报告 `evidence/2026-12-27/kernel-config-validate-1.0.15.txt`，1.0.8~1.0.14 报告保留；
- 已有构建证据位置：1.1 表与主线构建日志；APK 事实清单可用 `apk-inventory.sh` 复核体积/ABI/SHA-256/签名。

## 7. 更新记录

| 日期 | 变更 | 负责人 |
|---|---|---|
| 2026-12-27 | 初版：建立 36 项三内核矩阵、链式、Xray/Mihomo 专有、切内核、分应用/FakeIP/绕过局域网、不支持组合、覆盖安装、版本展示条目；全部状态默认 `未实测`；补齐证据规范与脚本/模板索引 | G 线（line-g-tests） |
| 2026-12-27 | 按 main 合并状态更新：生成器/矩阵/引擎已合并并单测/golden 通过；记录三 ABI AAR 与 Debug/Release APK 构建/验签证据、官方二进制解析结果；更新阻塞原因（手机操控未开启/android_shell disabled/无 Redroid/无真实服务端）；所有真机数据面保持 `未实测`；修正 Xray 链式字段为 `streamSettings.sockopt.dialerProxy`、Xray 原生 TUN（非 tun2socks）、Mihomo 规则集为内置 GEOSITE/GEOIP、PA-XR 负向口径 | G 线（line-g-tests） |
| 2026-12-28 | 新增 1.0.16 发版准备骨架：1.0.16 状态提示与 3.18 真机清单（RD-1016/LS-1016/NF-1016/SEM-1016/UP2-1016，全部待验收）；不写测试数/合并/发版（构建后由主代理填） | H 线（line-h-redact-docs） |
| 2026-12-29 | （旧证据，已作废）1.0.16 填实：状态更新为「已验证，待合并 main / 待打 tag v1.0.16」；干净 clone `fdb7ae9` 单测 1012（105/292 含 1 skip/50/565）、`BUILD SUCCESSFUL in 1h 1m 36s`（105 tasks，含 `:app:lintDebug`）、官方解析 13 PASS/1 FAIL、evidence 脱敏 OK、Go ok 0.159s、签名 Release 1.0.16/10016 三 ABI 体积/SHA、apksigner v2；3.18 增补 A–G 线 10 条重点步骤与日志关键字（全部待用户真机验收）；证据 `evidence/2026-12-29/` | 主线文档（line-i-docs-1016） |
| 2026-12-29 | （旧证据，已作废）`8a59c36` 复验：单测 1068（105/306 含 1 skip/50/607）、`BUILD SUCCESSFUL in 14m 8s`（105 tasks，含 `:app:lintDebug`）、官方解析 13 PASS/1 FAIL、Go ok 0.160s、新签名 APK 三 ABI 体积/SHA；证据改名 `superseded-8a59c36-*` 仅留档不引用；3.18 增补 §3.18.2 K 轮 8 条关注点（守卫停止确认、user-stop 防复活、降级弹窗锁定不可绕过、FakeIP 段不被私有 DNS 旁路吞、Mihomo `authentication` 不泄漏、订阅刷新 detour 保留、后台 fallback 通知、本地入站缺失报失败，全部待用户真机验收） | 主线文档（line-l-docs-final） |
| 2026-12-29 | （旧证据，已作废）`0522f6f` 复验：单测 1142（105/319 含 1 skip/50/668）、`BUILD SUCCESSFUL in 1h 4m 14s`（105 tasks，含 `:app:lintDebug`）、官方解析 13 PASS/1 FAIL、evidence 脱敏 OK、Go ok 0.160s、签名 APK 三 ABI 体积/SHA（arm64 57,094,353 `5e8df724…`）；旧 `8a59c36`/1068 与 `fdb7ae9`/1012 证据分别留档 `superseded-8a59c36-*`、`superseded-fdb7ae9-*` 作废；证据已改名 `superseded-0522f6f-*` 仅留档不引用；M/N/O/P/Q 五轮追加审计摘要写入 `docs/1.0.16-audit-notes.md` | 主线文档（line-r0-docs-0522） |
| 2026-12-29 | R 轮（第八轮）与 S 轮（第九轮）文档追加：`docs/1.0.16-audit-notes.md` 新增 §R（R1–R5 条目）与 §S（骨架）；README/CHANGELOG/PROGRESS/FEATURE_MATRIX 同步 R 轮摘要与 S 轮骨架，并将 `0522f6f`/1142 标注为旧证据；ACCEPTANCE 新增 §3.18.3 R/S 轮 8 条真机关注点（全部 `待用户真机验收`）；当时最终 HEAD 验证数字尚未填；未合并 main / 未打 tag / 已发 Release（run 52589769581） | 文档（line-s4-docs-r） |
| 2026-12-29 | W 轮（收尾轮）与 Y 轮（修正轮）文档补齐与最终 HEAD 填实：状态统一为「验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）」；README/CHANGELOG/ACCEPTANCE/FEATURE_MATRIX/PROGRESS/`docs/1.0.16-audit-notes.md`/`evidence/2026-12-27/build-and-validation.md` 全部改为最终 HEAD 数据（commit 2f29fb4 / 1292 单测 / 三 ABI 哈希）；新增 §3.18.5 Y 轮修正轮 6 条关注点（全部 `待用户真机验收`）；旧 `7a73a8c`/1274/`15m 32s` 证据改名 `superseded-7a73a8c-*` 作废（仅留档不引用）；`superseded-0522f6f-*`/`superseded-8a59c36-*`/`superseded-fdb7ae9-*` 仅留档不引用 | 文档（line-z-docs-final） |
