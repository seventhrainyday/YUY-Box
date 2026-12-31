package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.effectiveIpv6
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Short-lived socket identity used only to correlate probe evidence. */
object RouteProbeSource {
    fun newAddress(): String {
        val random = SecureRandom()
        return (1..3).joinToString(".", prefix = "127.") { (random.nextInt(254) + 1).toString() }
    }

    fun valid(address: String): Boolean {
        val parts = address.split('.')
        return parts.size == 4 && parts.first() == "127" && parts.drop(1).all {
            val n = it.toIntOrNull()
            n != null && n in 1..254 && it == n.toString()
        }
    }
}

/** Session-private credentials. Keep the password out of toString, errors and metadata. */
class RouteProbeListener(val port: Int, val password: String) {
    val username = "yuy-probe"

    init {
        require(port in 1..65535)
        require(password.length == 64 && password.all { it in '0'..'9' || it in 'a'..'f' })
    }

    // Xray authenticates the CONNECT user before routing. Give forced node health checks
    // their own identity, deterministic across encrypted session restores and re-generation.
    val healthPassword by lazy {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(), "HmacSHA256"))
        mac.doFinal(HEALTH_USER.toByteArray()).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    companion object {
        const val TAG = "route-probe"
        const val HEALTH_USER = "yuy-health"

        fun needed(mode: RouteMode, engine: KernelEngine) =
            mode == RouteMode.RULE || (mode == RouteMode.GLOBAL && engine == KernelEngine.XRAY)
    }
}

data class ConfigPlatform(
    val isAndroid: Boolean = true,
    val tunAvailable: Boolean = true,
    /** 当前网络是否具备全局 IPv6（供 Ipv6Mode.AUTO 解析）。 */
    val ipv6Available: Boolean = true,
    /** 当前非 VPN 底层网络提供的 DNS；生成器只采纳私网地址用于 LAN 名称，绝不猜路由器地址。 */
    val lanDnsServers: List<String> = emptyList(),
    /** 宿主必须明确提供 Android TUN 连接归属查询能力。 */
    val androidProcessLookupAvailable: Boolean = false,
    /** 被本次 VPN 分应用策略或引擎自身排除策略挡在 TUN 外的目标 UID。 */
    val excludedAppUids: Set<Int> = emptySet(),
    /** Authenticated loopback HTTP listener for rule diagnostics and Xray node health. */
    val routeProbe: RouteProbeListener? = null,
)

internal fun ConfigRequest.routeProbeListener(
    engine: KernelEngine,
    report: (ConfigMessage) -> Unit,
): RouteProbeListener? {
    val probe = platform.routeProbe ?: return null
    if (!RouteProbeListener.needed(settings.routeMode, engine)) return null
    // Keep the user-facing port free even when its switch is off.
    if (probe.port == settings.localSocksPort) {
        report(ConfigMessage("INVALID_PORT_SETTING", "platform.routeProbe.port", "分流拨测与本地代理的端口冲突，请重新连接"))
        return null
    }
    return probe
}

/** A diagnostic HTTP request should match the same user INBOUND rules as a mixed HTTP request. */
internal fun RouteProbeListener?.userInboundTags(tags: List<String>): List<String> =
    if (this != null && "mixed-in" in tags) tags + RouteProbeListener.TAG else tags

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
     * Android 下只接受当前用户已安装且反查唯一的包名。共享或未知 UID 必须显式处理。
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
