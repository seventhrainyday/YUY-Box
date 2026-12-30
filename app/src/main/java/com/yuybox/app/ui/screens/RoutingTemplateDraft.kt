package com.yuybox.app.ui.screens

import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingPlan
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.TemplatePlacement
import com.yuybox.core.config.TemplatePolicy
import com.yuybox.core.config.planRoutingRules
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule

internal data class TemplateDraft(
    val template: RoutingTemplate? = RoutingTemplate.STANDARD,
    val selection: Set<RoutingCategory> = emptySet(),
    val placement: TemplatePlacement = TemplatePlacement.APPEND,
    val proxy: String = OutboundRefs.PROXY,
    val overrides: Map<RoutingCategory, String> = emptyMap(),
) {
    val categories get() = template?.categories ?: selection
    val tags get() = template?.tags ?: categories.flatMap { it.tags }.toSet()
    val needsTarget get() = template?.policy == TemplatePolicy.MULTI_MODE && proxy == OutboundRefs.PROXY
    val manualOnly get() = template?.policy == TemplatePolicy.MANUAL_ONLY || template?.policy == TemplatePolicy.NO_PROBES
    val supportsOverrides get() = template?.policy != TemplatePolicy.MULTI_MODE &&
        template?.policy != TemplatePolicy.FAILOVER && template != RoutingTemplate.LIGHT &&
        template != RoutingTemplate.GFW && template != RoutingTemplate.HOME

    // An explicit choice survives a Geo refresh. Missing tags block application at preview.
    fun selectAvailable(available: Set<String>) = copy(selection = selection + RoutingCategory.entries.filter {
        !it.sensitive && available.containsAll(it.tags)
    })

    fun toggle(category: RoutingCategory) = copy(
        selection = if (category in selection) selection - category else selection + category,
        overrides = overrides - category,
    )

    fun clear() = copy(selection = emptySet(), overrides = emptyMap())

    fun withTarget(category: RoutingCategory?, ref: String) = when {
        category == null -> copy(proxy = ref)
        ref.isBlank() -> copy(overrides = overrides - category)
        else -> copy(overrides = overrides + (category to ref))
    }

    // Both the summary and the review use this exact plan, including IP and final TCP/UDP rows.
    fun plan(existing: List<RouteRule>, english: Boolean): RoutingPlan? {
        if (tags.isEmpty() || needsTarget) return null
        return planRoutingRules(existing, template, categories, placement, proxy, overrides, english)
    }
}

internal val RoutingCategory.symbol: String get() = when (this) {
    RoutingCategory.ADS -> "🚫"
    RoutingCategory.PRIVATE -> "🏠"
    RoutingCategory.AI -> "🤖"
    RoutingCategory.BILIBILI -> "📺"
    RoutingCategory.YOUTUBE -> "▶️"
    RoutingCategory.TELEGRAM -> "✈️"
    RoutingCategory.GITHUB -> "🐙"
    RoutingCategory.SPOTIFY -> "🎧"
    RoutingCategory.PIXIV -> "🎨"
    RoutingCategory.ABEMA -> "📡"
    RoutingCategory.E_HENTAI -> "🔞"
    RoutingCategory.PROXY_MEDIA -> "🎬"
    RoutingCategory.CLOUD -> "☁️"
    RoutingCategory.APPLE -> "🍎"
    RoutingCategory.MICROSOFT -> "💻"
    RoutingCategory.GOOGLE -> "🔍"
    RoutingCategory.SOCIAL -> "💬"
    RoutingCategory.STREAMING -> "🍿"
    RoutingCategory.GAMES -> "🎮"
    RoutingCategory.EDUCATION -> "🎓"
    RoutingCategory.FINANCE -> "🏦"
    RoutingCategory.PROXY_SERVICES -> "🔐"
    RoutingCategory.CHINA -> "🇨🇳"
    RoutingCategory.NON_CHINA -> "🌍"
}

internal fun RoutingTemplate.description(english: Boolean): String {
    fun text(zh: String, en: String) = if (english) en else zh
    return when (this) {
        RoutingTemplate.STANDARD -> text("国内与内网直连，常用海外服务走代理。", "Keep local and mainland traffic direct and proxy popular global services.")
        RoutingTemplate.ALL -> text("覆盖所有常规分类，敏感分类需手选。", "Include every regular category. Sensitive categories require manual selection.")
        RoutingTemplate.GFW -> text("只代理 GFW 域名，其余 TCP/UDP 直连。", "Proxy GFW domains only and send other TCP/UDP direct.")
        RoutingTemplate.LIGHT -> text("国内与内网直连，其余走当前出站。", "Send local and mainland traffic direct and the rest to the active outbound.")
        RoutingTemplate.TYPICAL -> text("单列苹果、微软、流媒体等常用服务。", "Split Apple, Microsoft and streaming services into separate rules.")
        RoutingTemplate.TYPICAL_ADS -> text("在典型分组前优先拦截广告。", "Block ads before matching the typical groups.")
        RoutingTemplate.HOME -> text("哔哩哔哩和国内服务走回国代理，其余直连。", "Proxy Bilibili and mainland services to China and go direct otherwise.")
        RoutingTemplate.FEW -> text("保留内网、国内、电报、谷歌和非中国分类。", "Keep local, mainland, Telegram, Google and non-China rules.")
        RoutingTemplate.FAILOVER -> text("节点连续探活失败时尝试同内核备用节点。", "Try a same-engine peer after repeated health check failures.")
        RoutingTemplate.MULTI -> text("手选节点或自动测速组，未匹配流量也跟随。", "Use a node or auto-test group for proxy and unmatched TCP/UDP traffic.")
        RoutingTemplate.NO_AUTO -> text("仅用手动节点，保留独立健康检查设置。", "Use manual nodes and keep health checks independent.")
        RoutingTemplate.NO_APPLE -> text("苹果服务跟随其他规则，不单独分流。", "Let other rules handle Apple services.")
        RoutingTemplate.NO_TEST -> text("细分常用服务，不使用自动测速组和健康检查。", "Split common services without auto-test groups or health checks.")
        RoutingTemplate.NO_TEST_APPLE -> text("无需测速和健康检查，不单列苹果服务。", "Skip probes and health checks and omit the Apple split.")
        RoutingTemplate.NO_TEST_APPLE_MICROSOFT -> text("无需测速和健康检查，不单列苹果与微软。", "Skip probes and health checks and omit the Apple and Microsoft splits.")
        RoutingTemplate.NO_MICROSOFT -> text("微软服务跟随其他规则，不单独分流。", "Let other rules handle Microsoft services.")
    }
}
