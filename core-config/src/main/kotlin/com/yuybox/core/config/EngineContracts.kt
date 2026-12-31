package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile

/** CHAIN 组合成出站 tag 的统一规则（三内核一致，便于逐跳测速）。 */
object ChainTags {
    private fun sanitize(id: String): String = id.filter { it.isLetterOrDigit() || it == '_' }

    /** 第 [index] 跳（0 起）的出站 tag；末跳 tag 同时作为链组对外 tag。 */
    fun hopTag(groupId: String, index: Int): String = "c_" + sanitize(groupId) + "_" + index

    fun hopTags(groupId: String, hopCount: Int): List<String> =
        (0 until hopCount).map { hopTag(groupId, it) }
}

/** 保留活动选择/测速组的标签。备用组通过校验后才能占用剩余标签，输出顺序仍与输入一致。 */
internal class PoolTagClaims(private val active: Set<String>, tagFor: (String) -> String) {
    private val required = active.mapTo(HashSet(), tagFor)
    private val claimed = HashSet<String>()

    fun claim(id: String, tag: String): Boolean = (id in active || tag !in required) && claimed.add(tag)
}

/** 各内核配置的文本格式与落盘扩展名。 */
enum class ConfigFormat(val wire: String, val extension: String) {
    SING_BOX_JSON("sing-box-json", "json"),
    MIHOMO_YAML("mihomo-yaml", "yaml"),
    XRAY_JSON("xray-json", "json"),
}

/** 与具体内核无关的配置生成结果。成功时 [content] 是可直接交给内核的配置文本。 */
sealed interface EngineConfigResult {
    val engine: KernelEngine

    data class Success(
        override val engine: KernelEngine,
        val format: ConfigFormat,
        val content: String,
        val warnings: List<ConfigMessage>,
        val profileTags: Map<String, String>,
        val groupTags: Map<String, String>,
        val finalTag: String,
        val ruleSetFiles: List<RuleSetFile>,
        /** CHAIN 组 id → 各跳在配置中的出站 tag（首跳…末跳），用于逐跳测速与连接详情。 */
        val chainHopTags: Map<String, List<String>> = emptyMap(),
        /** CHAIN 组 id → 各跳节点 profileId（节点跳）。 */
        val chainHopProfiles: Map<String, List<String>> = emptyMap(),
    ) : EngineConfigResult

    data class Failure(
        override val engine: KernelEngine,
        val errors: List<ConfigMessage>,
    ) : EngineConfigResult
}

/**
 * 每个内核一个生成器实现。实现必须先跑 [EngineCapabilities.validate] 做生成前矩阵校验，
 * 任何不支持的协议/传输/规则/链式/DNS/分应用组合都必须返回 [EngineConfigResult.Failure]，
 * 不允许静默丢弃节点、改语义或回退直连。
 */
interface EngineConfigGenerator {
    val engine: KernelEngine
    val format: ConfigFormat
    fun generate(request: ConfigRequest): EngineConfigResult
}

/**
 * 一次会话使用哪个内核：
 * - 选中节点有 [ProxyProfile.engineOverride] 时用覆盖值；
 * - 选中项是 CHAIN 组 id 时取末跳节点的覆盖值；
 * - 否则用 [AppSettings.defaultEngine]。
 */
object EngineSelection {
    fun forProfile(profile: ProxyProfile?, settings: AppSettings): KernelEngine =
        profile?.engineOverride ?: settings.defaultEngine

    fun resolve(request: ConfigRequest): KernelEngine {
        val settings = request.settings
        val selectedId = request.selectedProfileId?.trim().orEmpty()
        if (selectedId.isEmpty()) return settings.defaultEngine
        // 与校验器和三核生成器一致，同名的休眠分组不能决定当前节点的内核。
        request.profiles.firstOrNull { it.id == selectedId }?.let { return forProfile(it, settings) }
        val chain = request.groups.firstOrNull { it.id == selectedId && it.type == GroupType.CHAIN }
        if (chain != null) {
            val last = chain.members.lastOrNull()?.let { id -> resolveLastHop(id, request.profiles, request.groups) }
            return last?.engineOverride ?: settings.defaultEngine
        }
        val selectedGroup = request.groups.firstOrNull {
            it.id == selectedId && (it.type == GroupType.SELECTOR || it.type == GroupType.URL_TEST)
        }
        if (selectedGroup != null) {
            // 直接选中 selector/urltest 组：按组默认成员（defaultMemberId）的内核覆盖选择内核。
            val defaultMember = selectedGroup.defaultMemberId?.trim()?.takeIf { it.isNotEmpty() }
            val member = defaultMember?.let { id -> request.profiles.firstOrNull { it.id == id } }
            return member?.engineOverride ?: settings.defaultEngine
        }
        return settings.defaultEngine
    }

    private fun normalizeRef(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.startsWith("group:") -> OutboundRefs.groupId(trimmed)
            trimmed.startsWith("profile:") -> OutboundRefs.profileId(trimmed)
            else -> trimmed
        }
    }

    private fun resolveLastHop(id: String, profiles: List<ProxyProfile>, groups: List<ProxyGroup>): ProxyProfile? {
        var current: String? = normalizeRef(id)
        val seen = HashSet<String>()
        while (current != null) {
            val cur = current
            if (!seen.add(cur)) return null
            profiles.firstOrNull { it.id == cur }?.let { return it }
            val group = groups.firstOrNull { it.id == cur } ?: return null
            when (group.type) {
                GroupType.CHAIN -> {
                    // 链末跳可能是 `profile:` / `group:` 前缀或裸 id，统一归一化后继续解析。
                    current = normalizeRef(group.members.lastOrNull())
                }
                GroupType.SELECTOR, GroupType.URL_TEST -> {
                    val memberId = normalizeRef(group.defaultMemberId) ?: normalizeRef(group.members.firstOrNull())
                    return memberId?.let { mid -> profiles.firstOrNull { it.id == mid } }
                }
                GroupType.FOLDER -> return null
            }
        }
        return null
    }
}

/**
 * 配置生成统一入口：按 [EngineSelection.resolve] 选择内核并路由到对应生成器。
 * 旧调用方仍可直接用 [ConfigGenerator]（sing-box）保持零回归。
 */
object EngineConfigs {
    fun generator(engine: KernelEngine): EngineConfigGenerator = when (engine) {
        KernelEngine.SING_BOX -> SingBoxConfigGenerator
        KernelEngine.MIHOMO -> MihomoConfigGenerator
        KernelEngine.XRAY -> XrayConfigGenerator
    }

    fun generate(request: ConfigRequest, engine: KernelEngine = EngineSelection.resolve(request)): EngineConfigResult =
        generator(engine).generate(request)

    fun validate(request: ConfigRequest, engine: KernelEngine = EngineSelection.resolve(request)): List<ConfigMessage> =
        when (val result = generate(request, engine)) {
            is EngineConfigResult.Failure -> result.errors
            is EngineConfigResult.Success -> result.warnings.filter { it.code.startsWith("ERROR_") }
        }
}

/** sing-box 生成器适配：复用现有 [ConfigGenerator]，输出 JSON。 */
object SingBoxConfigGenerator : EngineConfigGenerator {
    override val engine: KernelEngine = KernelEngine.SING_BOX
    override val format: ConfigFormat = ConfigFormat.SING_BOX_JSON

    override fun generate(request: ConfigRequest): EngineConfigResult = when (val result = ConfigGenerator.generate(request)) {
        is ConfigResult.Success -> EngineConfigResult.Success(
            engine = engine,
            format = format,
            content = result.json,
            warnings = result.warnings,
            profileTags = result.profileTags,
            groupTags = result.groupTags,
            finalTag = result.finalTag,
            ruleSetFiles = result.ruleSetFiles,
            chainHopTags = result.chainHopTags,
            chainHopProfiles = result.chainHopProfiles,
        )
        is ConfigResult.Failure -> EngineConfigResult.Failure(engine, result.errors)
    }
}
