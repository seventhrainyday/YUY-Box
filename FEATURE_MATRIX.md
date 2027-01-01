# 功能矩阵（FEATURE_MATRIX）

## 2.0.0 全运行模式

默认 VPN Service 和仅代理继续使用既有三核路径。root 使用独立 CLI 与统一启停事务，缺能力、缺授权、配置错误或校验失败明确报错；已接管的流量保留持久 DROP，只有显式停止且精确清理确认后解除。以下是实现路径，均不代表用户设备数据面通过。

| 运行模式 | sing-box | Mihomo | Xray | 应用出站规则 |
| --- | --- | --- | --- | --- |
| VPN Service | 原有 VpnService | 原有 VpnService | 原有 VpnService | 原有 Android UID 路径 |
| TPROXY(ROOT) | tproxy 入站 | tproxy listener | dokodemo-door + tproxy | OUTPUT UID 通道，支持 PACKAGE/完整 UID |
| TUN(ROOT) | 原生 TUN | 原生 TUN listener | 明示 TUN2SOCKS 桥 | 先按截流范围等价计算应用规则；实际依赖应用身份时明确拒绝 |
| eBPF(ROOT) | TC/eBPF → 原生 TUN，实验 | TC/eBPF → 原生 TUN，实验 | ROOT_ENGINE_UNSUPPORTED | 同 TUN |
| TUN2SOCKS(ROOT) | 独立桥 → SOCKS | 独立桥 → SOCKS | 独立桥 → SOCKS | 同 TUN |
| BPF2SOCKS(ROOT) | TC/eBPF → 独立桥 → SOCKS | TC/eBPF → 独立桥 → SOCKS | TC/eBPF → 独立桥 → SOCKS | 同 TUN |
| REDIRECT(ROOT) | redirect 入站 | redir listener | dokodemo-door + redirect | OUTPUT UID 通道，支持 PACKAGE/完整 UID |

所有 root 路径均是 IPv4；独立 DNS 监听处理受管 TCP/UDP 53。REDIRECT 其余 UDP 明确阻断，其他 root 路径代理 TCP/UDP；ICMP 等非 TCP/UDP 流量不假定受代理支持。应用 allowlist/denylist 与 root/self/shell 排除独立于出站规则，TUN/桥模式也可使用截流名单。

| 条件 | 行为 |
| --- | --- |
| root 启动前本 App VPN/守卫仍在运行 | 建持久 gate 后自动停止，确认交接后启动；失败保留阻断 |
| 第三方 VPN、专用链/mark/table/TC 冲突 | 明确拒绝，不覆盖其他软件对象 |
| 原偏好启用 IPv6/FakeIP/mixed/LAN 分享 | 仅 root 会话副本关闭；原偏好不改写，受管 IPv6 阻断 |
| 规则模式 PACKAGE/UID + TUN/eBPF/桥 | 截流范围内恒真/恒假的谓词自动等价处理；需要区分受管应用时 ROOT_APP_RULE_UNSUPPORTED，并记录原规则索引/类型 |
| PACKAGE 未知、共享 UID、空 allowlist、超量通道 | 分别明确 ROOT_PACKAGE_UNRESOLVED / ROOT_PACKAGE_AMBIGUOUS / ROOT_EMPTY_ALLOWLIST / ROOT_TOO_MANY_UIDS |
| su、owner/connmark、策略路由、TUN、TC/eBPF 或程序缺失 | ROOT_* 明确失败，不启动另一模式 |
| 故障、配置更新或网络规则变化 | 先阻断再终止/重建，核对程序、监听、TUN/TC、规则内容和路由后发布 RUNNING |
| root 遥测、自动健康切换、VPN 拨测、特殊 endpoint | 明确不可用；不显示虚构结果 |

root 能力探测按失败步骤给出错误码；日志包含具体命令、退出码与脱敏 stderr，并保留首个失败和清理失败。su 标准输出和错误输出独立采集，管理器的 stderr 提示不影响身份判断。

缺少 addrtype 扩展时，probe、阻断 gate 与安装共用逐个本机地址绕过：IPv4 使用 /32、IPv6 使用 /128，并限定回环出口；保留回环、未指定、组播与有限广播目的地址，不把普通私网/局域网网段整体直连。成功兼容会记录 ROOT_LOCAL_BYPASS_FALLBACK；地址读取、解析或规则安装失败仍明确拒绝，地址集合改变须阻断并重建。

实现、错误边界及完整清单见 [设计](docs/2.0.0-root-tproxy-design.md) / [验证](docs/2.0.0-root-tproxy-validation.md)。证据必须绑定最终 HEAD；17 个支持组合的原生解析与五 CLI×四 ABI 检查不能替代设备连通性、DNS、泄漏和故障注入验收。


> 当前开发分支为 `fix/1.0.18`，见 [当前审计](docs/1.0.18-audit.md) 和 [真机复验清单](docs/1.0.18-validation.md)。
> 下列历史验证记录以 2026-12 全仓审计修复后的 `fix/1.0.16` 与 2026-12-30 热修 `fix/1.0.17` 为准（验证完成：HEAD `2f29fb4`，1292 单测，已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674））；每次发版请同步更新本文件、`PROGRESS.md` 与 `README.md`。
> 状态含义：**完成** = 代码 + 单测；**部分** = 有实现但有已知限制/缺实测；**未做/未验证** = 尚未实现或未做真机验证。
> 参考对象仅限 NekoBox 公开界面结构与 sing-box 官方文档；不复制其代码/素材/商标。
> **1.0.14 真机状态**：1.0.14 完成归因滑动窗口/代次、lanShare 同端口 reload、通知浅深字色、TCP protect、省电退避/日志批写；1.0.14 已合并 main/tag v1.0.14 由 GitHub Actions 发 Release（签名证书核对 64181674…）；真机项与覆盖安装 1.0.13→1.0.14 待用户验收（ACCEPTANCE 3.16），不得写成“已通过真机”。
> **1.0.15 真机状态**：1.0.15 完成节点健康检查/故障转移（含冷却期通知/回滚真实状态通知）、IPv6 AUTO 跟随、应用内检查更新、geodata 12h 更新/APK 去 geodata、节点拖拽排序、订阅失败通知/经代理更新、路由规则应用选择器，以及第三轮 pre-tag 修复（订阅脱敏顺序、geodata marker 分类/自愈、Mihomo LocalListenProbe、failover 冷却/通知重试、TCP 测速 fd 泄漏、归因 span/代次、脱敏脚本+CI）；**已合并 main（`f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`，Merge branch 'fix/1.0.15'）/ 已打 tag `v1.0.15` / 已发 Release**（https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 ，非 draft；Actions run 52301218166：redaction / build / Attach signed APKs to GitHub Release 全部 success）；真机项与覆盖安装 1.0.14→1.0.15 待用户验收（ACCEPTANCE 3.17），不得写成“已通过真机”。
> **1.0.16 状态（2026-12-29；验证完成，待合并 main / 待打 tag v1.0.16）**：分支 `fix/1.0.16`；**最终 HEAD 干净 clone 验证（commit `2f29fb4`）**：全量单测 **1292 项**（105/321 含 1 个门控 skip/50/816；0 failures / 0 errors / 1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）、官方解析 13 PASS/1 FAIL、evidence 脱敏 OK、Go 测试 ok 0.158s；签名 Release 1.0.16/10016 本地干净 clone 构建（arm64 57,166,441 `a9cf6924…` / armv7 57,992,715 `aade86a2…` / x86_64 61,144,482 `b59d20d5…`；apksigner v2 Verified、证书 `64181674…`、不含 geodata、含三内核 `.so`）；证据 `evidence/2026-12-29/`。**状态：验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）**；A–H 与 J/K 两轮追加审计（含“未做/部分”）、M/N/O/P/Q 五轮摘要、R/S/T/U/V/W/Y 轮明细见 `docs/1.0.16-audit-notes.md`；**1.0.16 没有真机通过证据**（ACCEPTANCE 3.18 全部待用户真机验收）。旧证据（已作废，仅留档不引用）：`superseded-7a73a8c-*`（`7a73a8c` / 1274 单测 / `15m 32s` / 旧 APK 57,161,365 `c2eb6f02…`）、`superseded-0522f6f-*`（`0522f6f` / 1142 单测 / `1h 4m 14s` / 旧 APK 57,094,353 `5e8df724…`）、`superseded-8a59c36-*`（`8a59c36` / 1068 单测 / `14m 8s`）、`superseded-fdb7ae9-*`（`fdb7ae9` / 1012 单测 / `1h 1m 36s`）。

> **三内核阶段的严格区分**：本文的「完成」只表示代码 + 单测/配置解析（含 golden）已完成，**不代表真机通过**；
> 三内核（sing-box / Mihomo / Xray）与链式增强的真机数据面验收见 `ACCEPTANCE.md`，当前该文件全部数据面条目仍为「未实测」。

## 三内核能力矩阵（sing-box 1.14.12 / Mihomo v1.19.36 / Xray v26.12.22）

> 版本钉定（2026-12）：sing-box **1.14.12**（`scripts/build-libbox.sh`）、Mihomo **v1.19.36**（`scripts/build-mihomo.sh`）、
> Xray-core **v26.12.22**（`scripts/build-xray.sh`）。机器可读矩阵由 `com.yuybox.core.config.EngineCapabilities` /
> `EngineCapabilityMatrix` 提供；摘要同步自 `core-config/src/test/resources/engine-capability-matrix.md`。
>
> ✅ 支持（生成器已实现等价配置映射）｜🟡 部分/近似（有限制，矩阵给 warning 或字段级校验）｜❌ 不支持（生成期明确报错，禁止静默丢弃/改语义/回退直连）。
> **以下「支持」均指代码/生成器/单测/配置 golden 层面；三内核真机数据面全部未实测，不得当作通过。**
> 生成前校验：Mihomo/Xray 生成器先调用 `EngineCapabilities.validate(request, engine)`；带 `ERROR_` 前缀的消息阻断生成并返回 Failure，
> 未引用节点产生 `PROFILE_SKIPPED` warning；被选中/链跳/规则引用的不支持项必须是 error。sing-box 生成器仍沿用既有 `validateProfile`/字段校验
> （保持旧行为零回归；矩阵代码已提供单测，数量以 1.0.15 实测 830 项为准）。以上均不代表真机通过。

### 1. 协议（出站）

| 协议 | sing-box 1.14.12 | Mihomo v1.19.36 | Xray v26.12.22 |
|---|---|---|---|
| Shadowsocks（含 2022） | ✅ 含 SIP003 插件 | ✅ 含 2022；obfs/v2ray-plugin/shadow-tls/restls | ✅ 含 2022；无 SIP003 插件 |
| VMess | ✅ | ✅ | ✅ |
| VLESS | ✅（Vision） | ✅（Vision） | ✅（Vision、VLESS Encryption） |
| Trojan | ✅ | ✅ | ✅ |
| Hysteria 1.x | ✅ | ✅ | ❌（hysteria 出站只接受 version=2） |
| Hysteria2 | ✅ | ✅ | ✅（protocol=hysteria + transport=hysteria + version=2；无端口跳跃/obfs） |
| TUIC | ✅ | ✅（v4/v5） | ❌ |
| WireGuard | ✅（endpoint） | ✅ | ✅ |
| AnyTLS | ✅ | ❌ | ❌ |
| Naive | ✅ | ❌ | ❌ |
| SSH | ✅ | ✅ | ❌ |
| SOCKS | ✅（4/4a/5） | ✅（仅 5） | ✅（仅 5） |
| HTTP | ✅ | ✅ | ✅ |
| tsubasa（预留） | ❌ | ❌ | ❌ |

### 2. 传输 / TLS / 特性

| 能力 | sing-box | Mihomo | Xray |
|---|---|---|---|
| TCP / RAW | ✅ | ✅ | ✅ |
| WebSocket | ✅ | ✅ | ✅ |
| gRPC | ✅ | ✅ | ✅（上游标 deprecated） |
| HTTP / H2 传输 | ✅ | 🟡 VLESS/VMess 支持；Trojan 不支持 | ❌ v26.12.22 已移除 |
| HTTPUpgrade | ✅ | 🟡 ws + `v2ray-http-upgrade` | ✅ |
| QUIC（V2Ray） | ✅ | ❌ | ❌ v26.12.22 已移除 |
| XHTTP / SplitHTTP | ❌ | ❌ | ✅ |
| mKCP | ❌ | ❌ | ✅ |
| TLS | ✅ | ✅ | ✅ |
| REALITY | ✅ | ✅（仅 X25519；VLESS/VMess 不支持 ws） | ✅（仅 RAW/XHTTP/gRPC） |
| REALITY 后量子（X25519MLKEM768 / ML-DSA-65） | 🟡 曲线与 chrome_pq 指纹有；无 mldsa65Verify | 🟡 Android 默认 chrome 支持混合握手，无 mldsa65Verify | ✅（X25519MLKEM768 + mldsa65Verify） |
| uTLS 指纹 | ✅ | ✅ | ✅ |
| ECH | ✅ | ❌ | ✅ |
| 证书 pin | ✅（SPKI SHA-256） | ❌ 节点模型是 SPKI pin，Mihomo 接受的是证书 DER SHA-256，无法安全转换；生成期明确报错 | ❌ 节点模型是 SPKI pin，Xray 接受的是 DER SHA-256，无法安全转换；生成期明确报错 |
| VLESS Encryption | ❌ | ❌ | ✅ |
| mux | ✅ smux/yamux/h2mux | ✅ smux/yamux/h2mux | 🟡 仅 mux.cool |
| UDP over TCP | ✅（SS/SOCKS4a/SOCKS5/Naive） | ✅（SS） | ❌ |
| hopInterval / serverPorts 端口跳跃 | ✅ | ✅（Hysteria/Hysteria2） | ❌ |
| SS SIP003 插件 | ✅ | ✅ | ❌ |
| Hysteria2 salamander obfs | ✅ | ✅ | ❌ |

TLS 关闭能力随协议与内核而异：sing-box 的 Hysteria/Hysteria2/TUIC/AnyTLS、Mihomo 的 Trojan/Hysteria/Hysteria2/TUIC 及 Xray 的 Hysteria2 不支持关闭 TLS；显式关闭会在生成期报错。sing-box/Xray 的 Trojan 可按配置关闭。

### 3. 路由规则

| 规则 | sing-box | Mihomo | Xray |
|---|---|---|---|
| DOMAIN / DOMAIN_SUFFIX / DOMAIN_KEYWORD / DOMAIN_REGEX | ✅ | ✅ | ✅ |
| IP_CIDR | ✅ | ✅ | ✅ |
| PORT | ✅ | ✅ | ✅ |
| PROTOCOL（嗅探协议） | ✅ | ❌ | 🟡 仅 http/tls/quic/bittorrent 且需 sniffing |
| INBOUND（入站） | ✅ | 🟡 IN-TYPE/IN-NAME 近似 | ✅ inboundTag |
| GEOSITE | ✅ 本地 .srs | ✅ 随包离线 geosite.dat（geodata-mode:true），不读 .srs | ✅ 随包离线 geosite.dat，不读 .srs |
| GEOIP | ✅ 本地 .srs | ✅ 随包离线 geoip.dat（geodata-mode:true），不读 .srs | ✅ 随包离线 geoip.dat，不读 .srs |
| PACKAGE（Android 包名） | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| UID | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| invert 取反 | ✅ | ✅ NOT | ❌ |
| 本地 `.srs` 规则集 | ✅ | ❌（.mrs/.yaml/.list） | ❌（geosite.dat/geoip.dat） |

### 4. 能力 / 组 / 链式 / FakeIP / 分应用 / urltest / TUN / 遥测

| 能力 | sing-box | Mihomo | Xray |
|---|---|---|---|
| FakeIP | ✅ dns fakeip | ✅ enhanced-mode: fake-ip | ✅ fakeDns + sniffing destOverride fakedns+others（**需 sniffing；1.0.8 生成器强制 `metadataOnly=false`，缺失 fakeIP 走 blackhole；真机未验证**） |
| 按应用 VPN 白名单/黑名单 | ✅ VpnService 层，与内核无关 | ✅ VpnService 层，与内核无关 | ✅ VpnService 层，与内核无关 |
| 路由规则 PACKAGE | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| 路由规则 UID | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| 链式（节点 detour） | ✅ detour | ✅ dialer-proxy | ✅ streamSettings.sockopt.dialerProxy（v26.12.22 已移除 proxySettings） |
| 链式跳引用代理组 | ✅ detour 可指向 selector/urltest | ❌ 生成器当前只接受节点跳（组跳报 `CHAIN_HOP_UNSUPPORTED`），与矩阵一致 | ❌（dialerProxy 只能指向单个出站 tag） |
| selector 组 | ✅ | ✅ | 🟡 无 selector；固定为当前选中成员，运行时不可切换，规则不能引用动态 selector |
| urltest 组 | ✅ | ✅ | 🟡 balancer + observatory 近似 |
| TUN | ✅ | ✅ | ✅ 原生 proxy/tun（Android 通过环境变量传 VpnService fd） |
| Clash API 遥测 | ✅ | ✅ | ❌ |
| 流量统计 | ✅ | ✅ | 🟡 stats gRPC 流量计数 |
| 连接列表（目标/规则/出站/进程） | ✅ | ✅ | ❌ 原生不可得，UI 必须明示只能提供流量统计 |

> 生成器补充说明（实现层限制，优先级低于上游能力）：三内核 CHAIN 组展开当前都要求**节点跳**；sing-box 还支持首跳引用代理组，
> Mihomo/Xray 生成器对 `group:` 跳返回 `CHAIN_HOP_UNSUPPORTED`；Xray selector 不生成动态 selector 组，按当前选中成员固定；
> Xray URL_TEST 生成 balancer + observatory 并给 `ENGINE_PARTIAL_FEATURE` warning。真实行为仍以真机验收为准。

### 5. DNS

| 能力 | sing-box | Mihomo | Xray |
|---|---|---|---|
| UDP / TCP / TLS / QUIC / HTTPS | ✅ | ✅ | ✅ |
| 远程 / 直连双 DNS | ✅ | ✅（nameserver / 代理后缀） | 🟡 模块自行直连查询，经代理需额外合成 |
| DNS 规则 DOMAIN / DOMAIN_SUFFIX | ✅ | ✅ nameserver-policy | ✅ server domains |
| DNS 规则 DOMAIN_KEYWORD | ✅ | ❌ | ✅ |
| DNS 规则 GEOSITE | ✅ 本地 .srs | ✅ 随包离线 geosite.dat | ✅ 随包离线 geosite.dat |
| DNS 规则 REJECT | ✅ | ✅ rcode:// 近似 | ❌ |
| 关闭缓存 | ✅ | 🟡 内存缓存常开 | ✅ |
| strategy PREFER_IPV4 | ✅ | ✅ 双栈近似 | 🟡 无严格 IPv4 优先 |
| strategy PREFER_IPV6 | ✅ | 🟡 无严格 IPv6 优先 | 🟡 |
| strategy IPV4_ONLY | ✅ | ✅ ipv6: false | ✅ UseIPv4 |
| strategy IPV6_ONLY | ✅ | ❌ | ✅ UseIPv6 |
| final（远程/直连/拒绝） | ✅ | ✅ / 🟡 REJECT 近似 | ✅ / 🟡 REJECT 近似 |
| 解析代理域名走直连/远程 | ✅ | ✅ / 🟡 | 🟡 |
| DNS 查询经代理 | ✅ | ✅ #代理组后缀 | 🟡 不能保证 |
| DNS insecure（跳过证书校验） | ✅ | ❌ | ❌ |
| DNS 自定义 serverName | ✅ | 🟡 由 URL 主机名决定 | 🟡 由服务器地址主机名决定 |

### 7. 1.0.8 能力边界与未证实项

> 1.0.7 已支持的 GEOSITE/GEOIP（Mihomo/Xray 离线 geodata、sing-box `.srs`）与三核 bypassCn 语义保持不变；本节只追加 1.0.8 的限制，不把未验证项写成通过。

- **Mihomo DIRECT DNS**：`bypassLan` 私有网段不包含 `198.18.0.0/15`（FakeIP 段不得被 DIRECT 抢走）；直连模式不启用 FakeIP、改用直连 DNS；`default-nameserver` 必须是纯 IP 的 UDP/TCP 直连 DNS，否则生成期 `DNS_BOOTSTRAP_INVALID`；代理服务器域名解析固定走直连 DNS（`DNS_PROXY_RESOLVE_DIRECT` 提示）。配置固定 `geo-auto-update: false`，`.dat` 随包离线、运行时不下载，仍以真机断网验证为准。
- **Xray FakeIP**：直连模式禁用并告警 `FAKEIP_DISABLED_DIRECT`；FakeIP 强制 sniffing、`destOverride` 含 `fakedns`、`metadataOnly=false`（未开 sniff 会自动启用并告警 `FAKEIP_FORCES_SNIFF`）；fakeIP 段路由到 blackhole，记录缺失不发给节点/直连。**Xray FakeIP 的 sniffing 前提、metadataOnly 行为与真机数据面均未在真机验证**；`ipPool/poolSize` 只是配置与官方解析层面证据。
- API 29 及以上由当前 VPN 查询连接归属。API 26–28 读取可用的 /proc/net 表，拒绝歧义和无法确认的归属。
- **FakeIP 跨内核限制**：sing-box/Mihomo 有各自的持久化 FakeIP 缓存，Xray `fakeDns` 无持久化字段；跨内核切换后旧 FakeIP 映射可能缺失，缺失日志 5 秒限频，内核按丢弃/失败处理而不静默改走错误出站。真机未验证。
- **守卫 VPN**：1.0.8 不再 30 秒自动停止；8 秒仅通知并持续阻断，直到用户重试/手动停止或新引擎替换。即使如此，VpnService 接管/替换时序由 Android 决定，**不能声称零直连窗口**；守卫失败、服务启动失败保留 TUN 等分支需真机验证。
- **reload/TUN**：Mihomo 的 TUN 参数指纹变化会明确拒绝 reload，旧配置继续运行，需断开重连；未真机验证「拒绝后旧连接仍可用、无二次 reload 黑洞」。
- **IPv6 AUTO**：自动模式按当前网络全局 IPv6 解析并写入 active meta，网络/模式变化导致 TUN 参数变化时需**断开重连**；UI 文案已改为“切换网络后需断开重连”，真机各网络切换未验证。
- **日志**：Xray access/error 源文件上限 1 MiB（完整消费后截断）、清空同步清源文件；应用 `files/logs` 仍 2 MiB/3 份；导出内容含域名/IP，仍需人工脱敏检查。

### 6. 生成前校验与 code 约定

- 节点：`profiles[i].type`、`.fields.network`、`.mux`、`.encryption`、`.echConfig`、`.mldsa65Verify`、`.certPinSha256`、`.plugin`、`.udpOverTcp`、`.serverPorts`、`.obfs`、`.socksVersion`、`.detourProfileId`、`.unsupportedReason`（sing-box 解析阶段标记）。
- 规则：`rules[i].type` / `.value` / `.invert` / `.outbound`；分组/链式：`groups[i].type` / `.testIntervalSeconds` / `.toleranceMs` / `.members[j]`；DNS：`settings.dns.*`、`settings.dns.rules[i].*`；选中项：`selectedProfileId`。
- error 的 `ConfigMessage.code` 以 `ERROR_` 开头（`errorsOf()` 取），warning 不带前缀（`PROFILE_SKIPPED` / `ENGINE_PARTIAL_FEATURE` / `EMPTY_GROUP_SKIPPED`）。常见 error：`UNSUPPORTED_PROTOCOL`、`UNSUPPORTED_TRANSPORT`、`UNSUPPORTED_FEATURE`、`UNSUPPORTED_RULE`、`UNSUPPORTED_GROUP`、`UNSUPPORTED_CHAIN`、`MISSING_OUTBOUND`、`MISSING_DETOUR`、`DETOUR_CYCLE`、`CHAIN_NOT_READY`、`CHAIN_DUPLICATE`、`CHAIN_HOP_UNSUPPORTED`、`CHAIN_SELECTED_BY_MEMBER`、`EMPTY_GROUP`、`GROUP_NOT_OUTBOUND`、`UNSUPPORTED_DNS`、`UNSUPPORTED_DNS_RULE`、`RULESET_MISSING`、`INVALID_RULE`、`INVALID_FIELD`、`NO_ACTIVE_PROFILE`。
- 与 sing-box `ConfigGenerator` 约定一致：URL_TEST interval < 10 秒 / tolerance < 0 为 error；SS2022 密钥长度、WG reserved=3、UUID 格式、字段必填等仍由各生成器字段校验。
- 每个内核一个生成器：`SingBoxConfigGenerator`（JSON）、`MihomoConfigGenerator`（YAML）、`XrayConfigGenerator`（JSON），统一由 `EngineConfigs.generate()` 按 `EngineSelection` 选择。

## A. 协议与出站

| # | 功能 | 状态 | 说明 / 证据 |
|---|---|---|---|
| A1 | Shadowsocks（2022 / 插件 / UDP over TCP） | 完成 | core-link 解析+生成、core-config 出站；`LinkParserTest`/`ConfigGeneratorTest` |
| A2 | VMess（alterId/security/传输/mux） | 完成 | cipher/security 拆分；`ConfigGeneratorTest.auditLocalMixedWarningVmessCipherCertPinAndWgBareIp` |
| A3 | VLESS（flow=xtls-rprx-vision） | 完成 | `LinkParserTest`、`multiProtocolStructure` |
| A4 | VLESS Reality（公钥/shortId/指纹） | 完成 | `vless-reality-rule.json` golden 经真实 sing-box `check` 通过 |
| A5 | VLESS + WS/gRPC/HTTPUpgrade | 完成 | core-config + 单测 |
| A6 | XHTTP 传输 | 部分（按内核） | **Xray 支持**（`XrayConfigGenerator` + golden `xray/xhttp-vless-encryption.json`）；**sing-box 1.14.12 不支持**（节点保留并标 `unsupportedReason`，生成期报错）；**Mihomo v1.19.36 不支持**（生成期报错）。真机连通未实测 |
| A7 | Trojan（TLS/WS/gRPC） | 完成 | 单测 + golden |
| A8 | Hysteria 1.x | 完成 | 解析/生成；hop_interval 归一化 |
| A9 | Hysteria2（obfs/端口跳跃/带宽） | 完成 | cert pin（pinSHA256）、`30s`→`30` 归一化单测 |
| A10 | TUIC v5 | 完成 | heartbeat 字段输出 |
| A11 | WireGuard（endpoint 形态） | 完成 | 裸 IP 自动补 `/32` `/128`；`global-wireguard.json` golden check 通过 |
| A12 | AnyTLS | 部分（仅 sing-box） | sing-box 支持（idle session 字段输出）；**Mihomo/Xray 无 AnyTLS 出站**，矩阵/生成期明确报错；真机未实测 |
| A13 | Naive | 完成 | 链接/生成/配置统一 TLS/明文规则 |
| A14 | SSH | 完成 | 私钥数组兼容；`client_version` 输出 |
| A15 | SOCKS / HTTP 代理出站 | 完成 | 单测 |
| A16 | Direct / Block / DNS 出站 | 完成 | hijack-dns 全模式无条件插入 |
| A17 | Selector / URLTest 分组出站 | 部分（按内核） | sing-box：selector/urltest 完整；Mihomo：`select`/`url-test`；**Xray：无 selector（生成时固定为当前成员，运行时不可切换），URLTest 用 balancer+observatory 近似（矩阵 PARTIAL，生成 warning）**；直连模式不生成 urltest；同组选节点走 `selectOutbound`；真机未实测 |
| A18 | 链式代理（三内核） | 完成（代码+单测；真机未实测） | **sing-box：outbound `detour`；Mihomo：`dialer-proxy`；Xray：`streamSettings.sockopt.dialerProxy`（当前版本不再支持 `proxySettings`）**。CHAIN 组显式展开（`ChainTags`，末跳为出口）、环/重复/缺失/自引用/组跳非法/节点 detour 冲突均在生成期报错不直连；订阅刷新重映射 CHAIN members/规则/选中项；链式构建器与逐跳测速见 B11；Xray/Mihomo 生成器当前只接受节点跳，sing-box 支持首跳组跳；真机数据面未实测 |
| A19 | 多路复用 mux | 部分（按内核） | sing-box/Mihomo：smux/yamux/h2mux；**Xray 仅 mux.cool**（矩阵 PARTIAL）；core-config 输出 |
| A20 | uTLS 指纹 | 完成 | 与证书 pin 分离（不再错映射）；三内核均支持 uTLS/fingerprint；Mihomo/Xray 的 pin 语义差异见三内核矩阵 |
| A21 | ECH | 部分（按内核） | sing-box（裸 base64 自动包 PEM；订阅数组换行连接）/Xray 支持；**Mihomo 生成器暂不支持 ECH**，矩阵/生成期报错 |
| A22 | tsubasa endpoint（私有分支） | 未做 | 预留类型；三内核解析/生成阶段均拒绝（`EngineGoldenTest` 三内核拒绝用例） |

## B. 节点管理

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| B1 | 手动添加/编辑/删除/克隆 | 完成 | ProfilesScreen / YuyRepository |
| B2 | 分组与标签 | 完成 | FOLDER/SELECTOR/URL_TEST |
| B3 | 搜索过滤 | 完成 | 后台防抖过滤 |
| B4 | 拖拽排序 | 部分 | 上移/下移；无拖拽手势 |
| B5 | 批量删除/去重/重命名 | 完成 | 多选批量 |
| B6 | 二维码生成 | 完成 | QrDialog |
| B7 | 扫码导入 | 完成 | zxing + 相机权限 |
| B8 | 剪贴板导入 | 完成 | Import sheet |
| B9 | 文件导入 | 完成 | SAF |
| B10 | 深链接导入 | 完成 | `yuybox://import?url=…`；有副作用链接必须确认且校验应用锁（v1.0.2） |
| B11 | 链式构建器（CHAIN 组 UI） | 完成（代码+单测；真机未实测） | `ChainBuilderScreen`：创建/多跳编辑/长按拖拽重排/保存/设为当前/整链+逐跳测速；主页链路全貌与 Dashboard/Profiles 入口；`ChainDraft` 组跳保存为 `group:<id>`；`ChainUiLogicTest`/`ChainSubscriptionRefreshTest`/`ChainConfigGeneratorTest` |

## C. 订阅

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| C1 | URL 订阅，自动识别 plain/base64/Clash/sing-box JSON/SIP008 | 完成 | SubscriptionParser 单测 |
| C2 | 手动 + 定时自动更新 | 完成 | WorkManager |
| C3 | 更新失败保留旧节点 | 完成 | replaceSubscriptionProfiles 事务 |
| C4 | subscription-userinfo 流量/到期 | 完成 | SubscriptionsScreen |
| C5 | 订阅节点与手动节点隔离 | 完成 | source + subscriptionId |
| C6 | 订阅去重 ID 纳入全部 fields 与 detour，落库重映射 detour（v1.0.2） | 完成 | `SubscriptionIdsTest`、`ChainSubscriptionConfigTest` |

## D. 测速

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| D1 | TCP 测速（单/批量） | 完成 | TcpTester |
| D2 | URL 测速（经运行内核） | 部分（按内核） | sing-box/Mihomo 经运行内核；**Xray Engine.urlTest 明确抛错（当前不支持），不造假**；`EngineGoldenTest`/引擎单测合并后已通过；真机未实测 |
| D3 | 并发/超时可调 | 完成 | Settings |
| D4 | 结果排序 | 完成 | |
| D5 | 测速不影响在用连接 | 部分 | URL 测速经运行内核；TCP 直连测速独立 |

## E. 路由

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| E1 | 全局/规则/直连三种模式 | 完成（代码+单测；三内核真机未实测） | **三内核生成器均实现** GLOBAL/RULE/DIRECT 语义与生成期校验；全局不吞规则（有提示）；GLOBAL 仍保留 FakeIP 段 REJECT/block、局域网域名常驻 DIRECT、DNS 劫持等安全/局域网规则，不生成用户规则与 bypassLan/bypassCn（见 E0）；sing-box 旧真机证据仅有 v1.0.1，Mihomo/Xray 数据面未实测 |
| E2 | 域名/后缀/关键词/正则/IP CIDR/端口/协议/入站 | 部分（按内核） | sing-box 全部支持；Mihomo 无 PROTOCOL 规则、INBOUND 用 IN-TYPE/IN-NAME 近似；Xray PROTOCOL 仅 http/tls/quic/bittorrent、INBOUND=inboundTag、无 invert；不支持项由矩阵 error 明确拒绝；单测覆盖；真机未实测 |
| E3 | geosite/geoip 规则集 | 完成（代码+golden+官方解析；真机未实测） | **sing-box：本地 `.srs`**，缺失时生成期报错；**Mihomo：生成 `GEOSITE/GEOIP`，使用随 APK 打包的离线 geosite.dat/geoip.dat（geodata-mode:true），不读 `.srs`**；**Xray：生成 `geosite:`/`geoip:`，使用随包离线 geodata，不读 `.srs`**；三核「绕过大陆」均映射为 geosite-cn/geoip-cn 直连，DNS 直线策略一致；见 README 三核语义表；真机未实测 |
| E4 | 按应用（包名/UID）规则 | 已接入，真机待验 | 三核通过 VPN 连接归属查询选择节点、直连或拒绝。系统分应用名单单独决定进入 VPN 的范围。 |
| E5 | 规则排序/启停/任意出站或分组 | 完成 | RoutingScreen |
| E6 | 规则集下载/缓存/失败保留旧缓存 | 完成 | RuleSetUpdater 原子替换 |
| E7 | 无条件 hijack-dns + FakeIP 豁免顺序（v1.0.2 移到用户规则之前） | 完成 | `auditHijackDns*` / `auditFakeIp*` 测试 |

### E0. 模式语义矩阵与规则顺序语义（1.0.16 文档化）

> 完整表与说明见 README「模式语义矩阵与规则顺序语义」；以 `fix/1.0.16` 当前生成器为准（只描述生成的配置语义，不代表真机通过）。1.0.16 起三核规则顺序统一；1.0.16 J5 起 bypassLan 私网段三核共用 `LanBypassRules`（RFC1918 + 链路本地，sing-box 改为显式 `ip_cidr`，不再用内置 `ip_is_private`），bypassLan/bypassCn 仅在 RULE 模式生成。

| 行为 | RULE | GLOBAL | DIRECT |
|---|---|---|---|
| 用户路由规则 | 三核生成（按 `sortOrder`） | 三核不生成（warning `RULES_IGNORED_ROUTE_MODE`） | 不生成 |
| bypassLan | 三核生成（同一 `LanBypassRules`：RFC1918 `10/8`、`172.16/12`、`192.168/16` + 链路本地 `169.254/16`；IPv6 `fc00::/7`、`fe80::/10`；sing-box 用显式 `ip_cidr`） | 不生成 | 不生成 |
| bypassCn | 三核生成（Mihomo 离线 geodata；sing-box `rule_set`；Xray geosite/geoip；DNS 侧国内域名→直连 DNS） | 不生成 | 不生成 |
| DNS | 远程+直连按设置，用户 DNS 规则生效，FakeIP 可选 | 同 RULE | 仅直连 DNS（sing-box 不生成用户 DNS 规则；FakeIP 服务/映射保留） |
| final | 选中节点/组 | sing-box/Xray：选中节点/组；Mihomo：`mode: rule` + 显式 GLOBAL 组 + `MATCH,GLOBAL` | `direct` |

规则顺序（三核统一，1.0.16）：**FakeIP 段 REJECT / DNS 劫持 → 局域网域名常驻 DIRECT → 用户规则（sortOrder）→ bypassLan → bypassCn → final**

- sing-box：`sniff` → `protocol=dns` + `ip_is_private=false` hijack-dns → FakeIP 段 reject → 局域网域名常驻 `direct` → 用户规则 → bypassLan（`ip_cidr` 私网段）→ bypassCn → `final`
- Mihomo：FakeIP 段 REJECT → `DOMAIN-SUFFIX,<lan 后缀>,DIRECT` → 用户规则 → bypassLan → bypassCn → `MATCH`（DNS 劫持由 `tun.dns-hijack: any:53` + DNS 配置承担）
- Xray：`inboundTag dns-remote/dns-direct` 路由 → `ip 私网段 + port 53 → direct` → `port 53 → dns` → FakeIP 段 block → 局域网域名常驻 `direct` → 用户规则 → bypassLan → bypassCn → `final`（`network tcp,udp`）
- 局域网域名常驻 DIRECT（`lan`/`local`/`home.arpa`/`internal`/`localhost`）排在用户规则之前，用户规则不能覆盖；bypassLan 排在用户规则之后。详见 README「模式语义矩阵与规则顺序语义」。
- 限制：Mihomo 内核原生 `mode: global/direct` 会忽略 `rules`（本应用三模式统一 `mode: rule`，直连/全局用 `MATCH,DIRECT`/`MATCH,GLOBAL` 表达）；Mihomo `store-selected: false` 导致 reload/重启后组内手选回到配置首项；真机数据面未验收。

## F. 按应用代理（两套，界面区分）

上表的 PACKAGE、UID 支持范围为 Android VPN 规则模式。代码能力与当前版本真机结果分别记录。真机结果见 R1 和 R14。

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| F1 | VPN 分应用（白名单/黑名单） | 完成（VpnService 层，三内核通用；真机未实测） | `VpnService.Builder addAllowed/DisallowedApplication`，与内核无关；三内核均可复用；真机新数据面未实测 |
| F2 | 路由规则按应用指定出站 | 已接入，真机待验 | 三核通过 VPN 连接归属查询选择节点、直连或拒绝。系统分应用名单单独决定进入 VPN 的范围。 |
| F3 | 界面明确区分 | 完成 | 路由页分两处说明 |

## G. DNS

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| G1 | 远程/直连双 DNS | 完成 | DnsScreen |
| G2 | DoH/DoT/DoQ/UDP/TCP | 完成 | DoT/DoQ 默认 853（审计 12） |
| G3 | FakeIP | 完成（代码+单测；三内核真机未实测） | sing-box：198.18.0.0/15、fc00::/18，TUN 排除假 IP 段；Mihomo：enhanced-mode fake-ip；Xray：fakeDns + sniffing destOverride；三内核配置生成已实现，真机未实测 |
| G4 | DNS 规则 | 部分（按内核） | sing-box 完整；Mihomo 无 DOMAIN_KEYWORD 规则、GEOSITE 需内置 geosite、REJECT 用 rcode:// 近似；Xray 无 REJECT 语义、geodata；三内核生成器已按矩阵校验/映射；真机未实测 |
| G5 | 缓存 | 完成 | |
| G6 | IPv4/IPv6 策略 | 部分（按内核） | sing-box 完整；Mihomo 无严格 PREFER_IPV4/IPV6、不支持 IPV6_ONLY；Xray 无严格 PREFER_*；直连模式 strategy 跟随 ipv6Mode；三内核真机未实测 |
| G7 | 域名解析走指定出站 | 完成 | default_domain_resolver |

## H. TUN 与入站

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| H1 | VpnService TUN | 部分（按内核） | sing-box：旧版真机验证；Mihomo：通过宿主 `openTun`/fd 接线，代码+单测；Xray：原生 `tun` inbound + `xray.tun.fd`（无 tun2socks），代码+单测；**Mihomo/Xray 真机 TUN 与 UDP 未实测** |
| H2 | system/gvisor/mixed 栈 | 完成 | 设置项 |
| H3 | MTU 可调 | 完成 | |
| H4 | IPv6 开/关/仅代理 | 完成 | route_exclude 补集处理 FakeIP |
| H5 | 嗅探 sniff 开关 | 完成 | 路由首条 action |
| H6 | 本地 SOCKS/HTTP 混合入站 | 完成 | 默认开，生成配置给出警告（审计 6） |
| H7 | 局域网共享与鉴权 | 完成 | 无鉴权直接报错 LAN_NO_AUTH |
| H8 | 绕过局域网 | 完成 | 私有地址直连 |
| H9 | 默认网络监控（审计 14） | 完成 | INTERNET+NOT_VPN、VALIDATED 优先、name:index 去重、setUnderlyingNetworks |
| H10 | 三内核 TUN 接线与自身流量排除 | 完成（代码+单测；真机未实测） | Mihomo 配置 `tun.file-descriptor: 0` 由 JNI 注入宿主 fd；Xray 原生 TUN 经环境变量 `xray.tun.fd`；Mihomo 自身流量回环由宿主 `excludeSelf`（VpnService 排除自身包名）避免，真实 protect 回调未实现 |

## I. 状态与统计

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| I1 | 连接状态/当前节点 | 完成 | 底栏 + 首页 |
| I2 | 实时上下行速率 | 完成 | 独立 trafficFlow 叶子收集（审计 16） |
| I3 | 会话流量 | 完成 | |
| I4 | 分组/节点流量统计 | 完成 | |
| I5 | 连接列表（目标/规则/出站/进程） | 部分（按内核） | sing-box/Mihomo 经 Clash API 提供；**Xray 原生无连接列表/连接级出站信息，UI 必须明示只提供流量统计**；三内核真机未实测 |
| I6 | 出口 IP 与地区检测 | 部分 | 已实现 `ipwho.is`；本环境无可用节点未做全协议实测 |
| I7 | 延迟历史小图 | 完成 | Sparkline |

## J. 日志

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| J1 | 实时日志 | 完成 | 导出日志真机验证 |
| J2 | 级别可选 | 完成 | 降级不 reload（审计 13） |
| J3 | 暂停/清空/导出 | 完成 | |
| J4 | 自动脱敏 | 完成 | 含 passphrase、Authorization/Cookie 冒号形式、裸密钥（审计 8） |
| J5 | 日志行自增 id + 贴底跟随（审计 16） | 完成 | |
| J6 | 三内核启动日志头与导出日志头 | 完成（代码+单测；真机未实测） | 启动行/导出日志头统一 `engine=<wire> version=<version>`（`ServiceState.engineTag`/`pinnedVersion`），版本与 BuildConfig 一致；F 线断言脚本 `assert-kernel-versions.sh`；真机日志头未实测 |

## K. 备份与同步

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| K1 | 本地全量备份/恢复 | 完成 | |
| K2 | WebDAV 同步 | 完成 | http 拒绝 Basic、上传强制加密（审计 7） |
| K3 | 备份加密 | 完成 | PBKDF2 + AES-256-GCM |
| K4 | 恢复前预览差异 | 完成 | 含安全字段旧→新 + 默认不导入 |
| K5 | 安全字段恢复策略（含订阅 URL 隔离，v1.0.2） | 完成 | `RestorePolicyTest` |

## L. 系统集成

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| L1 | 通知栏状态与快捷操作 | 完成 | |
| L2 | 快速设置磁贴 | 完成 | API29+ 才设置 subtitle；兼容旧 API |
| L3 | 桌面小部件 | 完成 | toggle 走独立非导出 receiver（审计 1） |
| L4 | 开机自启 | 完成 | BootReceiver exported=false，仅系统广播可触发 |
| L5 | 应用快捷方式 | 完成 | shortcuts.xml |
| L6 | 深链接开关代理 | 完成 | `yuybox://toggle|on|off` 等；确认弹窗 + 应用锁校验，未确认/未解锁不执行（v1.0.2） |

## M. 设置与更新

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| M1 | 主题浅/深/系统 + 动态取色 | 完成 | |
| M2 | 中文/英文 | 完成 | |
| M3 | 日志级别 | 完成 | 不触发 reload |
| M4 | 测速参数 | 完成 | |
| M5 | 订阅更新间隔 | 完成 | |
| M6 | 检查更新（仅正式版、严格更新） | 完成 | UpdateCheckerTest |
| M7 | 默认内核 + 节点级内核覆盖 | 完成（代码+单测；真机未实测） | 设置页选择 `defaultEngine`；节点编辑页 `engineOverride`（跟随/单内核）；`EngineSelection` 规则：节点覆盖 > 默认，CHAIN 取末跳覆盖；`EngineSelectionTest`；设置页显示各内核可用性与初始化错误 |
| M8 | 三内核版本展示（设置页/关于页） | 完成（代码+单测；真机未实测） | 设置页/关于页展示 `BuildConfig.LIBBOX_VERSION` / `MIHOMO_VERSION` / `XRAY_VERSION` 与默认内核；`KernelVersionContractTest`/`assert-kernel-versions.sh`；真机截图未取 |

## N. 配置预览与错误定位

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| N1 | 查看生成配置（脱敏，三内核格式） | 完成（代码+单测；真机未实测） | ConfigPreviewScreen/配置预览按 `ConfigFormat` 展示 sing-box JSON / Mihomo YAML / Xray JSON（脱敏）；`ConfigRedactor` 覆盖 |
| N2 | 校验失败可读定位 | 完成 | ConfigMessage(path/message/hint) |

## O. 外观与体验

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| O1 | 顶栏 | 完成 | |
| O2 | 分组标签页 | 完成 | |
| O3 | 节点卡片 | 完成 | |
| O4 | 底部连接按钮与流量 | 完成 | 底栏只留顶边（审计 16） |
| O5 | 现代质感 | 完成 | 单层 YuyCard（1dp 描边、无阴影、Surface(onClick) 裁剪涟漪） |
| O6 | 深色模式 | 完成 | 浅/深截图验收 |
| O7 | 延迟颜色分级 | 完成 | 浅色档位对比度 ≥4.5:1（审计 16） |
| O8 | 无障碍尺寸/大字体 | 部分 | 大字体可用；未做无障碍全面审计 |

## P. 安全与合规

| # | 功能 | 状态 | 说明 |
|---|---|---|---|
| P1 | GPL-3.0 许可 | 完成 | LICENSE |
| P2 | 不复制 NekoBox 代码/素材 | 完成 | 全新实现 |
| P3 | 本地数据加密/备份加密 | 完成 | SecretCipher + BackupCrypto |
| P4 | 日志/配置/导出脱敏 | 完成 | ConfigRedactorTest |
| P5 | 应用锁/防截屏 | 完成 | PBKDF2 PIN + FLAG_SECURE |
| P6 | 测试只用假地址/假凭据 | 完成 | example.com / 198.51.100.x |
| P7 | 组件导出收敛（审计 1） | 完成 | `ManifestSecurityTest` |
| P8 | reload/reconnect 稳定性（审计 2/3/13） | 完成 | epoch + 新建 CommandClient + sessionMutex + 防抖 |

## Q. 性能与质量（目标）

| # | 功能 | 目标 | 状态 | 证据 |
|---|---|---|---|---|
| Q1 | 冷启动到可交互 | < 1.5s | 未验证 | 需真机/Redroid 实测 |
| Q2 | 5000 节点滚动 | 不卡顿 | 未验证 | LazyColumn + 稳定 key + 后台防抖过滤 |
| Q3 | 1000 节点配置生成 | < 500ms | 完成 | 单测实测 18ms（历史），现仍通过性能单测 |
| Q4 | 连接速度与状态反馈 | 尽快建立 | 部分 | 真机直连连接正常；无系统化基准 |
| Q5 | 断线自动重连/网络切换 | 自动 | 完成 | client 重连只降级遥测；有单测覆盖配置逻辑 |
| Q6 | 空闲功耗 | 无轮询 | 部分 | 状态间隔推送、日志有界；未实测 |
| Q7 | 吞吐损耗 | 量化 | 未验证 | 需测试节点 |
| Q8 | R8 + ABI 分包 | 三 ABI | 完成 | CI 签名 Release 各 ABI |
| Q9 | Baseline Profile | 启动优化 | 未做 | 当前无 baseline-prof |

## R. 验收硬性项

| # | 功能 | 状态 | 证据 |
|---|---|---|---|
| R1 | 三核按应用规则命中 | 真机待验 | 历史 sing-box 日志只记录包名查询。按 ACCEPTANCE 3.6 分别核对三核的包名、UID、规则、出站及双应用实际出口和阻断结果。 |
| R2 | 全局模式不静默吞规则 | 完成 | UI 提示 + 内置 ip_is_private/hijack-dns；单测覆盖 |
| R3 | Reality 连 Xray ≥26.9.8 | 未验证 | 无 Reality 服务端 |
| R4 | 链接解析逐协议单测 | 完成 | core-link 全部单测 |
| R5 | 出站 tag 唯一/缺失引用生成期拦截 | 完成 | ConfigGenerator 单测 |
| R6 | keystore 不入库/加密备份/verify/覆盖安装 | 完成（仅历史覆盖安装） | 备份在私有目录；v1.0.0 → v1.0.1 签名包覆盖安装验证（数据保留，v1.0.1 版本 1019eda/5077036）；1.0.6/1.0.7/1.0.8 仅同签名、versionCode 递增，**覆盖安装未真机验证** |
| R7 | 导入→连接→出口 IP 变化→TCP/UDP/DNS | 完成（历史真机） | 真机 v1.0.1：规则模式「日本大阪」VLESS，浏览器 ipwho.is 出口 IP 已脱敏；日志 TUN TCP 294/DNS 86/outbound/vless 180；直连静置 60s 单次启动；1.0.8 未重新验证 |
| R8 | 负向测试 | 完成 | 单元测试覆盖错误节点/404/规则集缺失/非法配置；应用不崩溃 |
| R9 | 单元测试全过并汇报总数 | 完成（历史基线） | 2026-12-27 yuybox-dev 容器：core-link 104 + core-config 145 含 1 skip + core-backup 50 + app 134 = 433（含 1 个门控 skip），0 failures/errors；见 `evidence/2026-12-27/build-and-validation.md`（以 CI 为准） |
| R10 | 签名 Release APK、仓库、文档 | 完成 | GitHub Actions + Release |
| R11 | 三内核 × 三模式 × IP/TCP/UDP/DNS 真机数据面 | 未实测 | `ACCEPTANCE.md` 3.1 共 36 项（SB/MH/XR × GL/RU/DI × IP/TCP/UDP/DNS）；当前无可用 APK 安装/真机自动化受限/容器无真实代理节点；已有单测/golden/配置解析不替代 |
| R12 | 三内核两跳链式、Xray XHTTP/VLESS Encryption/REALITY、Mihomo Clash 导入+规则集 | 未实测（真机） | `ACCEPTANCE.md` 3.2–3.4；生成器 + golden 已完成并在容器通过 `EngineGoldenTest`；真机服务端/节点缺失 |
| R13 | 运行中切内核（会话重建/流量继续增长/日志不重复） | 未实测（真机） | `ACCEPTANCE.md` 3.5（6 项）；B 线引擎切换/回滚单测（`EngineSessionSwitchTest`/`SessionRollbackTest`）通过；真机未测 |
| R14 | 三内核分应用/FakeIP/绕过局域网；不支持组合报错不启动 | 未实测（真机） | `ACCEPTANCE.md` 3.6–3.7；矩阵 38 项单测与 E 线校验已合并；真机未测；Xray 在原生 TUN 入口绑定 UID，验收按应用命中及归属失败阻断 |
| R15 | 覆盖安装旧数据保留、三内核版本展示与日志头 | 未实测（真机） | `ACCEPTANCE.md` 3.8–3.9（UP-1/UP-2、VER-UI/LOG/CI）；旧 v1.0.1 覆盖安装与版本断言为历史证据，不适用三内核/1.0.8 新包；**1.0.8 覆盖安装未真机验证** |

## S. 三内核与链式代理增强（2026-12，代码+单测；真机均未实测）

> 本节汇总跨模块的新增能力。状态列「完成（代码+单测）」只代表仓库实现与容器内测试/配置解析通过，
> **真机数据面、APK 覆盖安装、运行中切内核等均未实测**；详见 `ACCEPTANCE.md` 与 `PROGRESS.md`。

| # | 功能 | 状态 | 说明 / 证据 |
|---|---|---|---|
| S1 | Engine 抽象 + 三内核注册/工厂 | 完成（代码+单测；真机未实测） | `Engine`/`EngineSession`/`EngineHost`/`EngineEvent`/`EngineFactory`/`EngineRegistry`；`SingBoxFactory`/`MihomoFactory`/`XrayFactory` 注册；单内核初始化失败隔离；`EngineRegistryTest`、`EngineTrafficAndLogTest` 通过 |
| S2 | 默认内核 + 节点级 `engineOverride` | 完成（代码+单测；真机未实测） | `AppSettings.defaultEngine`、`ProxyProfile.engineOverride`；`EngineSelection`/`EngineConfigs` 路由；`EngineSelectionTest`；UI 设置页/节点编辑入口 |
| S3 | 三内核配置生成器（统一入口） | 完成（代码+单测/配置解析；真机未实测） | `EngineConfigs.generate(request, engine)` → `SingBoxConfigGenerator`(JSON)/`MihomoConfigGenerator`(YAML)/`XrayConfigGenerator`(JSON)；`EngineConfigResult.Success/Failure`、`format`、`profileTags/groupTags/finalTag/chainHopTags` 统一；Mihomo/Xray 生成器先跑 `EngineCapabilities.validate`，sing-box 保留既有 `validateProfile` 字段校验 |
| S4 | 功能矩阵与生成前校验（E 线） | 完成（代码+矩阵单测；真机未实测） | `EngineCapabilities`/`EngineCapabilityMatrix`/`EngineValidator`；`EngineCapabilitiesTest`（数量以 1.0.15 实测 830 项为准）；error/warning 约定；文档 `core-config/src/test/resources/engine-capability-matrix.md`；Mihomo/Xray 生成器已接入；sing-box 保留既有校验；`core-config:test` 历史通过 |
| S5 | 链式构建器与订阅重映射（A 线） | 完成（代码+单测；真机未实测） | `ChainBuilderScreen`、`ChainDraft`、主页链路全貌、整链/逐跳测速；订阅刷新在落库事务内重映射 CHAIN members/规则/选中项；`ChainConfigGeneratorTest`、`ChainSubscriptionRefreshTest`、`ChainUiLogicTest` |
| S6 | Mihomo YAML 生成器（C 线） | 完成（代码+单测/golden；真机未实测） | `MihomoConfigGenerator`：协议映射/链式 `dialer-proxy`/select+url-test/规则映射/DNS/FakeIP/TUN 占位；拒绝 AnyTLS/Naive/XHTTP 等；golden `mihomo/chain-two-hop.yaml`、`mihomo/clash-import-ruleset.yaml` 已生成并通过 `EngineGoldenTest` |
| S7 | Xray JSON 生成器（D 线） | 完成（代码+单测/golden；真机未实测） | `XrayConfigGenerator`：VLESS（flow/encryption/xhttp/ws/grpc/httpupgrade/kcp/reality+tls）、VMess/Trojan/SS/SOCKS/HTTP/WireGuard/Hysteria2；链式 `streamSettings.sockopt.dialerProxy`；规则/DNS/FakeDNS/TUN `tun-in`+mixed+stats；不支持字段显式报错；golden `xray/chain-two-hop.json`、`xray/xhttp-vless-encryption.json` |
| S8 | Mihomo 引擎与自建 JNI AAR | 完成（代码+单测；三 ABI AAR 构建通过，真机未实测） | `scripts/build-mihomo.sh` + `mihomo-jni/`（自建 JNI c-shared，规避与 `libbox.aar` 的 `go/Seq` 重复类）；`MihomoNative`/`MihomoEngine`/`MihomoSession`（随机端口+64hex secret）/`ClashApiClient`（仅 127.0.0.1+Bearer）；`MihomoEngineTest` 等通过；容器三 ABI `libmihomo.aar` 41,172,660 bytes（SHA256 `f214f2ed…e8a07a1`；三 ABI `libmihomo.so` 39,999,688/37,486,068/42,734,152 bytes）；真机未实测 |
| S9 | Xray 引擎与自建 JNI AAR | 完成（代码+单测；三 ABI AAR 构建通过，真机未实测） | `scripts/build-xray.sh` + `xray-jni/`（自建 JNI c-shared + JNI C shim，Go 1.27 GOTOOLCHAIN=auto）；原生 TUN fd 经 `xray.tun.fd`，无 tun2socks；`XrayEngine`/`XrayNative`/`StatsParser`/`XrayFactory`；不支持 selectOutbound/connections 明确抛错；**1.0.9 URL 测速走应用层 HEAD（见 S28）**；容器三 ABI `libxray.aar` 37,992,987 bytes（SHA256 `257ec2c9…1f20e`；三 ABI `libxray.so` 35,873,200/34,720,576/38,287,376 bytes）；真机未实测 |
| S10 | 三内核构建脚本与 AAR 纪律 | 完成（脚本/CI 已合并；构建证据部分） | `scripts/build-libbox.sh`（sing-box gomobile）、`build-mihomo.sh`、`build-xray.sh` 唯一入口，钉版校验、禁止预编译二进制混入；`scripts/assert-kernel-versions.sh`、`assert-kernel-aars.sh`、`verify-apk-abis.sh`；CI 三内核分别缓存/构建，失败即红 |
| S11 | 三内核版本展示与日志头（F 线） | 完成（代码+单测/脚本；真机未实测） | `BuildConfig.LIBBOX_VERSION/MIHOMO_VERSION/XRAY_VERSION`、`core-model` 常量；设置/关于页展示默认内核+三版本；日志 `engine=<wire> version=<version>`；`KernelVersionContractTest`、`assert-kernel-versions.sh`、CI 版本断言 |
| S12 | 运行中切内核与失败回滚（B 线审计修复） | 完成（代码+单测；真机未实测） | 运行中 ACTION_START 恢复热重载、同引擎 `reload` 保留 TUN/旧会话；切内核/reload 失败以 `SessionRollbackSnapshot` 回滚内存与磁盘 active meta/config；`EngineSessionSwitchTest`、`SessionRollbackTest`、`ActiveSessionStoreTest`；真机切换未测 |
| S13 | 打包/ABI 分包与 APK 校验 | 完成（干净 clone commit 11d32ca 构建/验签） | **当前 1.0.13 / versionCode 10013** 签名 Release：arm64 64,165,747 / armv7 64,992,021 / x86_64 68,143,788 bytes，SHA256 arm64 `1a787ca1ab410166c9aab4a4be6ea686df8cb17b31a8d2e3b8f30f82157b500b`，apksigner v2 通过；libmihomo.aar 41,188,210 bytes SHA256 `9c837b26e0e3e7dda903be6e8ce8a6e205693c4b14b84135b4fe3c1887b12fb6`；arm64 复制 `/sdcard/Download/DSH-Go/YUY-Box-1.0.13-arm64-v8a-release.apk`，**未真机安装/运行/覆盖安装** |
| S14 | G 线测试/验收资产 | 完成（历史基线；真机取证未做） | `ACCEPTANCE.md`（全部真机数据面未实测）、`EngineFixtures`/`EngineGoldenTest`/`EngineSelectionTest`、`scripts/validate-kernel-configs.sh`（官方二进制解析校验，缺失 SKIP）、`scripts/acceptance/*`、`evidence/` 模板；开发容器 2026-12-27 历史全量单测 **452** 项（含 1 个门控 skip）（core-link 104 / core-config 136 / core-backup 50 / app 120，0 skip）；官方解析：sing-box check（chain-two-hop.json）通过、xray `Configuration OK`（chain-two-hop.json、xhttp-vless-encryption.json）、mihomo `test is successful`（chain-two-hop.yaml、clash-import-ruleset.yaml，含 GeoSite/MMDB）——均为**非真机**；报告待归档；详见 `evidence/2026-12-27/build-and-validation.md` |
| S15 | 1.0.7 绕过大陆（A 项） | 完成（代码+golden+官方解析；真机未实测） | sing-box 保持 geosite-cn/geoip-cn .srs 直连；Mihomo 生成 GEOSITE,cn,DIRECT + GEOIP,cn,DIRECT,no-resolve + geodata-mode:true + 国内域名 DNS 直连/fake-ip-filter；Xray 生成 geosite:cn/geoip:cn → direct + 国内域名 DNS 走直连；随包离线 geodata（Xray v26.9.30 geosite.dat/geoip.dat，校验 SHA256，脚本 fetch-geodata.sh）；三核 golden `golden/{singbox,mihomo,xray}/bypass-cn.*`；官方二进制校验通过 |
| S16 | 1.0.7 日志/可观测性/切换防泄漏/生命周期（C-H 项） | 完成（代码+单测/golden；真机未实测） | 持久化日志 + 进程边界 + UncaughtExceptionHandler + 时序日志；Xray access/error 日志接入 + 流量 stats；sing-box CommandClient 生命周期收敛；procfs owner 回退/connection refused 分类；IPv6 模式显式日志；Mihomo reload 保留 TUN fd + 切内核守卫 VPN/进程重启/Wait + 单最近任务卡片**目标**（1.0.8 已改 `finish()` 与持续阻断，待真机验证） |
| S17 | 1.0.8 Mihomo DIRECT DNS（A0） | 代码+单测；真机待验收 | `bypassLan` 排除 `198.18.0.0/15`；直连模式关闭 FakeIP、用直连 DNS；`default-nameserver` 纯 IP UDP/TCP 校验（`DNS_BOOTSTRAP_INVALID`）；代理域名解析走直连 DNS；`geo-auto-update: false`；`store-selected: false`（组内选择回退提示） |
| S18 | 1.0.8 Xray FakeIP 边界（A0；1.0.10 已改为直连保留 FakeIP） | 代码+单测/golden；真机待验收 | 1.0.10 起 direct 也保留 fakeDns+强制 sniffing（旧 FakeIP 连接经嗅探还原），无映射假 IP 仍 blackhole 快速拒绝；Xray-core fakeDns 无原生持久化字段（重载重建映射，依赖嗅探）；IPv4 `198.18.0.0/15` + IPv6 `2001:2::/48` 池；**真机与记录缺失路径未验证** |
| S19 | 1.0.8 切内核窗口/守卫持续阻断（A0/A） | 代码+单测；真机待验收 | 跳板 `NEW_TASK\|CLEAR_TOP\|SINGLE_TOP`（不再独立 taskAffinity/excludeFromRecents）+ 主 Activity `NEW_TASK\|CLEAR_TOP\|SINGLE_TOP` + `finish()`；守卫 8 秒仅通知不自动停止；失败先守卫/保留 TUN；`restart-old.lock` 文件锁；UI `onFailure` 回调；**非零直连窗口，无真机通过证据** |
| S20 | 1.0.8 reload/TUN 安全（B） | 代码+单测；真机待验收 | `TunRequest.tunFingerprint()` 变化明确拒绝 reload；`EngineReloadException(oldConfigRestored=true)` 防二次 reload；`mihomo-jni` `syscall.Dup` fd 证据 |
| S21 | 1.0.8 日志/防篡改（C/D） | 代码+单测；真机待验收 | Xray access/error 1 MiB 源文件上限、完整消费后截断、清空同步；导出含历史进程/边界；geodata 每次启动 SHA-256 校验；`geo-auto-update: false`；`.gitattributes` `*.dat binary` |
| S22 | 1.0.8 GLOBAL 结论/FakeIP 边界/procfs（E/F） | 代码+单测；能力未证实 | GLOBAL 根因**未证实**（仅代码路径排除自动改 mode；日志无法反推当时设置），新增 active config prepared 日志；`store-selected=false` UI 提示；procfs 4 次/秒 + 5 秒缓存 + 日志 5 秒限频；fakeip 缺记录日志 5 秒限频；**procfs 能力未在真机证实，Xray FakeIP 无持久化、跨内核可能缺失** |
| S23 | 1.0.8 IPv6 自动模式（G） | 代码+单测；真机待验收 | 关闭/自动/开启日志明确；自动模式检测全局 IPv6；configured/effective 写入 active meta 并按 effective 构建 TUN/配置；`[ENGINE] active config prepared: ... ipv6Configured=... ipv6Effective=...` |
| S24 | 1.0.8 最终干净 clone 验证 | 完成（commit d97c43a） | 全新 `git clone` + `--no-build-cache --rerun-tasks`：单测 526 项（104/173 含 1 skip/50/199；0 failures/errors）；签名 Release 三 ABI 重建、`apksigner verify` v2 通过；官方解析 13 PASS/1 FAIL（旧 multi-protocol 缺 cronet）；原始日志 `evidence/2026-12-27/clean-clone-test-build-108.log`、报告 `kernel-config-validate-1.0.8.txt`；**1.0.8 真机全部待用户验收，覆盖安装未验证** |
| S25 | 1.0.9 切内核自动恢复（UI 解耦） | 完成（代码+单测；真机待用户验收） | `EngineRestartActivity` 旧进程退出后直接启 `YuyVpnService ACTION_START`（目标引擎/连接状态 extra），服务终态信号、守卫启动成功才撤、失败保持阻断+通知重试、目标校验、MainActivity 自动重连修复、状态延迟判定、ACTION_START 幂等；`RestoreHandoffPolicyTest`、`EngineSwitchGuardPolicyTest`；**6 次连切真机待用户验收** |
| S26 | 1.0.9 详细通知 | 完成（代码+单测；真机待用户验收） | 节点标题/速度/总量/内核·路由·绕过大陆·时长（chronometer）/失败原因、断开+切换模式+重试、守卫阻断文案、STOPPED 不驻留、VISIBILITY_PRIVATE+publicVersion、渠道 LOW、`formatBytes`；`YuyNotificationsTest`；**三核真机通知待用户验收** |
| S27 | 1.0.9 新应用图标 | 完成（资源生成；真机待用户验收） | `docs/assets/icon-1024.png` 原图；adaptive 前景 80dp 安全区 + 蓝紫渐变背景、round 同步、mdpi~xxxhdpi mipmap、monochrome 剪影、`ic_stat_yuy`/`ic_tile` 盒+Y 单色、README 顶部图标；**圆形/圆角/水滴遮罩与主题图标真机待用户验收** |
| S28 | 1.0.9 Xray 应用层 URL 测速 | 完成（代码+单测；真机待用户验收） | 已连接经本地 mixed 入口 HEAD 到相同测速 URL，首字节耗时，`type=app` 进延迟历史/曲线并标注应用层；链式端到端；未连接/非当前节点/未开本地 mixed 明确「URL 测速失败：…」不报假数；Xray 不支持逐跳；错误过滤 `p_...`；sing-box/Mihomo 原路径不回退；`XrayAppUrlTesterTest`、XrayEngine urlTest 单测；**真机待用户验收** |
| S29 | 1.0.9 最终干净 clone 验证 | 完成（commit aca2d9f） | 全新 clone + `--no-build-cache --rerun-tasks`：单测 540 项（104/173 含 1 skip/50/213）；签名 Release 三 ABI、`apksigner verify` v2、官方解析 13 PASS/1 FAIL（multi-protocol 缺 cronet）；原始日志 `evidence/2026-12-27/clean-clone-test-build-109.log`、`clean-clone-post-109.txt`、报告 `kernel-config-validate-1.0.9.txt`；**真机/覆盖安装全部待用户验收** |
| S30 | 1.0.10 FakeIP 跨 reload/切模式持久化 | 完成（代码+单测/golden；真机待验收） | sing-box direct 保留 fakeip DNS+cache_file.store_fakeip；Mihomo direct 保留 enhanced-mode fake-ip+store-fake-ip；Xray direct 保留 fakeDns+sniffing；切模式/同核 reload 不清表；无映射 198.18/15 走 blackhole/REJECT 快速拒绝；Xray 无原生持久化字段已如实标注；golden direct-proxy-only/mihomo global-mode 已更新；**真机 iplark 切直连待用户验收** |
| S31 | 1.0.10 通知代理/直连拆分 | 完成（代码+单测；真机待验收） | 三引擎 OutboundTraffic 累计按 tag（sing-box 连接+链式每跳、Mihomo /connections chains、Xray stats outbound）；`TrafficSplitTracker` 计算代理/直连速率/总量；通知两行速度+各自总量；不可拆分只显示总速度；`YuyNotificationsTest`；**真机待验收** |
| S32 | 1.0.10 节点累计流量 | 完成（代码+单测；真机待验收） | `NodeTrafficStore` 落盘 files/node-traffic.json（profileId 键），`NodeTrafficAccumulator` 正增量（含链式每跳 tag→profile map）；卡片右下角 `↑ ↓` 无数据显示「—」；长按单节点重置、设置全部重置；删除 prune；格式复用通知 formatBytes；单测；**真机待验收** |
| S33 | 1.0.10 审计修复（C/D） | 完成（代码+单测；真机待验收） | 通知切模式失败回滚 routeMode/bypassCn（SessionRollbackSnapshot 字段+设置/服务回滚）；引擎成功但 VPN 无 TUN 置 FAILED+通知、守卫保持阻断；失败通知 VISIBILITY_PRIVATE+脱敏 publicVersion；切模式错误进 contentText；monochrome 缩进 66dp 安全圆 |
| S34 | 1.0.10 最终干净 clone 验证 | 完成（commit `3641d23`） | 全新 clone + `--no-build-cache --rerun-tasks`：单测 545 项（104/173 含 1 skip/50/218）；签名 Release 三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；日志 `clean-clone-test-build-1010.log`/`clean-clone-post-1010.txt`/`kernel-config-validate-1.0.10.txt`；**真机/覆盖安装待用户验收** |
| S35 | 1.0.11 自动恢复超时根因修复 | 完成（代码+单测；真机待验收） | `files/restore-request` 原子文件（extra 兜底）、跳板 :restart 初始化 PersistentLog、显式 target、marker 等待 4s、abort 先写 disabled 再放锁、ACTION_START 异常写 failed、failed 时 UI 不重复 connect、服务 ack 即拉 UI；`RestoreHandoffPolicyTest`；**6 次连切三核自动恢复待真机验收** |
| S36 | 1.0.11 通知折叠两行 RemoteViews | 完成（代码/布局/单测；真机待验收） | DecoratedCustomViewStyle + notification_collapsed/expanded.xml；折叠/锁屏两行代理/直连或总速度；展开总量/meta/chronometer/错误/按钮；publicVersion 脱敏；`YuyNotificationLayoutTest`；**折叠高度/按钮/锁屏待真机验收** |
| S37 | 1.0.11 FakeIP 快速拒绝补齐 | 完成（代码+单测/golden；真机待验收） | sing-box 无条件假 IP 段 reject（fakeip store 有映射先还原）；Mihomo 三模式 mode:rule（direct REJECT+MATCH,DIRECT；global REJECT+MATCH,GLOBAL；MihomoEngine 识别 MATCH,GLOBAL 并 PUT 选中）；Xray blackhole；golden 6 项更新；**真机切直连待验收** |
| S38 | 1.0.11 通知归因/拆分一致性 | 完成（代码+单测；真机待验收） | TrafficSplitTracker directKnown/proxyKnown 双源才 available，仅代理不冒充；resetBaseline 保留会话累计，reload 由计数回退识别新代；快照以总流量钳制 direct；`TrafficSplitTrackerTest` |
| S39 | 1.0.11 订阅流量迁移/恢复 TUN 检查 | 完成（代码+单测；真机待验收） | NodeTrafficStore.remapProfileIds 随 replaceSubscriptionProfiles idMap 迁移/合并/清理，删除 prune；恢复旧引擎/旧配置路径 VPN 无 TUN 检查（RestoredSessionTunPolicy）→ FAILED+通知，守卫阻断；测试 |
| S40 | 1.0.11 日志去重/Xray 级别 | 完成（代码+单测；真机待验收） | LogReplayDeduplicator 连接 ID+正文去重（容量 512）接入 Xray tail/EngineLogSeqGate/PersistentLogCore；XrayLogParser 映射 Debug/Info/Warning/Warn/Error/Fatal/Panic，access 默认 INFO；测试 |
| S41 | 1.0.11 最终干净 clone 验证 | 完成（commit f3a2d92） | 单测 591（104/176 含 1 skip/50/261）；签名 Release 三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；日志 `clean-clone-test-build-1011.log`/`clean-clone-post-1011.txt`/`kernel-config-validate-1.0.11.txt`；**真机/覆盖安装待验收** |
| S42 | 1.0.12 跳板 ≤2 秒自动恢复 | 完成（代码+单测；真机待验收） | generation 令牌、跳板仅 NEW_TASK 新实例、onResume 发 ACTION_START、onNewIntent 重置、Manifest standard/去 noHistory、ack 50ms×10=500ms、服务 ack 即拉 UI、failed 不重复 connect；`RestoreHandoffPolicyTest`；**6 次连切 ≤2 秒/无 attempt=50 待真机验收** |
| S43 | 1.0.12 Mihomo 监听释放与端口预检 | 完成（Go/Java 测试通过；真机待验收） | mihomo-jni teardown 关闭 controller+全部代理监听+waitTCPClosed 校验+goStart 错误上抛；重建 libmihomo.aar；LocalMixedPortPreflight 启动前检测端口占用明确提示；MihomoEngine stop 错误上抛；Go 5 测试通过与 LocalMixedPortPreflightTest；**三核启停后 bind 2080 待真机验收** |
| S44 | 1.0.12 通知对比度/折叠两行 | 完成（代码/布局/单测；真机待验收） | 总量 textColorPrimary 13sp；meta/Chronometer/节点 values/values-night 70% 色 13sp；TrafficSplitTracker markKnownSources 已知模式零值边，startEngine/reload 注入，折叠恒两行；**四组合截图与真机折叠待验收** |
| S45 | 1.0.12 干净 clone 验证 | 完成（commit 63c209f） | 单测 611（104/176 含 1 skip/50/281）；新 Mihomo AAR；签名 Release 三 ABI、apksigner v2、官方解析 13 PASS/1 FAIL；日志 `clean-clone-test-build-1012.log`/`clean-clone-post-1012.txt`/`kernel-config-validate-1.0.12.txt`；**真机/覆盖安装待验收** |
| S46 | 1.0.13 通知观感/标题/对比度 | 完成（代码/布局/单测；真机待验收） | 保留 RemoteViews（BigTextStyle 无法保证标题+两行/显式字号）；折叠标题 [分组]节点名 15sp bold、两行14sp/3dp/padding4、展开标题16sp/正文14sp、主#FFFFFF/次#B3FFFFFF；groupName 传递/回滚；**锁屏+下拉截图待验收** |
| S47 | 1.0.13 守卫无限黑洞看门狗 | 完成（代码+单测；真机待验收） | 跳板 marker 仅 onResume 后写/onNewIntent 重置；守卫 8s 超时每 8s 重发 ACTION_START 最多 5 次，耗尽保持阻断+通知，绝不自动放行；`EngineSwitchGuardPolicy`/`GuardVpnService`；**切内核后立即锁屏待验收** |
| S48 | 1.0.13 reload 增量端口预检/Mihomo 真实 bind | 完成（代码+Go/Java 单测；真机待验收） | 仅新旧监听不重合时预检；失败拒绝 reload、旧配置继续；Mihomo goStart 真实 net.Listen bind 探测+启动后 registry/TCP 校验；重建 AAR；**运行中改占用端口待验收** |
| S49 | 1.0.13 归因自检/日志 ANSI/级别 | 完成（代码+单测；真机待验收） | RULE direct 恒0 30s+3采样降级一行+WARN 5min限频、direct恢复；Xray outbound failure→WARN；ANSI 剥离接入落盘/入库/导出/解析；**真机待验收** |
| S50 | 1.0.13 最终干净 clone 验证 | 完成（commit 11d32ca） | 单测 643（104/177含1skip/50/312）；新 AAR/Go 测试/签名三ABI/apksigner/官方解析13/1；日志 `clean-clone-test-build-1013.log`/`clean-clone-post-1013.txt`/`kernel-config-validate-1.0.13.txt`；**真机/覆盖安装待验收** |
| S51 | 1.0.14 归因滑动窗口/代次 | 完成（代码+单测；真机待验收） | 30s+100KiB+3采样滚动窗口，direct增量临时恢复/旧样本滑出再降级；OutboundTraffic generation token 丢弃旧事件；引擎累计 start/stop/reload 清空；诊断/WARN 限频；测试 |
| S52 | 1.0.14 lanShare 重叠/reload 预检 | 完成（代码+单测；真机待验收） | ListenersOverlap 同端口回环/通配重叠跳过探测，不同端口真实 bind；失败旧配置继续 |
| S53 | 1.0.14 通知字色/TCP protect/省电 | 完成（代码+单测；真机待验收） | values 浅色深字/#B3000000、values-night 白字/#B3FFFFFF；TcpTester protectSocket（VPN 活跃 fail-closed、未连接直连、批量逐连接）；AdaptivePollPolicy/NotificationRefreshPolicy/PersistentLog 批写；无 WakeLock |
| S54 | 1.0.14 干净验证与发版 | 完成（commit 300fc45） | 单测 680（104/177含1skip/50/349）；Go 测试通过；签名三ABI/apksigner/官方解析13/1；日志 1014；已合并 main/tag v1.0.14 触发 GitHub Release |
| S55 | 1.0.15 节点健康/故障转移 | 完成（代码+单测；真机待验收） | NodeHealthPolicy/Tracker、探活 60s（息屏×3）、3 次失败切最低延迟并通知；URL_TEST/CHAIN 跳过；设置开关/间隔；第三轮：冷却期通知限频 60s、切换失败进冷却、SELECTOR 落盘/回滚失败按真实状态通知（rollbackUnavailable/previousTag）、健康通知 postHealthAlert 失败重试 1 次并 WARN |
| S56 | 1.0.15 IPv6 AUTO/检查更新 | 完成（代码+单测；真机待验收） | Ipv6AutoFollowPolicy 去抖/reload/失败保旧；UpdateChecker 严格 semver/更新日志/ABI 资产/静默自动 |
| S57 | 1.0.15 geodata/体积/启动 | 完成（代码+单测；<45MB 未达） | GeoDataUpdater 12h/校验/原子/回滚/日期；geodata 移出 APK（56.9MB）；首启下载/离线 fail-closed；useLegacyPackaging 保留压缩（false=161MB）；baseline profile（手工最小占位，非正式 profile）；启动计时日志；第三轮：GeoDataProvisioner 未知 marker 分类/自愈（markerKind/recoveryFor/ensureWith），已知 marker 损坏仍 fail-closed |
| S58 | 1.0.15 拖拽/订阅代理/应用选择器 | 完成（代码+单测；真机待验收） | ProfileOrder/Reorderable 拖拽落盘；SubscriptionUpdatePolicy 经代理+失败通知（第三轮 redactSecrets 顺序修正）；AppPicker/AppRuleLogic 包名/UID 选择与显示 |
| S59 | 1.0.15 最终干净验证 | 完成（commit 4467f73，HEAD） | 单测 830（104/177含1skip/50/499；0 failures/0 errors/1 skipped）、`BUILD SUCCESSFUL in 41m 42s`（105 tasks，含 lintDebug）、签名三ABI（arm64 56,937,929 `7fa246fd…f7ed` / armv7 57,764,203 `5323c0b6…86ee` / x86_64 60,915,970 `f6a2c8c7…55dc`）、apksigner v2、官方解析13/1、Go测试 ok 0.235s、evidence 脱敏 OK；日志 `clean-clone-test-build-1015.log`（HEAD）、`clean-clone-post-1015.txt`、`kernel-config-validate-1.0.15.txt`、`mihomo-go-test-1015.log`、`apk-size-manifest-1015.txt`；旧 `4d78b86/772/5de1ece3…` 证据已改名 `superseded-4d78b86-*` 仅留档不引用；已合并 main（`f2a62d2`）/ 已打 tag `v1.0.15` / 已发 Release（见 S61）；真机/覆盖安装待验收 |
| S60 | 1.0.15 第三轮 pre-tag 修复 | 完成（代码+单测；真机待验收） | (a) SubscriptionUpdatePolicy.redactSecrets 顺序修正 + 测试；(b) GeoDataProvisioner 未知 marker 分类/自愈 + 测试；(c) Mihomo LocalListenProbe `/proc/net/tcp(6)` 通配 LISTEN+属主 uid/inode，`/proc` 不可读回退 loopback connect 不误回滚，UDP 仅 trace；(d) CI build `needs: redaction`、fix/* push 跑单测+lint、发布/签名仅 main/tag/PR/dispatch、redaction 全分支；(e) failover 冷却期通知/切换失败进冷却/SELECTOR 回滚真实状态通知/postHealthAlert 重试 1 次 WARN；(f) TCP 测速 fd 泄漏修复、protect 失败/超时/不可达区分；(g) 归因 span 允许采样间隔（silenceSince）、代次 token 取数前捕获/emit 前复检；(h) 脱敏脚本扩全仓+auth/bearer+CI；(i) 旧 evidence 作废标注；(j) README geodata/Baseline Profile 表述纠正 |
| S61 | 1.0.15 发版与 Release 资产核对 | 完成（tag v1.0.15，已发 Release） | 合并 main `f2a62d2ec35a9c15d4fb24b570db5b057f3e1396`（Merge branch 'fix/1.0.15'）；tag `v1.0.15`；Actions run [52301218166](https://github.com/seventhrainyday/YUY-Box/actions/runs/52301218166)：redaction / build / Attach signed APKs to GitHub Release 全部 success；Release https://github.com/seventhrainyday/YUY-Box/releases/tag/v1.0.15 （非 draft）；GitHub Release 正式资产（CI 构建，已下载 apksigner 核对 v2 Verified、证书 SHA-256 `64181674ac5d44001db1ea965e22ddff1127d0c629875b557291eca9f4b965b0`、aapt versionCode=10015/versionName=1.0.15、不含 geodata、含 libbox/libmihomo/libxray）：app-arm64-v8a-release.apk 56,939,469 bytes `fe4ffb8162868b15764f239c40cb624bfe26937f937c257eb99d42c7e5e953e7`、app-armeabi-v7a-release.apk 57,763,303 `8184a07da9987297636f036814dc00b817dc69bd22d767471facedb3ec2d9a6b`、app-x86_64-release.apk 60,916,226 `4feb33a56890789299a3266eddffde7eadaf5258a8a18cd2258867315510ccf4`；与本地干净 clone 验证构建（arm64 56,937,929 `7fa246fd…`，830 测试验证证据）哈希/大小不同，本地=验证证据、GitHub Release=正式发版资产；真机/覆盖安装仍待验收 |
| S62 | 1.0.16 脱敏 Bearer 顺序（H 线） | 完成（代码+单测；最终 HEAD `2f29fb4` 验证；待合并 main / 待打 tag v1.0.16） | `ConfigRedactor.redactText` 先跑 `BEARER_REGEX` 再跑 JSON/键值/冒号规则：`authorization=Bearer <token>` 不再漏真 token；`PersistentLog` 落盘/导出仍只走 `LogRedactor.redact`→`ConfigRedactor.redactText` 同一实现；测试 `redactTextRedactsBearerTokenBeforeKeyValueRules`、`logRedactorSharesTheSameBearerRuleAsConfigRedactor`、`appendRedactsAuthorizationBearerThroughSharedLogRedactor` |
| S63 | 1.0.16 lanShare `/proc` 兜底不误报通配（H 线） | 完成（代码+单测；最终 HEAD `2f29fb4` 验证；待合并 main / 待打 tag v1.0.16） | `/proc` 不可读仍回退 loopback connect（不误回滚），但 lanShare 返回 `FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED` + `wildcardVerified=false`、detail `wildcard NOT verified`、trace unverified；修正 IPv4-mapped IPv6 常量（`0000000000000000FFFF000000000000` / `0000000000000000FFFF00000100007F`）与照抄错误值断言；测试 `verifierFallsBackToLoopbackConnectWhenProcUnreadable`、`verifierFallbackWithoutWildcardRequirementKeepsPlainFallbackPath`、`reloadLanShareWithUnreadableProcStillPassesViaLoopbackFallbackNotWildcardVerified` 等 |
| S64 | 1.0.16 健康告警通知权限替代提示（H 线） | 完成（代码+单测；最终 HEAD `2f29fb4` 验证；待合并 main / 待打 tag v1.0.16） | `YuyNotifications.notificationsEnabled`（应用开关 + Alerts 渠道）；`postHealthAlert` 关闭时返回 false 不再误报；`deliverHealthAlert(notificationsEnabled=…)` 返回 `fallback=IN_APP_BANNER`、attempts=0 不重试；YuyVpnService 写 `ServiceState.healthAlertBanner`；主页 InfoBanner + 知道了；测试 `deliverHealthAlertFallsBackToInAppBannerWhenNotificationsDisabled`、`healthAlertBannerTextContainsTitleAndMessage` |
| S65 | 1.0.16 版本/语义文档/审计记录（H 线） | 完成（文档；最终 HEAD `2f29fb4` 验证；待合并 main / 待打 tag v1.0.16） | `app/build.gradle.kts` 默认 versionName 1.0.16（versionCode 10016）；README/CHANGELOG/ACCEPTANCE/FEATURE_MATRIX/PROGRESS 1.0.16 章节（最终 HEAD 1292 单测/哈希/证据）；README + 本文件「模式语义矩阵、规则顺序语义」；`docs/1.0.16-audit-notes.md`（A–H + J/K + M/N/O/P/Q + R/S/T/U/V/W/Y 轮分线、集成修复、真机 10 条 + K 轮 8 条、验证数字） |
| S66 | 1.0.16 旧验证（`8a59c36`，已作废） | 作废（仅留档，不引用） | 旧：单测 1068（105/306 含 1 skip/50/607）、`BUILD SUCCESSFUL in 14m 8s`、签名 Release 1.0.16/10016（arm64 57,059,029 `2588ce55…a6d1` / armv7 57,885,303 `0f0aa8b9…66b4` / x86_64 61,037,070 `0727a8be…df83`）、官方解析 13 PASS/1 FAIL、Go ok 0.160s；证据已改名 `superseded-8a59c36-*`；被 `superseded-0522f6f-*`（1142 单测）、`superseded-7a73a8c-*`（1274 单测）与最终 HEAD `2f29fb4`（1292 单测）取代 |
| S67 | 1.0.16 A–H 线功能修复 | 完成（代码+单测；真机待验收） | A 规则顺序/按应用（三核统一顺序、Mihomo find-process-mode+PACKAGE→UID、规则拖拽/删除确认、运行中改分应用重建 TUN、ProcFsSocketOwner 直读 uid）；B 校验器/编辑器（三选一降级、兼容徽标、LDH/PORT/INBOUND/DNS 矩阵/GEODATA 预检、payload 加密+迁移、RE2 子集）；C 三核生成器（Xray/Mihomo/sing-box 各项，**部分**：sing-box 只生成被引用出站未做、Mihomo mtu 报错非夹紧、IPV6_ONLY 为 ERROR）；D DNS/FakeIP/IPv6（**限制**：Mihomo dns-hijack 不能排除 LAN 路由器、Xray fakeDns 无持久化、FakeIP 段 REJECT 无条件、Xray direct 保留 FakeIP 映射）；E 状态机（SessionGate/generation、SettingsRollback、ProcessRestart、TunFingerprint）；F 订阅/分组（selector 置首、detour 剪枝、urltest 上限、订阅刷新规则，**部分**：硬引用口径统一未做、WG→Xray dialerProxy 仅拦截提示）；G 健康/通知（reload 终态、top-N 重试、failedProfileIds TTL、通知权限申请/横幅，**限制**：MihomoEngine.urlTest API 异常分支无新增单测）。明细见 `docs/1.0.16-audit-notes.md` §2 |
| S68 | 1.0.16 J 轮追加审计（J1–J5） | 完成（代码+单测；真机待验收） | J1 守卫停止确认（GuardStopOutcome/guardStopAllowsStarted、stopService 返回值+守卫 TUN 真消失才报 STARTED）；user-stop marker 写入 restore-request disabled+失效 generation；跳板/看门狗/排队 START/后台订阅 reload 执行前查 user-stop+generation；看门狗 gate 重排上限+blockedReason UI；代理模式切核释放残留守卫。J2 规则错误码统一 `ERROR_` 前缀（RuleDegradePolicy 容错异码/无前缀，Mihomo PROTOCOL、Xray PACKAGE/UID 代理、invert 弹三选一）；`仅本次跳过` 按规则 id、断开/重连/切核/改规则即清、每次连接跳过必提示（RULE_SKIPPED_THIS_SESSION）。J3 superseded 停引擎再写终态；Xray 本地 mixed 后验失败先 bridge.stop()；sing-box final 不悬空（fallback p_<id> + warning / FINAL_OUTBOUND_MISSING）；节点字段跑 EngineMatrix（mldsa65 等 UNSUPPORTED_FEATURE）。J4 订阅升级首刷按连接指纹迁移旧 id 本地定制 + defaultMemberId 随 remap。J5 lanShare /proc 不可读三核统一 WARN「通配监听未校验」；ConfigRedactor Basic 脱敏+日志导出二次脱敏；bypassLan 三核统一 RFC1918+链路本地（LanBypassRules）；文档写清局域网域名常驻 DIRECT、GLOBAL 非纯全局、私有 DNS 三核落点 |
| S69 | 1.0.16 K 轮追加审计（K1–K4）+ 集成 | 完成（代码+单测+golden；真机待验收） | K1 StopResult/GuardStopOutcome + stopService 返回值/TUN 进程消失确认、UI 才报 STARTED；守卫启动/看门狗查 user-stop；userInitiated 先清标记再 START；手动停止后开机自连失效语义写 README/UI/ACCEPTANCE STOP-1016。K2 Xray 规则引用 SELECTOR 组降级弹窗可达（rules[N] 统一 ERROR_、组级 warning、错误去重、candidates 非 null）；应用锁定时禁跳过/只可取消；Xray 私有 IP:53 旁路改 LanBypassRules.dnsBypassRanges（剔除 FakeIP）且 FakeIP block 最前；撤销 c2308ec port==null 规避、A0XrayFakeIpTest 恢复顺序断言。K3 ConfigRedactor 增 Mihomo authentication 脱敏；lanShare 开+localMixed 关 WARN LAN_SHARE_NO_INBOUND。K4 detour 指向订阅外手动节点刷新保留；后台 reload 选中节点被删 fallback 通知+日志；本地入站后验结构化解析缺失即失败；sing-box 全重启失败真正恢复旧内核。集成：golden 重生成 Xray 4 个 + sing-box 3 个 |
| S70 | 1.0.16 M 轮追加审计（第三轮，M1–M2） | 已修（代码+单测；明细见 audit-notes §10） | 停止/启动串行化（guard stop 轮询后复查 sessionStillCurrent/user-stop、旧 stopEverything 带 generation 不杀新会话、已 STOPPED 点停止仍确认守卫、守卫确认按进程/TUN 真退出）；fallback 判定 remap id、通知入口、手动更新通知；内核错误全脱敏（logcat/UI/通知）、lanShare 未校验 UI 横幅、sing-box 恢复旧内核后验、远端 detour 不覆盖本地 |
| S71 | 1.0.16 N 轮追加审计（第四轮，N1–N3） | 已修（代码+单测；明细见 audit-notes §11） | USER_STOPPED/SUPERSEDED 停引擎关 TUN、STOPPED 未确认引擎仍派发 ACTION_STOP、双停止不吞守卫确认、stop→start/onDestroy 竞态（SessionControlQueue FIFO）、detour 来源区分（UPSTREAM/LOCAL/CLEARED）、改名撞名叠加指纹、脱敏盲区（password:/key/access_token/api_key/headers 转义）、Mihomo 恢复旧配置后验、lanShare banner 旧引擎校验 |
| S72 | 1.0.16 O 轮追加审计（第五轮，O1–O3） | 已修（代码+单测；明细见 audit-notes §12） | stop flow 回 sessionMutex 串行、reload/切模式/IPv6/fatal 入队、onDestroy drain 保留 STOP、StopRequested 验代次、凭据轮换（password/uuid/username/pluginOpts）仍迁移定制、LEGACY detour 解冻、logcat 异常脱敏、headers/冒号分支 |
| S73 | 1.0.16 P 轮追加审计（第六轮，P1–P2） | 已修（代码+单测；明细见 audit-notes §13） | 同端点仅凭据节点改名互换防串配、publicKey/hostKey 服务端身份变化提示、Authorization 整段（Digest/自定义）、多词口令、authToken/clientSecret/passphrase/转义嵌套 JSON 脱敏、LEGACY「采用上游」即时生效/上游清除提示、下拉重选同目标不改 LOCAL、StopRequested 盖戳代次与锁内复检、onDestroy drained STOP 守卫确认、排队 STOP 上限 |
| S74 | 1.0.16 Q 轮追加审计（第七轮，Q1–Q2） | 已修（代码+单测；明细见 audit-notes §14） | 停止超时清 stopInProgress 可重试、队列 STOP 过期出队、START 等锁有界、destroy 守卫轮询确认、普通销毁 engine.stop 抛错写 FAILED、采用上游后手动清除 CLEARED 不复活、未刷新节点采用上游需先刷新、歧义丢定制 warning、改名+换 publicKey 提示、pluginOpts 连接参数变化、多词口令核对 |
| S75 | 1.0.16 最终 HEAD 干净 clone 验证（`2f29fb4`） | 验证完成（HEAD 2f29fb4，1292 单测），已合并 main（c7a2bdb）/ 已打 tag v1.0.16 / 已发 Release（run 52535694674）；真机待验收 | 最终 HEAD 单测 **1292**（105/321 含 1 skip/50/816；0 failures/0 errors/1 skipped）、`:app:lintDebug` 通过、`BUILD SUCCESSFUL in 15m 23s`（105 tasks，`--no-build-cache --rerun-tasks`，`--max-workers=1`）；签名 Release 1.0.16/10016（arm64 57,166,441 `a9cf6924…` / armv7 57,992,715 `aade86a2…` / x86_64 61,144,482 `b59d20d5…`；apksigner v2 Verified、证书 `64181674…`；不含 geodata、含三内核 `.so`）；官方解析 13 PASS/1 FAIL；evidence 脱敏 OK；Go 测试 ok 0.158s；证据 `evidence/2026-12-29/{clean-clone-test-build-1016.log,clean-clone-post-1016.txt,kernel-config-validate-1.0.16.txt,mihomo-go-test-1016.log,apk-size-manifest-1016.txt}`；旧 `7a73a8c`/1274、`0522f6f`/1142、`8a59c36`/1068 与 `fdb7ae9`/1012 证据分别留档 `superseded-7a73a8c-*`、`superseded-0522f6f-*`、`superseded-8a59c36-*`、`superseded-fdb7ae9-*` 作废 |
| S76 | 1.0.16 R 轮追加审计（第八轮，R1–R5） | 已完成代码+单测（最终 HEAD `2f29fb4` 验证）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §R：R1 先停代码补证据（该轮证据已作废，仅留档 `superseded-0522f6f-*`）；R2 停止超时与延迟清理（`StopTimeoutPolicy` 代次+`acceptSeq` 双重校验、`StopTimeoutRecoveryPolicy` 500ms/2s 等锁/3 次重试/500ms 间隔真正停引擎/TUN/守卫、队列 STOP 过期出队+看门狗、START/RELOAD/CYCLE 排队有界与队列容量上限、START 等锁超时不误写健康 STARTED、延迟清理耗尽写 FAILED+重试文案、延迟清理跳过健康新会话）；R3 detour 与订阅 warning（手动选空记 LOCAL+null 刷新不复活、`known=false` 残留不假生效、服务端身份多候选/争抢落败 warning、warning 真到 UI（`SubscriptionRefreshReports`/`SubscriptionWarningUi`/`SubscriptionManager.lastReferenceReportFor` + 弹窗/订阅卡片）、多订阅 warning 不互相覆盖（`SubscriptionReferenceReportStore`）、改名+换 `publicKey` 提示、`pluginOpts` 变化不继承本地定制）；R4 plain destroy（`engine.stop` 带超时移出主线程 1500ms+200ms、失败/超时不关 TUN 无直连窗口并尝试守卫接管、`presenceForDestroy` 保守、守卫确认消失+引擎确认停止才 STOPPED 否则 FAILED+收尾入口）；R5 测试修复（`settleScheduler`、fake `onActionStop` 设 `stoppingFlag`、延迟清理虚拟时间、`staleStopTimeout` 对齐生产 stopping 生命周期） |
| S77 | 1.0.16 S 轮追加审计（第九轮） | 已完成代码+单测（最终 HEAD `2f29fb4` 验证）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §S：延迟清理 `acceptSeq` 锁内捕获、`StopRequested` null 代次锁内复检、`onRevoke` 代次推进进锁、destroy 直连窗口闭环（守卫接管等待确认/迟到 native stop 不交错）、清理内 `engine.stop` 有界化、守卫探测异常保守、`stopFlow` 失败重试、队列拒绝副作用代次+健康复检、看门狗单实例、测试 fake 改回生产 stopping 语义+`cleanupScope` 复活竞态+订阅 warning 生产 store/UI 连线 |
| S78 | 1.0.16 T 轮追加审计（第十轮） | 已完成代码+单测（最终 HEAD `2f29fb4` 验证）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §T：同会话停止不被 healthy-skip 吞（acceptSeq 相等/未知必须真停）、队列拒绝真传 `acceptSeqAtSubmit`、restore START 被拒绝/超时写 FAILED 终态、`PendingEngineStopRegistry` 门禁（旧引擎未确认停止不得并行启动新内核）、`EngineScopedHost.protectSocket` 按引擎身份拦截 + `TunOwnershipGate` 原子 TUN 归属、stopFlow 失败自动重试（有界/退避/去重）+ 看门狗退出补查重臂 + onDestroy 主线程预算 ≤3s / 后台 finalizer 预算 8s、`SessionCleanupProductionWiringTest` 直接驱动生产实现 |
| S79 | 1.0.16 U 轮追加审计（第十一轮） | 已完成代码+单测（最终 HEAD `2f29fb4` 验证）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §U：finalizer 代次守卫 + 预算硬上限（`FinalizeDestroyPolicy`/`FinalizeDestroyGuard`）、restore 终态信号归属校验（`RestoreSignalPolicy`）、`ControlCommandStampGate` 锁内覆盖盖戳并入队 + Stop 执行 acceptSeq 复检（`StopRequestPolicy.staleAcceptSeqReason`）、看门狗逐条过期（`SessionControlQueue.expireNext`）、`StopTimeoutFinalizer`/`DelayedStopCleanupDriver` 生产 internal 驱动器与测试驱动生产本体 |
| S80 | 1.0.16 V 轮追加审计（第十二轮） | 已完成代码+单测（最终 HEAD `2f29fb4` 验证）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §V：destroy finalizer 排空 StopRequested 不自我推进代次、进程级共享 generation/acceptSeq（`SessionGeneration` companion shared）、hard budget 真截断 closeTun/状态写/START 重派 + 检查动作同锁原子；restore 执行期 TTL 终局、restart-in-flight 不假成功、终局判定与重派原子、`restartToken` 随机+时效校验、状态文件唯一 tmp 原子写、跳板被杀/代理模式失败兜底终局；延迟清理耗尽锁内 acceptSeq 复检 + 再重试一轮 + 守卫接管、`preservedActive` 死分支删除 |
| S81 | 1.0.16 W 轮收尾（收尾轮） | 已完成代码+单测（最终 HEAD `2f29fb4` 验证）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §W：守卫接管检查-启动原子化（`GuardTakeoverGate`：启动前锁内复检、启动后锁内复检被取代则回滚停守卫）；hard budget 门控内层（`SessionStopFlow` 预算耗尽不写状态/不关 TUN/不写 postError/异常不写 FAILED、`cleanupSession`/`stopEngineInternal` 预算贯穿、迟到 closeTun 拒绝）；restore TTL 真终局（看门狗查 restore-status 终局不重发、跳板启动段/ack TTL、`abortRestart` 先写终局再清标志、token 随机+TTL、过期 token 拒绝） |
| S82 | 1.0.16 Y 轮修正轮 | 已完成代码+单测（最终 HEAD `2f29fb4` 验证；待合并 main / 待打 tag v1.0.16）；真机待验收 | 明细见 `docs/1.0.16-audit-notes.md` §Y：onRevoke 自推进豁免与 acceptSeq 判据、回滚所有权令牌、迟到建立堵死/回滚失败不吞、预算耗尽迟到 engineStopConfirmed 不写、commitStopped 守卫确认后写 STOPPED、预算耗尽不吞排队 START、restore started 终局不可覆盖/原子写、TTL 对齐、token 脱敏、watchdog SKIP_TERMINAL blockedReason+通知、ProcessRestart import 修复、证据最终 HEAD |
| S80 | 1.0.17 真机启动崩溃热修 | 完成（代码+单测+模拟器 instrumented；真机待验收） | AUTH_INLINE_REGEX ICU 兼容改写（`[{][^{}\r\n]*[}]`）；全仓 97 条生产正则 ICU 审计（仅 1 条失败并改写，见 `docs/1.0.17-regex-icu-audit.md`）；ConfigRedactorPatterns 安全编译+失败降级 `DEGRADED_MASK`+patternErrors 记录；YuyBoxApp 启动记录错误；`RegexIcuCompatibilityTest` instrumented（设备/API34 emulator 3/3 通过，run 52586223748）；versionName 1.0.17 / versionCode 10017 |
| S81 | 1.0.17 干净验证 | 完成（HEAD `462d4eb`，真机待验收） | 单测 1294（105/323 含 1 skip/50/816）、lintDebug 通过、BUILD SUCCESSFUL 16m24s（140 tasks 含 androidTest APK）、官方解析 13 PASS/1 FAIL、Go ok 0.159s；签名 APK arm64 57,167,525 `ac5f449f…` / armv7 57,993,795 `96432c54…` / x86_64 61,145,566 `9af1af34…`，apksigner v2，证书 64181674…；证据 `evidence/2026-12-30/` |
