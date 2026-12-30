package com.yuybox.app.test

import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.LogLine
import com.yuybox.app.service.ServiceState
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class RouteNodeCheck(val profileId: String, val level: RouteProbeLevel, val reason: String)

/** Explicit self-check only. Check the active endpoint, never an entire subscription or a pasted host. */
internal object RouteNodeChecks {
    private val tcpProtocols = setOf(Protocols.VMESS, Protocols.VLESS, Protocols.TROJAN, Protocols.SHADOWSOCKS,
        Protocols.SOCKS, Protocols.HTTP, Protocols.SSH, Protocols.ANYTLS)

    suspend fun run(
        profiles: List<ProxyProfile>, groups: List<ProxyGroup>, rules: List<RouteRule>, settings: AppSettings,
        expectedConfigHash: String?,
    ): List<RouteNodeCheck> {
        if (settings.routeMode != RouteMode.RULE || ServiceState.status.value != ConnectionStatus.STARTED ||
            ServiceState.routeMode.value != RouteMode.RULE) return emptyList()
        val engine = EngineSelection.resolve(ConfigRequest(profiles, groups, rules, settings.selectedProfileId, settings))
        val generation = ServiceState.appliedGeneration.value
        val tags = ServiceState.profileTags.value
        val groupTags = ServiceState.groupTags.value
        val members = ServiceState.tagProfiles.value
        val live = ServiceState.groups.value
        val selected = groupTags.mapValues { (_, tag) ->
            members[live[tag]?.selectedTag ?: tag]
        }
        fun current() = ServiceState.status.value == ConnectionStatus.STARTED &&
            ServiceState.appliedGeneration.value == generation && ServiceState.routeMode.value == RouteMode.RULE &&
            ServiceState.engine.value == engine && !expectedConfigHash.isNullOrBlank() &&
            ServiceState.appliedConfigHash.value == expectedConfigHash && ServiceState.groups.value == live
        val results = if (!current()) {
            val reason = when {
                expectedConfigHash.isNullOrBlank() -> "无法生成自检配置指纹，未探测节点，请查看自检结果和日志"
                ServiceState.appliedConfigHash.value.isBlank() -> "连接尚未确认生效，未探测节点，请稍后重试"
                else -> "当前配置与运行中的连接不一致，未探测节点，请先重连"
            }
            listOf(RouteNodeCheck("", RouteProbeLevel.WARNING, reason))
        } else {
            check(profiles, groups, rules, settings, tags.keys, selected, ::current) { profile, timeout ->
                TcpTester.testDetailed(profile.server, profile.port, timeout)
            }
        }
        // Index results locally. Never log the server, profile name, credential or user-controlled ID.
        ServiceState.appendLogs(results.mapIndexed { i, result ->
            val level = if (result.level == RouteProbeLevel.PASS) ServiceState.LEVEL_INFO else ServiceState.LEVEL_WARN
            LogLine(System.currentTimeMillis(), level, ServiceState.levelName(level),
                "[route-probe] engine=" + engine.wire + " node=" + (i + 1) + " result=" + result.level + " " + result.reason)
        })
        return results
    }

    internal suspend fun check(
        profiles: List<ProxyProfile>, groups: List<ProxyGroup>, rules: List<RouteRule>, settings: AppSettings,
        liveIds: Set<String>, selectedMembers: Map<String, String?>, current: () -> Boolean,
        dial: suspend (ProxyProfile, Int) -> TcpProbeOutcome,
    ): List<RouteNodeCheck> = coroutineScope {
        val nodes = profiles.associateBy { it.id }
        val collections = groups.associateBy { it.id }
        val groupIds = mutableSetOf<String>()
        val profileIds = mutableSetOf<String>()
        // The default outbound applies even if no user rule matches.
        settings.selectedProfileId?.let { id ->
            val group = collections[nodes[id]?.groupId ?: id]
            if (group != null && group.type != GroupType.FOLDER) groupIds += group.id else profileIds += id
        }
        for (rule in rules) {
            if (!rule.enabled || rule.unreadable) continue
            val ref = rule.outbound.trim()
            if (OutboundRefs.isProfile(ref)) profileIds += OutboundRefs.profileId(ref)
            if (OutboundRefs.isGroup(ref)) groupIds += OutboundRefs.groupId(ref)
        }
        val issues = mutableListOf<RouteNodeCheck>()
        fun warn(id: String, reason: String) = RouteNodeCheck(id, RouteProbeLevel.WARNING, reason)
        for (id in groupIds) {
            val member = selectedMembers[id]
            when {
                collections[id]?.type == GroupType.CHAIN -> issues += warn(id, "链式出站需通过整条链拨测，未直接访问各跳")
                member == null || nodes[member]?.groupId != id -> issues += warn(id, "分组未提供当前成员，未直接访问其他节点")
                else -> profileIds += member
            }
        }
        val slots = Semaphore(settings.testConcurrency.coerceIn(1, 3))
        val timeout = settings.testTimeoutMs.coerceIn(500, 5000)
        val results = profileIds.map { id ->
            async {
                val node = nodes[id]
                when {
                    node == null || !node.enabled -> RouteNodeCheck(id, RouteProbeLevel.FAILED, "引用的节点不存在或已停用")
                    id !in liveIds || !node.usable -> warn(id, "节点没有在当前连接中生效，未发送 TCP 探测")
                    !node.detourProfileId.isNullOrBlank() -> warn(id, "节点依赖前置代理，未绕过前置代理直接探测")
                    node.type !in tcpProtocols || node.field(FieldKeys.NETWORK).lowercase() !in setOf(
                        "", "tcp", "raw", "ws", "grpc", "http", "h2", "httpupgrade",
                    ) -> warn(id, "当前协议或传输不能用 TCP 建连验证，请查看真实拨测")
                    else -> slots.withPermit {
                        if (!current()) return@withPermit warn(id, "连接已变化，取消探测")
                        when (val result = dial(node, timeout)) {
                            is TcpProbeOutcome.Ok -> RouteNodeCheck(id, RouteProbeLevel.PASS, "节点 TCP 可达（" + result.ms + " ms），未验证协议握手")
                            TcpProbeOutcome.ProtectFailed -> warn(id, "VPN 套接字保护失败，已中止节点探测")
                            TcpProbeOutcome.Timeout -> RouteNodeCheck(id, RouteProbeLevel.FAILED, "节点 TCP 连接超时，请检查网络或更换节点")
                            TcpProbeOutcome.Unreachable -> RouteNodeCheck(id, RouteProbeLevel.FAILED, "节点 TCP 不可达，请检查网络或更换节点")
                        }
                    }
                }
            }
        }.awaitAll()
        issues + if (current()) results else results.map { warn(it.profileId, "拨测时连接已变化，检查结果作废") }
    }
}
