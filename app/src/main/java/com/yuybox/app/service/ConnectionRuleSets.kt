package com.yuybox.app.service

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleSets

/** Tags referenced by the generated configuration, excluding saved but inactive rules. */
internal fun ConfigRequest.connectionGeoTags(engine: KernelEngine): Set<String> {
    val tags = when (settings.routeMode) {
        RouteMode.RULE -> RuleSets.requiredTags(settings, rules)
        RouteMode.GLOBAL -> RuleSets.requiredTags(settings.copy(bypassCn = false), emptyList())
        RouteMode.DIRECT -> {
            // Mihomo maps every DNS policy to direct. Xray only emits the direct server's domains.
            val dns = when (engine) {
                KernelEngine.SING_BOX -> return emptySet()
                KernelEngine.MIHOMO -> settings.dns
                KernelEngine.XRAY -> settings.dns.copy(rules = settings.dns.rules.filter { it.target == DnsTarget.DIRECT })
            }
            RuleSets.requiredTags(settings.copy(bypassCn = false, dns = dns), emptyList())
        }
    }
    return if (engine == KernelEngine.SING_BOX) tags else tags.mapTo(linkedSetOf()) { it.lowercase() }
}

/** Only prefetch files the selected kernel will use for this connection or reload. */
internal suspend fun ConfigRequest.connectionRuleSets(
    engine: KernelEngine,
    allowDownload: Boolean,
    ensure: suspend (Set<String>) -> Unit,
    cached: () -> Set<String>,
): Set<String> {
    if (engine != KernelEngine.SING_BOX) return emptySet()
    if (allowDownload) {
        val needed = connectionGeoTags(engine)
        if (needed.isNotEmpty()) ensure(needed)
    }
    // Use the verified cache even after a successful download. The validator also checks
    // saved but inactive rules for warnings when running in global or direct mode.
    return cached()
}
