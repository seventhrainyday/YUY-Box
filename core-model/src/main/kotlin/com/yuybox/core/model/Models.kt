package com.yuybox.core.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Transient

/** 单个代理节点。敏感字段统一放在 [fields]，便于加密、脱敏与备份。 */
@Serializable
data class ProxyProfile(
    val id: String,
    val type: String,
    val name: String = "",
    val server: String = "",
    val port: Int = 0,
    val fields: Map<String, String> = emptyMap(),
    /** 组织分组（FOLDER / SELECTOR / URL_TEST），null 表示未分组。 */
    val groupId: String? = null,
    val subscriptionId: String? = null,
    val source: ProfileSource = ProfileSource.MANUAL,
    /** 链式代理：先经由此节点（profile id）出站，再连当前节点。 */
    val detourProfileId: String? = null,
    val tags: List<String> = emptyList(),
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    /** 解析阶段发现但不支持的特性（保留节点并显示，不允许静默丢弃）。 */
    val unsupportedReason: String? = null,
    /** 节点级内核覆盖；null 表示跟随 [AppSettings.defaultEngine]。 */
    val engineOverride: KernelEngine? = null,
    /**
     * 链式代理 detour 的来源，供订阅刷新区分「上游下发 / 本地手动 / 用户清空」：
     * - [DetourSource.LEGACY]（默认，旧数据/无历史）：保守处理——已有 detour 保留，没有才采用远端；
     *   1.0.16 第五轮：编辑页可一键迁移为 UPSTREAM/LOCAL/CLEARED，刷新时远端 detour 不同会给出提示；
     * - [DetourSource.UPSTREAM]：跟随订阅上游，远端 detour 变化（含上游清除）直接更新；
     * - [DetourSource.LOCAL]：用户手动设置，刷新保留本地目标（目标被删才回落远端）；
     * - [DetourSource.CLEARED]：用户显式清空，刷新后保持为空、不复活。
     */
    val detourSource: DetourSource = DetourSource.LEGACY,
    /**
     * 1.0.16 第六轮：最近一次订阅刷新观察到的上游 detour 目标（已映射到本地 id）。
     * 用于编辑页「采用上游」即时生效（不必等下一次刷新）；null 可能是「上游没有 detour」，
     * 是否真的观察过由 [lastRemoteDetourKnown] 区分（从未刷新 = 未知）。
     * 1.0.16 第七轮：从未观察过（[lastRemoteDetourKnown] 为 false 且这里为空）时「采用上游」不生效
     * （不许只翻来源标记造成假生效），UI 改为提示「需先刷新订阅再采用上游」
     * （见 [SubscriptionRefreshPolicy.followUpstreamBlockedReason]）。
     */
    val lastRemoteDetourId: String? = null,
    /**
     * 是否已经观察过上游 detour（即使上游没有 detour 也为 true）。
     * 为 true 且 [lastRemoteDetourId] 为空 = 上游已明确清除 detour。
     */
    val lastRemoteDetourKnown: Boolean = false,
    /** 本地测速目标的代次，从 Room 行读取，不随链接、备份或配置序列化。 */
    @Transient val latencyGeneration: Long = 0L,
) {
    fun field(key: String, default: String = ""): String = fields[key] ?: default
    fun fieldInt(key: String, default: Int = 0): Int = fields[key]?.trim()?.toIntOrNull() ?: default
    fun fieldBool(key: String, default: Boolean = false): Boolean =
        when (fields[key]?.trim()?.lowercase()) {
            "true", "1", "yes", "on" -> true
            "false", "0", "no", "off" -> false
            else -> default
        }

    /** 节点是否被 URL 测速、批量测试等操作视为可用。 */
    val usable: Boolean
        get() = enabled && unsupportedReason == null && Protocols.isConnectable(type) &&
            type != Protocols.TSUBASA && server.isNotBlank() && port in 1..65535

    val endpoint: String
        get() = "$server:$port"
}

/** 链式代理 detour 的来源；见 [ProxyProfile.detourSource]。 */
@Serializable
enum class DetourSource {
    /**
     * 旧数据/来源未知：按保守规则处理（见 [SubscriptionRefreshPolicy.mergeLocalCustomization]）。
     * 解冻路径：编辑页重选 detour、或一键迁移 [SubscriptionRefreshPolicy.migrateLegacyDetour]。
     */
    LEGACY,
    /** 订阅上游下发：跟随上游更新（含上游清空）。 */
    UPSTREAM,
    /** 用户手动设置：保留本地目标。 */
    LOCAL,
    /** 用户显式清空：刷新后不复活。 */
    CLEARED,
}

@Serializable
enum class ProfileSource { MANUAL, SUBSCRIPTION }

/** 可用内核。wire 值用于配置注释、日志与设置展示。 */
@Serializable
enum class KernelEngine(val wire: String) {
    SING_BOX("sing-box"),
    MIHOMO("mihomo"),
    XRAY("xray"),
    ;

    companion object {
        fun fromWire(raw: String?): KernelEngine? {
            val value = raw?.trim()?.lowercase() ?: return null
            return entries.firstOrNull { it.wire == value || it.name.lowercase() == value }
        }
    }
}

@Serializable
enum class GroupType {
    FOLDER,
    SELECTOR,
    URL_TEST,
    /** 链式代理组：members 按「首跳 → … → 末跳」有序排列，末跳为出口。 */
    CHAIN,
}

@Serializable
data class ProxyGroup(
    val id: String,
    val name: String,
    val type: GroupType = GroupType.FOLDER,
    val testUrl: String = "",
    val testIntervalSeconds: Int = 180,
    val toleranceMs: Int = 50,
    val sortOrder: Int = 0,
    val createdAt: Long = 0L,
    /**
     * CHAIN 组的有序跳列表：节点 id 或 组 id，首跳在前、末跳（出口）在后。
     * 其他类型组忽略该字段（成员仍由 ProxyProfile.groupId 决定）。
     */
    val members: List<String> = emptyList(),
    /**
     * SELECTOR / URL_TEST 组的默认成员（节点 id），三内核共用：
     * 生成配置时该成员排组内首位 / 作为默认选中项，reload 后选中不漂移。
     * 为空（旧数据）时回退到当前 selectedProfileId（若属于该组）或成员列表首项。
     */
    val defaultMemberId: String? = null,
)

@Serializable
data class SubscriptionInfo(
    val upload: Long = 0L,
    val download: Long = 0L,
    val total: Long = 0L,
    val expireEpochSeconds: Long = 0L,
) {
    val used: Long get() = (upload + download).coerceAtLeast(0L)
    val remaining: Long get() = if (total > 0L) (total - used).coerceAtLeast(0L) else 0L
    val hasQuota: Boolean get() = total > 0L
    val hasExpire: Boolean get() = expireEpochSeconds > 0L
}

/** Durable Room outbox for settings/traffic work following a subscription transaction. */
@Serializable
data class SubscriptionLocalSync(
    val operationId: String,
    val selectedBefore: String? = null,
    val selectedAfter: String? = null,
    val idMap: Map<String, String> = emptyMap(),
    val removedIds: Set<String> = emptySet(),
    val reports: List<String> = emptyList(),
    val warningAfterReplay: String? = null,
)

@Serializable
data class Subscription(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true,
    val autoUpdate: Boolean = true,
    val intervalHours: Int = 24,
    /**
     * 是否经当前代理的本地 SOCKS/HTTP 入站更新：true=经代理，false=直连，null=跟随
     * [AppSettings.subscriptionUpdateViaProxy]。旧数据/旧备份缺少该字段时保持 null（跟随全局）。
     */
    val updateViaProxy: Boolean? = null,
    val lastUpdatedAt: Long = 0L,
    val lastAttemptAt: Long = 0L,
    val lastError: String? = null,
    /** Written with profiles; cleared only after durable local replay. */
    val pendingLocalSync: SubscriptionLocalSync? = null,
    /** 最近一次更新实际使用的路径（direct/proxy），用于 UI 与日志核对。 */
    val lastPath: UpdatePath? = null,
    val info: SubscriptionInfo? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    val format: String? = null,
    val createdAt: Long = 0L,
)

/** 订阅更新流量路径：直连或经当前代理的本地入口。 */
@Serializable
enum class UpdatePath(val wire: String) {
    @SerialName("direct") DIRECT("direct"),
    @SerialName("proxy") PROXY("proxy"),
}

@Serializable
enum class RuleType {
    @SerialName("DOMAIN") DOMAIN,
    @SerialName("DOMAIN_SUFFIX") DOMAIN_SUFFIX,
    @SerialName("DOMAIN_KEYWORD") DOMAIN_KEYWORD,
    @SerialName("DOMAIN_REGEX") DOMAIN_REGEX,
    @SerialName("IP_CIDR") IP_CIDR,
    @SerialName("PORT") PORT,
    @SerialName("PROTOCOL") PROTOCOL,
    @SerialName("INBOUND") INBOUND,
    @SerialName("GEOSITE") GEOSITE,
    @SerialName("GEOIP") GEOIP,
    @SerialName("PACKAGE") PACKAGE,
    @SerialName("UID") UID,
}

/**
 * 路由规则（连接层按应用指定出站）。
 * 注意：这和 VPN 分应用（决定哪些 App 的流量进入隧道）是两套独立设置。
 */
@Serializable
data class RouteRule(
    val id: String,
    val type: RuleType,
    /** 多个值可用英文逗号或换行分隔。 */
    val value: String,
    /** 可选显示名（只用于 UI，不影响匹配与生成）。 */
    val name: String = "",
    val outbound: String = OutboundRefs.PROXY,
    val enabled: Boolean = true,
    val invert: Boolean = false,
    val sortOrder: Int = 0,
    /**
     * 存储层解码失败时生成的占位标记（不写入数据库）。UI 必须显式标注并禁止覆盖原密文。
     */
    @kotlinx.serialization.Transient
    val unreadable: Boolean = false,
)

@Serializable
enum class DnsProtocol { UDP, TCP, TLS, QUIC, HTTPS }

@Serializable
enum class DnsDetour { DIRECT, PROXY }

@Serializable
enum class IpStrategy { PREFER_IPV4, PREFER_IPV6, IPV4_ONLY, IPV6_ONLY }

@Serializable
enum class DnsTarget { REMOTE, DIRECT, REJECT }

@Serializable
data class DnsServerConfig(
    val protocol: DnsProtocol = DnsProtocol.HTTPS,
    /** IP 或域名（域名会通过 default_domain_resolver 解析）。 */
    val host: String = "1.1.1.1",
    val port: Int = 443,
    val path: String = "/dns-query",
    val detour: DnsDetour = DnsDetour.PROXY,
    /** DoH/DoT/DoQ 的 TLS 服务器名，留空时使用 host（当 host 为域名）。 */
    val serverName: String = "",
    val insecure: Boolean = false,
)

@Serializable
enum class DnsRuleType { DOMAIN, DOMAIN_SUFFIX, DOMAIN_KEYWORD, GEOSITE }

@Serializable
data class DnsRule(
    val id: String,
    val type: DnsRuleType = DnsRuleType.DOMAIN_SUFFIX,
    val value: String,
    val target: DnsTarget = DnsTarget.DIRECT,
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
)

@Serializable
data class DnsSettings(
    val remote: DnsServerConfig = DnsServerConfig(
        protocol = DnsProtocol.HTTPS,
        host = "1.1.1.1",
        port = 443,
        path = "/dns-query",
        detour = DnsDetour.PROXY,
    ),
    val direct: DnsServerConfig = DnsServerConfig(
        protocol = DnsProtocol.UDP,
        host = "223.5.5.5",
        port = 53,
        path = "",
        detour = DnsDetour.DIRECT,
    ),
    val fakeIp: Boolean = false,
    val cache: Boolean = true,
    val strategy: IpStrategy = IpStrategy.PREFER_IPV4,
    val finalTarget: DnsTarget = DnsTarget.REMOTE,
    val rules: List<DnsRule> = emptyList(),
    /** 解析代理服务器域名时使用的 DNS（direct 或 remote）。 */
    val resolveProxyDomainsVia: DnsTarget = DnsTarget.DIRECT,
)

@Serializable
enum class ThemeMode { SYSTEM, LIGHT, DARK, SCHEDULED }

@Serializable
enum class LogLevel(val wire: String) {
    DEBUG("debug"),
    INFO("info"),
    WARN("warn"),
    ERROR("error"),
}

@Serializable
enum class ServiceMode {
    VPN, PROXY_ONLY, ROOT_TPROXY, ROOT_TUN, ROOT_EBPF, ROOT_TUN2SOCKS, ROOT_BPF2SOCKS, ROOT_REDIRECT;

    val isRoot: Boolean get() = this != VPN && this != PROXY_ONLY
}

/** 路由模式。GLOBAL / DIRECT 下自定义规则不生效，界面必须明确提示。 */
@Serializable
enum class RouteMode { GLOBAL, RULE, DIRECT }

@Serializable
enum class TunStack(val wire: String) {
    SYSTEM("system"),
    GVISOR("gvisor"),
    MIXED("mixed"),
}

@Serializable
enum class Ipv6Mode {
    /** 开：TUN 分配 IPv6 地址并路由全部 IPv6 流量，AAAA 正常解析。 */
    ENABLED,
    /** 关：TUN 不分配 IPv6 地址、不路由 IPv6，AAAA 返回空 NOERROR。 */
    DISABLED,
    /** 自动：按当前网络是否具备全局 IPv6 解析为开/关（由构建配置时固化进当前会话）。 */
    AUTO,
    /** 仅代理（旧兼容）：TUN 分配 IPv6 地址并代理公网 IPv6，但局域网 IPv6 段绕过隧道。 */
    PROXY_ONLY,
}

/** 解析给定网络能力下的有效 IPv6 模式；AUTO 按是否具备全局 IPv6 落到 ENABLED/DISABLED。 */
fun Ipv6Mode.effectiveIpv6(ipv6Available: Boolean): Ipv6Mode = when (this) {
    Ipv6Mode.AUTO -> if (ipv6Available) Ipv6Mode.ENABLED else Ipv6Mode.DISABLED
    else -> this
}

@Serializable
enum class PerAppVpnMode {
    /** 仅勾选的应用进入 VPN（Android addAllowedApplication）。 */
    ALLOWLIST,
    /** 勾选的应用绕过 VPN（Android addDisallowedApplication）。 */
    DENYLIST,
}

enum class GeoDataMode { AUTO, PROXY, DIRECT }

@Serializable
data class AppSettings(
    // 外观与语言
    val themeMode: ThemeMode = ThemeMode.DARK,
    val dynamicColor: Boolean = false,
    val language: String = "system", // system / zh / en
    // 日志
    val logLevel: LogLevel = LogLevel.INFO,
    val logMaxLines: Int = 2000,
    // 连接
    val selectedProfileId: String? = null,
    /** 全局默认内核；节点可用 [ProxyProfile.engineOverride] 覆盖。 */
    val defaultEngine: KernelEngine = KernelEngine.SING_BOX,
    val serviceMode: ServiceMode = ServiceMode.VPN,
    val routeMode: RouteMode = RouteMode.RULE,
    val bypassLan: Boolean = true,
    val bypassCn: Boolean = false,
    val allowBypass: Boolean = false,
    val autoConnectOnBoot: Boolean = false,
    val autoReconnect: Boolean = true,
    // 节点健康检查（1.0.15 #1）：仅单节点模式（非 URL_TEST/CHAIN 组）生效；连续失败自动故障转移。
    val nodeHealthCheckEnabled: Boolean = true,
    /** URL 探活周期（秒）；息屏时由 NodeHealthPolicy 拉长，不在此处改写。 */
    val nodeHealthCheckIntervalSeconds: Int = 60,
    /** 自动故障转移后的冷却期（秒，默认 60，NodeHealthPolicy 夹紧到 10–600）；防 A/B 振荡与通知刷屏。 */
    val nodeHealthCheckCooldownSeconds: Int = 60,
    // TUN / 入站
    val tunStack: TunStack = TunStack.MIXED,
    val tunMtu: Int = 9000,
    val ipv6Mode: Ipv6Mode = Ipv6Mode.ENABLED,
    val sniffEnabled: Boolean = true,
    /** 回环 SOCKS/HTTP 入站默认关闭；旧版本的默认开启须重新确认。 */
    val localMixedEnabled: Boolean = false,
    val localMixedConsentVersion: Int = 1,
    val localMixedMigrationNotice: Boolean = false,
    val localSocksPort: Int = 2080,
    val lanShareEnabled: Boolean = false,
    val lanUsername: String = "",
    val lanPassword: String = "",
    // 按应用 VPN（与路由规则里的按应用出站是两回事）
    val perAppVpnEnabled: Boolean = false,
    val perAppVpnMode: PerAppVpnMode = PerAppVpnMode.DENYLIST,
    val perAppVpnPackages: List<String> = emptyList(),
    // DNS
    val dns: DnsSettings = DnsSettings(),
    // 测速
    val testUrl: String = "https://www.gstatic.com/generate_204",
    val testTimeoutMs: Int = 5000,
    val testConcurrency: Int = 8,
    // GeoIP/GeoSite（Mihomo/Xray 的 geosite.dat/geoip.dat）
    // 保留旧字段，已要求经代理的安装和备份升级后仍然禁止直连。
    val geoDataUpdateViaProxy: Boolean = false,
    val geoDataForceDirect: Boolean = false,
    /** Optional HTTPS origin for GitHub release file transport. Never supplies digests. */
    val geoDataMirror: String = "",
    // 订阅
    val subscriptionAutoUpdate: Boolean = true,
    val subscriptionIntervalHours: Int = 24,
    /** 订阅更新默认是否经当前代理本地入口（单个订阅可用 [Subscription.updateViaProxy] 覆盖）。 */
    val subscriptionUpdateViaProxy: Boolean = false,
    // WebDAV
    val webDavUrl: String = "",
    val webDavUsername: String = "",
    val webDavPassword: String = "",
    val webDavPath: String = "/YUY-Box/backup.json",
    // 安全
    val appLockEnabled: Boolean = false,
    val appLockPinHash: String = "",
    val appLockPinSalt: String = "",
    val secureScreen: Boolean = false,
    // 其他
    val notificationEnabled: Boolean = true,
    val updateCheckEnabled: Boolean = true,
) {
    // 旧版总是写入默认 false，不能把它解释为用户要求绕过系统 VPN。
    val geoDataMode: GeoDataMode get() = when {
        geoDataUpdateViaProxy -> GeoDataMode.PROXY
        geoDataForceDirect -> GeoDataMode.DIRECT
        else -> GeoDataMode.AUTO
    }

    fun withGeoDataMode(mode: GeoDataMode) = copy(
        geoDataUpdateViaProxy = mode == GeoDataMode.PROXY,
        geoDataForceDirect = mode == GeoDataMode.DIRECT,
    )
}
