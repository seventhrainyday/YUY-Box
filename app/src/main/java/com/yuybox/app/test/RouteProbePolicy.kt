package com.yuybox.app.test

import com.yuybox.app.service.ConnectionView
import com.yuybox.core.config.FakeIpRangeGuard
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Fixed HTTPS samples only. Never dial pasted strings, private networks or sensitive categories. */
internal enum class RouteProbeSample(val host: String, val category: RoutingCategory? = null) {
    EXIT("ipwho.is"),
    YOUTUBE("www.youtube.com", RoutingCategory.YOUTUBE),
    TELEGRAM("telegram.org", RoutingCategory.TELEGRAM),
    GOOGLE("www.google.com", RoutingCategory.GOOGLE),
    CHINA("www.baidu.com", RoutingCategory.CHINA),
    GFW("www.wikipedia.org"),
    ADS("doubleclick.net", RoutingCategory.ADS),
    AI("openai.com", RoutingCategory.AI),
    BILIBILI("www.bilibili.com", RoutingCategory.BILIBILI),
    GITHUB("github.com", RoutingCategory.GITHUB),
    SPOTIFY("www.spotify.com", RoutingCategory.SPOTIFY),
    PIXIV("www.pixiv.net", RoutingCategory.PIXIV),
    ABEMA("abema.tv", RoutingCategory.ABEMA),
    PROXY_MEDIA("www.netflix.com", RoutingCategory.PROXY_MEDIA),
    CLOUD("aws.amazon.com", RoutingCategory.CLOUD),
    APPLE("www.apple.com", RoutingCategory.APPLE),
    MICROSOFT("www.microsoft.com", RoutingCategory.MICROSOFT),
    SOCIAL("www.instagram.com", RoutingCategory.SOCIAL),
    STREAMING("www.bbc.com", RoutingCategory.STREAMING),
    GAMES("store.steampowered.com", RoutingCategory.GAMES),
    EDUCATION("www.mit.edu", RoutingCategory.EDUCATION),
    FINANCE("www.paypal.com", RoutingCategory.FINANCE),
    PROXY_SERVICES("ngrok.com", RoutingCategory.PROXY_SERVICES),
    NON_CHINA("stackoverflow.com", RoutingCategory.NON_CHINA);

    val label: String get() = category?.label ?: if (this == EXIT) "出口 IP" else "GFW"
}

internal enum class RouteProbeLevel { PASS, WARNING, FAILED }

/** Only fixed labels may leave the device. A proxy challenge can contain arbitrary server text. */
internal enum class RouteProbeIssue(val label: String, val reason: String) {
    LISTENER("探针监听未确认", "无法确认独立拨测通道属于当前应用，未发送认证信息，请断开后重新连接"),
    LISTENER_TIMEOUT("探针监听确认超时", "独立拨测通道归属确认超时，未发送认证信息，请稍后重试"),
    AUTHENTICATION("探针认证失败", "独立拨测通道认证失败（HTTP 407），未验证目标，请断开后重新连接"),
    TIMEOUT("拨测超时", "拨测超时，无法确认目标连通性或拦截结果，请检查网络后重试"),
}

internal data class RouteProbeExpected(
    val outbound: String,
    val ruleNumber: Int? = null,
    val outboundTag: String? = null,
)

/** [exitIp] and [actualOutbounds] are local screen data. Never stringify or serialize into a report. */
internal class RouteProbeResult(
    val sample: RouteProbeSample,
    val level: RouteProbeLevel,
    val reason: String,
    val exitIp: String? = null,
    val issue: RouteProbeIssue? = null,
    val actualOutbounds: Set<String> = emptySet(),
)

internal object RouteProbePolicy {
    fun exitIp(body: String): String? = runCatching {
        val json = Json.parseToJsonElement(body).jsonObject
        if (json["success"] != JsonPrimitive(true)) return null
        json["ip"]?.jsonPrimitive?.takeIf { it.isString }?.content?.takeIf {
            it.length <= 45 && it.none { c -> c.isWhitespace() || c == '[' || c == ']' } && FakeIpRangeGuard.isIpLiteral(it)
        }
    }.getOrNull()

    private fun blocked(tag: String) = tag == "block" || tag == "REJECT" || tag == "REJECT-DROP"
    private fun direct(tag: String) = tag == "direct" || tag == "DIRECT" || tag == "direct-lan"
    private fun group(tag: String) = tag.startsWith("g_")

    fun observedLabel(tags: Set<String>): String = when {
        tags.isEmpty() -> "未确认"
        tags.any(::blocked) -> "拦截"
        tags.any(::direct) -> "直连"
        tags.any(::group) -> "分组"
        tags.any { it.startsWith("p_") || it.startsWith("c_") } -> "节点"
        else -> "未知出站"
    }

    fun expectedLabel(expected: RouteProbeExpected?): String = when (val ref = expected?.outbound) {
        null -> "未确认"
        OutboundRefs.BLOCK -> "拦截"
        OutboundRefs.DIRECT -> "直连"
        OutboundRefs.PROXY -> "默认代理"
        else -> if (OutboundRefs.isGroup(ref)) "分组" else if (OutboundRefs.isProfile(ref)) "节点" else "其他"
    }

    fun evaluate(
        sample: RouteProbeSample,
        expected: RouteProbeExpected?,
        liveTag: String?,
        actual: Set<String>,
        http: Int?,
        ip: String?,
    ): RouteProbeResult {
        val prefix = expected?.ruleNumber?.let { "预期第 $it 条 · " }.orEmpty() +
            "预期 " + expectedLabel(expected) + " · 实测 " + observedLabel(actual) + " · "
        fun result(level: RouteProbeLevel, reason: String) = RouteProbeResult(
            sample, level, prefix + reason, ip.takeIf { sample == RouteProbeSample.EXIT },
            actualOutbounds = actual.toSet(),
        )
        val connected = http != null
        val expectBlock = expected?.outbound == OutboundRefs.BLOCK
        if (expectBlock && connected) return result(RouteProbeLevel.FAILED, "应拦截但收到了 HTTPS 应答，请检查顺序")
        if (!connected && !expectBlock && actual.none(::blocked)) {
            return result(RouteProbeLevel.FAILED, "HTTPS 不可达，请检查网络、节点和目标服务")
        }
        if (expected == null || liveTag.isNullOrBlank() || expected.outboundTag != liveTag) {
            return result(RouteProbeLevel.WARNING, "当前规则或生效出站无法确认，请核对配置并重连")
        }
        if (actual.isEmpty() || actual.any { '*' in it }) {
            return result(RouteProbeLevel.WARNING, if (connected) "HTTPS 可达，缺少该连接的出站证据" else "未连通，不能确认是否被规则拦截，可开启调试日志后重试")
        }
        if (expectBlock && actual == setOf(liveTag) && blocked(liveTag)) return result(RouteProbeLevel.PASS, "内核确认已拦截")
        if (liveTag !in actual || actual.size != 1) {
            if (group(liveTag) && actual.none(::group) && actual.none(::blocked) && actual.none(::direct)) {
                return result(RouteProbeLevel.WARNING, "仅观测到成员，无法确认所属分组")
            }
            return result(RouteProbeLevel.FAILED, "实际出站与预期不符，请核对顺序和出站")
        }
        if (!connected) return result(RouteProbeLevel.FAILED, "未收到 HTTPS 应答")
        if (sample == RouteProbeSample.EXIT && ip == null) return result(RouteProbeLevel.WARNING, "未取得有效出口 IP")
        if (http !in 200..399) return result(RouteProbeLevel.WARNING, "出站一致，目标返回 HTTP $http")
        return result(RouteProbeLevel.PASS, "HTTPS 可达，出站一致")
    }
}

/** Match the local socket and exact authority. A nearby connection to the same website never suffices. */
internal object RouteProbeEvidence {
    private val singId = Regex("""\[([0-9]+) [^\]]+\] """)

    /** Both libbox and Clash list the selected member first, the rule's outbound last. */
    fun fromConnections(
        engine: KernelEngine, connections: Collection<ConnectionView>, previous: Set<String>, source: String, host: String,
    ): Set<String> {
        val inbound = when (engine) {
            KernelEngine.SING_BOX, KernelEngine.MIHOMO -> "route-probe"
            KernelEngine.XRAY -> return emptySet() // Only the access file has per-socket evidence.
        }
        val match = connections.singleOrNull {
            it.id.isNotBlank() && it.id !in previous && it.source == source && it.network.equals("tcp", true) &&
                it.inbound == inbound && it.destination.endsWith(":443") &&
                (it.domain == host || it.destination == "$host:443")
        } ?: return emptySet()
        if (match.outbound.isBlank() || match.chain.firstOrNull()?.let { it != match.outbound } == true) return emptySet()
        return setOf(match.chain.lastOrNull() ?: match.outbound)
    }

    fun fromLogs(engine: KernelEngine, lines: List<String>, source: String, host: String): Set<String> {
        val target = "$host:443"
        return when (engine) {
            KernelEngine.XRAY -> lines.mapNotNull { line ->
                val after = line.substringAfter("from $source accepted //$target [route-probe ", "")
                if (!after.startsWith("-> ") && !after.startsWith(">> ")) null
                else after.drop(3).substringBefore(']', "").ifBlank { null }
            }.distinct().singleOrNull()?.let(::setOf).orEmpty()
            KernelEngine.MIHOMO -> lines.mapNotNull { line ->
                val suffix = line.substringAfter("[TCP] $source", "")
                val flow = if (suffix.startsWith('(')) suffix.substringAfter(')', "") else suffix
                if (!flow.startsWith(" --> $target ")) null
                else flow.substringAfterLast(" using ", "").trim().trimEnd('"').ifBlank { null }
            }.distinct().singleOrNull()?.substringBefore('[')?.let(::setOf).orEmpty()
            KernelEngine.SING_BOX -> {
                fun id(line: String) = singId.find(line)?.groupValues?.get(1)
                val session = lines.filter { it.endsWith("inbound/http[route-probe]: inbound connection from $source") }
                    .mapNotNull(::id).distinct().singleOrNull() ?: return emptySet()
                val related = lines.filter { id(it) == session }
                val destinations = related.filter { "inbound/http[route-probe]: " in it }
                    .mapNotNull { it.substringAfter(" inbound connection to ", "").ifBlank { null } }.distinct()
                if (destinations.singleOrNull() != target) return emptySet()
                val outbound = related.filter { " outbound/" in it && it.endsWith("]: outbound connection to $target") }
                    .mapNotNull { it.substringAfter(" outbound/").substringAfter('[', "").substringBefore(']', "").ifBlank { null } }
                    .distinct()
                // Reject has no outbound socket. Only an explicit router verdict can prove it.
                val decisions = related.filter { " router: match[" in it }.mapNotNull {
                    val action = it.substringAfterLast(" => ", "")
                    when {
                        action == "reject" || action.startsWith("reject(") -> "block"
                        action.startsWith("route(") -> action.removePrefix("route(").substringBefore(')').substringBefore(',')
                        else -> null
                    }
                }.distinct()
                when {
                    decisions.isEmpty() -> outbound.singleOrNull()?.let(::setOf).orEmpty()
                    decisions.size != 1 || outbound.size > 1 -> emptySet()
                    outbound.isEmpty() || decisions == outbound -> decisions.toSet()
                    decisions.single().startsWith("g_") && outbound.single().startsWith("p_") -> decisions.toSet()
                    else -> emptySet()
                }
            }
        }
    }
}
