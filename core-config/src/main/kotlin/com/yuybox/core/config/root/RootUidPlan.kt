package com.yuybox.core.config.root

import com.yuybox.core.model.*

/** Snapshot current-user package bindings before generating either routes or the firewall plan. */
data class RootUidPlan(
    val appUid: Int,
    val allowlist: Boolean,
    val scopeUids: Set<Int>,
    val channelUids: List<Int>,
    val packageUids: Map<String, Int>,
) {
    val tags: List<String> get() = listOf(RootPolicy.DEFAULT_TAG) + channelUids.map(RootPolicy::tag)
    val ports: List<Int> get() = (RootPolicy.FIRST_PORT..RootPolicy.FIRST_PORT + channelUids.size).toList()
    fun captures(uid: Int): Boolean = uid !in RootPolicy.BYPASS_UIDS && uid != appUid &&
        if (allowlist) uid in scopeUids else uid !in scopeUids

    companion object {
        fun resolve(
            settings: AppSettings, rules: List<RouteRule>, appUid: Int,
            uidForPackage: (String) -> Int?, packagesForUid: (Int) -> List<String>,
        ): RootUidPlan {
            val bindings = linkedMapOf<String, Int>()
            fun resolvePackage(pkg: String): Int {
                val uid = uidForPackage(pkg)?.takeIf { it > 0 }
                    ?: throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED)
                if (packagesForUid(uid).singleOrNull() != pkg) throw RootFailure(RootError.ROOT_PACKAGE_AMBIGUOUS)
                bindings[pkg] = uid
                return uid
            }
            val allow = settings.perAppVpnEnabled && settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST
            val scope = if (settings.perAppVpnEnabled) settings.perAppVpnPackages.map { resolvePackage(it.trim()) }.toSet() else emptySet()
            if (allow && scope.isEmpty()) throw RootFailure(RootError.ROOT_EMPTY_ALLOWLIST)
            if (allow && scope.any { it in RootPolicy.BYPASS_UIDS || it == appUid }) throw RootFailure(RootError.ROOT_UID_EXCLUDED)
            val channels = linkedSetOf<Int>()
            val plan = RootUidPlan(appUid, allow, scope, emptyList(), bindings)
            if (settings.serviceMode.isRoot && !RootPolicy.preservesUid(settings.serviceMode)) {
                RootAppRules.specialize(settings, rules, plan, ::resolvePackage)
                return plan.copy(packageUids = bindings.toMap())
            }
            if (settings.routeMode == RouteMode.RULE) for (rule in rules.filter { it.enabled }) {
                if (rule.type != RuleType.PACKAGE && rule.type != RuleType.UID) continue
                for (token in RuleValues.split(rule.type, rule.value)) {
                    val uid = if (rule.type == RuleType.PACKAGE) resolvePackage(token) else
                        token.toIntOrNull()?.takeIf { it > 0 } ?: throw RootFailure(RootError.ROOT_PACKAGE_UNRESOLVED)
                    if (!plan.captures(uid) && !rule.invert) throw RootFailure(RootError.ROOT_UID_EXCLUDED)
                    channels += uid
                }
            }
            if (channels.size > RootPolicy.MAX_UIDS) throw RootFailure(RootError.ROOT_TOO_MANY_UIDS)
            return plan.copy(channelUids = channels.sorted(), packageUids = bindings.toMap())
        }
    }
}
