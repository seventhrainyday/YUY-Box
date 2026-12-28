package com.yuybox.core.config

import com.yuybox.core.model.DnsDetour
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType

/**
 * 三内核能力矩阵的数据与单点判定逻辑。
 *
 * 依据的上游版本（2026-12 固定）：
 * - sing-box v1.14.11（option 目录、transport/v2ray 目录、docs/schema.json）
 * - Mihomo v1.19.0（adapter/outbound 目录、rules/parser.go、docs/config.yaml）
 * - Xray-core v26.9.30（infra/conf 目录、proxy 目录、transport/internet 目录）
 */
internal object EngineMatrix {
    private const val SB = "sing-box v1.14.11"
    private const val MH = "mihomo v1.19.0"
    private const val XR = "Xray-core v26.9.30"

    private fun ok(detail: String = "", evidence: String = ""): Capability =
        Capability(CapabilityStatus.SUPPORTED, detail, evidence)

    private fun part(detail: String = "", evidence: String = ""): Capability =
        Capability(CapabilityStatus.PARTIAL, detail, evidence)

    private fun no(detail: String = "", evidence: String = ""): Capability =
        Capability(CapabilityStatus.UNSUPPORTED, detail, evidence)

    private fun row(
        category: CapabilityCategory,
        key: String,
        label: String,
        singBox: Capability,
        mihomo: Capability,
        xray: Capability,
    ) = CapabilityEntry(category, key, label, singBox, mihomo, xray)

    val v2rayTransportProtocols: Set<String> = setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)

    fun isV2RayTransportProtocol(type: String): Boolean =
        type.trim().lowercase() in v2rayTransportProtocols

    private val v2rayNetworks = listOf("tcp", "ws", "grpc", "http", "httpupgrade", "quic", "xhttp", "kcp")

    /** 矩阵。key 约定：`protocol.*`、`feature.*`、`rule.*`、`rule_set.*`、`dns.*`。 */
    val entries: List<CapabilityEntry> = listOf(
        // ------------------------------------------------------------------ 协议
        row(
            CapabilityCategory.PROTOCOL, "protocol.shadowsocks", "Shadowsocks（含 2022）",
            ok("含 2022 系列与 SIP003 插件", SB), ok("含 2022 系列与 obfs/v2ray-plugin/shadow-tls/restls", MH),
            ok("含 2022 系列；不支持 SIP003 插件", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.vmess", "VMess",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.vless", "VLESS",
            ok("含 Vision flow", SB), ok("含 Vision flow", MH), ok("含 Vision flow、VLESS Encryption", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.trojan", "Trojan",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.hysteria", "Hysteria 1.x",
            ok("", SB), ok("支持 ports/hop-interval 与 xplus obfs", MH),
            no("Xray-core v26.9.30 的 hysteria 出站只接受 version=2（即 Hysteria2）", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.hysteria2", "Hysteria2",
            ok("", SB), ok("", MH),
            ok("通过 protocol=hysteria + transport=hysteria + settings.version=2 实现；不支持端口跳跃与 salamander obfs", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.tuic", "TUIC",
            ok("", SB), ok("v4 token / v5 uuid+password", MH),
            no("Xray-core v26.9.30 无 TUIC 出站", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.wireguard", "WireGuard",
            ok("endpoint", SB), ok("wireguard 出站", MH), ok("wireguard 出站", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.anytls", "AnyTLS",
            ok("", SB), no("v1.19.0 adapter/outbound 无 anytls", MH),
            no("Xray-core v26.9.30 无 anytls 出站", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.naive", "Naive",
            ok("option/naive.go", SB), no("无 naive 出站（http 出站不等价）", MH),
            no("无 naive 出站", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.ssh", "SSH",
            ok("", SB), ok("adapter/outbound/ssh.go", MH),
            no("无 ssh 出站", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.socks", "SOCKS",
            ok("SOCKS 4/4a/5", SB), ok("仅 SOCKS5", MH), ok("仅 SOCKS5", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.http", "HTTP",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.PROTOCOL, "protocol.tsubasa", "tsubasa 端点（预留）",
            no("预留私有分支端点，未移植", SB), no("未实现", MH), no("未实现", XR),
        ),

        // ------------------------------------------------------------------ 传输 / TLS / 特性
        row(
            CapabilityCategory.TRANSPORT, "transport.tcp", "TCP / RAW 传输",
            ok("", SB), ok("", MH), ok("second-gen RAW", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.ws", "WebSocket 传输",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.grpc", "gRPC 传输",
            ok("", SB), ok("", MH), ok("（上游已标记 deprecated，仍可用）", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.http", "HTTP / H2 传输",
            ok("", SB), part("VLESS/VMess 支持 network: http/h2；Trojan v1.19.0 只支持 tcp/ws/grpc", MH),
            no("v26.9.30 已移除 HTTP/2 传输（transport_internet.go 返回 removed feature），请改用 xhttp", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.httpupgrade", "HTTPUpgrade 传输",
            ok("", SB), part("用 network: ws + ws-opts.v2ray-http-upgrade: true 表示", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.quic", "QUIC 传输（V2Ray）",
            ok("transport/v2rayquic", SB), no("v1.19.0 无 QUIC 传输", MH),
            no("v26.9.30 已移除 QUIC 传输，xhttp h3 替代", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.xhttp", "XHTTP / SplitHTTP 传输",
            no("sing-box 1.14.11 无 xhttp（现有生成器已硬编码拦截）", SB),
            no("v1.19.0 无 xhttp/splithttp", MH), ok("splithttp", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "transport.kcp", "mKCP 传输",
            no("sing-box 无 kcp", SB), no("v1.19.0 无 kcp", MH), ok("mkcp", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.tls", "TLS",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.reality", "REALITY",
            ok("TLS reality（uTLS 指纹）", SB), ok("vless/vmess/trojan 的 reality-opts（仅 X25519）", MH),
            ok("仅 RAW / XHTTP / gRPC 传输可配 REALITY（transport_internet.go 硬校验）", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.reality_mlkem", "REALITY 后量子（ML-KEM / ML-DSA）",
            part("TLS curve_preferences 支持 X25519MLKEM768、uTLS 有 chrome_pq 指纹；REALITY 选项无 mldsa65Verify", SB),
            no("v1.19.0 REALITY 只解析 X25519 public-key/short-id，无 ML-KEM/ML-DSA-65 选项", MH),
            ok("REALITY 支持 X25519MLKEM768 握手与 mldsa65Verify（ML-DSA-65 证书签名验证）", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.utls", "uTLS 指纹",
            ok("", SB), ok("client-fingerprint", MH), ok("tlsSettings.fingerprint", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.ech", "ECH",
            ok("outbound tls.ech", SB), no("v1.19.0 无 ECH 配置", MH), ok("tlsSettings.echConfigList", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.cert_pin", "证书 pin",
            ok("certificate_public_key_sha256（SPKI 哈希）", SB),
            no("节点模型的 certPinSha256 是 SPKI pin；Mihomo fingerprint 为证书 DER SHA-256，无法安全转换，生成器明确报不支持", MH),
            no("节点模型的 certPinSha256 是 SPKI pin；Xray pinnedPeerCertSha256 为证书 DER SHA-256，无法安全转换，生成器明确报不支持", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.vless_encryption", "VLESS Encryption",
            no("v1.14.11 VLESSOutboundOptions 无 encryption 字段", SB),
            no("v1.19.0 VlessOption 无 encryption 字段", MH),
            ok("mlkem768x25519plus（native/xorpub/random，1rtt/0rtt）", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.mux", "多路复用 mux",
            ok("smux / yamux / h2mux", SB), ok("smux / yamux / h2mux（sing-mux）", MH),
            part("仅 mux.cool（concurrency/xudp 参数），不是 smux/yamux/h2mux", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.udp_over_tcp", "UDP over TCP",
            ok("Shadowsocks / SOCKS / Naive 出站", SB), ok("Shadowsocks（v1/v2）", MH),
            no("Xray-core v26.9.30 无 udp-over-tcp 出站选项", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.hop_interval", "端口跳跃 hopInterval / serverPorts",
            ok("Hysteria / Hysteria2", SB), ok("Hysteria / Hysteria2（ports + hop-interval）", MH),
            no("Xray hysteria transport 只支持单一 server/port，无端口跳跃", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.ss_plugin", "Shadowsocks SIP003 插件",
            ok("obfs-local / v2ray-plugin", SB), ok("obfs / v2ray-plugin / shadow-tls / restls", MH),
            no("Shadowsocks 出站无 plugin 配置", XR),
        ),
        row(
            CapabilityCategory.TRANSPORT, "feature.hysteria2_obfs", "Hysteria2 salamander obfs",
            ok("", SB), ok("", MH), no("Xray hysteria transport 无 salamander obfs 选项", XR),
        ),

        // ------------------------------------------------------------------ 路由规则
        row(
            CapabilityCategory.RULE, "rule.domain", "DOMAIN 规则",
            ok("", SB), ok("DOMAIN", MH), ok("domain", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.domain_suffix", "DOMAIN_SUFFIX 规则",
            ok("", SB), ok("DOMAIN-SUFFIX", MH), ok("domain:", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.domain_keyword", "DOMAIN_KEYWORD 规则",
            ok("", SB), ok("DOMAIN-KEYWORD", MH), ok("keyword:", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.domain_regex", "DOMAIN_REGEX 规则",
            ok("", SB), ok("DOMAIN-REGEX", MH), ok("regexp:", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.ip_cidr", "IP_CIDR 规则",
            ok("", SB), ok("IP-CIDR / IP-CIDR6", MH), ok("ip", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.port", "PORT 规则",
            ok("", SB), ok("DST-PORT（支持范围）", MH), ok("port（支持范围）", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.protocol", "PROTOCOL（嗅探协议）规则",
            ok("", SB), no("v1.19.0 rules/parser.go 无嗅探协议规则（仅 NETWORK tcp/udp）", MH),
            part("routing.protocol 只认 http / tls / quic / bittorrent，且需 inbound sniffing", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.inbound", "INBOUND（入站）规则",
            ok("inbound", SB), part("用 IN-TYPE / IN-NAME 近似入站 tag，映射由生成器完成", MH),
            ok("inboundTag", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.geosite", "GEOSITE 规则",
            ok("本地 .srs rule_set", SB), ok("GEOSITE 规则使用随 APK 打包的离线 geosite.dat（geodata-mode:true），不能直接读取 .srs 缓存", MH),
            ok("geosite: 规则使用随 APK 打包的离线 geosite.dat（xray.location.asset=filesDir），不能直接读取 .srs 缓存", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.geoip", "GEOIP 规则",
            ok("本地 .srs rule_set", SB), ok("GEOIP 规则使用随 APK 打包的离线 geoip.dat（geodata-mode:true），不能直接读取 .srs 缓存", MH),
            ok("geoip: 规则使用随 APK 打包的离线 geoip.dat，不能直接读取 .srs 缓存", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.package", "PACKAGE（Android 包名）规则",
            ok("package_name", SB), part("映射为 PROCESS-NAME（Android 包名），依赖进程查找", MH),
            no("Xray 路由无 Android 包名匹配；分应用只能走 VpnService 层", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.uid", "UID 规则",
            ok("user_id（Android）", SB), ok("UID（Android）", MH),
            no("Xray 路由无 Android UID 匹配；分应用只能走 VpnService 层", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.invert", "规则取反 invert",
            ok("invert: true", SB), ok("用 NOT 逻辑规则包裹", MH), no("Xray routing 规则无取反", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule.outbound_dns", "规则出站 DNS（hijack-dns）",
            ok("action: hijack-dns", SB),
            no("Mihomo rules/parser.go 没有 hijack-dns 动作，规则不能指向 DNS 出站", MH),
            no("Xray-core v26.9.30 没有等价的 hijack-dns 规则动作；规则出站不能使用 dns", XR),
        ),
        row(
            CapabilityCategory.RULE, "rule_set.srs", "本地 .srs 规则集",
            ok("sing-box rule_set binary", SB), no("Mihomo 使用 .mrs/.yaml/.list rule-provider，不读 .srs", MH),
            no("Xray 使用 geosite.dat/geoip.dat 或自定义规则文件，不读 .srs", XR),
        ),

        // ------------------------------------------------------------------ 能力
        row(
            CapabilityCategory.FEATURE, "feature.fake_ip", "FakeIP",
            ok("dns fakeip server", SB), ok("enhanced-mode: fake-ip", MH),
            ok("fakeDns + inbound sniffing destOverride fakedns+others（infra/conf/fakedns.go）", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.per_app_vpn", "按应用 VPN（白名单/黑名单）",
            ok("VpnService 层（Android addAllowed/DisallowedApplication），与内核无关", SB),
            ok("VpnService 层，与内核无关", MH), ok("VpnService 层，与内核无关", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.per_app_rule_package", "按应用路由规则 PACKAGE",
            ok("route rule package_name", SB), part("PROCESS-NAME 近似", MH),
            no("无 Android 包名路由匹配", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.per_app_rule_uid", "按应用路由规则 UID",
            ok("route rule user_id", SB), ok("UID 规则", MH),
            no("无 Android UID 路由匹配", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.chain", "链式代理（节点 detour）",
            ok("outbound detour", SB), ok("proxy dialer-proxy", MH),
            ok("streamSettings.sockopt.dialerProxy（v26.9.30 移除了 outbound proxySettings）", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.bypass_cn", "绕过大陆（bypassCn）",
            ok("geosite-cn/geoip-cn 本地 .srs 直连", SB),
            ok("GEOSITE,cn,DIRECT + GEOIP,cn,DIRECT,no-resolve（随包离线 geodata，geodata-mode:true；国内域名 DNS 走直连）", MH),
            ok("geosite:cn/geoip:cn → direct（随包离线 geodata；国内域名 DNS 走直连）", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.chain_hop_group", "链式跳引用代理组",
            ok("detour 可指向 selector/urltest 出站", SB),
            no("Mihomo 生成器当前只接受节点跳；组跳（selector/url-test/嵌套 CHAIN）生成期报 CHAIN_HOP_UNSUPPORTED，不静默展开", MH),
            no("dialerProxy 只能指向 single outbound tag，不能指向分组/balancer；需把组展开为具体节点", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.selector_group", "selector 组",
            ok("selector 出站", SB), ok("type: select", MH),
            part("无 selector 组；选中项由当前 selectedProfileId 决定，切换需重生成配置；规则不能引用动态 selector", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.urltest_group", "urltest 组",
            ok("urltest 出站（url/interval/tolerance）", SB),
            ok("type: url-test（tolerance/interval/url）", MH),
            part("用 routing.balancers + observatory（leastPing/leastLoad）近似", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.tun", "TUN 入站",
            ok("", SB), ok("", MH),
            ok("v26.9.30 proxy/tun，Android 通过环境变量传入 VpnService fd（tun_android.go）；需应用侧创建 TUN 并接线", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.clash_api", "Clash API 遥测",
            ok("experimental.clash_api", SB), ok("external-controller", MH),
            no("无 Clash API", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.stats", "流量/连接统计",
            ok("Clash API / V2Ray API stats", SB), ok("Clash API", MH),
            part("只有 stats gRPC 流量计数；无连接级列表", XR),
        ),
        row(
            CapabilityCategory.FEATURE, "feature.connection_list", "连接列表（目标/规则/出站/进程）",
            ok("Clash API /connections", SB), ok("Clash API /connections", MH),
            no("Xray 原生无连接列表与连接级出站信息；UI 必须明示只能显示流量统计", XR),
        ),

        // ------------------------------------------------------------------ DNS
        row(
            CapabilityCategory.DNS, "dns.protocol.udp", "DNS over UDP",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.protocol.tcp", "DNS over TCP",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.protocol.tls", "DNS over TLS",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.protocol.quic", "DNS over QUIC",
            ok("", SB), ok("dns/doq.go", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.protocol.https", "DNS over HTTPS",
            ok("", SB), ok("dns/doh.go", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.insecure", "DNS 跳过证书校验",
            ok("tls.insecure", SB), no("Mihomo DNS 服务器无 insecure/跳过校验选项", MH),
            no("Xray DNS 无 allowInsecure 选项", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.server_name", "DNS 自定义 TLS serverName",
            ok("tls.server_name", SB), part("由 DoH URL 主机名决定，无独立 serverName 选项", MH),
            part("由 DNS 服务器地址主机名决定，无独立 serverName 选项", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.cache_disable", "关闭 DNS 缓存",
            ok("disable_cache", SB), part("Mihomo 内存 DNS 缓存常开，只提供 cache-algorithm", MH),
            ok("disableCache", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.strategy.prefer_ipv4", "DNS 策略 PREFER_IPV4",
            ok("prefer_ipv4", SB), ok("ipv6: true 双栈 + ipv6-timeout 近似；无严格 IPv4 优先开关", MH),
            part("queryStrategy UseIP 双栈；无严格 IPv4 优先开关", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.strategy.prefer_ipv6", "DNS 策略 PREFER_IPV6",
            ok("prefer_ipv6", SB), part("ipv6: true 双栈，无严格 IPv6 优先开关", MH),
            part("queryStrategy UseIP 双栈，无严格 IPv6 优先开关", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.strategy.ipv4_only", "DNS 策略 IPV4_ONLY",
            ok("", SB), ok("ipv6: false", MH), ok("queryStrategy: UseIPv4", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.strategy.ipv6_only", "DNS 策略 IPV6_ONLY",
            ok("", SB), no("Mihomo 无法只解析 IPv6（ipv6: false 会屏蔽 AAAA）", MH),
            ok("queryStrategy: UseIPv6", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.final.remote", "DNS final = 远程",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.final.direct", "DNS final = 直连",
            ok("", SB), ok("", MH), ok("", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.final.reject", "DNS final = REJECT",
            ok("", SB), part("只能用 rcode:// 服务器近似拒绝", MH),
            part("Xray 无 final 拒绝语义，需要 routing 丢弃 DNS 查询近似", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.resolve_proxy_direct", "解析代理域名走直连 DNS",
            ok("default_domain_resolver", SB), ok("proxy-server-nameserver", MH),
            part("Xray 用 outbound domainStrategy + DNS 模块，无专用的代理域名直连 DNS 开关", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.resolve_proxy_remote", "解析代理域名走远程 DNS",
            ok("default_domain_resolver", SB), ok("proxy-server-nameserver 指向远程 DNS 列表（resolveProxyDomainsVia=REMOTE 已实现）", MH),
            no("Xray DNS 模块不区分代理域名解析所用服务器；resolveProxyDomainsVia=REMOTE 生成期明确报 UNSUPPORTED_DNS", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.detour_proxy", "DNS 查询经代理发出",
            ok("server detour", SB), ok("服务器地址加 #代理组/节点", MH),
            part("Xray DNS 模块自行直连查询；经代理需额外 DNS outbound/routing，不能保证", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.rule.domain", "DNS 规则 DOMAIN",
            ok("", SB), ok("nameserver-policy", MH), ok("DNS server domains 精确匹配", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.rule.domain_suffix", "DNS 规则 DOMAIN_SUFFIX",
            ok("", SB), ok("nameserver-policy domain-suffix", MH), ok("DNS server domains 后缀匹配", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.rule.domain_keyword", "DNS 规则 DOMAIN_KEYWORD",
            ok("", SB), no("nameserver-policy 不支持关键词匹配", MH),
            ok("DNS server domains 支持 keyword:", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.rule.geosite", "DNS 规则 GEOSITE",
            ok("rule_set", SB), ok("geosite: 使用随包离线 geosite.dat", MH),
            ok("geosite: 使用随包离线 geosite.dat", XR),
        ),
        row(
            CapabilityCategory.DNS, "dns.rule.target_reject", "DNS 规则目标 REJECT",
            ok("action: reject", SB), ok("rcode://refused / success 近似", MH),
            no("Xray 无法按域名拒绝 DNS 查询；只能 routing 丢弃近似且会脱离 DNS 规则顺序", XR),
        ),
    )

    val protocolTypes: List<String> = entries
        .filter { it.category == CapabilityCategory.PROTOCOL }
        .map { it.key.removePrefix("protocol.") }

    private val entryByKey: Map<String, CapabilityEntry> = entries.associateBy { it.key }

    fun normalizeKey(key: String): String {
        val raw = key.trim().lowercase()
        if (raw in entryByKey) return raw
        val candidates = listOf("feature.$raw", "transport.$raw", "rule.$raw", "protocol.$raw", "dns.$raw")
        for (candidate in candidates) {
            if (candidate in entryByKey) return candidate
        }
        return raw
    }

    fun entry(key: String): CapabilityEntry? = entryByKey[normalizeKey(key)]

    fun capability(engine: KernelEngine, key: String): Capability =
        entry(key)?.forEngine(engine)
            ?: no("未登记的矩阵项：$key", "")

    private val builtinOutbounds = setOf(Protocols.DIRECT, Protocols.BLOCK, Protocols.DNS)

    fun protocolCapability(engine: KernelEngine, type: String): Capability {
        val t = type.trim().lowercase()
        if (t in builtinOutbounds) {
            return ok("内置出站类型，不是可导入节点协议")
        }
        return entry("protocol.$t")?.forEngine(engine)
            ?: no("未登记的协议类型「$type」", "")
    }

    fun normalizeNetwork(raw: String): String = when (raw.trim().lowercase()) {
        "" -> ""
        "raw", "tcp" -> "tcp"
        "ws", "websocket" -> "ws"
        "grpc", "gun" -> "grpc"
        "http", "h2" -> "http"
        "httpupgrade" -> "httpupgrade"
        "quic" -> "quic"
        "xhttp", "splithttp" -> "xhttp"
        "kcp", "mkcp" -> "kcp"
        else -> raw.trim().lowercase()
    }

    fun transportCapability(engine: KernelEngine, type: String, network: String): Capability {
        val t = type.trim().lowercase()
        val n = normalizeNetwork(network)
        if (n.isEmpty() || n == "tcp") {
            return ok("TCP / RAW 传输", "")
        }
        if (t !in v2rayTransportProtocols) {
            return no("协议 $t 不使用 $n 传输；该协议只使用其原生传输", "")
        }
        if (n !in v2rayNetworks) {
            return no("未知传输方式「$network」", "")
        }
        return when (engine) {
            KernelEngine.SING_BOX -> when (n) {
                "ws" -> ok("", "transport/v2raywebsocket")
                "grpc" -> ok("", "transport/v2raygrpc")
                "http" -> ok("", "transport/v2rayhttp")
                "httpupgrade" -> ok("", "transport/v2rayhttpupgrade")
                "quic" -> ok("", "transport/v2rayquic")
                "xhttp" -> no("sing-box 1.14.11 不支持 XHTTP 传输；现有生成器已硬编码拦截", "option/v2ray_transport.go 仅 http/ws/quic/grpc/httpupgrade")
                "kcp" -> no("sing-box 1.14.11 不支持 mKCP", "option/v2ray_transport.go")
                else -> no("不支持的传输方式「$network」", "")
            }
            KernelEngine.MIHOMO -> when (n) {
                "ws" -> ok("", "adapter/outbound/vless.go / vmess.go / trojan.go")
                "grpc" -> ok("", "adapter/outbound/*.go")
                "http" -> if (t == Protocols.TROJAN) {
                    no("Mihomo v1.19.0 TrojanOption 只处理 ws/grpc/tcp，不支持 http/h2 传输", "adapter/outbound/trojan.go")
                } else {
                    ok("network: http（VLESS/VMess）", "adapter/outbound/vless.go / vmess.go")
                }
                "httpupgrade" -> part("用 network: ws + ws-opts.v2ray-http-upgrade: true 表示（不是独立 network）", "adapter/outbound/*.go WSOptions")
                "quic" -> no("Mihomo v1.19.0 无 QUIC 传输", "adapter/outbound")
                "xhttp" -> no("Mihomo v1.19.0 无 XHTTP/SplitHTTP 传输", "adapter/outbound")
                "kcp" -> no("Mihomo v1.19.0 无 mKCP", "adapter/outbound")
                else -> no("不支持的传输方式「$network」", "")
            }
            KernelEngine.XRAY -> when (n) {
                "ws" -> ok("（上游已标记 deprecated，仍可用）", "infra/conf/transport_internet.go")
                "grpc" -> ok("（上游已标记 deprecated，仍可用）", "infra/conf/transport_internet.go")
                "httpupgrade" -> ok("", "infra/conf/transport_internet.go")
                "xhttp" -> ok("splithttp", "infra/conf/transport_internet.go")
                "kcp" -> ok("mkcp", "infra/conf/transport_internet.go")
                "http" -> no("Xray-core v26.9.30 已移除 HTTP/2 传输（报错建议改用 XHTTP）", "infra/conf/transport_internet.go TransportProtocol.Build")
                "quic" -> no("Xray-core v26.9.30 已移除 QUIC 传输（xhttp h3 替代）", "infra/conf/transport_internet.go TransportProtocol.Build")
                else -> no("不支持的传输方式「$network」", "")
            }
        }
    }

    fun ruleCapability(engine: KernelEngine, type: RuleType): Capability = when (type) {
        RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX, RuleType.DOMAIN_KEYWORD, RuleType.DOMAIN_REGEX,
        RuleType.IP_CIDR, RuleType.PORT -> ok("", "")
        RuleType.PROTOCOL -> when (engine) {
            KernelEngine.SING_BOX -> ok("route rule protocol（嗅探后匹配）", "sing-box route rule")
            KernelEngine.MIHOMO -> no("v1.19.0 rules/parser.go 无嗅探协议规则（只有 NETWORK tcp/udp）", "rules/parser.go")
            KernelEngine.XRAY -> part("routing.protocol 只认 http / tls / quic / bittorrent，且需 inbound sniffing", "infra/conf/router.go")
        }
        RuleType.INBOUND -> when (engine) {
            KernelEngine.SING_BOX -> ok("route rule inbound", "sing-box route rule")
            KernelEngine.MIHOMO -> part("Mihomo 用 IN-TYPE / IN-NAME 近似入站 tag，映射由生成器完成", "rules/parser.go")
            KernelEngine.XRAY -> ok("routing.inboundTag", "infra/conf/router.go")
        }
        RuleType.GEOSITE, RuleType.GEOIP -> when (engine) {
            KernelEngine.SING_BOX -> ok("本地 .srs rule_set", "rule_set binary")
            KernelEngine.MIHOMO -> ok("GEOSITE/GEOIP 使用随 APK 打包的离线 geosite.dat/geoip.dat（geodata-mode:true），不能直接读取 .srs 缓存", "rules/parser.go, docs/config.yaml")
            KernelEngine.XRAY -> ok("geosite:/geoip: 使用随 APK 打包的离线 geosite.dat/geoip.dat，不能直接读取 .srs 缓存", "infra/conf/router.go geodata")
        }
        RuleType.PACKAGE -> when (engine) {
            KernelEngine.SING_BOX -> ok("route rule package_name（Android）", "sing-box route rule")
            KernelEngine.MIHOMO -> part("映射为 PROCESS-NAME（Android 包名），依赖进程查找", "rules/parser.go PROCESS-NAME")
            KernelEngine.XRAY -> no("Xray 路由无 Android 包名匹配；分应用只能走 VpnService 层", "infra/conf/router.go")
        }
        RuleType.UID -> when (engine) {
            KernelEngine.SING_BOX -> ok("route rule user_id（Android）", "sing-box route rule")
            KernelEngine.MIHOMO -> ok("UID 规则（Android）", "rules/parser.go")
            KernelEngine.XRAY -> no("Xray 路由无 Android UID 匹配；分应用只能走 VpnService 层", "infra/conf/router.go")
        }
    }

    fun ruleCapability(engine: KernelEngine, type: RouteRule): Capability = ruleCapability(engine, type.type)

    fun ruleInvertCapability(engine: KernelEngine): Capability = when (engine) {
        KernelEngine.SING_BOX -> ok("invert: true", "sing-box route rule")
        KernelEngine.MIHOMO -> ok("用 NOT 逻辑规则包裹", "rules/parser.go NOT")
        KernelEngine.XRAY -> no("Xray routing 规则无取反", "infra/conf/router.go")
    }

    /** PROTOCOL 规则允许的嗅探协议值；空集合表示该内核不支持该规则类型。 */
    fun protocolRuleValues(engine: KernelEngine): Set<String> = when (engine) {
        KernelEngine.SING_BOX -> setOf("tls", "http", "quic", "dns", "stun", "bittorrent", "dtls", "ssh", "rdp", "ntp")
        KernelEngine.MIHOMO -> emptySet()
        KernelEngine.XRAY -> setOf("http", "tls", "quic", "bittorrent")
    }

    fun dnsStrategyKey(strategy: IpStrategy): String = when (strategy) {
        IpStrategy.PREFER_IPV4 -> "dns.strategy.prefer_ipv4"
        IpStrategy.PREFER_IPV6 -> "dns.strategy.prefer_ipv6"
        IpStrategy.IPV4_ONLY -> "dns.strategy.ipv4_only"
        IpStrategy.IPV6_ONLY -> "dns.strategy.ipv6_only"
    }

    fun dnsFinalKey(target: DnsTarget): String = when (target) {
        DnsTarget.REMOTE -> "dns.final.remote"
        DnsTarget.DIRECT -> "dns.final.direct"
        DnsTarget.REJECT -> "dns.final.reject"
    }

    fun dnsResolveProxyKey(target: DnsTarget): String = when (target) {
        DnsTarget.REMOTE -> "dns.resolve_proxy_remote"
        else -> "dns.resolve_proxy_direct"
    }

    fun dnsProtocolCapability(engine: KernelEngine, protocol: DnsProtocol): Capability =
        capability(engine, "dns.protocol.${protocol.name.lowercase()}")

    fun dnsCapability(engine: KernelEngine, settings: DnsSettings): Capability {
        val caps = ArrayList<Capability>()
        caps += dnsProtocolCapability(engine, settings.remote.protocol)
        caps += dnsProtocolCapability(engine, settings.direct.protocol)
        if (settings.remote.insecure || settings.direct.insecure) caps += capability(engine, "dns.insecure")
        if (settings.remote.serverName.isNotBlank() || settings.direct.serverName.isNotBlank()) {
            caps += capability(engine, "dns.server_name")
        }
        if (!settings.cache) caps += capability(engine, "dns.cache_disable")
        if (settings.fakeIp) caps += capability(engine, "feature.fake_ip")
        caps += capability(engine, dnsStrategyKey(settings.strategy))
        caps += capability(engine, dnsFinalKey(settings.finalTarget))
        caps += capability(engine, dnsResolveProxyKey(settings.resolveProxyDomainsVia))
        if (settings.remote.detour == DnsDetour.PROXY || settings.direct.detour == DnsDetour.PROXY) {
            caps += capability(engine, "dns.detour_proxy")
        }
        for (rule in settings.rules) {
            if (!rule.enabled) continue
            caps += capability(engine, "dns.rule.${rule.type.name.lowercase()}")
            if (rule.target == DnsTarget.REJECT) caps += capability(engine, "dns.rule.target_reject")
        }
        return merge(caps, "DNS")
    }

    /**
     * 节点字段级特性引用：矩阵 [profileCapability] 与 EngineValidator 共用同一份判定来源，
     * 避免“矩阵说支持、校验器说 error”的口径分叉。
     */
    internal data class ProfileFeatureRef(
        val key: String,
        val field: String,
        val subject: String,
        /** 按协议/字段组合细化判定；null 表示直接使用 [capability] 的矩阵项。 */
        val override: ((KernelEngine) -> Capability)? = null,
    ) {
        fun capability(engine: KernelEngine): Capability =
            override?.invoke(engine) ?: EngineMatrix.capability(engine, key)
    }

    private fun muxAppliesTo(engine: KernelEngine, type: String): Boolean = when (engine) {
        KernelEngine.SING_BOX -> type in setOf(Protocols.SHADOWSOCKS, Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)
        KernelEngine.MIHOMO -> type in Protocols.profileTypes
        KernelEngine.XRAY -> type in setOf(Protocols.SHADOWSOCKS, Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN)
    }

    internal fun profileFeatureRefs(profile: ProxyProfile): List<ProfileFeatureRef> {
        val type = profile.type.trim().lowercase()
        val refs = ArrayList<ProfileFeatureRef>()
        fun add(key: String, field: String, subject: String, override: ((KernelEngine) -> Capability)? = null) {
            refs += ProfileFeatureRef(key, field, subject, override)
        }
        val reality = profile.fieldBool(FieldKeys.REALITY) ||
            profile.field(FieldKeys.SECURITY).equals("reality", ignoreCase = true) ||
            profile.field(FieldKeys.PUBLIC_KEY).isNotBlank()
        if (reality) {
            add("feature.reality", "fields.${FieldKeys.REALITY}", "REALITY")
            if (profile.field("mldsa65Verify").isNotBlank()) {
                add(
                    "feature.reality_mlkem", "fields.mldsa65Verify", "REALITY 后量子（ML-DSA-65 证书验证）",
                    override = { eng ->
                        when (eng) {
                            KernelEngine.XRAY -> ok("Xray REALITY 支持 mldsa65Verify（ML-DSA-65 证书签名验证）", XR)
                            KernelEngine.SING_BOX -> no("sing-box 1.14.11 的 REALITY 选项没有 mldsa65Verify（ML-DSA-65 证书验证）", SB)
                            KernelEngine.MIHOMO -> no("Mihomo v1.19.0 的 REALITY 选项只有 public-key/short-id，没有 mldsa65Verify（ML-DSA-65）", MH)
                        }
                    },
                )
            }
        }
        val encryption = profile.field(FieldKeys.ENCRYPTION).trim()
        if (type == Protocols.VLESS && encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
            add("feature.vless_encryption", "fields.${FieldKeys.ENCRYPTION}", "VLESS Encryption（$encryption）")
        }
        if (profile.field(FieldKeys.ECH_CONFIG).isNotBlank()) {
            add("feature.ech", "fields.${FieldKeys.ECH_CONFIG}", "ECH")
        }
        if (profile.field(FieldKeys.CERT_PIN_SHA256).isNotBlank()) {
            add("feature.cert_pin", "fields.${FieldKeys.CERT_PIN_SHA256}", "证书 pin")
        }
        val muxRaw = profile.field(FieldKeys.MUX).trim().lowercase()
        if (muxRaw.isNotEmpty() && muxRaw !in setOf("none", "off", "false", "0")) {
            add(
                "feature.mux", "fields.${FieldKeys.MUX}", "mux",
                override = { eng ->
                    if (!muxAppliesTo(eng, type)) {
                        no("${eng.wire} 的 ${Protocols.displayName(type)} 出站不支持 mux 设置", "")
                    } else {
                        EngineMatrix.capability(eng, "feature.mux")
                    }
                },
            )
        }
        if (profile.fieldBool(FieldKeys.UDP_OVER_TCP)) {
            add(
                "feature.udp_over_tcp", "fields.${FieldKeys.UDP_OVER_TCP}", "UDP over TCP",
                override = { eng ->
                    val applicable = when (eng) {
                        KernelEngine.SING_BOX -> type in setOf(Protocols.SHADOWSOCKS, Protocols.SOCKS, Protocols.NAIVE)
                        KernelEngine.MIHOMO -> type == Protocols.SHADOWSOCKS
                        KernelEngine.XRAY -> false
                    }
                    if (applicable) {
                        EngineMatrix.capability(eng, "feature.udp_over_tcp")
                    } else {
                        no("${eng.wire} 的 ${Protocols.displayName(type)} 出站不支持 udp-over-tcp", "")
                    }
                },
            )
        }
        if ((type == Protocols.HYSTERIA || type == Protocols.HYSTERIA2) &&
            (profile.field(FieldKeys.SERVER_PORTS).isNotBlank() || profile.field(FieldKeys.HOP_INTERVAL).isNotBlank())
        ) {
            val field = if (profile.field(FieldKeys.SERVER_PORTS).isNotBlank()) {
                "fields.${FieldKeys.SERVER_PORTS}"
            } else {
                "fields.${FieldKeys.HOP_INTERVAL}"
            }
            add("feature.hop_interval", field, "端口跳跃（serverPorts/hopInterval）")
        }
        if (type == Protocols.SHADOWSOCKS && profile.field(FieldKeys.PLUGIN).isNotBlank()) {
            add("feature.ss_plugin", "fields.${FieldKeys.PLUGIN}", "Shadowsocks 插件「${profile.field(FieldKeys.PLUGIN).take(40)}」")
        }
        if (type == Protocols.HYSTERIA2 && profile.field(FieldKeys.OBFS).isNotBlank()) {
            add("feature.hysteria2_obfs", "fields.${FieldKeys.OBFS}", "Hysteria2 obfs")
        }
        if (type == Protocols.SOCKS) {
            val version = profile.field(FieldKeys.SOCKS_VERSION).trim().ifBlank { "5" }
            if (version != "5") {
                add(
                    "protocol.socks", "fields.${FieldKeys.SOCKS_VERSION}", "socks 出站版本（当前 $version）",
                    override = { eng ->
                        if (eng == KernelEngine.SING_BOX && version in setOf("4", "4a")) {
                            ok("", SB)
                        } else {
                            no("${eng.wire} 的 socks 出站仅支持 SOCKS5（当前 $version）", "")
                        }
                    },
                )
            }
        }
        return refs
    }

    fun profileCapability(engine: KernelEngine, profile: ProxyProfile): Capability {
        val type = profile.type.trim().lowercase()
        val caps = ArrayList<Capability>()
        caps += protocolCapability(engine, type)
        val network = normalizeNetwork(profile.field(FieldKeys.NETWORK))
        if (network.isNotEmpty()) caps += transportCapability(engine, type, network)
        for (ref in profileFeatureRefs(profile)) caps += ref.capability(engine)
        return merge(caps, "节点")
    }

    fun groupCapability(engine: KernelEngine, group: ProxyGroup): Capability = when (group.type) {
        GroupType.FOLDER -> ok("文件夹分组只用于 UI 组织，不生成出站")
        GroupType.SELECTOR -> capability(engine, "feature.selector_group")
        GroupType.URL_TEST -> capability(engine, "feature.urltest_group")
        GroupType.CHAIN -> capability(engine, "feature.chain")
    }

    fun chainHopGroupCapability(engine: KernelEngine): Capability = when (engine) {
        KernelEngine.SING_BOX -> ok("detour 可指向 selector/urltest 出站", "sing-box outbound detour")
        KernelEngine.MIHOMO -> ok("dialer-proxy 可指向代理组（proxydialer.NewByName 查 tunnel.Proxies）", "component/proxydialer/proxydialer.go")
        KernelEngine.XRAY -> no("dialerProxy 只能指向 single outbound tag，不能指向分组/balancer；需把组展开为具体节点", "transport/internet sockopt.dialerProxy")
    }

    fun merge(caps: List<Capability>, subject: String): Capability {
        if (caps.isEmpty()) return ok()
        val worst = caps.maxByOrNull { it.status.ordinal } ?: return ok()
        if (worst.status == CapabilityStatus.SUPPORTED) {
            val details = caps.map { it.detail }.filter { it.isNotBlank() }.distinct()
            return Capability(CapabilityStatus.SUPPORTED, details.joinToString("；"), worst.evidence)
        }
        val bad = caps.filter { it.status != CapabilityStatus.SUPPORTED }
        val detail = bad.map { it.detail }.filter { it.isNotBlank() }.distinct().joinToString("；")
        val evidence = bad.map { it.evidence }.filter { it.isNotBlank() }.distinct().joinToString("；")
        return Capability(worst.status, "$subject：$detail", evidence)
    }

    // ------------------------------------------------------------------ Markdown
    private fun escapeCell(text: String): String = text
        .replace("|", "\\|")
        .replace("\n", " ")
        .replace("\r", " ")

    private fun cell(cap: Capability): String {
        val mark = when (cap.status) {
            CapabilityStatus.SUPPORTED -> "✅ 支持"
            CapabilityStatus.PARTIAL -> "🟡 部分"
            CapabilityStatus.UNSUPPORTED -> "❌ 不支持"
        }
        val detail = cap.detail.trim()
        val body = escapeCell(if (detail.isEmpty()) mark else "$mark：$detail")
        return body
    }

    fun markdown(): String {
        val sb = StringBuilder()
        sb.append("| 类别 | 能力项 | sing-box ").append(EngineCapabilities.SING_BOX_VERSION)
            .append(" | Mihomo ").append(EngineCapabilities.MIHOMO_VERSION)
            .append(" | Xray ").append(EngineCapabilities.XRAY_VERSION).append(" |\n")
        sb.append("|---|---|---|---|---|\n")
        for (e in entries) {
            sb.append("| ").append(e.category.label)
                .append(" | ").append(escapeCell(e.label))
                .append(" | ").append(cell(e.singBox))
                .append(" | ").append(cell(e.mihomo))
                .append(" | ").append(cell(e.xray))
                .append(" |\n")
        }
        return sb.toString()
    }
}
