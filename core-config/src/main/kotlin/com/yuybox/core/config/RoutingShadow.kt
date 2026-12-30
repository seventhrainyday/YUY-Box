package com.yuybox.core.config

import com.yuybox.core.config.FakeIpRangeGuard.Net
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import java.math.BigInteger
import java.util.BitSet
import java.util.TreeMap

/** Check the actual first-match order, including retained rules before a template's final PORT.
 * A partial overlap or a suspected relationship between different Geo lists is not proof. */
fun RoutingPlan.firstShadowedAddition(settings: AppSettings, engine: KernelEngine): RouteRule? {
    val newIds = added.mapTo(hashSetOf()) { it.id }
    val earlier = EarlierMatches(settings, engine)
    for (rule in after) {
        if (!rule.enabled) continue
        val values = RuleValues.split(rule.type, rule.value)
        if (values.isEmpty()) continue // malformed rows are rejected by normal configuration validation
        if (newIds.remove(rule.id)) {
            if (earlier.covers(rule.type, values)) return rule
            if (newIds.isEmpty()) return null
        }
        // An added category and a retained inverse can together hide the final destination.
        earlier.add(rule, values)
    }
    return null
}

internal class EarlierMatches(settings: AppSettings, private val engine: KernelEngine) {
    private val ports = BitSet()
    private val networks = NetworkUnion()
    private val invertedNetworks = mutableListOf<List<Net>>()
    private val positive = mutableMapOf<RuleType, MutableSet<String>>()
    private val inverted = mutableMapOf<RuleType, MutableList<MutableSet<String>>>()
    private var tunCovered = false
    private var allDomains = false

    init {
        // Only unconditional built-ins preceding user rules. sing-box hijacks DNS by protocol.
        if (engine == KernelEngine.XRAY) ports.set(53)
        if (settings.dns.fakeIp) ports.set(853)
        for (cidr in LanBypassRules.FAKE_IP_V4 + LanBypassRules.FAKE_IP_V6) {
            networks.add(checkNotNull(FakeIpRangeGuard.parseCidr(cidr)))
        }
        if (settings.ipv6Mode == Ipv6Mode.DISABLED) networks.add(checkNotNull(FakeIpRangeGuard.parseCidr("::/0")))
    }

    fun add(rule: RouteRule, values: List<String>) {
        // Xray rejects inversion in its validator. Do not attribute any coverage to it.
        if (rule.invert && engine == KernelEngine.XRAY) return
        when (rule.type) {
            RuleType.PORT -> {
                if (values.any { RuleValues.portError(it) != null }) return
                val matches = if (rule.invert) BitSet() else ports
                for (value in values) {
                    val range = value.split('-', ':')
                    matches.set(range.first().trim().toInt(), range.last().trim().toInt() + 1)
                }
                if (rule.invert) {
                    matches.flip(1, 65536)
                    ports.or(matches)
                }
            }
            RuleType.INBOUND -> {
                // All engines send mixed-in straight to the active proxy before user rules.
                if (values.all { RuleValues.formatError(rule.type, it) == null } && ("tun-in" in values) != rule.invert) {
                    tunCovered = true
                }
            }
            RuleType.IP_CIDR -> {
                val nets = values.map { FakeIpRangeGuard.parseCidr(it) ?: return }
                if (rule.invert) invertedNetworks += nets else nets.forEach(networks::add)
            }
            else -> {
                val tokens = values.mapTo(hashSetOf()) {
                    when (rule.type) {
                        RuleType.GEOSITE, RuleType.GEOIP, RuleType.PROTOCOL -> it.lowercase()
                        RuleType.UID -> it.toIntOrNull()?.takeIf { uid -> uid > 0 }?.toString() ?: return
                        else -> it
                    }
                }
                if (rule.invert) {
                    val clauses = inverted.getOrPut(rule.type) { mutableListOf() }
                    // A flow has at most one UID and one sniffed protocol. To escape several
                    // inverted rules it must lie in the intersection of their exceptions.
                    if ((rule.type == RuleType.UID || rule.type == RuleType.PROTOCOL) && clauses.isNotEmpty()) {
                        clauses.single().retainAll(tokens)
                    } else {
                        clauses.add(tokens)
                    }
                } else {
                    positive.getOrPut(rule.type) { hashSetOf() }.addAll(tokens)
                    // Recognize simple match-all expressions without evaluating user regexes.
                    if (rule.type == RuleType.DOMAIN_REGEX && tokens.any { it in MATCH_ALL_DOMAINS }) allDomains = true
                }
            }
        }
    }

    fun covers(type: RuleType, values: List<String>): Boolean {
        if (tunCovered || ports.nextClearBit(1) > 65535) return true
        // NOT(A OR B) leaves only A or B. A different Geo list may overlap either, and an
        // IP match can inspect multiple DNS answers, so don't assume those are disjoint.
        if (inverted.any { (kind, clauses) -> clauses.any { positive[kind].orEmpty().containsAll(it) } }) return true
        if (invertedNetworks.any { it.all(networks::contains) }) return true
        val allIps = networks.full(32) && networks.full(128)
        // IP-only rules alone cannot prove that a domain without an address was matched.
        if (allDomains && allIps) return true
        return when (type) {
            RuleType.DOMAIN, RuleType.DOMAIN_KEYWORD, RuleType.DOMAIN_SUFFIX, RuleType.DOMAIN_REGEX -> allDomains
            RuleType.PORT -> values.all { value ->
                if (RuleValues.portError(value) != null) return@all false
                val parts = value.split('-', ':')
                ports.nextClearBit(parts.first().trim().toInt()) > parts.last().trim().toInt()
            }
            RuleType.GEOSITE, RuleType.GEOIP ->
                (if (type == RuleType.GEOSITE) allDomains else allIps) || values.all { it.lowercase() in positive[type].orEmpty() }
            RuleType.IP_CIDR -> values.all { FakeIpRangeGuard.parseCidr(it)?.let(networks::contains) == true }
            else -> false
        }
    }
}

private val MATCH_ALL_DOMAINS = setOf(".*", "^.*$", ".+", "^.+$")

/** Disjoint inclusive intervals, kept separately by address family. No DNS or host enumeration. */
private class NetworkUnion {
    private val byFamily = mapOf(32 to TreeMap<BigInteger, BigInteger>(), 128 to TreeMap<BigInteger, BigInteger>())

    fun add(net: Net) {
        val ranges = byFamily.getValue(net.bits)
        var start = net.start
        var end = net.end
        val previous = ranges.floorEntry(start)
        if (previous != null && previous.value + BigInteger.ONE >= start) {
            start = previous.key
            end = maxOf(end, previous.value)
        }
        while (true) {
            val next = ranges.higherEntry(start) ?: break
            if (next.key > end + BigInteger.ONE) break
            end = maxOf(end, next.value)
            ranges.remove(next.key)
        }
        ranges[start] = end
    }

    fun contains(net: Net): Boolean = byFamily.getValue(net.bits).floorEntry(net.start)?.value?.let { it >= net.end } == true

    fun full(bits: Int): Boolean = byFamily.getValue(bits)[BigInteger.ZERO] == BigInteger.ONE.shiftLeft(bits) - BigInteger.ONE
}
