package com.yuybox.core.model

enum class RuleSetKind(val wire: String) {
    GEOSITE("geosite"),
    GEOIP("geoip"),
}

data class RuleSetDefinition(
    val tag: String,
    val kind: RuleSetKind,
    val name: String,
    val fileName: String,
    val url: String,
)

/**
 * 规则集定义。应用会先把 .srs 下载到本地并原子替换，配置只引用本地缓存；
 * 下载失败时保留旧文件，因此不会中断已有连接。
 */
object RuleSets {
    private const val GEOSITE_BASE = "https://raw.githubusercontent.com/SagerNet/sing-geosite/rule-set/"
    private const val GEOIP_BASE = "https://raw.githubusercontent.com/SagerNet/sing-geoip/rule-set/"

    private val namePattern = Regex("""^[A-Za-z0-9!@._-]{1,64}$""")

    fun isValidName(name: String): Boolean =
        name.isNotBlank() && !name.contains("..") && namePattern.matches(name)

    fun definition(kind: RuleSetKind, name: String): RuleSetDefinition? {
        if (!isValidName(name)) return null
        val prefix = kind.wire
        val canonical = if (kind == RuleSetKind.GEOSITE && name.equals("gfw", ignoreCase = true)) "gfw" else name
        val fileName = "$prefix-$canonical.srs"
        val url = when {
            // The SagerNet tree has no geosite-gfw.srs. An explicit tag must never turn into
            // the broader geolocation-!cn rule. Cache and validation stay the same.
            kind == RuleSetKind.GEOSITE && canonical == "gfw" ->
                "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/sing/geo/geosite/gfw.srs"
            kind == RuleSetKind.GEOSITE -> GEOSITE_BASE + fileName
            else -> GEOIP_BASE + fileName
        }
        return RuleSetDefinition(tag = "$prefix-$canonical", kind = kind, name = canonical, fileName = fileName, url = url)
    }

    /** A DAT attribute filters the base GeoSite record. Each SRS tag still has its own file. */
    fun isGfwTag(tag: String): Boolean = tag.substringBefore('@').equals("geosite-gfw", ignoreCase = true)

    /** Include restored and manually entered route and DNS references in GeoSite updates. */
    fun requiresGfw(settings: AppSettings, rules: List<RouteRule>): Boolean = requiredTags(settings, rules).any(::isGfwTag)

    private fun MutableSet<String>.collect(type: RuleType, raw: String) {
        val kind = when (type) {
            RuleType.GEOSITE -> RuleSetKind.GEOSITE
            RuleType.GEOIP -> RuleSetKind.GEOIP
            else -> return
        }
        for (name in RuleValues.split(type, raw)) {
            // Invalid names are rejected by preflight and must never become download URLs.
            definition(kind, name)?.let { add(it.tag) }
        }
    }

    /** A single editor draft must not inherit unrelated DNS, bypass or saved route tags. */
    fun requiredTags(rule: RouteRule): Set<String> = buildSet {
        if (rule.enabled) collect(rule.type, rule.value)
    }

    /** Keep prefetch aligned with the individual route and DNS values used by the generator. */
    fun requiredTags(settings: AppSettings, rules: List<RouteRule>): Set<String> = buildSet {
        if (settings.bypassCn) {
            add("geosite-cn")
            add("geoip-cn")
        }
        for (rule in rules) if (rule.enabled) collect(rule.type, rule.value)
        for (rule in settings.dns.rules) {
            if (rule.enabled && rule.type == DnsRuleType.GEOSITE) collect(RuleType.GEOSITE, rule.value)
        }
    }

    /** 界面上常用规则集的快捷选项。 */
    val popularGeosite: List<String> = listOf(
        "cn", "geolocation-!cn", "gfw", "category-ads-all", "apple", "google", "microsoft", "telegram",
        "twitter", "youtube", "netflix", "spotify", "github", "openai",
    )
    val popularGeoip: List<String> = listOf("cn", "private", "us", "jp", "sg", "hk", "tw", "ru")

    /** 绕过局域网的私有地址段。 */
    val privateCidrs: List<String> = listOf(
        "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
        "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.168.0.0/16",
        "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/4", "240.0.0.0/4",
        "::1/128", "fc00::/7", "fe80::/10", "ff00::/8",
    )
}
