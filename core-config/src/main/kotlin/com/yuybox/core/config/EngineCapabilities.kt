package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode

/** 功能矩阵支持级别。 */
enum class CapabilityStatus { SUPPORTED, PARTIAL, UNSUPPORTED }

/**
 * 单个能力项在某内核下的支持情况。
 *
 * - [detail] 说明差异、限制或生成器需要做的映射；
 * - [evidence] 记录依据的上游版本/源码路径，便于复核。
 */
data class Capability(val status: CapabilityStatus, val detail: String = "", val evidence: String = "")

/** 矩阵类别，用于文档分组与 UI 展示。 */
enum class CapabilityCategory(val label: String) {
    PROTOCOL("协议"),
    TRANSPORT("传输 / TLS / 特性"),
    RULE("路由规则"),
    FEATURE("能力"),
    DNS("DNS"),
}

/** 一条按内核分列的功能矩阵记录。 */
data class CapabilityEntry(
    val category: CapabilityCategory,
    val key: String,
    val label: String,
    val singBox: Capability,
    val mihomo: Capability,
    val xray: Capability,
) {
    fun forEngine(engine: KernelEngine): Capability = when (engine) {
        KernelEngine.SING_BOX -> singBox
        KernelEngine.MIHOMO -> mihomo
        KernelEngine.XRAY -> xray
    }
}

/**
 * 三内核功能矩阵 + 生成前校验。
 *
 * 依据（2026-12 固定版本，均以上游源码为准）：
 * - sing-box v1.14.12：option 目录、transport/v2ray 目录、docs/schema.json
 * - Mihomo v1.19.36：adapter/outbound 目录、rules/parser.go、docs/config.yaml
 * - Xray-core v26.12.22：infra/conf 目录、proxy 目录、transport/internet 目录
 *
 * 校验约定（与既有生成器解耦）：
 * - **error**：`ConfigMessage.code` 以 [ERROR_CODE_PREFIX] 开头；
 * - **warning**：其余 code（`PROFILE_SKIPPED` / `ENGINE_PARTIAL_FEATURE` 等），不阻断生成。
 *
 * 生成器集成方式：
 * ```kotlin
 * val issues = EngineCapabilities.validate(request, engine)
 * val errors = EngineCapabilities.errorsOf(issues)
 * if (errors.isNotEmpty()) return EngineConfigResult.Failure(engine, errors)
 * // 继续生成配置，并把 warningsOf(issues) 合并进 Success.warnings
 * ```
 * 禁止忽略 [errorsOf] 的结果继续生成。未引用节点的问题会以 `PROFILE_SKIPPED` warning
 * 返回（与现有 sing-box 语义一致），但被选中、链式跳、规则或选中分组引用的节点/规则/分组
 * 一旦不支持必须返回 error，绝不静默丢弃或回退直连。
 */
object EngineCapabilities {
    const val SING_BOX_VERSION = "1.14.12"
    const val MIHOMO_VERSION = "v1.19.36"
    const val XRAY_VERSION = "v26.12.22"

    /** error 级别 code 的统一前缀（`EngineConfigs.validate` 已按该前缀过滤）。 */
    const val ERROR_CODE_PREFIX = "ERROR_"

    /** 规则级「当前内核不支持」error code（校验器与三个生成器共用的单点常量）。 */
    const val CODE_UNSUPPORTED_RULE = ERROR_CODE_PREFIX + "UNSUPPORTED_RULE"
    const val CODE_UNSUPPORTED_GROUP = ERROR_CODE_PREFIX + "UNSUPPORTED_GROUP"

    /** 未引用节点被跳过时的 warning code（沿用 sing-box 生成器语义）。 */
    const val CODE_PROFILE_SKIPPED = "PROFILE_SKIPPED"

    /** 已知但当前内核只能部分支持时的 warning code。 */
    const val CODE_PARTIAL_FEATURE = "ENGINE_PARTIAL_FEATURE"

    /** 1.0.16 #4：lanShare 开启但 localMixed 关闭（没有任何本地监听）时的三核统一 warning code。 */
    const val CODE_LAN_SHARE_NO_INBOUND = "LAN_SHARE_NO_INBOUND"

    /** 三核统一文案：校验器与三个生成器共用同一份，避免各写一套/有的静默成功。 */
    const val LAN_SHARE_NO_INBOUND_MESSAGE =
        "lanShare 开启但本地入站未启用，无本地监听（局域网设备无法连接本地代理）"
    const val LAN_SHARE_NO_INBOUND_HINT =
        "在设置里开启本地入站（localMixed），或关闭局域网共享（lanShare）"

    /**
     * lanShare 开启但 localMixed 关闭时返回统一 warning（不阻断）；其余情况返回 null。
     * 该校验器/生成器共用的单点实现保证 sing-box / Mihomo / Xray 三核口径一致。
     */
    fun lanShareNoInboundWarning(settings: AppSettings): ConfigMessage? =
        if (settings.lanShareEnabled && !settings.localMixedEnabled) {
            ConfigMessage(
                CODE_LAN_SHARE_NO_INBOUND,
                "settings.lanShareEnabled",
                LAN_SHARE_NO_INBOUND_MESSAGE,
                LAN_SHARE_NO_INBOUND_HINT,
            )
        } else {
            null
        }

    internal fun unauthenticatedMixedWarning(settings: AppSettings): ConfigMessage? =
        if (settings.localMixedEnabled && !settings.lanShareEnabled) {
            ConfigMessage(
                "LOCAL_MIXED_OPEN",
                "settings.localMixedEnabled",
                "本地 SOCKS/HTTP 入站在 127.0.0.1:${settings.localSocksPort} 开启且未经身份验证；本机其他应用可使用此代理，不受 VPN 分应用名单限制",
                "不需要本地代理或经代理更新订阅时，关闭「本地入站」",
            )
        } else null

    internal fun missingProxyOnlyInboundError(settings: AppSettings): ConfigMessage? =
        if (settings.serviceMode == ServiceMode.PROXY_ONLY && !settings.localMixedEnabled) {
            ConfigMessage(
                errorCode("NO_INBOUND"),
                "settings",
                "仅代理模式必须启用本地 SOCKS/HTTP 入站，否则没有任何流量入口",
                "开启本地入站或改用 VPN 模式",
            )
        } else null

    /** Root listeners and routing must be installed together by the privileged compiler. */
    internal fun rootCompilerRequiredError(settings: AppSettings): ConfigMessage? =
        if (settings.serviceMode.isRoot) {
            ConfigMessage(
                errorCode("ROOT_COMPILER_REQUIRED"),
                "settings.serviceMode",
                "root 运行模式必须通过 root 配置编译器生成，普通配置入口无法安装截流入站",
                "使用 root 启动入口，或切换到 VPN / 仅代理模式",
            )
        } else null

    /** 全部矩阵项（供文档/UI 展示）。 */
    val entries: List<CapabilityEntry> get() = EngineMatrix.entries

    /** 矩阵中登记的可导入协议类型（与 [com.yuybox.core.model.Protocols.profileTypes] 对齐，另含 tsubasa）。 */
    val protocolTypes: List<String> get() = EngineMatrix.protocolTypes

    /** 该 ConfigMessage 是否为阻断性错误。 */
    fun isError(message: ConfigMessage): Boolean = message.code.startsWith(ERROR_CODE_PREFIX)

    /** 统一错误码前缀：生成器/校验器的 error 一律带 `ERROR_`，已带前缀的原样返回（避免重复拼接）。 */
    fun errorCode(code: String): String =
        if (code.startsWith(ERROR_CODE_PREFIX)) code else ERROR_CODE_PREFIX + code

    fun errorsOf(messages: List<ConfigMessage>): List<ConfigMessage> = messages.filter { isError(it) }

    fun warningsOf(messages: List<ConfigMessage>): List<ConfigMessage> = messages.filterNot { isError(it) }

    /** 按 key 查询能力项，例如 `feature.xhttp`、`protocol.vless`、`rule.geosite`。 */
    fun capability(engine: KernelEngine, key: String): Capability = EngineMatrix.capability(engine, key)

    fun protocol(engine: KernelEngine, type: String): Capability = EngineMatrix.protocolCapability(engine, type)

    fun transport(engine: KernelEngine, type: String, network: String): Capability =
        EngineMatrix.transportCapability(engine, type, network)

    fun rule(engine: KernelEngine, type: RouteRule): Capability = EngineMatrix.ruleCapability(engine, type.type)

    fun ruleType(engine: KernelEngine, type: RuleType): Capability = EngineMatrix.ruleCapability(engine, type)

    fun ruleInvert(engine: KernelEngine): Capability = capability(engine, "rule.invert")

    /** 规则出站 dns（sing-box hijack-dns）能力；Mihomo/Xray 均不支持，必须报错拦截。 */
    fun ruleOutboundDns(engine: KernelEngine): Capability = capability(engine, "rule.outbound_dns")

    /**
     * 规则直接引用选择组（SELECTOR）的能力：Xray 无动态 selector，规则不能引用（error）；
     * 其余内核沿用矩阵 selector 组能力。校验器与生成器共用该单点判定。
     */
    fun ruleSelectorGroupRef(engine: KernelEngine): Capability = when (engine) {
        KernelEngine.XRAY -> Capability(
            CapabilityStatus.UNSUPPORTED,
            "Xray 没有 selector 组，规则不能引用选择器分组（只能引用当前选中节点或链式组）",
            "",
        )
        else -> capability(engine, "feature.selector_group")
    }

    fun ruleSetSrs(engine: KernelEngine): Capability = capability(engine, "rule_set.srs")

    fun dns(engine: KernelEngine, settings: DnsSettings): Capability = EngineMatrix.dnsCapability(engine, settings)

    fun dnsProtocol(engine: KernelEngine, protocol: DnsProtocol): Capability =
        EngineMatrix.dnsProtocolCapability(engine, protocol)

    fun fakeIp(engine: KernelEngine): Capability = capability(engine, "feature.fake_ip")

    fun perApp(engine: KernelEngine): Capability = capability(engine, "feature.per_app_vpn")

    /** 路由规则层面的按应用匹配（区别于 VpnService 层分应用）。 */
    fun perAppRule(engine: KernelEngine, type: RuleType): Capability = when (type) {
        RuleType.PACKAGE -> capability(engine, "feature.per_app_rule_package")
        RuleType.UID -> capability(engine, "feature.per_app_rule_uid")
        else -> capability(engine, "feature.per_app_vpn")
    }

    fun chain(engine: KernelEngine): Capability = capability(engine, "feature.chain")

    fun chainHopGroup(engine: KernelEngine): Capability = capability(engine, "feature.chain_hop_group")

    fun urlTest(engine: KernelEngine): Capability = capability(engine, "feature.urltest_group")

    fun selector(engine: KernelEngine): Capability = capability(engine, "feature.selector_group")

    fun tun(engine: KernelEngine): Capability = capability(engine, "feature.tun")

    fun clashApi(engine: KernelEngine): Capability = capability(engine, "feature.clash_api")

    fun stats(engine: KernelEngine): Capability = capability(engine, "feature.stats")

    /** Xray 原生没有连接列表；UI 必须明示只能提供流量统计。 */
    fun connectionList(engine: KernelEngine): Capability = capability(engine, "feature.connection_list")

    fun vlessEncryption(engine: KernelEngine): Capability = capability(engine, "feature.vless_encryption")

    fun realityMlkem(engine: KernelEngine): Capability = capability(engine, "feature.reality_mlkem")

    fun ech(engine: KernelEngine): Capability = capability(engine, "feature.ech")

    fun certPin(engine: KernelEngine): Capability = capability(engine, "feature.cert_pin")

    fun mux(engine: KernelEngine): Capability = capability(engine, "feature.mux")

    fun udpOverTcp(engine: KernelEngine): Capability = capability(engine, "feature.udp_over_tcp")

    fun hopInterval(engine: KernelEngine): Capability = capability(engine, "feature.hop_interval")

    /** 节点整体能力（协议 + 传输 + 该节点实际使用的字段特性）的最差状态。 */
    fun profile(engine: KernelEngine, profile: ProxyProfile): Capability =
        EngineMatrix.profileCapability(engine, profile)

    fun group(engine: KernelEngine, group: ProxyGroup): Capability =
        EngineMatrix.groupCapability(engine, group)

    /**
     * 生成前校验：按当前内核逐节点（字段级）、逐规则、逐组、DNS、链式、选中项/规则引用检查。
     * 返回 error 与 warning 混合列表，用 [errorsOf]/[warningsOf] 拆分。
     */
    fun validate(request: ConfigRequest, engine: KernelEngine): List<ConfigMessage> =
        EngineValidator(request, engine).run()

    /**
     * 规则编辑器保存前的单规则预检：复用 [EngineValidator] 同一套规则校验逻辑（路径为 `rules[0]`），
     * 只校验这一条规则，不触发选中项/分组/DNS 等全局检查。
     */
    fun rulePreflight(
        engine: KernelEngine,
        rule: RouteRule,
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup>,
        settings: AppSettings,
        availableRuleSets: Set<String> = emptySet(),
        geoDataAvailable: Boolean = true,
        platform: ConfigPlatform = ConfigPlatform(),
        packageUidMap: Map<String, Int> = emptyMap(),
    ): List<ConfigMessage> = EngineValidator(
        ConfigRequest(
            profiles = profiles,
            groups = groups,
            rules = listOf(rule),
            selectedProfileId = settings.selectedProfileId,
            settings = settings.copy(routeMode = RouteMode.RULE),
            availableRuleSets = availableRuleSets,
            geoDataAvailable = geoDataAvailable,
            platform = platform,
            packageUidMap = packageUidMap,
        ),
        engine,
    ).runRulePreflight()

    /** [validate] 的别名，供生成器开头调用。 */
    fun preflight(request: ConfigRequest, engine: KernelEngine): List<ConfigMessage> =
        validate(request, engine)

    /** 三内核分列的功能矩阵 Markdown 表格（供主线同步 FEATURE_MATRIX.md）。 */
    fun matrixMarkdown(): String = EngineMatrix.markdown()

    /** 当前内核列（key → Capability），便于按引擎展示。 */
    fun matrixFor(engine: KernelEngine): List<CapabilityEntry> = entries
}
