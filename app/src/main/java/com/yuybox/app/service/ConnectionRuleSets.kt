package com.yuybox.app.service

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleSets

/** Only prefetch files the selected kernel will use for this connection or reload. */
internal suspend fun ConfigRequest.connectionRuleSets(
    engine: KernelEngine,
    allowDownload: Boolean,
    ensure: suspend (Set<String>) -> Unit,
    cached: () -> Set<String>,
): Set<String> {
    if (engine != KernelEngine.SING_BOX) return emptySet()
    if (allowDownload) {
        val needed = when (settings.routeMode) {
            RouteMode.RULE -> RuleSets.requiredTags(settings, rules)
            // Global still evaluates user DNS rules. Direct ignores both route and DNS rules.
            RouteMode.GLOBAL -> RuleSets.requiredTags(settings.copy(bypassCn = false), emptyList())
            RouteMode.DIRECT -> emptySet()
        }
        if (needed.isNotEmpty()) ensure(needed)
    }
    // Use the verified cache even after a successful download. The validator also checks
    // saved but inactive rules for warnings when running in global or direct mode.
    return cached()
}
