package com.yuybox.core.config

import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import com.yuybox.core.model.ServiceMode
import java.net.IDN

/** Query the installed file for this engine. Null means unknown, never a negative match. */
fun interface RoutingGeoMatcher {
    fun matches(engine: KernelEngine, tag: String, target: String): Boolean?
}

/** Number is 1-based in the unfiltered editor, including disabled rows. Null outbound means no verdict. */
data class RoutingMatch(
    val engine: KernelEngine,
    val number: Int?,
    val rule: RouteRule?,
    val category: RoutingCategory?,
    val outbound: String?,
    val reason: String,
    val outboundTag: String? = null,
)

data class RoutingIssue(
    val number: Int?,
    val rule: RouteRule?,
    val code: String,
    val reason: String,
    val failed: Boolean,
)

/** A read-only snapshot. Compile once per engine, off the UI thread, and discard the config text. */
class RoutingDiagnostics(private val request: ConfigRequest, private val geo: RoutingGeoMatcher) {
    private val settings = request.settings.resolvedIpv6(request.platform.ipv6Available)
    private val ipv6 = settings.ipv6Mode != Ipv6Mode.DISABLED
    private val numbers = request.rules.sortedWith(compareBy({ it.sortOrder }, { it.id }))
        .mapIndexed { i, r -> r.id to i + 1 }.toMap()
    // Equal sortOrder follows the original list order in all three generators.
    private val active = request.rules.filter { it.enabled }.sortedBy { it.sortOrder }
    private val hasIpRules = active.any { it.type in IP_TYPES }
    private val values = active.associate { it.id to RuleValues.split(it.type, it.value) }
    private val compiled = KernelEngine.entries.associateWith { lazy { compile(it) } }

    private data class Plan(
        val errors: List<RoutingIssue>,
        val default: String? = null,
        val tags: Map<String, String> = emptyMap(),
        // A generated config remains usable even if a particular rule cannot match.
        val ruleIssues: List<RoutingIssue> = emptyList(),
    )

    private fun sourceRule(message: ConfigMessage): RouteRule? =
        message.path.takeIf { it.startsWith("rules[") }?.substringAfter('[')?.substringBefore(']')
            ?.toIntOrNull()?.let(active::getOrNull)

    private fun xrayRuleIssue(message: ConfigMessage): RoutingIssue {
        val row = sourceRule(message)
        // XRAY_RULE_NEVER_MATCH also covers an OR-list with just one missing inbound.
        val partial = row?.type == RuleType.INBOUND && values.getValue(row.id).any {
            (it == "tun-in" && settings.serviceMode == ServiceMode.VPN) || (it == "mixed-in" && settings.localMixedEnabled)
        }
        val reason = when {
            partial -> "Xray 仅启用了部分指定入站，请检查 VPN 模式和本地入站设置"
            row?.type == RuleType.INBOUND -> "Xray 未启用指定入站，此规则无法命中，请检查 VPN 模式和本地入站设置"
            row?.type == RuleType.PROTOCOL -> "Xray 没有启用嗅探的入站，协议规则无法命中，请检查嗅探设置"
            else -> "Xray 有无法命中的条件，请检查规则和入站设置"
        }
        return RoutingIssue(row?.let { numbers[it.id] }, row, "CONFIG", reason, failed = !partial && row != null)
    }

    private fun compile(engine: KernelEngine): Plan {
        val unreadable = request.rules.firstOrNull { it.unreadable }
        if (unreadable != null) return Plan(listOf(RoutingIssue(numbers[unreadable.id], unreadable,
            "CONFIG", "规则无法解密，请先恢复数据", true)))
        // Filter disabled rules before generation so even sing-box's enabled-only indices map back.
        val result = EngineConfigs.generate(request.copy(rules = active), engine)
        if (result is EngineConfigResult.Failure) {
            val issues = result.errors.map { error ->
                val row = sourceRule(error)
                val code = when {
                    "RULESET" in error.code || "GEODATA" in error.code -> "GEO"
                    "PACKAGE" in error.code || "APP_RULE" in error.code || "PROCESS_LOOKUP" in error.code -> "APP"
                    error.path.endsWith(".outbound") || error.path == "selectedProfileId" ||
                        error.path.startsWith("profiles[") || error.path.startsWith("groups[") -> "OUTBOUND"
                    else -> "CONFIG"
                }
                // Never copy arbitrary validator messages (may contain a node name or package) into reports.
                val reason = when (code) {
                    "GEO" -> "所需 Geo 数据或规则集未就绪，请更新"
                    "OUTBOUND" -> "出站不存在、已停用或与该内核不兼容，请检查节点与分组"
                    "APP" -> when {
                        "PACKAGE" in error.code -> "应用未安装、不可见或共享 UID，请重新选择"
                        "OUTSIDE_VPN" in error.code -> "应用不进入 VPN，请检查分应用名单"
                        else -> "应用规则需要 VPN 和可用的连接归属查询"
                    }
                    else -> "该内核无法使用当前配置，请检查规则与内核支持范围"
                }
                RoutingIssue(row?.let { numbers[it.id] }, row, code, "$reason（${error.code}）", true)
            }
            return Plan(issues.distinct())
        }
        result as EngineConfigResult.Success
        val tags = buildMap {
            result.profileTags.forEach { (id, tag) -> put(OutboundRefs.profile(id), tag) }
            result.groupTags.forEach { (id, tag) -> put(OutboundRefs.group(id), tag) }
            put(OutboundRefs.DIRECT, if (engine == KernelEngine.MIHOMO) "DIRECT" else "direct")
            put(OutboundRefs.BLOCK, if (engine == KernelEngine.MIHOMO) "REJECT" else "block")
            put(OutboundRefs.DNS, "dns")
        }
        // Xray materializes a selector as the chosen member's tag. Keep the logical group
        // for cross-engine comparison and the actual member tag for the live probe.
        val selected = request.selectedProfileId?.trim()
        val group = request.profiles.firstOrNull { it.id == selected }?.groupId ?: selected
        val default = group?.let(OutboundRefs::group)?.takeIf { tags[it] == result.finalTag }
            ?: tags.entries.singleOrNull { it.value == result.finalTag }?.key
        val ruleIssues = result.warnings.filter { it.code == "XRAY_RULE_NEVER_MATCH" }.map(::xrayRuleIssue)
        return Plan(emptyList(), default, tags, ruleIssues)
    }

    /** The caller supplies DNS answers for this host only. Empty means unknown, never a negative IP match. */
    fun simulate(
        target: String,
        packageName: String? = null,
        port: Int = 443,
        protocol: String = "tls",
        resolvedIps: List<String> = emptyList(),
    ): List<RoutingMatch> {
        val app = packageName?.trim()?.takeIf { it.isNotBlank() }
        val uid = app?.let { request.packageUidMap[it] }
        val host = normalizeHost(target)
        val invalid = when {
            host == null || (host.isEmpty() && app == null) -> "请输入合法域名、IP 或选择应用"
            port !in 1..65535 -> "端口应在 1 到 65535 之间"
            app != null && (uid == null || uid <= 0) -> "无法确认应用 UID，请重新选择已安装的应用"
            app != null && (settings.serviceMode != ServiceMode.VPN || uid in request.platform.excludedAppUids) -> "该应用不经过当前 VPN"
            else -> null
        }
        if (invalid != null) return KernelEngine.entries.map { RoutingMatch(it, null, null, null, null, invalid) }
        val flow = Flow(checkNotNull(host), app, uid, port, protocol.lowercase())
        return KernelEngine.entries.map { simulate(it, flow, resolvedIps) }
    }

    /** Prediction for an actual routed probe only. The caller verifies its live, source-bound listener. */
    fun simulateProbe(target: String, resolvedIps: List<String> = emptyList()): List<RoutingMatch> {
        val host = normalizeHost(target)
        if (host.isNullOrEmpty() || !settings.localMixedEnabled || settings.routeMode != RouteMode.RULE) {
            return KernelEngine.entries.map { RoutingMatch(it, null, null, null, null, "拨测需要有效目标、规则模式与本地入站") }
        }
        val flow = Flow(host, null, null, 443, "tls", probe = true)
        return KernelEngine.entries.map { simulate(it, flow, resolvedIps) }
    }

    private data class Flow(
        val host: String, val app: String?, val uid: Int?, val port: Int, val protocol: String, val probe: Boolean = false,
        // null = the kernel has only a domain in this pass. Empty = it needs an address we couldn't verify.
        val addresses: List<String>? = null,
        val addressOnly: Boolean = false,
    ) {
        val ip = FakeIpRangeGuard.isIpLiteral(host)
        val domain = !ip && !addressOnly && host.isNotEmpty()
        val lan get() = addresses.orEmpty().any { ip ->
            LanBypassRules.ranges(true).any { FakeIpRangeGuard.containsAddress(it, ip) }
        }

        // Keep these ports aligned with the generated Mihomo sniffer block.
        fun mayOverrideDestination() = when (protocol) {
            "http" -> port == 80 || port in 8080..8880
            "tls", "quic" -> port == 443 || port == 8443
            else -> false
        }
    }

    private fun usableAddresses(engine: KernelEngine, answers: List<String>): List<String> {
        val ips = answers.map { it.trim().removeSurrounding("[", "]").lowercase() }.distinct()
        // A cached synthetic address or malformed answer cannot be used as a real destination.
        if (ips.any { !FakeIpRangeGuard.isIpLiteral(it) || FakeIpRangeGuard.overlapsFakeIpRange(it) }) return emptyList()
        return ips.filter {
            if (FakeIpRangeGuard.literalBytes(it)?.size == 16) ipv6 && settings.dns.strategy != IpStrategy.IPV4_ONLY
            else engine == KernelEngine.MIHOMO || settings.dns.strategy != IpStrategy.IPV6_ONLY
        }
    }

    private fun simulate(engine: KernelEngine, flow: Flow, answers: List<String>): RoutingMatch {
        if (flow.ip) return evaluate(engine, flow.copy(addresses = listOf(flow.host)))
        if (flow.host.isEmpty() || (!flow.probe && settings.serviceMode == ServiceMode.PROXY_ONLY)) return evaluate(engine, flow)
        val ips = usableAddresses(engine, answers)
        var uncertainMapping = false
        if (settings.dns.fakeIp) {
            // sing-box inserts resolve before the first IP rule and checks the full answer set.
            // Xray uses AsIs. Mihomo clears the synthetic destination and uses no-resolve, except
            // that the generated geosite:cn FakeIP filter gives the TUN a real address.
            if (engine == KernelEngine.SING_BOX) return evaluate(engine, flow.copy(addresses = ips))
            if (engine != KernelEngine.MIHOMO || flow.probe || !settings.bypassCn) return evaluate(engine, flow)
            val realAddress = matches(engine, RuleType.GEOSITE, "cn", flow)
            if (realAddress == false) return evaluate(engine, flow)
            uncertainMapping = realAddress == null
        } else if (engine == KernelEngine.XRAY && (flow.probe ||
                (settings.sniffEnabled && flow.protocol in setOf("http", "tls", "quic")))) {
            // IPIfNonMatch: domain, app, port etc. get a complete first pass. Only on a miss
            // does Xray run the rules again with all addresses available to each IP matcher.
            return evaluate(engine, flow) { evaluate(engine, flow.copy(addresses = ips, addressOnly = true)) }
        } else if (flow.probe) {
            // An HTTP CONNECT hostname is not a TUN packet with a concrete destination IP.
            return evaluate(engine, flow)
        }

        // A real TUN connection has exactly one destination, not the union of all A and AAAA answers.
        // Without Xray sniffing the kernel sees only that address, not the original DNS question.
        val tun = flow.copy(addressOnly = engine == KernelEngine.XRAY)
        if (ips.isEmpty()) return evaluate(engine, tun.copy(addresses = emptyList()))
        val matches = ips.map { evaluate(engine, tun.copy(addresses = listOf(it))) }.distinct()
        val result = matches.singleOrNull() ?: return RoutingMatch(engine, null, null, null, null,
            "DNS 返回多个地址，命中的规则或出站不同，未确定实际目标地址")
        if (result.outbound != null && engine == KernelEngine.MIHOMO &&
            (uncertainMapping || (settings.sniffEnabled && flow.mayOverrideDestination())) && result != evaluate(engine, flow)) {
            val reason = if (uncertainMapping) "无法核对 Mihomo 的 FakeIP 排除列表，命中结果未确定"
                else "Mihomo 嗅探可能覆盖原目的 IP，命中结果未确定"
            return RoutingMatch(engine, null, null, null, null, reason)
        }
        return result
    }

    private fun evaluate(engine: KernelEngine, flow: Flow, onMiss: (() -> RoutingMatch)? = null): RoutingMatch {
        val plan = compiled.getValue(engine).value
        fun unknown(reason: String) = RoutingMatch(engine, null, null, null, null, reason)
        plan.errors.firstOrNull()?.let { return unknown(it.reason) }
        fun hit(ref: String, reason: String, rule: RouteRule? = null, category: RoutingCategory? = null): RoutingMatch {
            val resolved = if (ref == OutboundRefs.PROXY) plan.default else ref
            if (resolved == null || resolved !in plan.tags) return unknown("没有可确认的出站")
            return RoutingMatch(engine, rule?.let { numbers[it.id] }, rule, category, resolved, reason, plan.tags[resolved])
        }
        val host = flow.host
        if (flow.ip) {
            if (FakeIpRangeGuard.overlapsFakeIpRange(host)) return hit(OutboundRefs.BLOCK, "未还原的 FakeIP 地址保护")
            if (!ipv6 && FakeIpRangeGuard.parseCidr(host)?.bits == 128) return hit(OutboundRefs.BLOCK, "已停用 IPv6")
        }
        if (!flow.probe && settings.serviceMode == ServiceMode.PROXY_ONLY && settings.routeMode != RouteMode.DIRECT) {
            return hit(OutboundRefs.PROXY, "仅代理模式的本地入站优先走当前出站")
        }
        if (engine == KernelEngine.SING_BOX && flow.protocol == "dns" && !flow.lan) {
            return hit(OutboundRefs.DNS, "内置 DNS 接管")
        }
        if (flow.port == 53) {
            if (engine != KernelEngine.MIHOMO && flow.lan) return hit(OutboundRefs.DIRECT, "局域网 DNS 直连")
            if (engine != KernelEngine.SING_BOX) return hit(OutboundRefs.DNS, "内置 DNS 接管")
        }
        if (flow.domain && isLanDomain(host)) {
            return if (DnsServerRules.lanServers(request.platform, ipv6).isEmpty()) {
                hit(OutboundRefs.BLOCK, "无可用的局域网 DNS")
            } else hit(OutboundRefs.DIRECT, "局域网名称保护").copy(outboundTag = if (engine == KernelEngine.MIHOMO) "DIRECT" else "direct-lan")
        }
        when (settings.routeMode) {
            RouteMode.DIRECT -> return hit(OutboundRefs.DIRECT, "直连模式下用户规则不生效")
            RouteMode.GLOBAL -> return hit(OutboundRefs.PROXY, "全局模式下用户规则不生效")
            RouteMode.RULE -> Unit
        }
        if (settings.dns.fakeIp && flow.port == 853) return hit(OutboundRefs.BLOCK, "FakeIP 模式拦截 DoT")
        for (rule in active) {
            val tokens = values.getValue(rule.id)
            val number = numbers.getValue(rule.id)
            var uncertain = false
            val match = tokens.firstOrNull { value ->
                val valueMatches = matches(engine, rule.type, value, flow)
                if (valueMatches == null) uncertain = true
                valueMatches == true
            }
            if (match == null && uncertain) {
                val detail = when {
                    host.isEmpty() -> "请补充域名或 IP"
                    rule.type in IP_TYPES && flow.addresses?.isEmpty() == true -> "需使用实际 DNS 解析结果"
                    rule.type == RuleType.DOMAIN_REGEX -> "无法安全模拟此正则"
                    else -> "无法核对 Geo 数据或标签，请更新"
                }
                return unknown("第 $number 条规则未确定，$detail")
            }
            if ((match != null) != rule.invert) {
                val category = if (rule.invert) null else category(rule.type, match, tokens)
                return hit(rule.outbound.trim(), if (rule.invert) "命中取反条件" else "首条命中", rule, category)
            }
        }
        // sing-box inserts no resolve for bypassLan itself. It can reuse an earlier IP rule's result.
        val lanBeforeResolve = settings.dns.fakeIp && engine == KernelEngine.SING_BOX && !flow.ip && !hasIpRules
        if (settings.bypassLan && !lanBeforeResolve) {
            if (host.isEmpty()) return unknown("绕过局域网需要域名或 IP")
            if (flow.lan) return hit(OutboundRefs.DIRECT, "绕过局域网", category = RoutingCategory.PRIVATE)
            if (flow.addresses?.isEmpty() == true) return unknown("绕过局域网未确定，需使用实际 DNS 解析结果")
        }
        if (settings.bypassCn) {
            if (host.isEmpty()) return unknown("绕过大陆需要域名或 IP")
            for (kind in listOf(RuleType.GEOSITE, RuleType.GEOIP)) {
                when (matches(engine, kind, "cn", flow)) {
                    true -> return hit(OutboundRefs.DIRECT, "绕过大陆", category = RoutingCategory.CHINA)
                    null -> return unknown(if (kind == RuleType.GEOIP && flow.addresses?.isEmpty() == true)
                        "绕过大陆的 GeoIP 条件未确定，需使用实际 DNS 解析结果" else "无法核对大陆 Geo 数据，请更新")
                    false -> Unit
                }
            }
        }
        return onMiss?.invoke() ?: hit(OutboundRefs.PROXY, "没有命中规则，使用默认出站")
    }

    private fun Flow.matchIp(test: (String) -> Boolean?): Boolean? {
        if (addresses == null) return false
        if (addresses.isEmpty()) return null
        var verdict: Boolean? = false
        for (ip in addresses) when (test(ip)) {
            true -> return true
            null -> verdict = null
            false -> Unit
        }
        return verdict
    }

    private fun matches(engine: KernelEngine, type: RuleType, value: String, flow: Flow): Boolean? {
        val host = flow.host
        if (type in IP_TYPES || type in DOMAIN_TYPES) {
            if (host.isEmpty()) return null
            if (type in DOMAIN_TYPES && !flow.domain) return false
        }
        return when (type) {
            RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX -> {
                val name = value.lowercase()
                if (engine == KernelEngine.XRAY && name.startsWith("*.")) host.endsWith(name.drop(1))
                else host == name || (type == RuleType.DOMAIN_SUFFIX && host.endsWith(".$name"))
            }
            RuleType.DOMAIN_KEYWORD -> host.contains(value.lowercase())
            RuleType.DOMAIN_REGEX -> compileRegex(value, engine)?.containsMatchIn(host)
            RuleType.IP_CIDR -> flow.matchIp { FakeIpRangeGuard.containsAddress(value, it) }
            RuleType.GEOSITE, RuleType.GEOIP -> {
                val kind = if (type == RuleType.GEOSITE) RuleSetKind.GEOSITE else RuleSetKind.GEOIP
                val name = if (engine == KernelEngine.SING_BOX) value else value.lowercase()
                val tag = RuleSets.definition(kind, name)?.tag ?: return null
                if (type == RuleType.GEOIP) flow.matchIp { geo.matches(engine, tag, it) }
                else geo.matches(engine, tag, host)
            }
            RuleType.INBOUND -> value == if (flow.probe) "mixed-in" else "tun-in"
            RuleType.PORT -> {
                val parts = value.split('-', ':')
                flow.port in parts.first().trim().toInt()..parts.last().trim().toInt()
            }
            RuleType.PROTOCOL -> (engine != KernelEngine.XRAY || settings.sniffEnabled || settings.dns.fakeIp) &&
                flow.protocol == value.lowercase()
            RuleType.PACKAGE -> flow.app == value
            RuleType.UID -> flow.uid != null && flow.uid == value.toIntOrNull()
        }
    }

    fun inspect(engine: KernelEngine): List<RoutingIssue> = buildList {
        val plan = compiled.getValue(engine).value
        addAll(plan.errors)
        addAll(plan.ruleIssues)
        if (active.isEmpty()) return@buildList
        if (settings.routeMode != RouteMode.RULE || settings.serviceMode != ServiceMode.VPN) {
            add(RoutingIssue(null, null, "CONFIG", "当前路由模式或入站不经过用户规则", false))
            return@buildList
        }
        val unreachable = plan.ruleIssues.filter { it.failed }.mapNotNullTo(hashSetOf()) { it.rule?.id }
        val earlier = EarlierMatches(settings, engine)
        val seen = mutableMapOf<Triple<RuleType, Boolean, Set<String>>, RouteRule>()
        val covered = mutableMapOf<RuleType, MutableSet<String>>(
            RuleType.DOMAIN_SUFFIX to DnsServerRules.LAN_DOMAIN_SUFFIXES.toMutableSet(),
        )
        // Android supplies only reverse-verified, unique package bindings. Compare these as UIDs
        // for coverage, but keep the original editor rule in every reported issue.
        val owners = request.packageUidMap.takeIf {
            request.platform.isAndroid && request.platform.androidProcessLookupAvailable && request.platform.tunAvailable
        }.orEmpty()
        val counts = owners.values.groupingBy { it }.eachCount()
        for (rule in active) {
            if (rule.id in unreachable) continue
            val raw = values.getValue(rule.id)
            val uids = if (rule.type == RuleType.PACKAGE) raw.mapNotNull { name ->
                owners[name]?.takeIf { it > 0 && counts[it] == 1 && it !in request.platform.excludedAppUids }
            } else emptyList()
            val condition = if (uids.isNotEmpty() && uids.size == raw.size) {
                rule.copy(type = RuleType.UID, value = uids.joinToString(","))
            } else rule
            val type = condition.type
            val tokens = if (condition === rule) raw.map { canonical(type, it, engine) }.toSet()
                else uids.map { it.toString() }.toSet()
            if (tokens.isEmpty() || (rule.invert && engine == KernelEngine.XRAY)) continue
            val same = seen.putIfAbsent(Triple(type, rule.invert, tokens), rule)
            val number = numbers[rule.id]
            if (same != null && same.outbound.trim() == rule.outbound.trim()) {
                add(RoutingIssue(number, rule, "DUPLICATE", "与第 ${numbers[same.id]} 条的条件和出站重复", false))
            } else if (same != null || (!rule.invert && (earlier.covers(type, tokens.toList()) ||
                    tokens.all { coveredBy(covered, type, it) }))) {
                add(RoutingIssue(number, rule, "SHADOWED", "匹配范围已被前序规则或内置保护完全覆盖", true))
            } else if (!rule.invert && (rule.type == RuleType.GEOSITE || rule.type == RuleType.GEOIP) &&
                tokens.any { it in covered[rule.type].orEmpty() }) {
                add(RoutingIssue(number, rule, "DUPLICATE", "部分 Geo 标签与前序规则重复，其余标签仍可命中", false))
            }
            earlier.add(condition, tokens.toList())
            if (!rule.invert) covered.getOrPut(type) { mutableSetOf() }.addAll(tokens)
        }
    }

    private fun coveredBy(covered: Map<RuleType, Set<String>>, type: RuleType, value: String): Boolean {
        if (value in covered[type].orEmpty()) return true
        if (type != RuleType.DOMAIN && type != RuleType.DOMAIN_SUFFIX) return false
        var name = value
        while (name.isNotEmpty()) {
            if (name in covered[RuleType.DOMAIN_SUFFIX].orEmpty()) return true
            name = name.substringAfter('.', "")
        }
        return false
    }

    private fun canonical(type: RuleType, token: String, engine: KernelEngine): String = when (type) {
        RuleType.GEOSITE, RuleType.GEOIP -> if (engine == KernelEngine.SING_BOX) token else token.lowercase()
        RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX, RuleType.PROTOCOL, RuleType.DOMAIN_KEYWORD -> token.lowercase()
        RuleType.UID -> token.toIntOrNull()?.toString() ?: token
        RuleType.PORT -> token.replace(':', '-').filterNot(Char::isWhitespace)
        else -> token
    }

    companion object {
        private val IP_TYPES = setOf(RuleType.IP_CIDR, RuleType.GEOIP)
        private val DOMAIN_TYPES = setOf(RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX, RuleType.DOMAIN_KEYWORD,
            RuleType.DOMAIN_REGEX, RuleType.GEOSITE)
        private val separators = Regex("""[,，;；\s]+""")

        fun targets(text: String): List<String> = text.splitToSequence(separators)
            .filter { it.isNotBlank() }.distinctBy { normalizeHost(it) ?: it }.toList()

        fun isLanDomain(host: String): Boolean = DnsServerRules.isLanDomain(host)

        /** Require the same winning rule as well as the same logical outbound, never compare engine-local tags. */
        fun agreement(matches: List<RoutingMatch>): Boolean? {
            if (matches.size != KernelEngine.entries.size || matches.map { it.engine }.distinct().size != matches.size ||
                matches.any { it.outbound == null }) return null
            return matches.map { it.rule?.id to it.outbound }.distinct().size == 1
        }

        /** Empty input is reserved for an application-only simulation. Invalid input is null. */
        fun normalizeHost(target: String): String? {
            val raw = target.trim()
            if (raw.isEmpty()) return ""
            if (raw.length > 254) return null
            val unwrapped = raw.removeSurrounding("[", "]")
            if (unwrapped.none { it == '[' || it == ']' } && FakeIpRangeGuard.isIpLiteral(unwrapped)) return unwrapped.lowercase()
            val domain = try {
                IDN.toASCII(raw, IDN.USE_STD3_ASCII_RULES).lowercase().removeSuffix(".")
            } catch (_: IllegalArgumentException) { return null }
            return domain.takeIf { RuleValues.isValidDomain(it) && !it.all { c -> c == '.' || c in '0'..'9' } }
        }

        private fun category(type: RuleType, token: String?, values: List<String>): RoutingCategory? = when (type) {
            RuleType.GEOSITE, RuleType.GEOIP -> RoutingCategory.entries.firstOrNull {
                "${type.name.lowercase()}-${token?.lowercase()}" in it.tags
            }
            RuleType.IP_CIDR -> RoutingCategory.PRIVATE.takeIf {
                values.toSet() == LanBypassRules.dnsBypassRanges(true).toSet()
            }
            else -> null
        }

        private val boundedRepeat = Regex("""\{([0-9]{1,2})(?:,([0-9]{1,2}))?\}""")

        /** Only use on normalized hosts. Omit engine for GeoSite DAT/SRS patterns. Only Mihomo's
         * user DOMAIN_REGEX uses IgnoreCase. Unknown patterns stop simulation instead of missing. */
        fun compileRegex(pattern: String, engine: KernelEngine? = null): Regex? {
            if (pattern.isBlank() || pattern.length > 256) return null
            // On valid domains this common GeoSite prefix needs at most one group. Avoid
            // nested repetition when translating a linear-time native regex to the JVM.
            val safe = if (pattern.startsWith("^(.+\\.)*")) "^(.+\\.)?" + pattern.removePrefix("^(.+\\.)*") else pattern
            val body = safe.removePrefix("(?i)")
            if (body.count { it == '(' } > 4 || listOf(")+", ")*", "){", "(?", "\\Q", "&&").any { it in body }) return null
            var variable = body.count { it in "*+?" }
            var braces = body.count { it == '{' }
            for (repeat in boundedRepeat.findAll(body)) {
                braces--
                val min = repeat.groupValues[1].toInt()
                val max = repeat.groupValues[2].toIntOrNull() ?: min
                if (max !in min..63) return null
                if (min != max) variable++
            }
            if (braces != 0 || variable > 2 || RuleValues.regexError(safe) != null) return null
            return if (engine == KernelEngine.MIHOMO) Regex(safe, RegexOption.IGNORE_CASE) else Regex(safe)
        }
    }
}
