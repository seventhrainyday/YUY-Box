package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRouteWireGuardTest {
    private val wg = EngineFixtures.profile(
        "wg", Protocols.WIREGUARD, server = "198.51.100.1",
        fields = mapOf(
            FieldKeys.PRIVATE_KEY to Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() }),
            FieldKeys.PEER_PUBLIC_KEY to Base64.getEncoder().encodeToString(ByteArray(32) { (it + 1).toByte() }),
            FieldKeys.LOCAL_ADDRESS to "10.0.0.2/32",
        ),
    )
    private val socks = EngineFixtures.profile("socks", Protocols.SOCKS, server = "203.0.113.1")
    private val app = RouteRule("app", RuleType.PACKAGE, "com.example.app")
    private val uid = RouteRule("uid", RuleType.UID, "10123")

    private fun checkWarning(
        engine: KernelEngine,
        expected: Boolean,
        rule: RouteRule,
        selected: String = socks.id,
        profiles: List<ProxyProfile> = listOf(socks, wg),
        groups: List<ProxyGroup> = emptyList(),
    ): EngineConfigResult.Success {
        val request = ConfigRequest(
            profiles, groups, listOf(rule), selected, AppSettings(selectedProfileId = selected),
            platform = ConfigPlatform(androidProcessLookupAvailable = true),
            packageUidMap = mapOf(app.value to 10123),
        )
        val editor = EngineCapabilities.rulePreflight(
            engine, rule, profiles, groups, request.settings,
            platform = request.platform, packageUidMap = request.packageUidMap,
        )
        val context = "$engine ${rule.type} ${rule.outbound} via $selected"
        assertTrue("$context: $editor", EngineCapabilities.errorsOf(editor).isEmpty())
        val generated = EngineConfigs.generate(request, engine)
        if (generated is EngineConfigResult.Failure) throw AssertionError("$context: ${generated.errors}")
        generated as EngineConfigResult.Success
        for (issues in listOf(editor, generated.warnings)) {
            val warnings = issues.filter { it.code == "APP_ROUTE_WIREGUARD_IP" }
            assertEquals("$context: $issues", if (expected) 1 else 0, warnings.size)
            if (expected) with(warnings.single()) {
                assertEquals("rules[0].outbound", path)
                assertTrue("WireGuard" in message && "目标 IP" in message && "域名" in message)
                assertFalse(EngineCapabilities.isError(this))
            }
        }
        return generated
    }

    @Test
    fun concreteAndDefaultExitsDiscloseIpRoutingWithoutReplacingTheExit() {
        for (engine in KernelEngine.entries) {
            checkWarning(engine, true, app.copy(outbound = OutboundRefs.profile(wg.id)))
            val result = checkWarning(engine, true, uid, selected = wg.id)
            assertEquals(result.profileTags.getValue(wg.id), result.finalTag)
            checkWarning(engine, false, app.copy(outbound = OutboundRefs.DIRECT), selected = wg.id)
            checkWarning(engine, false, uid.copy(outbound = OutboundRefs.BLOCK), selected = wg.id)
            checkWarning(engine, false, app.copy(enabled = false), selected = wg.id)
            checkWarning(engine, false, RouteRule("d", RuleType.DOMAIN, "example.com"), selected = wg.id)
            val inactive = ConfigRequest(
                listOf(wg), emptyList(), listOf(app), wg.id, AppSettings(routeMode = RouteMode.GLOBAL),
            )
            assertFalse(EngineCapabilities.validate(inactive, engine).any { it.code == "APP_ROUTE_WIREGUARD_IP" })
        }
    }

    @Test
    fun autoGroupMaySwitchToWireGuardButPinnedProfilesDoNotFollowTheirGroup() {
        val auto = ProxyGroup("auto", "Auto", GroupType.URL_TEST)
        val members = listOf(socks.copy(groupId = auto.id), wg.copy(groupId = auto.id))
        for (engine in KernelEngine.entries) {
            checkWarning(engine, true, app.copy(outbound = OutboundRefs.group(auto.id)), socks.id, members, listOf(auto))
            checkWarning(engine, true, uid, socks.id, members, listOf(auto))
            checkWarning(engine, false, app.copy(outbound = OutboundRefs.profile(socks.id)), auto.id, members, listOf(auto))
            checkWarning(engine, false, uid, auto.id, listOf(members.first(), members.last().copy(enabled = false)), listOf(auto))
        }
    }

    @Test
    fun xraySelectorChecksOnlyItsFixedMember() {
        val selector = ProxyGroup("pick", "Pick", GroupType.SELECTOR, defaultMemberId = socks.id)
        val members = listOf(socks.copy(groupId = selector.id), wg.copy(groupId = selector.id))
        val fixed = checkWarning(KernelEngine.XRAY, false, uid, wg.id, members, listOf(selector))
        assertEquals(fixed.profileTags.getValue(socks.id), fixed.finalTag)
        val swapped = checkWarning(KernelEngine.XRAY, true, app, socks.id, members, listOf(selector.copy(defaultMemberId = wg.id)))
        assertEquals(swapped.profileTags.getValue(wg.id), swapped.finalTag)
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO)) {
            checkWarning(engine, true, uid, selector.id, members, listOf(selector))
        }
    }

    @Test
    fun onlyTheLastHopReceivesTheAppTarget() {
        val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(wg.id, OutboundRefs.profile(socks.id)))
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            checkWarning(engine, false, app, chain.id, groups = listOf(chain))
        }
        val reversed = chain.copy(members = chain.members.reversed())
        checkWarning(KernelEngine.MIHOMO, true, uid.copy(outbound = OutboundRefs.group(chain.id)), groups = listOf(reversed))
        checkWarning(KernelEngine.MIHOMO, true, app, chain.id, groups = listOf(reversed))
        for (engine in KernelEngine.entries) {
            checkWarning(engine, false, app, profiles = listOf(socks.copy(detourProfileId = wg.id), wg))
        }
    }

    private fun expectBlocked(engine: KernelEngine, selected: String, profiles: List<ProxyProfile>, groups: List<ProxyGroup>) {
        val settings = AppSettings(selectedProfileId = selected)
        val platform = ConfigPlatform(androidProcessLookupAvailable = true)
        val explicit = if (groups.isEmpty()) OutboundRefs.profile(selected) else OutboundRefs.group(selected)
        for (target in listOf(explicit, OutboundRefs.PROXY)) {
            val rule = uid.copy(outbound = target)
            val editor = EngineCapabilities.rulePreflight(engine, rule, profiles, groups, settings, platform = platform)
            val code = if (groups.isEmpty()) "ERROR_MISSING_OUTBOUND" else "ERROR_CHAIN_NOT_READY"
            assertTrue("$engine $target: $editor", editor.any { it.path == "rules[0].outbound" && it.code == code })
            val req = ConfigRequest(profiles, groups, listOf(rule), selected, settings, platform = platform)
            val result = EngineConfigs.generate(req, engine)
            assertTrue(result is EngineConfigResult.Failure && result.errors.any { "WireGuard" in it.message })
        }
    }

    @Test
    fun editorRejectsUnsupportedChainPositionsBeforeConnecting() {
        val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(socks.id, OutboundRefs.profile(wg.id)))
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.XRAY)) {
            expectBlocked(engine, chain.id, listOf(socks, wg), listOf(chain))
        }
        expectBlocked(KernelEngine.SING_BOX, chain.id, listOf(socks, wg), listOf(chain.copy(members = chain.members.reversed())))
    }

    @Test
    fun xrayRejectsWireGuardDetoursIncludingTransitiveReferences() {
        val detoured = wg.copy(detourProfileId = socks.id)
        val exit = socks.copy(id = "exit", detourProfileId = wg.id)
        expectBlocked(KernelEngine.XRAY, wg.id, listOf(socks, detoured), emptyList())
        expectBlocked(KernelEngine.XRAY, exit.id, listOf(socks, detoured, exit), emptyList())
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO)) {
            checkWarning(engine, true, uid, wg.id, listOf(socks, detoured))
        }
    }
}
