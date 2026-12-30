package com.yuybox.core.config

import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import java.util.UUID

/** Declaration order is first-match order. Keep specific services ahead of umbrella lists. */
enum class RoutingCategory(
    val label: String,
    val english: String,
    val sites: String,
    val destination: String = OutboundRefs.PROXY,
    val sensitive: Boolean = false,
) {
    ADS("广告拦截", "Ad blocking", "category-ads-all", OutboundRefs.BLOCK),
    PRIVATE("私有网络", "Private networks", "private", OutboundRefs.DIRECT),
    AI("AI 服务", "AI services", "category-ai-!cn, category-ai-cn"),
    BILIBILI("哔哩哔哩", "Bilibili", "bilibili", OutboundRefs.DIRECT),
    YOUTUBE("油管视频", "YouTube", "youtube"),
    TELEGRAM("电报消息", "Telegram", "telegram"),
    GITHUB("GitHub", "GitHub", "github"),
    SPOTIFY("Spotify", "Spotify", "spotify"),
    PIXIV("Pixiv", "Pixiv", "pixiv"),
    ABEMA("Abema", "Abema", "abema"),
    E_HENTAI("E-Hentai", "E-Hentai", "ehentai", sensitive = true),
    PROXY_MEDIA("代理媒体", "Media via proxy", "netflix, disney, hbo, hulu, primevideo, dazn"),
    CLOUD("云服务", "Cloud services", "aws, azure, cloudflare, digitalocean"),
    APPLE("苹果服务", "Apple", "apple", OutboundRefs.DIRECT),
    MICROSOFT("微软服务", "Microsoft", "microsoft"),
    GOOGLE("谷歌服务", "Google", "google"),
    SOCIAL("社交媒体", "Social media", "category-social-media-!cn, category-social-media-cn"),
    STREAMING("流媒体", "Streaming", "category-media"),
    GAMES("游戏平台", "Gaming", "category-games"),
    EDUCATION("教育资源", "Education", "category-education-cn, category-scholar-cn, category-scholar-!cn"),
    FINANCE("金融服务", "Finance", "category-finance", OutboundRefs.DIRECT),
    PROXY_SERVICES("代理服务", "Proxy services", "category-proxy-tunnels, category-vpnservices"),
    CHINA("国内服务", "Mainland China", "cn", OutboundRefs.DIRECT),
    NON_CHINA("非中国", "Non-China domains", "geolocation-!cn");

    val tags: Set<String> get() = buildSet {
        RuleValues.split(RuleType.GEOSITE, sites).forEach { add("geosite-$it") }
        if (this@RoutingCategory == CHINA) add("geoip-cn")
    }
}

private val minimal = setOf(RoutingCategory.PRIVATE, RoutingCategory.CHINA)
private val essentials = minimal + setOf(RoutingCategory.TELEGRAM, RoutingCategory.GOOGLE, RoutingCategory.NON_CHINA)
private val typical = essentials + setOf(
    RoutingCategory.AI, RoutingCategory.YOUTUBE, RoutingCategory.GITHUB, RoutingCategory.APPLE,
    RoutingCategory.MICROSOFT, RoutingCategory.STREAMING,
)
private val grouped = typical + setOf(
    RoutingCategory.BILIBILI, RoutingCategory.SOCIAL, RoutingCategory.SPOTIFY, RoutingCategory.GAMES,
    RoutingCategory.PROXY_MEDIA, RoutingCategory.CLOUD,
)

/** Selection constraints are enforced against live outbounds before writing, not inferred from labels. */
enum class TemplatePolicy { NORMAL, FAILOVER, MULTI_MODE, MANUAL_ONLY, NO_PROBES }

enum class RoutingTemplate(
    val label: String,
    val english: String,
    val categories: Set<RoutingCategory>,
    val policy: TemplatePolicy = TemplatePolicy.NORMAL,
) {
    STANDARD("标准（推荐）", "Standard (recommended)", essentials + setOf(RoutingCategory.AI, RoutingCategory.YOUTUBE, RoutingCategory.GITHUB)),
    ALL("全分组", "All groups", RoutingCategory.entries.filterNot { it.sensitive }.toSet()),
    GFW("极简（GFW）", "Minimal (GFW)", emptySet()),
    LIGHT("轻量（国内直连国外代理）", "Light (China direct)", minimal),
    TYPICAL("典型分组", "Typical groups", typical),
    TYPICAL_ADS("典型分组+去广告", "Typical + ad blocking", typical + RoutingCategory.ADS),
    HOME("回国专用", "Proxy to China", minimal + RoutingCategory.BILIBILI),
    FEW("精简少量分组", "Compact groups", essentials),
    FAILOVER("精简故障转移", "Compact failover", minimal + RoutingCategory.NON_CHINA, TemplatePolicy.FAILOVER),
    MULTI("精简多模式（自动/手动）", "Compact (auto/manual)", essentials + RoutingCategory.STREAMING, TemplatePolicy.MULTI_MODE),
    NO_AUTO("无自动测速", "No automatic selection", typical + RoutingCategory.BILIBILI, TemplatePolicy.MANUAL_ONLY),
    NO_APPLE("无苹果分流", "No Apple split", grouped - RoutingCategory.APPLE),
    NO_TEST("无测速", "No probes", grouped, TemplatePolicy.NO_PROBES),
    NO_TEST_APPLE("无测速&苹果", "No probes or Apple", grouped - RoutingCategory.APPLE, TemplatePolicy.NO_PROBES),
    NO_TEST_APPLE_MICROSOFT("无测速&苹果&微软", "No probes, Apple or Microsoft", grouped - setOf(RoutingCategory.APPLE, RoutingCategory.MICROSOFT), TemplatePolicy.NO_PROBES),
    NO_MICROSOFT("无微软分流", "No Microsoft split", grouped - RoutingCategory.MICROSOFT);

    val tags: Set<String> get() = if (this == GFW) setOf("geosite-gfw") else categories.flatMap { it.tags }.toSet()
}

enum class TemplatePlacement { APPEND, AFTER_APPS, REPLACE_NON_APP }

data class RoutingPlan(
    val before: List<RouteRule>,
    val after: List<RouteRule>,
    val added: List<RouteRule>,
    val template: RoutingTemplate?,
    val placement: TemplatePlacement,
) {
    val requiredTags: Set<String> get() = geoTags(added)
    val removedCount: Int get() = before.size + added.size - after.size

    companion object {
        fun geoTags(rules: List<RouteRule>): Set<String> = buildSet {
            for (rule in rules) {
                if (!rule.enabled || rule.type != RuleType.GEOSITE && rule.type != RuleType.GEOIP) continue
                for (name in RuleValues.split(rule.type, rule.value)) add("${rule.type.name.lowercase()}-$name")
            }
        }
    }
}

/** A preview is the exact batch committed by Room, including IDs and order. No hidden settings changes. */
fun planRoutingRules(
    existing: List<RouteRule>,
    template: RoutingTemplate?,
    categories: Set<RoutingCategory> = template?.categories.orEmpty(),
    placement: TemplatePlacement = TemplatePlacement.APPEND,
    proxy: String = OutboundRefs.PROXY,
    overrides: Map<RoutingCategory, String> = emptyMap(),
    english: Boolean = false,
    newId: () -> String = { UUID.randomUUID().toString() },
): RoutingPlan {
    require(template == null || categories == template.categories) { "不能跳过模板中的分类" }
    require(categories.isNotEmpty() || template == RoutingTemplate.GFW) { "请先选择分流分类" }
    require(existing.none { it.unreadable }) { "存在无法解密的规则，请先恢复数据" }
    require(proxy == OutboundRefs.PROXY || OutboundRefs.isProfile(proxy) || OutboundRefs.isGroup(proxy)) { "请选择有效代理出站" }
    require(overrides.keys.all { it in categories }) { "分类不在本次预览中" }
    val before = existing.sortedWith(compareBy({ it.sortOrder }, { it.id }))
    val inserted = mutableListOf<RouteRule>()
    fun add(name: String, type: RuleType, value: String, target: String) {
        inserted += RouteRule(id = newId(), name = name, type = type, value = value, outbound = target)
    }
    if (template == RoutingTemplate.GFW) add("GFW", RuleType.GEOSITE, "gfw", proxy)
    for (category in RoutingCategory.entries.filter { it in categories }) {
        val name = if (english) category.english else category.label
        val target = overrides[category] ?: when {
            template == RoutingTemplate.HOME && category != RoutingCategory.PRIVATE -> proxy
            category.destination == OutboundRefs.PROXY -> proxy
            else -> category.destination
        }
        add(name, RuleType.GEOSITE, category.sites, target)
        when (category) {
            RoutingCategory.CHINA -> add("$name · IP", RuleType.GEOIP, "cn", target)
            // SagerNet has no equivalent geoip-private. Use the same LAN prefixes on all engines,
            // excluding the FakeIP pool even when the user later enables FakeIP.
            RoutingCategory.PRIVATE -> add("$name · IP", RuleType.IP_CIDR,
                LanBypassRules.dnsBypassRanges(ipv6Enabled = true).joinToString(", "), target)
            else -> Unit
        }
    }
    val (apps, others) = before.partition { it.type == RuleType.PACKAGE || it.type == RuleType.UID }
    val ordered = when (placement) {
        TemplatePlacement.APPEND -> before + inserted
        TemplatePlacement.AFTER_APPS -> apps + inserted + others
        TemplatePlacement.REPLACE_NON_APP -> apps + inserted
    }.toMutableList()
    // Native final is the active proxy. Explicit port rules cover TCP/UDP otherwise unmatched by
    // either the template or retained user rules. A direct catch-all is always shown in the preview.
    if (template == RoutingTemplate.HOME || template == RoutingTemplate.GFW || proxy != OutboundRefs.PROXY && template == RoutingTemplate.MULTI) {
        val target = if (template == RoutingTemplate.MULTI) proxy else OutboundRefs.DIRECT
        add(if (english) "Other TCP/UDP" else "其他 TCP/UDP", RuleType.PORT, "1-65535", target)
        ordered += inserted.last()
    }
    val ids = ordered.map { it.id }
    require(ids.none { it.isBlank() } && ids.distinct().size == ids.size) { "规则 ID 重复或为空" }
    val after = ordered.mapIndexed { index, rule -> rule.copy(sortOrder = index) }
    val addedIds = inserted.mapTo(hashSetOf()) { it.id }
    return RoutingPlan(before, after, after.filter { it.id in addedIds }, template, placement)
}
