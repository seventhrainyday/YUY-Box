package com.yuybox.app.ui.state

import com.yuybox.app.service.connectionGeoTags
import com.yuybox.app.test.RouteProbeIssue
import com.yuybox.app.test.RouteProbeLevel
import com.yuybox.app.test.RouteProbeSample
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.RoutingDiagnostics
import com.yuybox.core.config.RoutingMatch
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import java.time.LocalDate
import java.time.temporal.ChronoUnit

internal enum class RouteFix(val label: String) {
    GEO("更新 Geo"), SRS("更新规则集"), RULES("调整规则"), NODES("查看节点"),
    CONNECT("查看连接"), LOGS("查看日志"), APP("重新选择应用"),
}

internal enum class CheckKind(val title: String) {
    DATA("Geo 数据"), APP("应用与 UID"), OUTBOUND("出站配置"), SHADOWED("规则被遮蔽"),
    DUPLICATE("规则重复"), CONFIG("规则配置"), PROBE("HTTP 探针拨测"),
}

internal const val PROBE_SCOPE = "拨测「通过」仅确认私有 HTTP 探针在规则引擎中的路径（模拟 mixed-in）。未验证真实 TUN 流量或应用的 PACKAGE、UID、INBOUND 规则命中情况。"
internal const val PROBE_IP_SCOPE = "仅「出口 IP」项查询并显示该样本的出口 IP；其他分类验证各自的 HTTPS 路径，不额外查询 IP。各项可能走不同出站。"

internal data class RouteCheck(
    val kind: CheckKind,
    val level: RouteProbeLevel,
    val reason: String,
    val fix: RouteFix,
    val number: Int? = null,
    val sample: RouteProbeSample? = null,
    val exitIp: String? = null,
    val expected: RoutingMatch? = null,
    val probeIssue: RouteProbeIssue? = null,
    /** Local display only; node and group names must stay out of logs and exported reports. */
    val actualOutbound: String? = null,
)

/** Resolve only the observed tag. A prediction or current group selection is not per-request evidence. */
internal fun probeOutboundLabel(
    actual: Set<String>, profileNames: Map<String, String>, groupNames: Map<String, String>,
): String {
    val tag = actual.singleOrNull()?.takeUnless { it.isBlank() || '*' in it } ?: return "未确认"
    return when (tag) {
        "direct", "DIRECT", "direct-lan" -> "直连"
        "block", "REJECT", "REJECT-DROP" -> "拦截"
        else -> profileNames[tag]?.takeIf(String::isNotBlank)?.let { "节点 · " + it }
            ?: groupNames[tag]?.takeIf(String::isNotBlank)?.let { "分组 · " + it + "（成员未确认）" }
            ?: "未确认"
    }
}

internal data class RouteSimulation(val input: String, val matches: List<RoutingMatch>, val dnsCount: Int? = null) {
    val agreement = RoutingDiagnostics.agreement(matches)
}

internal data class RouteReport(
    val engine: KernelEngine,
    val checks: List<RouteCheck> = emptyList(),
    val simulations: List<RouteSimulation> = emptyList(),
) {
    val hasProbes get() = checks.any { it.kind == CheckKind.PROBE }

    /** Construct from allowlisted fields only. No user text, endpoint, address, UID, package, tag or log. */
    fun export(): String = buildString {
        appendLine("YUY-Box · 分流规则测试 · " + engine.wire)
        if (hasProbes) appendLine(PROBE_SCOPE)
        for ((i, result) in simulations.withIndex()) {
            val outcome = when (result.agreement) { true -> "一致"; false -> "不同"; null -> "无法判断" }
            appendLine("样本 " + (i + 1) + " · " + outcome)
            for (match in result.matches) {
                val type = match.rule?.type?.name ?: "—"
                val outbound = when (match.outbound) {
                    OutboundRefs.BLOCK -> "拦截"
                    OutboundRefs.DIRECT -> "直连"
                    OutboundRefs.DNS -> "DNS"
                    null -> "未知"
                    else -> "代理"
                }
                appendLine(listOfNotNull(match.engine.wire, match.number?.toString() ?: "—", type,
                    match.category?.takeUnless { it.sensitive }?.label, outbound).joinToString(" · "))
            }
        }
        for (item in checks) {
            val fields = listOfNotNull(item.level.name, item.kind.title, item.number?.let { "#$it" },
                item.sample?.label, item.probeIssue?.label, item.fix.label.takeIf { item.level != RouteProbeLevel.PASS })
            appendLine(fields.joinToString(" · "))
        }
    }
}

/** A self-check covers the selected connection. Manual simulation compares all engines. */
internal class RouteDataRequirements(request: ConfigRequest, selfCheck: Boolean) {
    val engine = EngineSelection.resolve(request)
    val srs = if (!selfCheck || engine == KernelEngine.SING_BOX) request.connectionGeoTags(KernelEngine.SING_BOX) else emptySet()
    val dat = when {
        !selfCheck -> request.connectionGeoTags(KernelEngine.MIHOMO) + request.connectionGeoTags(KernelEngine.XRAY)
        engine == KernelEngine.SING_BOX -> emptySet()
        else -> request.connectionGeoTags(engine)
    }
}

/** The DAT directory indexes GeoSite base codes, while a matching record must carry all attributes. */
internal fun missingDatTags(
    required: Set<String>, available: Set<String>, matched: Set<String>, hasDomains: Boolean, hasIps: Boolean,
): Set<String> = required.filterTo(linkedSetOf()) { tag ->
    val site = tag.startsWith("geosite-")
    val code = if (site) tag.substringBefore('@') else tag
    code !in available || (if (site) hasDomains else hasIps) && tag !in matched
}

internal fun staleGeo(date: String?, today: LocalDate): Boolean? {
    val parsed = date?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return null
    return ChronoUnit.DAYS.between(parsed, today).takeIf { it >= 0 }?.let { it > 7 }
}

internal fun checkRouteData(
    fix: RouteFix, count: Int, missing: Set<String>, stale: Boolean?, matches: Map<String, Map<String, Boolean?>>,
): RouteCheck {
    val srs = fix == RouteFix.SRS
    val label = if (srs) "sing-box SRS" else "Mihomo / Xray DAT"
    val (level, reason) = when {
        missing.isNotEmpty() -> RouteProbeLevel.FAILED to "缺失或损坏的标签 · " + missing.take(8).joinToString()
        stale == true -> RouteProbeLevel.WARNING to if (srs) "本地文件超过 7 天，建议检查更新" else "数据日期距今超过 7 天，建议检查更新"
        matches.values.any { null in it.values } -> RouteProbeLevel.WARNING to "部分条件无法离线核对"
        stale == null -> RouteProbeLevel.WARNING to "标签齐全，数据日期未知"
        else -> RouteProbeLevel.PASS to "已核对所需的 $count 个标签"
    }
    return RouteCheck(CheckKind.DATA, level, "$label · $reason", fix)
}

internal fun checkPackageBindings(rules: List<RouteRule>, current: Map<String, Int>, previous: Map<String, Int>) = buildList {
    val sorted = rules.sortedWith(compareBy({ it.sortOrder }, { it.id }))
    sorted.forEachIndexed { index, rule ->
        if (rule.enabled && rule.type == RuleType.PACKAGE) {
            val names = RuleValues.split(rule.type, rule.value).distinct()
            val missing = names.count { it !in current }
            val changed = names.count { it in current && it in previous && current[it] != previous[it] }
            val unconfirmed = names.count { it !in previous }
            val (level, reason) = when {
                rule.unreadable || names.isEmpty() -> RouteProbeLevel.FAILED to "无法读取应用规则，请检查数据"
                missing > 0 -> RouteProbeLevel.FAILED to "$missing 个应用未安装、不可见或共享 UID，请重新选择"
                changed > 0 -> RouteProbeLevel.FAILED to "$changed 个应用的 UID 与上次连接不同，请核对并重连"
                unconfirmed > 0 -> RouteProbeLevel.WARNING to "当前可识别，但没有上次连接的 UID 可比对"
                else -> RouteProbeLevel.PASS to "应用已安装，UID 与上次连接一致"
            }
            add(RouteCheck(CheckKind.APP, level, reason, RouteFix.APP, index + 1))
        }
    }
}
