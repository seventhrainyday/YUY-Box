package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.effectiveIpv6
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule

data class ConfigPlatform(
    val isAndroid: Boolean = true,
    val tunAvailable: Boolean = true,
    /** 当前网络是否具备全局 IPv6（供 Ipv6Mode.AUTO 解析）。 */
    val ipv6Available: Boolean = true,
    /** 当前非 VPN 底层网络提供的 DNS；生成器只采纳私网地址用于 LAN 名称，绝不猜路由器地址。 */
    val lanDnsServers: List<String> = emptyList(),
    /** Android Mihomo 必须具备真实 socket owner 查询桥接才可启用进程规则；当前宿主未接通。 */
    val androidProcessLookupAvailable: Boolean = false,
)

data class ConfigRequest(
    val profiles: List<ProxyProfile>,
    val groups: List<ProxyGroup>,
    val rules: List<RouteRule>,
    val selectedProfileId: String? = null,
    val settings: AppSettings = AppSettings(),
    /** 本地规则集缓存目录；配置引用其中的 `<tag>.srs`。 */
    val ruleSetDir: String = "/data/user/0/com.yuybox.app/files/rulesets",
    /** 已成功缓存的规则集 tag（例如 geosite-cn / geoip-cn）。未在集合中的规则集不会写入配置。 */
    val availableRuleSets: Set<String> = emptySet(),
    val workingDir: String = "/data/user/0/com.yuybox.app/files",
    val platform: ConfigPlatform = ConfigPlatform(),
    /**
     * 包名 → Android uid 映射（仅 Android 宿主能提供；纯 JVM 测试可注入）。
     * Mihomo 生成器优先把 PACKAGE 规则翻译成 UID（避免子进程名 `包名:xxx` 漏命中），
     * 找不到映射时退回 PROCESS-NAME 并产生显式 warning（近似语义，不静默）。
     */
    val packageUidMap: Map<String, Int> = emptyMap(),
    /**
     * 离线 geodata（geosite.dat / geoip.dat）是否可用。
     * Mihomo/Xray 的 GEOSITE/GEOIP 规则依赖它们；缺失时校验层必须报 GEODATA_MISSING（不能等内核启动才失败）。
     * 默认 true 保持既有调用方/单测兼容；生产路径由 GeoDataProvisioner 状态传入。
     */
    val geoDataAvailable: Boolean = true,
)

/** 可读的配置错误/警告。path 采用 `profiles[2].fields.uuid` 这类定位格式，绝不包含凭据原值。 */
data class ConfigMessage(
    val code: String,
    val path: String,
    val message: String,
    val hint: String = "",
)

data class RuleSetFile(
    val tag: String,
    val fileName: String,
    val url: String,
)

sealed interface ConfigResult {
    data class Success(
        val json: String,
        val warnings: List<ConfigMessage>,
        val profileTags: Map<String, String>,
        val groupTags: Map<String, String>,
        val finalTag: String,
        val ruleSetFiles: List<RuleSetFile>,
        /** CHAIN 组 id → 各跳在配置中的出站 tag（首跳…末跳），用于 UI 逐跳测速与延迟展示。 */
        val chainHopTags: Map<String, List<String>> = emptyMap(),
        /** CHAIN 组 id → 各跳节点 profileId（节点跳），用于把链式每一跳流量归到各自节点。 */
        val chainHopProfiles: Map<String, List<String>> = emptyMap(),
    ) : ConfigResult

    data class Failure(val errors: List<ConfigMessage>) : ConfigResult
}

/** 生成配置前把 AUTO 解析成 ENABLED/DISABLED（配置内容必须与运行时 TUN 一致）。 */
fun AppSettings.resolvedIpv6(ipv6Available: Boolean): AppSettings =
    if (ipv6Mode == Ipv6Mode.AUTO) copy(ipv6Mode = ipv6Mode.effectiveIpv6(ipv6Available)) else this
