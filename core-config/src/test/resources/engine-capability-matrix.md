# YUY-Box 三内核功能矩阵（矩阵数据与生成前校验的依据）

> 版本钉定（2026-12）：
> - **sing-box 1.14.11**（仓库 `scripts/build-libbox.sh` 唯一构建入口；行为核对 `option/`、`transport/v2ray*`、`docs/schema.json`）
> - **Mihomo v1.19.0**（`adapter/outbound/*.go`、`rules/parser.go`、`docs/config.yaml`）
> - **Xray-core v26.9.30**（`infra/conf/*.go`、`proxy/*`、`transport/internet/*`）
>
> 机器可读版本由 `com.yuybox.core.config.EngineCapabilities` 提供：
> `entries` / `capability(engine, key)` / `matrixMarkdown()`。
> 本文件是给 `FEATURE_MATRIX.md` 同步用的摘要表；完整逐项 detail/evidence 见 `matrixMarkdown()`。
>
> 状态：✅ SUPPORTED（支持且可生成等价配置）｜🟡 PARTIAL（有实现但需生成器映射/有限制）｜❌ UNSUPPORTED（不支持，必须报错或跳过）
>
> 校验约定：`EngineCapabilities.validate(request, engine)` 返回 error+warning 混合列表；
> error 的 `ConfigMessage.code` 以 `ERROR_` 开头（用 `errorsOf()` 取），warning 不带前缀（`PROFILE_SKIPPED` /
> `ENGINE_PARTIAL_FEATURE` / `EMPTY_GROUP_SKIPPED`）。生成器必须在 `ERROR_` 非空时返回 Failure，禁止 fail-open。

## 1. 协议（出站）

| 协议 | sing-box 1.14.11 | Mihomo v1.19.0 | Xray v26.9.30 |
|---|---|---|---|
| Shadowsocks（含 2022） | ✅（含 SIP003 插件） | ✅（含 2022；obfs/v2ray-plugin/shadow-tls/restls） | ✅（含 2022；无 SIP003 插件） |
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

## 2. 传输 / TLS / 特性

| 能力 | sing-box | Mihomo | Xray |
|---|---|---|---|
| TCP / RAW | ✅ | ✅ | ✅ |
| WebSocket | ✅ | ✅ | ✅ |
| gRPC | ✅ | ✅ | ✅（上游标 deprecated） |
| HTTP / H2 传输 | ✅ | 🟡 VLESS/VMess 支持；Trojan 不支持 | ❌ v26.9.30 已移除 |
| HTTPUpgrade | ✅ | 🟡 ws + `v2ray-http-upgrade` | ✅ |
| QUIC（V2Ray） | ✅ | ❌ | ❌ v26.9.30 已移除 |
| XHTTP / SplitHTTP | ❌ | ❌ | ✅ |
| mKCP | ❌ | ❌ | ✅ |
| TLS | ✅ | ✅ | ✅ |
| REALITY | ✅ | ✅（仅 X25519；VLESS/VMess 不支持 ws） | ✅（仅 RAW/XHTTP/gRPC） |
| REALITY 后量子（X25519MLKEM768 / ML-DSA-65） | 🟡 曲线与 chrome_pq 指纹有；无 mldsa65Verify | 🟡 Android 默认 chrome 支持混合握手，无 mldsa65Verify | ✅（X25519MLKEM768 + mldsa65Verify） |
| uTLS 指纹 | ✅ | ✅ | ✅ |
| ECH | ✅ | ❌ | ✅ |
| 证书 pin | ✅（SPKI SHA-256） | ❌ 节点模型是 SPKI pin，Mihomo 接受的是证书 DER SHA-256，无法安全转换；生成期报错 | ❌ 节点模型是 SPKI pin，Xray 接受的是 DER SHA-256，无法安全转换；生成期报错 |
| VLESS Encryption | ❌ | ❌ | ✅ |
| mux | ✅ smux/yamux/h2mux | ✅ smux/yamux/h2mux | 🟡 仅 mux.cool |
| UDP over TCP | ✅（SS/SOCKS/Naive） | ✅（SS） | ❌ |
| hopInterval / serverPorts 端口跳跃 | ✅ | ✅（Hysteria/Hysteria2） | ❌ |
| SS SIP003 插件 | ✅ | ✅ | ❌ |
| Hysteria2 salamander obfs | ✅ | ✅ | ❌ |

## 3. 路由规则

| 规则 | sing-box | Mihomo | Xray |
|---|---|---|---|
| DOMAIN / DOMAIN_SUFFIX / DOMAIN_KEYWORD / DOMAIN_REGEX | ✅ | ✅ | ✅ |
| IP_CIDR | ✅ | ✅ | ✅ |
| PORT | ✅ | ✅ | ✅ |
| PROTOCOL（嗅探协议） | ✅ | ❌ | 🟡 仅 http/tls/quic/bittorrent 且需 sniffing |
| INBOUND（入站） | ✅ | 🟡 IN-TYPE/IN-NAME 近似 | ✅ inboundTag |
| GEOSITE | ✅ 本地 .srs | ✅ 随包离线 geosite.dat（geodata-mode） | ✅ 随包离线 geosite.dat |
| GEOIP | ✅ 本地 .srs | ✅ 随包离线 geoip.dat（geodata-mode） | ✅ 随包离线 geoip.dat |
| PACKAGE（Android 包名） | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| UID | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| invert 取反 | ✅ | ✅ NOT | ❌ |
| 本地 `.srs` 规则集 | ✅ | ❌（.mrs/.yaml/.list） | ❌（geosite.dat/geoip.dat） |

## 4. 能力 / 组 / 链式 / FakeIP / TUN / 遥测

| 能力 | sing-box | Mihomo | Xray |
|---|---|---|---|
| FakeIP | ✅ dns fakeip | ✅ enhanced-mode: fake-ip | ✅ fakeDns + sniffing destOverride fakedns+others |
| 按应用 VPN 白名单/黑名单 | ✅ VpnService 层 | ✅ VpnService 层 | ✅ VpnService 层 |
| 路由规则 PACKAGE | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| 路由规则 UID | ✅ Android TUN | ✅ CMFA + UID | ✅ TUN 守卫 + user |
| 链式（节点 detour） | ✅ detour | ✅ dialer-proxy | ✅ sockopt.dialerProxy（v26.9.30 移除 proxySettings） |
| 链式跳引用代理组 | ✅ | ❌（生成器只接受节点跳） | ❌（dialerProxy 只能单出站 tag） |
| selector 组 | ✅ | ✅ | 🟡 无 selector；final 取当前选中节点，规则不能引用动态 selector |
| urltest 组 | ✅ | ✅ | 🟡 balancer + observatory 近似 |
| TUN | ✅ | ✅ | ✅ v26.9.30 proxy/tun（Android 传 VpnService fd） |
| Clash API 遥测 | ✅ | ✅ | ❌ |
| 流量统计 | ✅ | ✅ | 🟡 stats gRPC 流量计数 |
| 连接列表（目标/规则/出站/进程） | ✅ | ✅ | ❌ 原生不可得，UI 必须明示 |

## 5. DNS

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

## 6. 生成前校验路径与 code 约定

- 节点：`profiles[i].type`（协议不支持）、`profiles[i].fields.network`（传输）、`profiles[i].fields.mux`、`.encryption`、`.echConfig`、`.mldsa65Verify`、`.certPinSha256`、`.plugin`、`.udpOverTcp`、`.serverPorts`、`.obfs`、`.socksVersion`、`.detourProfileId`、`.unsupportedReason`（仅 sing-box）。
- 规则：`rules[i].type`、`rules[i].value`、`rules[i].invert`、`rules[i].outbound`。
- 分组/链式：`groups[i].type`、`groups[i].testIntervalSeconds`、`groups[i].toleranceMs`、`groups[i].members[j]`。
- DNS：`settings.dns.remote.*`、`settings.dns.direct.*`、`settings.dns.cache`、`settings.dns.strategy`、`settings.dns.finalTarget`、`settings.dns.resolveProxyDomainsVia`、`settings.dns.fakeIp`、`settings.dns.rules[i].type/.value/.target`。
- 选中项：`selectedProfileId`。
- 规则引用不支持节点 → 同时有 `profiles[j].*` 与 `rules[i].outbound` 两条 error；未引用节点 → `PROFILE_SKIPPED` warning（path `profiles[i]`）。
- 常见 code（error 带 `ERROR_` 前缀）：`UNSUPPORTED_PROTOCOL`、`UNSUPPORTED_TRANSPORT`、`UNSUPPORTED_FEATURE`、`UNSUPPORTED_RULE`、`UNSUPPORTED_GROUP`、`UNSUPPORTED_CHAIN`、`MISSING_OUTBOUND`、`MISSING_DETOUR`、`DETOUR_CYCLE`、`CHAIN_NOT_READY`、`CHAIN_DUPLICATE`、`EMPTY_GROUP`、`GROUP_NOT_OUTBOUND`、`UNSUPPORTED_DNS`、`UNSUPPORTED_DNS_RULE`、`RULESET_MISSING`、`INVALID_RULE`、`INVALID_FIELD`、`NO_ACTIVE_PROFILE`。
- 与 main 上的 sing-box `ConfigGenerator` 约定保持一致：URL_TEST interval < 10 秒 / tolerance < 0 是 error（`groups[i].testIntervalSeconds` / `groups[i].toleranceMs`）；SS2022 密钥长度、WG reserved=3、UUID 格式、字段必填等仍由各生成器校验（矩阵不重复）。
