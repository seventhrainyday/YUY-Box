# 更新日志

## [2.0.0] - 开发中

运行模式统一选择 VPN Service、TPROXY(ROOT)、TUN(ROOT)、eBPF(ROOT)、TUN2SOCKS(ROOT)、BPF2SOCKS(ROOT)、REDIRECT(ROOT)，保留仅代理。root 通过独立三核 CLI、桥与真实 TC/eBPF 后端执行，一键准备会话所需设置并交接本 App 的 VPN/守卫，保留用户原偏好。17 个支持组合与 Xray/eBPF 拒绝边界见 [功能矩阵](FEATURE_MATRIX.md)。REDIRECT 只代理 TCP，独立 DNS 处理 TCP/UDP 53，其余受管 UDP 与所有受管 IPv6 阻断；TUN/桥会等价处理截流范围内恒真/恒假的 PACKAGE/UID 规则，实际依赖不同应用身份时给出规则位置与明确拒绝。

root 安装自动回收已确认归属的残留，为被占用的 mark、connmark、策略优先级和路由表选择空闲值。日志明示冲突项、自动避让与本次分配；分配 journal 与 eBPF 实际程序绑定，重试、监督与停止按会话记录精确处理，其他软件规则保留。

root 启停和重建按命令代次串行，建立持久阻断后再交接；核对进程、监听、链内容和路由后才报告运行。异常保留归属及阻断，显式停止并确认精确清理后才解除。显式停止取消迟到的编辑和自动恢复。规则资源使用私有会话快照。root 遥测、自动健康切换与 VPN 规则拨测暂不提供。

能力探测失败按身份、工具、路由、策略、owner/MARK/CONNMARK、TPROXY TCP/UDP、REDIRECT TCP/UDP、TUN、BPF、阻断与清理步骤区分错误码。日志保留具体命令、真实退出码及脱敏 stderr；首个失败与后续清理失败分别记录，空 stderr 明示为空。su 标准输出与错误输出独立采集，授权管理器的 stderr 提示不再干扰 root 身份判断。凭据、外部地址和私有路径在日志入口脱敏。

修复 root 探测和启动对未使用的 IPv6 mangle 能力的额外要求，IPv6 继续按 filter 规则阻断；REDIRECT 不再要求 MARK target 或 TPROXY。旧 probe 残留继续保守核查，新记录按实际表精确清理。

缺少 addrtype 扩展时，probe、阻断 gate 与安装共用逐个本机地址绕过：IPv4 使用 /32、IPv6 使用 /128，并限定回环出口；保留回环、未指定、组播与有限广播目的地址，不把普通私网/局域网网段整体直连。成功兼容会记录 ROOT_LOCAL_BYPASS_FALLBACK；地址读取、解析或规则安装失败仍明确拒绝，地址集合改变须阻断并重建。

[设计与事务](docs/2.0.0-root-tproxy-design.md) · [完整验证清单](docs/2.0.0-root-tproxy-validation.md)。最终同 HEAD CI 要求 JVM、双 API、双 lint、47 场景普通 parser、17 组合 root parser、五 CLI 四 ABI ELF、Android 加载、BPF namespace 和签名证据。CI 和容器结果不代表 OEM/SELinux 真机数据面通过；只在功能、自检与 CI 完成后交付最终测试包，本分支不合 main、不打 tag、不发 Release。

## 1.0.18（2026-12-31）

Android 8.0 及以上可用。请按设备架构选择 `arm64-v8a`、`armeabi-v7a`、`x86` 或 `x86_64` 安装包。1.0.16 因启动崩溃已撤回，保留源码标签。

### 分流与连接

- 修复规则模式直接切换全局后，旧连接清理晚于 TUN 销毁、迟到套接字继续留在旧会话的问题。切换时先结束旧连接，并拒绝旧会话迟到返回的 TCP/UDP，保留浏览器缓存 FakeIP 的域名还原能力。
- 三核支持按应用（`PACKAGE`）选择节点、直连或拦截。修复国内域名命中 `geosite-cn`、本地 DNS 返回真实 IP 后，指定代理无法加载网页的问题。开启嗅探后，命中的代理可按识别到的域名连接，直连和未命中的流量保留原来的处理方式。
- 自动测速和故障转移分组切换节点后，按最终成员的能力决定是否使用域名。sing-box 的 SOCKS4 节点保留原 IP。Mihomo 和 Xray 仅支持 SOCKS5，编辑规则时会提示不兼容的出站。
- 三个内核的选择组和自动测速组都会提示并跳过不可用的候选节点。修复 Mihomo 中闲置节点标签冲突阻止连接的问题。未使用的坏链不再影响其他节点。指定节点、必经前跳不可用，或当前分组没有可用成员时，仍会阻止连接并提示原因。
- 规则页提供 16 个模板、24 个分类，应用前可预览顺序、冲突和出站，应用后可撤销。修复同优先级路由和 DNS 规则在编辑、恢复与生成配置时顺序不一致的问题。
- 新增批量模拟、分类自检和脱敏报告。修复应用模板后重连仍提示配置不一致的问题。关闭本地 SOCKS/HTTP 也能拨测。拨测走独立认证入口，结果只验证这条规则路径。按应用和 TUN 入站仍要用对应应用实测。
- 自检在发送认证信息前确认连接由当前应用接收。繁忙时会短暂重试，监听确认超时、认证失败和目标超时分别显示。
- Xray 周期健康检查通过独立入口验证当前节点，关闭本地代理时也可工作。修复健康检查规则与按应用分流共用用户字段导致 Xray 无法启动的问题。
- 三核健康检查遇到测速站点拒绝访问、限流或服务异常时跳过本轮，避免误判节点故障。Xray 选择组固定了默认成员时只监控并提醒。
- 健康切换绑定发起时的运行会话。用户在候选准备期间重载模式、规则或排队控制命令后，旧计划会中止，避免覆盖新配置。
- 自检日志保留每轮分类结果和中断状态。调整日志显示级别后，已连接会话可继续拨测。减少重复日志处理，缩短共享 UID 的包名列表。
- 改进切核后 Mihomo 对旧 FakeIP 和空 DNS 应答的处理，缩短 sing-box 经 VLESS 建立 QUIC 连接时的初始等待。低流量时不再过早提示直连统计降级。
- 修复 Mihomo 分应用白名单下的 TCP 连接与 REALITY 兼容性、Xray 直连域名解析和 sing-box 重载后的 FakeIP 映射。关闭 IPv6 时继续拦截应用的 IPv6 流量，避免嗅探后绕过设置。
- 内核更新至 sing-box 1.14.12、Mihomo v1.19.36、Xray v26.12.22。切核时改进前台服务恢复及状态提示。

### 节点、外观与数据

- 测试包版本显示源码短 SHA 和构建序号，首页、关于、通知与日志均能区分；正式版保留干净版本名。共享递增安装编号支持从测试包覆盖升级到正式包，首页完整版本标识可使用整行宽度显示。
- 节点分组和计数常驻显示，返回时保留筛选、排序和选择。批量删除提示隐藏的选中项。测速区分 TCP 和 URL，切换节点、修改中转和恢复备份后不再沿用失效延迟。
- 首页、节点、规则、我的统一四栏导航。「我的」按七组整理，顶部直达外观、日志和检查更新。六套主题支持预览，新增透明主题、背景模糊与暗化、卡片透明度、强调色、圆角、节点密度和深浅定时切换。
- Geo 更新可选自动、强制代理或强制直连。未连接时自动跟随系统默认网络，支持可选镜像与摘要校验。旧版 SRS 缓存升级后需联网核验一次。

## 1.0.17 (2026-12-30，热修)

- **修复真机启动崩溃**：`ConfigRedactor.AUTH_INLINE_REGEX` 的 `\{[^}\r\n]*}` 被 Android ICU 拒绝（`PatternSyntaxException near index 77`），改为 `[{][^{}\r\n]*[}]`；脱敏语义不变，原有脱敏单测全过。
- **全仓正则 ICU 审计**：97 条生产模式 + 18 条测试模式逐条用 ICU 引擎编译，仅 1 条不兼容并改写（清单 `docs/1.0.17-regex-icu-audit.md`）。
- **静态初始化防崩**：`ConfigRedactorPatterns` 每条模式安全编译，失败记录错误并降级整段打码 `DEGRADED_MASK`，Application 启动记录错误不闪退、不 fail-open。
- **设备等价验证**：新增 Android instrumented `RegexIcuCompatibilityTest`（全部生产模式编译 + ConfigRedactor + Application 启动冒烟）及 CI `instrumented` job（API 34 x86_64 emulator），run 52586223748 实测 3/3 通过。
- **版本/验证**：1.0.17 / 10017；干净 clone 单测 1294（105/323 含 1 skip/50/816）、lintDebug 通过、BUILD SUCCESSFUL 16m24s（140 tasks，含 androidTest APK）、官方解析 13/1、Go ok 0.159s；签名三 ABI arm64 57,167,525 `ac5f449f…` / armv7 57,993,795 `96432c54…` / x86_64 61,145,566 `9af1af34…`，apksigner v2，证书 64181674…。真机与覆盖安装待用户验收。

## 1.0.16 (2026-12-29；已撤回)

> 1.0.16 因启动崩溃已撤回，请使用 1.0.17。Release 页面与 APK 已移除，保留源码标签。

> 状态：**验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；分线 A–H、J/K 两轮、M/N/O/P/Q 五轮、R 轮、S 轮、T 轮、U 轮、V 轮、W 轮、Y 轮（修正轮）明细见 `docs/1.0.16-audit-notes.md`（§R/§S/§T/§U/§V/§W/§Y）。真机待用户验收（ACCEPTANCE 3.18），无真机通过证据。旧证据（已作废，仅留档不引用）：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s`）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s`）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s`）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s`）。

- **A 规则顺序与按应用**：三核统一规则顺序（FakeIP REJECT/DNS 劫持→用户规则(sortOrder)→bypassLan→bypassCn→final）；Mihomo `find-process-mode: always` + PACKAGE→UID 优先（FALLBACK PROCESS-NAME + 警告）；新规则默认插顶部；`reorderRules` 双写 + 规则拖拽 + 删除确认；运行中改分应用/allowBypass 重建 TUN；PerApp 失败不静默/ALLOWLIST 空阻止/包名 trim+distinct；`ProcFsSocketOwner` 直读 uid 列、`/proc/net/*` 去 pid 扫；guard 全阻断明示；openTun/closeTun 同锁。
- **B 校验器与编辑器**：三选一降级弹窗（`RuleDegradePolicy` + Xray DIRECT PACKAGE→disallowed 翻译）；编辑器按内核标兼容徽标/置灰/预检/GEODATA 一键下载/remember key；引擎校验补全（域名 LDH、包名、INBOUND、PORT 1..65535、出站 DNS 矩阵、GEOSITE/GEOIP dat 预检、非规则模式降级 warning）；规则 payload 加密 + 旧明文迁移 + unreadable 占位 + `@SerialName` + name + 规范化和 RE2 子集；`profileCapability` 与 Validator 共用判定；CHAIN 成员前缀统一。
- **C 三核生成器**：Xray（PROTOCOL 改写 protocol 数组、IPv6 方括号、finalTag 空、INBOUND/VMess/Reality/SNI/kcp/tcp/grpc/xhttp、SS/SOCKS/Hy2/WG reserved/allowedIPs、detour 环、只生成被引用出站、balancer log-level、domainStrategy）；Mihomo（IP-CIDR6+v4/v6 分流、裸 IP 补前缀、`no-resolve`、invert NOT(OR)、IN-TYPE 校验、值规范化、DNS policy 冲突、sniffer、strategy/cache、tag 碰撞、detour 环、mtu、lanShare 警告、密码冒号、log-level、url-test lazy、GLOBAL 组、bypassLan 收窄）；sing-box（Reality 显式、协议/传输白名单、Trojan TLS、VLESS encryption、Hy1/2 obfs、SSH host_key、Vision、透传校验、detour 缺失报错、凭据 trim、SS2022、selector `interrupt_exist_connections`、urltest `idle_timeout`、block、`yuy_auto`、ShadowTLS 明确不支持）。**部分/取舍**：sing-box 只生成被引用出站未做（兼容现有测试/golden 保留全部节点）；Mihomo `tun.mtu` 生成期报错非夹紧；Mihomo `dns.strategy IPV6_ONLY` 为 ERROR 非 PARTIAL 警告。
- **D DNS/FakeIP/IPv6**：bootstrap/domain_resolver、Xray resolveProxyRemote 明确 error、Mihomo `proxy-server-nameserver`/`direct-nameserver`/`follow-policy`、Xray final DIRECT `skipFallback`、缺 DNS 服务器报错、DNS host/port/path 规范化、sing-box `geosite-cn`→dns-direct + FakeIP 豁免、LAN 域常驻、FakeIP 下 IP 规则 resolve/警告、`fake-ip-range6`、`query_type` 裁剪、HTTPS/SVCB 空应答、`FakeIpRangeGuard` 纯字面量、IPv6 DISABLED `::/0 REJECT`、模式 DNS 语义 warning、sniff 关+FakeIP 关仍劫持 DNS、DoT 853 reject、Xray `AsIs`。**限制**：Mihomo `tun.dns-hijack` 无法排除 LAN 路由器（显式警告）；Xray fakeDns 无持久化（显式警告）；FakeIP 段 REJECT 过渡期无条件启用未加放行开关；Xray direct 保留 FakeIP 映射按 1.0.10 语义未禁用。
- **E 状态机**：`SessionGate`/generation、同 hash 跳过门控 + meta 提交 + applied hash、`SettingsRollback` 条件回滚、`ActiveMeta` hash/generation、`pendingRestartNotice`、`GuardRestorePolicy`、`ProcessRestart` 单飞/代次、debounce source 合并、`LocalMixedPostcheck` 三核、`TunFingerprint` sing-box 字段完备、`SingBoxEngine` 状态机修复。
- **F 订阅/分组**：selector 默认成员置首 + `defaultMemberId`、detour 不动点剪枝/环检测、Xray balancer `$` 精确、urltest 参数统一上限/testUrl、DIRECT 不生成 urltest、直接选中 selector/urltest 组三核一致、订阅保留本地定制/引用清理/latency 迁移/版本锁/数量骤降阈值/304 补拉/大小上限/重定向拦截/去重/导入去重/`selectProfile` 引用校验/Workers 数据变化才 reload。**部分**：硬引用口径三核统一未做；WG 跳 Xray `dialerProxy` 仅代码拦截+提示未写矩阵文档。
- **G 健康/通知**：reload 终态确认 + 失败通知旧节点恢复、selector active meta 同步、候选延迟新鲜度/top-N 重试/切换后验证、结构化错误码 + 底层网络 VALIDATED + skip breaker、Xray 探活路由风险、Mihomo API 异常不吞 `delay=0`、`failedProfileIds` TTL + 单调冷却、探活请求身份、监控范围说明、循环生命周期、锁外准备/锁内提交、长连接提示、通知权限运行时申请 + 投递前检查 + 失败替代横幅。**限制**：`MihomoEngine.urlTest` API 异常分支无新增单测。
- **脱敏（H 线）**：`ConfigRedactor` 的 Bearer 规则提前到 JSON/键值/冒号规则之前，`authorization=Bearer <token>` 等号形式不再漏真 token；`PersistentLog` 落盘/导出继续共用 `LogRedactor.redact`→`ConfigRedactor.redactText` 同一实现（新增单测）。
- **Mihomo lanShare 监听后验（H 线）**：`/proc/net/tcp(6)` 不可读仍回退 loopback connect（不误回滚），但不再假报“已校验通配”：返回 `FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED` + `wildcardVerified=false`，trace 写 unverified；修正 IPv4-mapped IPv6 常量与照抄错误值的测试。
- **健康告警通知权限（H 线）**：通知权限关闭/渠道禁用时 `postHealthAlert` 不再误报成功；`deliverHealthAlert` 返回 `fallback=IN_APP_BANNER` 不重试；YuyVpnService 写 `ServiceState.healthAlertBanner`，主页显示应用内横幅（可关闭）。
- **J 轮追加审计（J1–J5）**：J1 守卫停止确认（`GuardStopOutcome`/`guardStopAllowsStarted`、`stopService` 返回值 + 守卫 TUN 真消失才报 `STARTED`）；user-stop marker 写入 `restore-request` disabled + 失效 generation；跳板/看门狗/排队 START/后台订阅 reload 执行前查 user-stop + generation；看门狗 gate 重排上限 + `blockedReason` UI；代理模式切核释放残留守卫。J2 规则错误码统一 `ERROR_` 前缀（`RuleDegradePolicy` 容错异码/无前缀，Mihomo PROTOCOL、Xray PACKAGE/UID 代理、invert 弹三选一）；`仅本次跳过` 按规则 id、断开/重连/切核/改规则即清、每次连接跳过必提示（`RULE_SKIPPED_THIS_SESSION`）。J3 superseded 必须停引擎再写终态；Xray 本地 mixed 后验失败先 `bridge.stop()` 再标失败；sing-box final 不悬空（group skipped→fallback `p_<id>` + warning；`FINAL_OUTBOUND_MISSING` 兜底）；sing-box 节点字段跑 `EngineMatrix`（`mldsa65` 等 `UNSUPPORTED_FEATURE` 报错）。J4 订阅升级首刷按连接指纹迁移旧 id 本地定制（enabled/group/tags/rename/engineOverride/sortOrder/createdAt/detour）+ `defaultMemberId` 随 remap 更新 + 新增 Test。J5 lanShare `/proc` 不可读三核统一 WARN「通配监听未校验」（`wildcardUnverified`）；`ConfigRedactor` Basic 脱敏 + 日志导出二次脱敏；bypassLan 三核统一 RFC1918+链路本地（`LanBypassRules` 单点）；文档写清局域网域名常驻 DIRECT、GLOBAL 非纯全局、私有 DNS 三核落点。
- **K 轮追加审计（K1–K4）**：K1 守卫停止加确认（`StopResult`/`GuardStopOutcome`、`stopService` 返回值 + TUN/进程消失确认、UI 才报 `STARTED`；守卫启动/看门狗查 user-stop；`userInitiated` 先清标记再 START 防迟到 START 复活；停过一次后开机自连失效语义写入 README/UI/ACCEPTANCE `STOP-1016`）。K2 Xray 规则引用 SELECTOR 组降级弹窗可达（`rules[N]` 统一 `ERROR_`、组级错误降级 warning、错误去重、`candidates` 非 null）；应用锁定时降级弹窗禁跳过/禁用按钮只可取消；Xray 私有 IP:53 旁路改用 `LanBypassRules.dnsBypassRanges`（剔除 FakeIP `fc00::/18`、`198.18.0.0/15`）且 FakeIP block 排最前；撤销 c2308ec 的 `port == null` 规避、`A0XrayFakeIpTest` 恢复真实顺序断言。K3 `ConfigRedactor` 增 Mihomo `authentication` 脱敏（YAML block/内联/JSON/日志，预览/导出/日志全覆盖）；lanShare 开但 localMixed 关三核统一 WARN `LAN_SHARE_NO_INBOUND`。K4 detour 指向订阅外手动节点刷新保留；后台 reload 选中节点被删切 fallback 通知+日志（`BackgroundSelectionFallbackPolicy`/`SubscriptionNotifier`）；本地入站后验结构化解析（`configDeclaresLocalMixed`）缺失即失败不跳过；sing-box 全重启失败真正恢复旧内核（重新 `startOrReload` 旧配置，不恢复则明确失败）。
- **M/N/O/P/Q 五轮追加审计（摘要，明细见 `docs/1.0.16-audit-notes.md` §10–§14）**：M（第三轮）停止/启动串行化（guard stop 轮询后复查 `sessionStillCurrent`/user-stop、旧 `stopEverything` 带 generation 不杀新会话、已 STOPPED 点停止仍确认守卫、守卫确认按进程/TUN 真退出）、fallback 判定 remap id、通知入口、手动更新通知、内核错误全脱敏（logcat/UI/通知）、lanShare 未校验 UI 横幅、sing-box 恢复旧内核后验、远端 detour 不覆盖本地。N（第四轮）USER_STOPPED/SUPERSEDED 停引擎关 TUN、STOPPED 未确认引擎仍派发 ACTION_STOP、双停止不吞守卫确认、stop→start/onDestroy 竞态（`SessionControlQueue` FIFO）、detour 来源区分（UPSTREAM/LOCAL/CLEARED）、改名撞名叠加指纹、脱敏盲区（`password:` /`key=`/`access_token=`/`api_key=`/`headers`/转义）、Mihomo 恢复旧配置后验、lanShare banner 旧引擎校验。O（第五轮）stop flow 回 `sessionMutex` 串行、reload/切模式/IPv6/fatal 入队、onDestroy drain 保留 STOP、`StopRequested` 验代次、凭据轮换（password/uuid/username/pluginOpts）仍迁移定制、LEGACY detour 解冻、logcat 异常脱敏、headers/冒号分支。P（第六轮）同端点仅凭据节点改名互换防串配、`publicKey`/`hostKey` 服务端身份变化提示、Authorization 整段（Digest/自定义）、多词口令、`authToken`/`clientSecret`/`passphrase`/转义嵌套 JSON 脱敏、LEGACY「采用上游」即时生效/上游清除提示、下拉重选同目标不改 LOCAL、`StopRequested` 盖戳代次与锁内复检、onDestroy drained STOP 守卫确认、排队 STOP 上限。Q（第七轮）停止超时清 `stopInProgress` 可重试、队列 STOP 过期出队、START 等锁有界、destroy 守卫轮询确认、普通销毁 `engine.stop` 抛错写 FAILED、采用上游后手动清除 CLEARED 不复活、未刷新节点采用上游需先刷新、歧义丢定制 warning、改名+换 publicKey 提示、`pluginOpts` 连接参数变化、多词口令核对。**R/S/T/U/V/W/Y 七轮均已完成代码+单测；最终验证见下方「验证」条目（HEAD 2f29fb4，1292 单测）。**
- **R 轮（第八轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §R）**：先停代码补证据（该轮干净 clone 证据已作废，仅留档 `superseded-0522f6f-*`）；停止超时 `StopTimeoutPolicy` 代次+`acceptSeq` 双重校验、`StopTimeoutRecoveryPolicy` 延迟清理（500ms 延迟/2s 等锁/3 次重试/500ms 间隔）真正停引擎/TUN/守卫、队列 STOP 过期出队+看门狗、START/RELOAD/CYCLE 排队有界与队列容量上限、START 等锁超时不误写健康 STARTED、延迟清理耗尽写 FAILED+重试文案、延迟清理跳过健康新会话；detour 手动选空记 LOCAL+null 刷新不复活、`known=false` 残留 `lastRemoteDetourId` 不假生效（采用上游需先刷新）、服务端身份多候选/争抢落败 warning、warning 真到 UI（`SubscriptionRefreshReports`/`SubscriptionWarningUi` + `SubscriptionManager.lastReferenceReportFor` + 手动/全部更新弹窗/订阅卡片）、多订阅 warning 不互相覆盖（`SubscriptionReferenceReportStore` 按订阅存）、改名+换 `publicKey` 提示、`pluginOpts` 连接参数变化不继承本地定制；plain destroy 的 `engine.stop` 带超时移出主线程（1500ms+200ms）、失败/超时不关 TUN（无直连窗口）并尝试守卫接管、守卫探测 `presenceForDestroy` 保守、守卫确认消失+引擎确认停止才 STOPPED 否则 FAILED+收尾入口；测试修复 `settleScheduler`（backgroundScope 需 yield+advanceUntilIdle）、fake `onActionStop` 设 `stoppingFlag`、延迟清理测试虚拟时间推进、`staleStopTimeout` 断言对齐生产 stopping 生命周期。
- **S 轮（第九轮，已完成代码+单测，见 `docs/1.0.16-audit-notes.md` §S）**：延迟清理 `acceptSeq` 锁内捕获、`StopRequested` null 代次锁内复检、`onRevoke` 代次推进进锁、destroy 直连窗口闭环（守卫接管等待确认/迟到 native stop 不交错）、清理内 `engine.stop` 有界化、守卫探测异常保守、`stopFlow` 失败重试、队列拒绝副作用代次+健康复检、看门狗单实例、测试 fake 改回生产 stopping 语义+`cleanupScope` 复活竞态+订阅 warning 生产 store/UI 连线。
- **T 轮（第十轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §T）**：同会话停止不被 healthy-skip 吞（`StopTimeoutPolicy.decideActiveSession` / `mustSkipHealthyStarted` 要求 acceptSeq 已前进；同会话健康 STARTED 也真正停引擎/TUN/守卫）；队列拒绝真传 `acceptSeqAtSubmit`（不再硬编码 -1）；restore START 被拒绝/超时写 FAILED 终态（不永远 STARTING）；`PendingEngineStopRegistry` 门禁（旧引擎未确认停止不得并行启动新内核）；`EngineScopedHost.protectSocket` 按引擎身份拦截 + `TunOwnershipGate` 原子 TUN 归属；stopFlow 失败自动重试（有界/退避/去重）+ 看门狗退出补查重臂 + onDestroy 主线程预算 ≤3s / 后台 finalizer 预算 8s；`SessionCleanupProductionWiringTest` 直接驱动生产实现。
- **U 轮（第十一轮，已完成代码+单测，见 `docs/1.0.16-audit-notes.md` §U）**：finalizer 代次守卫 + 预算硬上限（`FinalizeDestroyPolicy`/`FinalizeDestroyGuard`）；restore 终态信号归属校验（`RestoreSignalPolicy`）；`ControlCommandStampGate` 锁内覆盖盖戳并入队 + Stop 执行 acceptSeq 复检（`StopRequestPolicy.staleAcceptSeqReason`）；看门狗逐条过期（`SessionControlQueue.expireNext`）；`StopTimeoutFinalizer`/`DelayedStopCleanupDriver` 生产 internal 驱动器与测试驱动生产本体。
- **V 轮（第十二轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §V）**：destroy finalizer 排空 StopRequested 不自我推进代次、进程级共享 generation/acceptSeq（`SessionGeneration` companion shared）、hard budget 真截断 closeTun/状态写/START 重派 + 检查动作同锁原子；restore 执行期 TTL 终局、restart-in-flight 不假成功、终局判定与重派原子、`restartToken` 随机+时效校验、状态文件唯一 tmp 原子写、跳板被杀/代理模式失败兜底终局；延迟清理耗尽锁内 acceptSeq 复检 + 再重试一轮 + 守卫接管、`preservedActive` 死分支删除。
- **W 轮（收尾轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §W）**：守卫接管检查-启动原子化（`GuardTakeoverGate`：启动前锁内复检、启动后锁内复检被取代则回滚停守卫）；hard budget 门控内层（`SessionStopFlow` 预算耗尽不写状态/不关 TUN/不写 postError/异常不写 FAILED、`cleanupSession`/`stopEngineInternal` 预算贯穿、迟到 closeTun 拒绝）；restore TTL 真终局（看门狗查 restore-status 终局不重发、跳板启动段/ack TTL、`abortRestart` 先写终局再清标志、token 随机+TTL、过期 token 拒绝）。
- **W 轮（收尾轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §W）**：守卫接管检查-启动原子化（`GuardTakeoverGate`：启动前锁内复检、启动后锁内复检被取代则回滚停守卫）；hard budget 门控内层（`SessionStopFlow` 预算耗尽不写状态/不关 TUN/不写 postError/异常不写 FAILED、`cleanupSession`/`stopEngineInternal` 预算贯穿、迟到 closeTun 拒绝）；restore TTL 真终局（看门狗查 restore-status 终局不重发、跳板启动段/ack TTL、`abortRestart` 先写终局再清标志、token 随机+TTL、过期 token 拒绝）。
- **Y 轮（修正轮，已完成代码+单测；明细见 `docs/1.0.16-audit-notes.md` §Y）**：`onRevoke` 自推进豁免与 acceptSeq 判据、回滚所有权令牌、迟到建立堵死/回滚失败不吞、预算耗尽迟到 `engineStopConfirmed` 不写、`commitStopped` 守卫确认后写 STOPPED、预算耗尽不吞排队 START、restore started 终局不可覆盖/原子写、TTL 对齐、token 脱敏、watchdog `SKIP_TERMINAL` blockedReason+通知、`ProcessRestart` import 修复、证据最终 HEAD。
- **集成修复**：`EngineContracts` 缺 `OutboundRefs` import、`FakeIpRangeGuard` 静态初始化顺序 + IPv4-mapped signed 比较、`SubscriptionManager updateLocked` return、nullable `applicationInfo`、`ProcFsSocketOwner` KDoc 嵌套注释、`RoutingScreen` `Box` import 与非 composable `tr`、`ReloadHashTracker` candidate 清除语义；golden 重新生成 14 个文件；J/K 轮后集成再重新生成 Xray 4 个 + sing-box 3 个（bypassLan 统一、FakeIP-first 顺序），`A0XrayFakeIpTest` 恢复顺序断言。
- **文档**：README/FEATURE_MATRIX 新增「模式语义矩阵、规则顺序语义」章节；README/CHANGELOG/ACCEPTANCE/FEATURE_MATRIX/PROGRESS 1.0.16 章节（最终 HEAD `2f29fb4` 验证数字）；`docs/1.0.16-audit-notes.md`（A–H + J/K + M/N/O/P/Q + R/S/T/U/V/W/Y 轮分线、最终验证数字、真机 10 条）；`evidence/2026-12-29/`。
- **版本**：`app/build.gradle.kts` 默认 versionName 1.0.16（versionCode 派生 10016）。
- **验证（最终 HEAD `2f29fb4` 干净 clone 证据）**：全量单测 **1292 项**（core-link 105 / core-config 321 含 1 个门控 skip / core-backup 50 / app 816；0 failures / 0 errors / 1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）；官方解析 13 PASS / 1 FAIL（旧 multi-protocol 缺 cronet）；evidence 脱敏 OK；Go 测试 `ok yuybox/mihomo-jni 0.158s`。签名 Release 1.0.16 / versionCode 10016（最终 HEAD 本地干净 clone 验证证据）：arm64-v8a 57,166,441 bytes（`a9cf69243e1a8de412c6f10e086873febbd4ca93a4468597e85dc67204b08404`，已复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.16-arm64-v8a-release.apk`）、armeabi-v7a 57,992,715（`aade86a22446744f70cb30d6f9005232c703a216d5caa89b4f608a4e9443a5cb`）、x86_64 61,144,482（`b59d20d58bb7b21f6a642ce20644f1c0c5cc3e16377efe4992119337d690cf54`）；`apksigner verify` v2 Verified，证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`；APK 不含 geodata、含三内核 `.so`。证据 `evidence/2026-12-29/clean-clone-test-build-1016.log`、`clean-clone-post-1016.txt`、`kernel-config-validate-1.0.16.txt`、`mihomo-go-test-1016.log`、`apk-size-manifest-1016.txt`；说明见 `evidence/2026-12-27/build-and-validation.md` §22。**状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）；真机与 1.0.15→1.0.16 覆盖安装待用户验收（ACCEPTANCE 3.18）。** **旧证据（已作废，仅留档不引用）**：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s` / 57,161,365 等）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s` / 57,094,353 等）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s` / 57,059,029 等）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / 57,042,137 / `1h 1m 36s`）。

## 1.0.15 (2026-12-28)

- **节点健康检查/自动故障转移**：单节点默认 60s URL 探活（息屏×3），连续失败 3 次自动切同组/订阅延迟最低节点并通知；URL_TEST/CHAIN 不接管；可关/调间隔。
  - 第三轮：冷却期通知（限频 60s）、切换失败进冷却、SELECTOR 落盘/回滚失败按真实状态通知（`rollbackUnavailable`/`previousTag`）、健康通知 `postHealthAlert` 失败重试 1 次并 WARN。
- **IPv6 AUTO 跟随**：网络 IPv6 能力变化去抖后自动 rebuild/reload TUN，失败保留旧会话并报错；非 AUTO 不重建。
- **检查更新**：GitHub Releases 严格 semver 仅提示新版本（禁降级），显示更新日志；ABI 资产走系统浏览器；自动静默/手动报错。
- **geodata 更新/体积/启动**：12h 更新通道（SHA256/结构校验/原子替换/失败保旧/日期显示/手动更新）；APK 移除 27MB geodata（arm64 56.9MB，<45MB 未达因三内核 .so 158MB，`useLegacyPackaging=false` 实测 161MB 故保持压缩）；baseline profile+profileinstaller（`baseline-prof.txt` 为手工最小占位，**不是**正式 Baseline Profile）；启动阶段计时日志。
  - 第三轮：`GeoDataProvisioner` 未知 marker 分类/自愈（`markerKind`/`recoveryFor`/`ensureWith`；已知 marker 损坏仍 fail-closed，无内置资产时在线自愈；新增测试）。
- **节点拖拽排序**：仅手动排序可长按拖拽，过滤子集移动合并回全量，持久化 sortOrder。
- **订阅失败通知/经代理更新**：失败通知+旧数据保留；每订阅/全局经代理（需连接+本地入站，失败不回退）；路径标注。
  - 第三轮：`SubscriptionUpdatePolicy.redactSecrets` 顺序修正（Authorization Bearer/Basic 整段、裸 Bearer/Basic、非 http scheme `vless://uuid@` 脱 userinfo/query、http 只留 `scheme://host`）+ 新测试。
- **应用选择器**：PACKAGE/UID 规则点选应用（图标/名称/包名/搜索/多选/手动兜底），规则列表显示应用名；VPN 分应用可搜索多选。
- **第三轮 pre-tag 修复（其他）**：Mihomo `LocalListenProbe` `/proc/net/tcp(6)` 通配 LISTEN + 属主 uid/inode 校验，`/proc` 不可读回退 loopback connect（不误回滚），UDP 仅 trace；TCP 测速 fd 泄漏修复、protect 失败/超时/不可达区分；归因自检 span 允许采样间隔（`silenceSince`）、代次 token 取数前捕获/emit 前复检；脱敏脚本扩全仓 + auth/bearer 凭据模式 + CI；CI `build` `needs: redaction`，`fix/*` push 跑单测+lint（发布/签名步骤仅 main/tag/PR/dispatch），redaction job 全分支；旧 evidence 作废标注（`superseded-4d78b86-*` 仅留档不引用）；README geodata/Baseline Profile 表述纠正。
- **验证**：1.0.15/10015；**已合并 main（`f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft；Actions run 52301218166 的 redaction / build / Attach signed APKs to GitHub Release 全部 success）；GitHub Release 正式资产为 CI 构建：app-arm64-v8a-release.apk 56,939,469 bytes（`fe4ffb8162868b15764f239c40cb624bfe26937f937c257eb99d42c7e5e953e7`）、app-armeabi-v7a-release.apk 57,763,303（`8184a07da9987297636f036814dc00b817dc69bd22d767471facedb3ec2d9a6b`）、app-x86_64-release.apk 60,916,226（`4feb33a56890789299a3266eddffde7eadaf5258a8a18cd2258867315510ccf4`），已下载 apksigner 核对 v2 Verified、证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`、aapt versionCode=10015 versionName=1.0.15、不含 geodata、含 libbox/libmihomo/libxray；与下方本地干净 clone 验证构建（arm64 56,937,929 `7fa246fd…`）哈希/大小不同，本地=验证证据、Release=正式发版资产；干净 clone 最终验证（commit `4467f73`）单测 830 项（104/177 含 1 skip/50/499；0 failures / 0 errors / 1 skipped）、`BUILD SUCCESSFUL in 41m 42s`（105 tasks，含 `:app:lintDebug`）、签名三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL、Go 测试通过（ok 0.235s）、evidence 脱敏 OK；日志 `evidence/2026-12-27/clean-clone-test-build-1015.log`（HEAD）、`clean-clone-post-1015.txt`、`kernel-config-validate-1.0.15.txt`、`mihomo-go-test-1015.log`、`apk-size-manifest-1015.txt`；旧的 `4d78b86 / 772 / 5de1ece3…` 证据已改名 `superseded-4d78b86-*` 并作废（仅留档不引用）；真机与 1.0.14→1.0.15 覆盖安装待验收。

## 1.0.14 (2026-12-28)

- **归因自检滑动窗口**：30s 窗口内 direct 增量=0 且总流量增量>100KiB（跨度≥30s、采样≥3）才降级一行+WARN；窗口滚动续期，direct 有增量临时恢复，旧样本滑出后可重新降级（修复涨 1 字节整代解除武装）；诊断日志 60s 限频、WARN 5min 限频。`OutboundTraffic` 带 generation token，service/tracker/accumulator 丢弃旧代次；Mihomo/Sing-box/Xray 累计 start/stop/reload 清理；Mihomo outboundCumulative/connectionTotals stop/start 清空。
- **lanShare 同端口 reload**：LocalMixedPortPreflight 监听重叠时跳过探测，不撞自身旧监听；新端口占用仍拒绝、旧配置继续。
- **通知字色深浅分离**：values 浅色 #FF000000/#B3000000，values-night #FFFFFFFF/#B3FFFFFF。
- **TCP 测速 protect**：TcpTester 建连前对 socket fd 调 YuyVpnService.protectSocket；VPN 活跃 protect 失败/异常/无 fd 直接失败，未连接照常直连，批量逐连接 protect；新增 VpnSocketProtector/TcpSocketGuard seam/测试。
- **省电**：AdaptivePollPolicy（Mihomo connections/proxies、Xray stats 无流量退避到 10s，有流量恢复 1s，sing-box 推送不变）；NotificationRefreshPolicy 亮屏 1s/息屏 10s（状态变化立即刷新，屏幕广播唤醒）；PersistentLog 1s/64KB 批写、FATAL/停止 flush；无 WakeLock。
- **验证/发版**：1.0.14/10014；干净 clone 单测 680 项（104/177 含 1 skip/50/349）、Go 测试通过、签名三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；真机项与覆盖安装 1.0.13→1.0.14 待用户验收。已合并 main/tag v1.0.14 由 GitHub Actions 构建并发布 Release。

## 1.0.13 (2026-12-28)

- **通知观感/标题（仿 NekoBox）**：保留 DecoratedCustomViewStyle+RemoteViews（BigTextStyle 折叠态不能保证标题+两行速度和显式字号颜色）。折叠标题「[分组] 节点名」15sp bold 单行省略，两行速度 14sp+lineSpacingExtra 3dp，上下 padding 4dp；展开标题 16sp bold，正文/总量 14sp，行距 3dp；主文字显式 #FFFFFF、次要 #B3FFFFFF（values/values-night 同值；浅色通知栏取舍待真机确认）；新增 connectedGroupName/ActiveMeta.groupName 传递与回滚。脱敏 publicVersion/按钮/总量保持。
- **守卫无限黑洞看门狗**：跳板 marker 改 onResume 后写（onNewIntent 重置重跑）；守卫 8s 超时自动重发 YuyVpnService ACTION_START（每 8s，最多 5 次，幂等），耗尽保持 TUN 阻断+通知，绝不自动放行直连；新引擎接管/停止/onRevoke 取消看门狗；`EngineSwitchGuardPolicy` 新策略与测试。
- **reload 增量端口预检**：`LocalMixedPortPreflight.reloadFailureMessage(old,new)` 仅新旧监听不重合时查新端口（改端口/localMixed false→true/lanShare 变化）；失败回滚 active/模式、旧配置继续运行并明确报错；同端口不误报。Mihomo Go 侧 `goStart` 用真实 `net.Listen` bind 探测（失败关 dup TUN 并返回错误），启动后 listener registry+TCP 校验；`MihomoEngine` reload 失败保留旧会话。重建 libmihomo.aar（41,188,210 bytes，SHA256 `9c837b26e0e3e7dda903be6e8ce8a6e205693c4b14b84135b4fe3c1887b12fb6`）。
- **通知归因自检**：规则模式总流量>0、direct 恒 0 持续 30s 且至少 3 次采样 → available=false 只显示总速度并 WARN（5 分钟限频）；direct 后续上报恢复；global/direct 不降级；不影响节点累计。
- **日志**：Xray `failed to process outbound` 提升 WARN（不降已有 WARN+）；ANSI 剥离（CSI/SGR/256/真彩/OSC/8-bit）接入 ConfigRedactor/LogRedactor、PersistentLog 落盘与导出、ServiceState 入库、LogReplayDeduplicator 解析前。
- **版本/验证**：1.0.13/10013；干净 clone 单测 643 项（104/177 含 1 skip/50/312）；Go 测试通过；签名 Release 三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；真机与 1.0.12→1.0.13 覆盖安装待验收。

## 1.0.12 (2026-12-28)

- **跳板等待 5 秒/自动恢复**：`:restart` 被 CLEAR_TOP|SINGLE_TOP 复用只走 onNewIntent 未重置；未 RESUMED 发 FGS 受后台限制；50×100ms 超时才兜底；noHistory 致等待中销毁。修复：每次切核 generation 令牌 + 跳板仅 NEW_TASK 新实例置前台 + onResume 才发 ACTION_START + onNewIntent 重置重跑；Manifest 显式 standard/去 noHistory；ack 50ms×10=500ms，服务收到 ACTION_START 即 ack 立即拉 MainActivity；failed/starting/started 时 UI 不重复 connect；日志含 generation/attempt/max/elapsed。
- **Mihomo 停机释放 2080 监听**：mihomo-jni teardown 关闭 controller 与全部代理监听（HTTP/Socks/Redir/TProxy/Mixed/ShadowSocks/VMess/TUIC/inbound/tunnel/DNS），waitTCPClosed 校验失败明确报错，goStart 校验配置端口绑定；重建 libmihomo.aar（41,181,412 bytes，SHA256 `f8dba27e585566c5406065af48b986322fcf5cd4abaf94483d356ae5f7845875`）。应用侧新增 LocalMixedPortPreflight 启动前占用检测（127.0.0.1/0.0.0.0）明确提示；保留默认 2080（不做迁移覆盖用户设置）。Go 测试 5 项通过。
- **通知展开对比度**：总量行 textColorPrimary 13sp；meta/Chronometer/节点行 @color/yuy_notification_secondary（values #B3000000 / values-night #B3FFFFFF 70%）13sp；RemoteViews 显式应用主题色；publicVersion 脱敏不变。
- **折叠恒两行**：TrafficSplitTracker markKnownSources(routeMode,finalTag)：GLOBAL/RULE direct 已知、DIRECT proxy=0 已知、finalTag 无效不冒充；YuyVpnService startEngine/reload 注入；available=total && directKnown && proxyKnown；首次采样 0；proxy=total-direct 钳制非负且和≤total；节点累计不注入零值。
- **版本/验证**：1.0.12/10012；干净 clone 单测 611 项（104/176 含 1 skip/50/281）、新 AAR 构建、apksigner v2、官方解析 13 PASS/1 FAIL；真机与 1.0.11→1.0.12 覆盖安装待用户验收。

## 1.0.11 (2026-12-28)

- **自动恢复超时根因修复（Mihomo→Xray 真机 8.6 秒）**：跳板 :restart 使用 SharedPreferences 读到上一轮旧值、且 :restart 未初始化 PersistentLog 导致 auto-restore 日志丢失；旧进程等 marker 1.5s 过短、abort 先放锁再写取消存在竞态、ACTION_START 异常无终态。改为 disk `files/restore-request` 原子文件（extra 仅兜底）、跳板进程初始化日志、显式 target、marker 等 4s、abort 先写 disabled 再放锁、服务 action 异常写 failed、UI 在 failed 时不再自动 connect、等待服务 ack 即拉 UI。修复后需连切三核 6 次不手动/10 秒内恢复/日志 auto-restore→started；真机待验收。
- **通知栏折叠两行自定义布局**：DecoratedCustomViewStyle + notification_collapsed/expanded RemoteViews；折叠/锁屏显示代理/直连两行速度（拆分不可用只显示总速度）；展开显示各自总量、内核/路由/绕过大陆/时长/节点/错误；按钮（断开/切换模式/重试）在展开视图；chronometer 用 elapsedRealtime；publicVersion 脱敏、LOW/静默不变。
- **FakeIP 快速拒绝补齐**：sing-box 改为无条件假 IP 段 reject（在 sniff/hijack-dns 后、用户规则/bypassLan 前；fakeip store 有映射先还原域名，无映射/关闭/残留快速拒绝）；Mihomo 三模式统一 mode:rule（direct=假 IP REJECT+MATCH,DIRECT；global=假 IP REJECT+MATCH,GLOBAL；显式 GLOBAL 组保留，MihomoEngine 按 MATCH,GLOBAL 继续 PUT 选中出站）；Xray 已无条件 blackhole；不再夸大“三核都有应用层持久化映射”（Xray-core fakeDns 无原生持久化字段）。
- **通知归因**：TrafficSplitTracker 分开 directKnown/proxyKnown，available 需双方+total 可用；只有代理数据不再把总量算代理；resetBaseline 保留会话累计并清 per-tag 基线；snapshot 以总流量钳制 direct，proxy=total-direct（proxy+direct≤total）。
- **订阅 id 迁移/恢复 TUN 检查**：NodeTrafficStore.migrateNodeTrafficRecords/remapProfileIds 随订阅 refresh idMap 迁移（合并/清旧键/清理下架），YuyRepository.replaceSubscriptionProfiles 调用；删除/去重/删订阅 prune；恢复旧引擎/旧配置两条路径补 VPN 无 TUN 检查，置 FAILED+通知且守卫保持阻断。
- **日志**：LogReplayDeduplicator 按连接 ID+正文去重（容量 512，保留不同连接/内容/无 ID 行），接入 Xray tail/EngineLogSeqGate/PersistentLogCore；XrayLogParser 正确映射 [Debug]/[Info]/[Warning]/[Warn]/[Error]/[Fatal]/[Panic]，access 默认 INFO、无头 error 回退 WARN，不再把 Info/Debug 标 WARN。
- **版本/验证**：1.0.11 / versionCode 10011；干净 clone 单测 591 项、签名 Release 三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；**真机与 1.0.10→1.0.11 覆盖安装全部待用户验收**。

## 1.0.10 (2026-12-28)

- **A. FakeIP 跨 reload/切模式持久化与快速拒绝**：sing-box/Mihomo 直连模式保留 FakeIP 与 cache/store-fake-ip，Xray direct 保留 fakeDns+强制 sniffing；切模式/同核 reload 不主动清映射，旧 198.18/15 假 IP（缓存页面连接）经映射/嗅探还原域名后继续直连；无映射假 IP 走 Xray blackhole、Mihomo/sing-box REJECT/快速拒绝，不再 5 秒直连拨号超时。Xray-core fakeDns 无原生持久化字段，依赖嗅探还原，无法嗅探的由 blackhole 快速拒绝。
- **B. 通知栏代理/直连拆分**：OutboundTraffic 改为三引擎按 tag 累计（sing-box 连接+链式每跳、Mihomo /connections chains、Xray stats outbound）；通知正文两行「代理 ↑↓ / 直连 ↑↓」，展开加代理/直连各自会话总量；拆分数据不可用时明确只显示总速度，不冒充代理速度。
- **节点流量累计**：节点卡片右下角累计 `↑ ↓`（无数据「—」），落盘 files/node-traffic.json，profileId 为键跨会话/重启/切内核累加，订阅更新/改名不丢，删节点 prune；长按单节点「重置流量统计」、设置「重置全部节点流量统计」；格式复用通知 formatBytes；Mihomo 快照丢最终增量等限制在功能矩阵注明。
- **C. 审计修复**：通知切模式 reload 失败回滚 routeMode/bypassCn（纳入 SessionRollbackSnapshot），通知/设置不再显示假新模式；引擎启动/重载成功但 VPN 无 TUN 置 FAILED+失败通知，守卫保持阻断，不再误报已连接。
- **D. 细节**：失败通知加 VISIBILITY_PRIVATE+脱敏 publicVersion；monochrome 图标缩进 66dp 安全圆；切模式失败原因进通知 contentText；版本 1.0.10 / versionCode 10010。
- **验证**：干净 clone（commit 3641d23）单测 545 项、签名 Release 三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；**真机项与覆盖安装 1.0.9→1.0.10 全部待用户验收**。

## 1.0.9 (2026-12-28)

- **切内核自动恢复（真机 1.0.8 根因修复）**：1.0.8 真机日志显示两次切内核新进程已启动、守卫 VPN 持续黑洞、主窗口未回前台、手动打开 App 才 `startEngine`。1.0.9 将自动恢复与 UI 解耦：可见 `EngineRestartActivity` 确认旧进程退出后直接启动 `YuyVpnService` `ACTION_START`（带目标引擎、切换前连接状态 extra），不依赖 `MainActivity` 创建；服务校验目标与 active meta 一致，启动成功才撤守卫；失败保持守卫阻断、通知点按可打开 App 或重试；主窗口 `CLEAR_TOP|SINGLE_TOP` 拉起，失败不影响已恢复连接；修复 `MainActivity` 仅在 `savedInstanceState==null` 消费自动重连标记导致永不恢复的问题；服务/UI 状态对齐，恢复中不误报 FAILED/blocked；ACTION_START 幂等防并发重复 startEngine。
- **通知栏详细版**：当前节点标题（无节点 YUY-Box）；速度第一行；展开 BigText 显示会话总量、内核·路由模式·绕过大陆开/关·连接时长/失败原因；chronometer 由系统计时；按钮「断开」+「切换模式」（全局→规则→直连，走现有 build/persist/reload，失败回滚并显示原因）+ FAILED「重试」；守卫阻断通知显示「切换内核中，已阻断防直连」+重试；STOPPED 不驻留；`VISIBILITY_PRIVATE`+脱敏 publicVersion，锁屏不露节点名；渠道保持 LOW；补 `formatBytes`/内容单测。
- **应用图标**：使用用户提供的 `yuy-box-icon-1024.png`（原图 `docs/assets/icon-1024.png`）：adaptive 前景 80dp 安全缩放 + 蓝紫渐变背景、`ic_launcher_round`、mdpi~xxxhdpi 旧版 mipmap 全部重生成；monochrome 猫耳耳机人物抱盒剪影；通知小图标/快捷方式 tile 换盒+Y 单色剪影；默认 splash 使用新 launcher 图标；README 顶部更新。
- **Xray 应用层 URL 测速**：不再返回“内核不支持”：已连接且为当前链路时经本地 mixed 入口发 HEAD 到相同测速 URL、计首字节耗时、延迟事件 `type=app` 进同一延迟历史/曲线并标注应用层；链式测端到端；未连接/非当前节点/未开本地 mixed 明确报「URL 测速失败：原因」，不报假延迟；Xray 不支持逐跳 URL 测速；错误文案人话化、过滤 `p_...` 内部 ID；sing-box/Mihomo 不回退。
- **证据/文档**：清理 evidence 首行开发主机 IP+端口并新增归档前脱敏规则；对齐 ACCEPTANCE 三处 golden/解析“未重跑”表述；版本 1.0.9 / versionCode 10009；**真机项全部待用户验收**（6 次连切内核、通知、图标、Xray URL 测速、覆盖安装 1.0.8→1.0.9），不声称通过。

## 1.0.8 (2026-12-27)

- **1.0.8 复审补修（1e3dd45 审计）**：UI/service 幂等 hash 纳入 TUN 参数指纹，单独改 per-app/allowBypass 不再被静默吞掉（引擎明确拒绝并要求断开重连）；跳板 Activity 写 ready marker 旧进程确认后才退出，未确认不杀旧进程；守卫 marker 写失败时 onRevoke 将旧服务置 FAILED/阻断而非显示已连接；用户 FakeIP 段 IP-CIDR DIRECT 生成期拦截；FakeIP 关/直连残留假 IP 兜底（Xray 无条件 blackhole；Mihomo 仅 rule 模式 REJECT；sing-box 在 rule/global 模式把 REJECT 放在 bypassLan 之前；**Mihomo global/direct 因内核忽略 rules 无规则兜底、sing-box direct 不生成规则，残留假 IP 可能直连拨号失败或（Mihomo global）交给 GLOBAL/节点，属于明确限制，不宣称三内核兜底**）；Xray 源日志改为 1MiB 硬上限（超限即截断并记录 dropped）且异核清空清源文件；GLOBAL 根因改为未证实；IPv6 文案统一“需断开重连”；当前 1.0.8 测试数/APK 以干净 clone 复验结果为准；历史版本测试数保留原值，不统一改写。


> 状态：代码 + 单测层面；**不声称任何真机通过**。真机验收清单见 `ACCEPTANCE.md` 3.10，全部待用户真机验收。

- **A0 Mihomo DIRECT DNS**：`bypassLan` 私有网段列表排除 `198.18.0.0/15`，避免 FakeIP 连接被 `DIRECT` 抢走；直连模式不启用 FakeIP、改用直连真实 DNS；`default-nameserver` 必须是纯 IP 的 UDP/TCP 直连 DNS 做 bootstrap（不满足生成期报 `DNS_BOOTSTRAP_INVALID`）；解析代理服务器域名固定走直连 DNS；配置固定 `geo-auto-update: false`，离线 geodata 不自动在线更新。
- **A0 Xray FakeIP 边界**：直连模式禁用 FakeIP 并告警 `FAKEIP_DISABLED_DIRECT`；启用 FakeIP 时强制开启 sniffing、`destOverride` 含 `fakedns` 且 `metadataOnly=false`（未开 sniff 时告警 `FAKEIP_FORCES_SNIFF` 并自动启用）；Xray 把 `198.18.0.0/15`、`fc00::/18`（IPv6 开启时另含 `2001:2::/48`）**无条件**指向 blackhole；Mihomo 仅 rule 模式且 FakeIP 关闭时 REJECT 残留假 IP，global/direct 内核忽略 rules 无规则兜底；sing-box 在 rule/global 且 FakeIP 关闭时把 reject 放在 bypassLan 之前（direct 不生成兜底）；用户 IP-CIDR 指 FakeIP 段且 DIRECT 无论 FakeIP 开关生成期报 `FAKEIP_RANGE_DIRECT`。
- **A0 切内核窗口**：`:restart` 跳板以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 置顶到原主任务并 `finish()`（不再使用 `finishAndRemoveTask()` / `CLEAR_TASK`）；新进程 `MainActivity` 以 `CLEAR_TOP|SINGLE_TOP` 复用原任务。切换期间仍有短暂断网，最近任务是否只剩一张卡片待真机验证。
- **A 守卫与失败处理**：`:guard` 不再 30 秒自动停止；8 秒未被新引擎接替时只更新通知并继续黑洞阻断，由用户重试/手动停止或新 VPN 替换。服务启动失败时先尝试建立守卫 VPN；守卫失败则保留现有 TUN 继续阻断（不关闭唯一 TUN 造成静默直连），拒绝时通过 UI 失败回调显示原因。旧进程退出改为文件锁握手（`files/restart-old.lock`），跳板拿到锁才启动新进程，替代 PID 轮询。
- **B reload/TUN 安全**：reload 前比较 TUN 参数指纹（MTU/IPv6/DNS/路由/分应用/excludeSelf 等），参数变化明确拒绝并要求断开重连，绝不静默复用旧 TUN；`EngineReloadException(oldConfigRestored=true)` 让服务层不再执行第二轮 reload；保留 `mihomo-jni` 启动时 `syscall.Dup` TUN fd 的 double-close 修复证据。
- **C 日志上限/清空/导出**：Xray access/error 源日志单文件上限 1 MiB（`XrayLogFiles`，access+error 合计最多 2 MiB），仅在 tail 完整消费后原地截断；清空日志同步清源文件；导出包含历史进程日志与 `LOG FILE` 边界并继续脱敏（导出的是已 tail 入应用日志的行，不是源文件原文）。应用自身 `files/logs/` 仍为 2 MiB/份、按天/大小轮转、保留最近 3 份。
- **D 防篡改/离线更新**：离线 geodata 每次启动前校验 SHA-256（随包资产与解压目标均校验），损坏/缺失拒绝启动；Mihomo `geo-auto-update: false`；`.gitattributes` 将 `*.dat` 标为 binary，避免文本转换破坏 geodata。
- **E GLOBAL 根因（未证实）**：代码路径只能证明 `mode` 严格来自 `settings.routeMode`，无自动 GLOBAL→RULE 逻辑；1.0.6 日志无法反推启动与 reload 之间设置是否被改，根因未证实。新增 `active config prepared` 日志，保留显式 GLOBAL 组与 `PUT /proxies/GLOBAL`。Mihomo `store-selected: false` 会让 reload/重启后的组内手动选择回到配置顺序首节点，UI 已加提示，属于当前实现限制。
- **F procfs/能力边界**：procfs 回退全量扫描最多 4 次/秒、查询结果缓存 5 秒、命中日志 5 秒限频；现代 Android 对 `/proc/net` 与其他进程 fd 的访问受厂商/版本限制，**能力未在真机证实**。FakeIP 映射跨内核切换（尤其 Xray 无持久化）可能缺失，相关日志 5 秒限频，缺失时不静默改走错误出站；真机待验证。
- **G IPv6 自动模式**：关闭/自动/开启三档均写入启动日志；自动模式按当前网络是否有全局 IPv6 解析为 enabled/disabled，并把 configured/effective 固化到 active meta，服务启动/重载按 effective 值构建 TUN 与配置，避免配置与 TUN 不一致。
- 版本 `1.0.8`；同签名、versionCode 递增，**1.0.8 覆盖安装未真机验证**（1.0.6/1.0.7 同样只满足同签名、versionCode 递增，覆盖安装未真机验证）。

## 1.0.7 (2026-12-27)

- **绕过大陆三核等价（A）**：Mihomo 生成 `GEOSITE,cn,DIRECT`/`GEOIP,cn,DIRECT,no-resolve` 与 `geodata-mode: true`；Xray 生成 `geosite:cn`/`geoip:cn` 直连路由并支持 GEOSITE/GEOIP 路由与 DNS 规则；sing-box 保持 `.srs`。三内核均随 APK 打包离线 `geosite.dat`/`geoip.dat`（Xray v26.9.30 官方，SHA256 校验），新增 `scripts/fetch-geodata.sh`，离线优先；Mihomo/Xray 国内域名 DNS 走直连（Mihomo 同时设置 fake-ip-filter geosite:cn）；规则顺序统一为局域网 → 绕过大陆 → 用户规则 → MATCH。新增三内核 `golden/.../bypass-cn.*` 与 `mihomo/global-mode.yaml`，官方 sing-box/xray/mihomo 解析校验通过。
- **Mihomo 模式/选中节点确定性（B）**：GLOBAL 模式显式生成 GLOBAL 组且首项为选中节点，规则模式不操作 GLOBAL；启动日志打印真实 mode/finalTag，GLOBAL 落地后记录选中出站；reload/冷启动/重启路径配置模式一致。
- **最近任务单卡片（C，目标）**：`:restart` 跳板 `excludeFromRecents + noHistory + 独立 taskAffinity`，等旧进程退出后以 `NEW_TASK|CLEAR_TOP|SINGLE_TOP` 复用主任务并 `finishAndRemoveTask()`；该 `finishAndRemoveTask()` 实现已于 1.0.8 改为 `finish()`（保留主任务），效果待真机验证。
- **Xray 可观测性（D）**：开启 `log.access`，XrayEngine 实时 tail `xray-access.log`/`xray-error.log` 进入应用日志（脱敏、分级）；stats 流量计数照常；不支持操作仍明确报错。
- **sing-box 控制通道（E）**：先启动/重载服务再订阅 CommandClient，reload 先 retire 旧 client；旧 epoch/重复/停止中的断连不再告警或重复重连，只重连 client，绝不重载隧道；新增 CommandClientPolicy 测试。
- **进程归属/FakeIP/连接拒绝（F）**：`FindConnectionOwner` 增加 procfs 回退，未知 owner 返回空 owner（不再刷 failed to search process）；sing-box FakeIP 持久化 cache_file 校验，Mihomo `store-fake-ip: true`；连接拒绝/超时日志分类带 outbound/target。
- **IPv6 显式化（G）**：设置/启动日志显式打印 IPv6 模式；关闭时明确为 “disabled by setting”，AAAA 空答是用户知情行为，默认值保持不变。
- **降低切内核直连窗口（H，非零窗口）**：Mihomo reload 保留 TUN fd（stop 不再关闭 VpnService TUN）；切内核先用独立 `:guard` 进程守卫 VPN 建立黑洞 TUN（fail-closed，30s 超时兜底），再结束旧进程/启动新内核；跳板等待旧进程真正退出。此处的 30 秒自动退出已在 1.0.8 改为持续阻断；VpnService 接管/替换时序由系统决定，不能据此声称不存在直连窗口，真机未验证。
- 版本 `1.0.7` / versionCode `10007`；签名 Release 三 ABI APK 通过 apksigner verify；同签名、versionCode 递增，**覆盖安装未真机验证**。

## 1.0.6 (2026-12-27)

- 持久化日志（files/logs，轮转 3 份、每行 flush、进程边界、UncaughtExceptionHandler、导出历史进程日志）、三内核 native 时序日志。
- 切内核进程重启方案（`:restart` 跳板）、冷启动 `ensureInitialized`、Mihomo TUN fd dup/stop 幂等 + Clash 遥测 stop 前退出、Xray `fakeDns` 格式修复与错误分类透传、Xray 显式 DNS 路由、证书 pin/链式组跳矩阵修正。
- 版本 `1.0.6`；同签名、versionCode 递增，**覆盖安装未真机验证**。

## 1.0.5 (2026-12-27)

- 启动闪退修复：启动时不再同时加载三个内核原生库（懒加载/按需初始化）。

## 1.0.4 (2026-12-27)

- 审计闭环：Mihomo GLOBAL 出站、Xray/Mihomo 默认 proxy 规则出站、exclude-self ALLOWLIST/失败中止、Xray remote DNS 显式路由、Mihomo WG 多地址报错、证书 pin/链式组跳矩阵修正。
