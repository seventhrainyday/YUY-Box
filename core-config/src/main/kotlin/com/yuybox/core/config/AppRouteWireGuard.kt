package com.yuybox.core.config

import com.yuybox.core.model.GroupDefaults
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType

/** WireGuard transports IP packets. Only the final hop sees the app's target. */
internal class AppRouteWireGuard(
    request: ConfigRequest,
    private val engine: KernelEngine,
    private val usable: (String) -> Boolean,
    private val generatedProxy: String? = null,
) {
    private val selected = request.selectedProfileId?.trim()
    private val active = request.platform.isAndroid && request.settings.routeMode == RouteMode.RULE
    private val profiles by lazy { request.profiles.associateBy { it.id } }
    private val groups by lazy { request.groups.associateBy { it.id } }
    private val exits = mutableMapOf<String, Boolean>()

    fun warning(rule: RouteRule, path: String): ConfigMessage? {
        if (!active || (rule.type != RuleType.PACKAGE && rule.type != RuleType.UID)) return null
        val ref = rule.outbound.trim()
        if (!exits.getOrPut(ref) { usesWireGuard(ref) }) return null
        return ConfigMessage(
            "APP_ROUTE_WIREGUARD_IP", "$path.outbound",
            "按应用规则选用 WireGuard 出口时，若已有真实目标 IP，出口会沿用该 IP，无法按嗅探到的域名重新解析。部分网站可能无法加载。",
            "如需由出口解析域名，请改用支持域名的节点，例如 SOCKS5。",
        )
    }

    private fun proxyRef(): String? {
        generatedProxy?.let { return it }
        val id = selected ?: return null
        val profile = profiles[id] ?: return OutboundRefs.group(id)
        val group = groups[profile.groupId]
        return if (group != null && (group.type == GroupType.SELECTOR || group.type == GroupType.URL_TEST)) {
            OutboundRefs.group(group.id)
        } else OutboundRefs.profile(profile.id)
    }

    private fun usesWireGuard(raw: String): Boolean {
        val ref = if (raw == OutboundRefs.PROXY) proxyRef() ?: return false else raw
        if (OutboundRefs.isProfile(ref)) return profiles[OutboundRefs.profileId(ref)]?.isWireGuardExit() == true
        if (!OutboundRefs.isGroup(ref)) return false
        val group = groups[OutboundRefs.groupId(ref)] ?: return false
        return when (group.type) {
            GroupType.FOLDER -> false
            GroupType.SELECTOR, GroupType.URL_TEST -> groupCanSelectWireGuard(group)
            GroupType.CHAIN -> {
                // A group hop is only legal at the start of a chain. The exit is always a node.
                val last = group.members.lastOrNull()?.trim() ?: return false
                !OutboundRefs.isGroup(last) && profiles[OutboundRefs.profileId(last)]?.isWireGuardExit() == true
            }
        }
    }

    private fun ProxyProfile.isWireGuardExit() = enabled && type.equals(Protocols.WIREGUARD, true) && usable(id)

    private fun groupCanSelectWireGuard(group: ProxyGroup): Boolean {
        val members = profiles.values.asSequence().filter { it.enabled && it.groupId == group.id }
        if (engine != KernelEngine.XRAY || group.type != GroupType.SELECTOR) {
            return members.any { it.isWireGuardExit() }
        }
        // Xray compiles a selector to one fixed member. Other members cannot take over at runtime.
        val ids = members.filter { usable(it.id) }
            .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
            .map { it.id }.toList()
        val chosen = GroupDefaults.resolveDefaultMemberId(group, ids, selected)
        return profiles[chosen]?.isWireGuardExit() == true
    }
}
