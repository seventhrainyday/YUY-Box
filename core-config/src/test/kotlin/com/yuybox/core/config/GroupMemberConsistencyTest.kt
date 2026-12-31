package com.yuybox.core.config

import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GroupMemberConsistencyTest {
    private val good = EngineFixtures.profile("healthy", Protocols.SOCKS, server = "healthy.example.com", groupId = "pool")
    private val bad = EngineFixtures.profile("bad", Protocols.SOCKS, server = "bad.example.com", groupId = "pool")
    private val base = EngineFixtures.profile("base", Protocols.SOCKS, server = "base.example.com")
    private val directRule = EngineFixtures.rule("r", RuleType.DOMAIN, "example.com", OutboundRefs.profile(bad.id))
    private val pools = listOf(GroupType.SELECTOR, GroupType.URL_TEST).map { ProxyGroup("pool", "Pool", it, defaultMemberId = bad.id) }

    private fun success(request: ConfigRequest, engine: KernelEngine): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        if (result is EngineConfigResult.Failure) throw AssertionError("$engine: ${result.errors}")
        return result as EngineConfigResult.Success
    }

    private fun errors(request: ConfigRequest, engine: KernelEngine): List<ConfigMessage> {
        val result = EngineConfigs.generate(request, engine)
        assertTrue("$engine accepted a broken path: ${request.selectedProfileId}", result is EngineConfigResult.Failure)
        return (result as EngineConfigResult.Failure).errors
    }

    @Test
    fun poolsDiscardInvalidCandidatesButCannotReplaceExplicitTargets() {
        for (engine in KernelEngine.entries) for (pool in pools) {
            val otherEngine = KernelEngine.entries.first { it != engine }
            for (invalid in listOf(
                bad.copy(port = 0),
                bad.copy(type = Protocols.TSUBASA),
                bad.copy(engineOverride = otherEngine),
                bad.copy(detourProfileId = "missing"),
            )) {
                val request = EngineFixtures.request(listOf(invalid, good, base), listOf(pool), selected = pool.id)
                val byRule = request.copy(selectedProfileId = base.id, rules = listOf(directRule.copy(outbound = OutboundRefs.group(pool.id))))
                val cases = mutableListOf(request, request.copy(selectedProfileId = good.id))
                if (pool.type == GroupType.URL_TEST || engine != KernelEngine.XRAY) cases += byRule
                for (candidate in cases) {
                    val result = success(candidate, engine)
                    assertTrue("$engine: ${result.warnings}", result.warnings.any {
                        it.path.startsWith("profiles[0]") && it.code in setOf("PROFILE_SKIPPED", "DETOUR_INVALID")
                    })
                    assertTrue(good.id in result.profileTags && good.server in result.content)
                    assertFalse(bad.id in result.profileTags || bad.server in result.content || "p_bad" in result.content)
                    val poolTag = result.groupTags.getValue(pool.id)
                    assertTrue(poolTag in result.content)
                    if (candidate.selectedProfileId != base.id) assertEquals(poolTag, result.finalTag)
                }
                errors(request.copy(selectedProfileId = bad.id), engine)
                errors(request.copy(rules = listOf(directRule)), engine)
                val empty = errors(request.copy(profiles = request.profiles - good), engine)
                assertTrue("$engine: $empty", empty.any { it.code.endsWith("EMPTY_GROUP") })
            }
        }
    }

    @Test
    fun editorAndGenerationAgreeOnIneligiblePoolMembers() {
        val pool = pools.last()
        val rule = directRule.copy(outbound = OutboundRefs.group(pool.id))
        for (engine in KernelEngine.entries) {
            for (broken in listOf(
                listOf(bad.copy(type = Protocols.DIRECT)),
                listOf(bad.copy(type = " socks ")),
                listOf(bad.copy(id = "")),
                listOf(bad, bad.copy(server = "ambiguous.example.com")),
                listOf(bad.copy(engineOverride = KernelEngine.entries.first { it != engine })),
            )) {
                val request = EngineFixtures.request(broken + base, listOf(pool), listOf(rule), base.id)
                for (candidate in listOf(request, request.copy(profiles = request.profiles + good))) {
                    val issues = EngineCapabilities.rulePreflight(engine, rule, candidate.profiles, candidate.groups, candidate.settings)
                    val viable = good in candidate.profiles
                    assertEquals("$engine: $issues", viable, EngineCapabilities.errorsOf(issues).isEmpty())
                    if (viable) {
                        val config = success(candidate, engine)
                        assertEquals(setOf(base.id, good.id), config.profileTags.keys)
                        assertTrue(config.warnings.any { it.code == "PROFILE_SKIPPED" })
                    } else {
                        assertTrue(errors(candidate, engine).any { it.code.endsWith("EMPTY_GROUP") })
                    }
                }
            }
        }
    }

    @Test
    fun requiredHopsCannotUseTheHealthySiblingInstead() {
        val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(OutboundRefs.profile(bad.id), base.id))
        val exit = base.copy(detourProfileId = bad.id)
        val request = EngineFixtures.request(listOf(bad.copy(port = 0), good, base), pools.take(1) + chain, selected = chain.id)
        for (engine in KernelEngine.entries) {
            errors(request, engine)
            errors(request.copy(selectedProfileId = exit.id, profiles = request.profiles - base + exit), engine)
        }
    }

    @Test
    fun unusedTagCannotDisplaceARequiredProfileOrItsDialerInEitherOrder() {
        val unused = base.copy(id = "ba-se", server = "unused.example.com")
        val exit = good.copy(groupId = null, detourProfileId = base.id)
        val rule = directRule.copy(outbound = OutboundRefs.profile(unused.id))
        val profiles = listOf(unused, base, exit)
        for (engine in KernelEngine.entries) for (ordered in listOf(profiles, profiles.reversed())) {
            for (selected in listOf(base.id, exit.id)) {
                val request = EngineFixtures.request(ordered, selected = selected, rules = listOf(rule))
                for (inactive in listOf(
                    request.copy(rules = listOf(rule.copy(enabled = false))),
                    request.copy(settings = EngineFixtures.baseSettings(RouteMode.GLOBAL)),
                )) {
                    val result = success(inactive, engine)
                    assertEquals(result.profileTags.getValue(selected), result.finalTag)
                    assertTrue(base.id in result.profileTags && base.server in result.content)
                    assertFalse(unused.id in result.profileTags || unused.server in result.content)
                }
                assertTrue(errors(request, engine).any { it.code.endsWith("DUPLICATE_TAG") })
            }
        }
    }

    @Test
    fun aSelfConflictingPathCannotReserveTheHealthySelectorsTag() {
        val relay = base.copy(id = "b-ad")
        val broken = bad.copy(detourProfileId = relay.id)
        val healthy = good.copy(id = "b--ad")
        val profiles = listOf(broken, relay, healthy)
        for (engine in KernelEngine.entries) for (ordered in listOf(profiles, profiles.reversed())) {
            val request = EngineFixtures.request(ordered, listOf(pools.first()), selected = "pool")
            val result = success(request, engine)
            assertEquals(setOf(healthy.id), result.profileTags.keys)
            assertTrue(healthy.server in result.content)
            assertFalse(broken.server in result.content || relay.server in result.content)
            assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[${ordered.indexOf(broken)}]" })
            assertTrue(errors(request.copy(selectedProfileId = broken.id), engine).any { it.code.endsWith("DUPLICATE_TAG") })
        }
    }

    @Test
    fun ambiguousIdsAreExcludedAsAWholeAndFailWhenRequired() {
        val duplicate = bad.copy(server = "duplicate.example.com")
        val profiles = listOf(bad, duplicate, good)
        for (engine in KernelEngine.entries) for (ordered in listOf(profiles, profiles.reversed())) {
            val request = EngineFixtures.request(ordered, listOf(pools.first()), selected = "pool")
            val result = success(request, engine)
            assertEquals(setOf(good.id), result.profileTags.keys)
            assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" })
            assertFalse(bad.server in result.content || duplicate.server in result.content)
            errors(request.copy(profiles = ordered - good), engine)
            errors(request.copy(selectedProfileId = bad.id), engine)
            errors(request.copy(rules = listOf(directRule)), engine)
            errors(request.copy(profiles = ordered + base.copy(detourProfileId = bad.id), selectedProfileId = base.id), engine)
        }
    }

    @Test
    fun remoteDnsBootstrapLoopOnlyExcludesTheUnresolvableMember() {
        val settings = EngineFixtures.baseSettings()
        val remote = settings.copy(dns = settings.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE))
        val ip = good.copy(server = "198.51.100.10")
        val request = EngineFixtures.request(listOf(bad, ip), pools.take(1), selected = "pool", settings = remote)
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO)) {
            val result = success(request, engine)
            assertEquals(setOf(good.id), result.profileTags.keys)
            assertTrue(result.warnings.any { it.code == "PROFILE_SKIPPED" && it.path == "profiles[0]" })
            assertFalse(bad.server in result.content)
            val explicit = errors(request.copy(selectedProfileId = bad.id), engine)
            assertTrue(explicit.any { it.code == "DNS_BOOTSTRAP_INVALID" && it.path == "profiles[0].server" })
        }
    }
}
