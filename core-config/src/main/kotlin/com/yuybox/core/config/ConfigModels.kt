package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule

data class ConfigPlatform(
    val isAndroid: Boolean = true,
    val tunAvailable: Boolean = true,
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
    ) : ConfigResult

    data class Failure(val errors: List<ConfigMessage>) : ConfigResult
}
