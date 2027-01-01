package com.yuybox.core.config.root

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues

/**
 * A TUN or SOCKS bridge loses connection UID, but not every application predicate needs it.
 * Evaluate predicates that are constant over the captured UID set before checking capability.
 * This is an equivalent session-only policy; the user's stored rules stay intact.
 */
internal object RootAppRules {
    fun specialize(
        settings: AppSettings, rules: List<RouteRule>, plan: RootUidPlan,
        uidForPackage: (String) -> Int,
    ): List<RouteRule> {
        if (settings.routeMode != RouteMode.RULE) return emptyList()
        if (RootPolicy.preservesUid(settings.serviceMode)) return rules
        val captured = if (plan.allowlist) plan.scopeUids.filterTo(linkedSetOf(), plan::captures) else emptySet()
        if (plan.allowlist && captured.isEmpty()) throw RootFailure(RootError.ROOT_EMPTY_ALLOWLIST)
        return rules.mapIndexedNotNull { index, rule ->
            if (!rule.enabled || rule.type !in setOf(RuleType.PACKAGE, RuleType.UID)) return@mapIndexedNotNull rule
            val values = RuleValues.split(rule.type, rule.value)
            if (values.isEmpty()) throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED, index, rule.type)
            val matches = values.map { token ->
                if (rule.type == RuleType.PACKAGE) uidForPackage(token) else
                    token.toIntOrNull()?.takeIf { it > 0 }
                        ?: throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED, index, rule.type)
            }.filterTo(linkedSetOf(), plan::captures)
            val predicate = when {
                matches.isEmpty() -> false
                plan.allowlist && matches.containsAll(captured) -> true
                else -> throw RootFailure(RootError.ROOT_APP_RULE_UNSUPPORTED, index, rule.type)
            }
            if (predicate == rule.invert) null else rule.copy(type = RuleType.INBOUND, value = "tun-in", invert = false)
        }
    }
}
