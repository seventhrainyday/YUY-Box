package com.yuybox.core.config

import com.yuybox.core.model.GroupType
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingDiagnosticsTest {
    private val base = EngineFixtures.bypassCnScenario(false).copy(
        availableRuleSets = setOf("geosite-youtube", "geosite-google", "geosite-cn", "geoip-cn"),
    )
    private val noGeo = RoutingGeoMatcher { _, _, _ -> null }
    private val selected = OutboundRefs.profile(base.selectedProfileId!!)
    private val video = RouteRule("video", RuleType.GEOSITE, "youtube", outbound = OutboundRefs.BLOCK)
    private val app = RouteRule("app", RuleType.PACKAGE, "com.example.app", outbound = OutboundRefs.DIRECT)
    private val network = RouteRule("net", RuleType.IP_CIDR, "192.0.2.0/24", outbound = OutboundRefs.BLOCK)
    private val answer = listOf("192.0.2.1")

    private fun diagnostics(vararg rules: RouteRule) = RoutingDiagnostics(base.copy(rules = rules.toList()), noGeo)

    private fun List<RoutingMatch>.expect(ref: String?, number: Int? = null) {
        assertEquals(KernelEngine.entries.toList(), map { it.engine })
        for (match in this) {
            assertEquals(match.toString(), ref, match.outbound)
            assertEquals(match.toString(), number, match.number)
        }
        assertEquals(if (ref == null) null else true, RoutingDiagnostics.agreement(this))
    }

    @Test fun batchNormalizesCaseIdnAndRootDotsWithoutResolvingOrDiscardingInvalidRows() {
        val inputs = RoutingDiagnostics.targets(
            "\nEXAMPLE.org. example.org，例子.测试\nxn--fsqu00a.xn--0zwm56d, https://invalid/path 192.0.2.1",
        )
        assertEquals(listOf("EXAMPLE.org.", "例子.测试", "https://invalid/path", "192.0.2.1"), inputs)
        val test = diagnostics(RouteRule("exact", RuleType.DOMAIN, "example.org, xn--fsqu00a.xn--0zwm56d", outbound = OutboundRefs.DIRECT))
        test.simulate(inputs.first()).expect(OutboundRefs.DIRECT, 1)
        test.simulate(inputs[1]).expect(OutboundRefs.DIRECT, 1)
        listOf("", inputs[2], "999.0.0.0", "[::1", "192.0.2.1::1", "*.example.org", "example.org..", "example.org:443", "invalid/name").forEach {
            test.simulate(it).expect(null)
        }
    }

    @Test fun actualGeoTagsAndEditorNumbersWithDisabledRowsAndStableTies() {
        val rules = listOf(
            RouteRule("later", RuleType.DOMAIN_SUFFIX, "youtube.com", sortOrder = 1),
            video, app.copy(enabled = false, sortOrder = -1),
        )
        val calls = mutableListOf<KernelEngine>()
        val test = RoutingDiagnostics(base.copy(rules = rules)) { engine, tag, target ->
            calls.add(engine)
            tag == "geosite-youtube" && target == "youtube.com"
        }
        val hits = test.simulate("YouTube.COM.")
        hits.expect(OutboundRefs.BLOCK, 2)
        assertTrue(hits.all { it.category == RoutingCategory.YOUTUBE && it.rule == video })
        assertEquals(KernelEngine.entries.toList(), calls)
        test.simulate("www.youtube.com").expect(selected, 3)
        assertEquals(listOf("later", "video", "app"), rules.map { it.id })
        assertEquals(listOf("block", "REJECT", "block"), hits.map { it.outboundTag })
    }

    @Test fun noGuessPastUnknownGeoOrMissingSrsAndNeverTreatUnknownAsInvertedMatch() {
        val rules = listOf(video, RouteRule("all", RuleType.PORT, "1-65535", sortOrder = 1))
        val test = RoutingDiagnostics(base.copy(rules = rules)) { engine, _, _ ->
            when (engine) {
                KernelEngine.SING_BOX -> null
                KernelEngine.MIHOMO -> true
                KernelEngine.XRAY -> false
            }
        }
        val hits = test.simulate("youtube.com")
        assertEquals(listOf(null, OutboundRefs.BLOCK, selected), hits.map { it.outbound })
        assertNull(RoutingDiagnostics.agreement(hits))
        assertNull(RoutingDiagnostics.agreement(hits.drop(1)))
        diagnostics(video.copy(invert = true)).simulate("example.org").expect(null)
        val missing = RoutingDiagnostics(base.copy(rules = rules, availableRuleSets = emptySet(), geoDataAvailable = false)) { _, _, _ -> true }
        missing.simulate("youtube.com").expect(null)
        for (engine in KernelEngine.entries) assertTrue(missing.inspect(engine).any { it.code == "GEO" && it.failed })
    }

    @Test fun geoMismatchIncludesDifferentFirstRulesEvenIfBothUseSameNode() {
        val rules = listOf(video.copy(outbound = selected), RouteRule("next", RuleType.PORT, "443", sortOrder = 2))
        val hits = RoutingDiagnostics(base.copy(rules = rules)) { engine, _, _ -> engine == KernelEngine.XRAY }.simulate("youtube.com")
        assertEquals(false, RoutingDiagnostics.agreement(hits))
        assertEquals(listOf(2, 2, 1), hits.map { it.number })
        assertTrue(hits.all { it.outbound == selected && it.outboundTag != null })
    }

    @Test fun selectedGroupAndSelectedMemberPreserveTheLogicalSelectorWithTheActualXrayTag() {
        val group = ProxyGroup("selector", "Selector", GroupType.SELECTOR)
        val profile = base.profiles.single().copy(groupId = group.id)
        for (id in listOf(group.id, profile.id)) {
            val request = base.copy(profiles = listOf(profile), groups = listOf(group), selectedProfileId = id)
            val test = RoutingDiagnostics(request, noGeo)
            val hits = test.simulateProbe("example.org", resolvedIps = answer)
            hits.expect(OutboundRefs.group(group.id))
            val xray = EngineConfigs.generate(request, KernelEngine.XRAY) as EngineConfigResult.Success
            assertEquals(xray.profileTags.getValue(profile.id), hits.single { it.engine == KernelEngine.XRAY }.outboundTag)
        }
    }

    @Test fun packageOnlyAndUidFollowUserOrderAndUidVisibility() {
        val test = diagnostics(app, video.copy(sortOrder = 1))
        test.simulate("", "com.example.app").expect(OutboundRefs.DIRECT, 1)
        test.simulate("youtube.com", "com.example.app").expect(OutboundRefs.DIRECT, 1)
        test.simulate("youtube.com", "com.unknown.app").expect(null)
        test.simulate("youtube.com").expect(null)
        val uid = app.copy(type = RuleType.UID, value = "10123")
        diagnostics(uid).simulate("example.org", "com.example.app").expect(OutboundRefs.DIRECT, 1)
        diagnostics(uid).simulate("example.org", resolvedIps = answer).expect(selected)
        diagnostics(video, app.copy(sortOrder = 3)).simulate("", "com.example.app").expect(null)
        val missing = RoutingDiagnostics(base.copy(rules = listOf(app), packageUidMap = emptyMap()), noGeo)
        for (engine in KernelEngine.entries) {
            val issues = missing.inspect(engine)
            assertTrue(issues.toString(), issues.any { it.code == "APP" && it.failed && it.number == 1 })
            assertFalse(issues.any { "com.example" in it.reason })
        }
    }

    @Test fun packageAndVerifiedUidAreTheSameAndroidConditionInEitherOrder() {
        val uid = RouteRule("uid", RuleType.UID, "10123", outbound = OutboundRefs.BLOCK)
        for ((first, second) in listOf(app to uid, uid to app)) {
            val later = second.copy(sortOrder = 1)
            val test = diagnostics(first, later)
            test.simulate("example.org", app.value).expect(first.outbound, 1)
            val duplicate = diagnostics(first, later.copy(outbound = first.outbound))
            for (engine in KernelEngine.entries) {
                val hidden = test.inspect(engine).single()
                assertEquals("SHADOWED", hidden.code)
                assertTrue(hidden.failed)
                assertEquals(2, hidden.number)
                assertEquals(later, hidden.rule)
                assertFalse(hidden.reason.contains(app.value) || hidden.reason.contains(uid.value))
                val repeat = duplicate.inspect(engine).single()
                assertEquals("DUPLICATE", repeat.code)
                assertFalse(repeat.failed)
            }
        }
    }

    @Test fun packageShadowRequiresAllCurrentBindingsToBeCovered() {
        val other = app.copy(id = "other", value = "com.example.other", sortOrder = 1)
        val both = RouteRule("uids", RuleType.UID, "10123, 10124", outbound = OutboundRefs.BLOCK, sortOrder = 2)
        val request = base.copy(rules = listOf(app, other, both), packageUidMap = base.packageUidMap + (other.value to 10124))
        val covered = RoutingDiagnostics(request, noGeo)
        val partial = RoutingDiagnostics(request.copy(rules = listOf(app, other.copy(enabled = false), both)), noGeo)
        val changed = RoutingDiagnostics(request.copy(packageUidMap = request.packageUidMap + (other.value to 10125)), noGeo)
        val missing = RoutingDiagnostics(request.copy(packageUidMap = base.packageUidMap), noGeo)
        for (engine in KernelEngine.entries) {
            assertEquals("SHADOWED", covered.inspect(engine).single().code)
            assertTrue(partial.inspect(engine).isEmpty())
            assertTrue(changed.inspect(engine).isEmpty())
            val issues = missing.inspect(engine)
            assertTrue(issues.any { it.code == "APP" && it.failed })
            assertFalse(issues.any { it.code == "SHADOWED" })
        }
    }

    @Test fun crossTypeCoverageRequiresAnUnambiguousAndroidOwnerAndRespectsInversion() {
        val uid = RouteRule("uid", RuleType.UID, "10123", outbound = OutboundRefs.BLOCK, sortOrder = 1)
        val request = base.copy(rules = listOf(app, uid))
        val ambiguous = RoutingDiagnostics(request.copy(packageUidMap = base.packageUidMap + ("com.example.shared" to 10123)), noGeo)
        val unsupported = RoutingDiagnostics(request.copy(platform = base.platform.copy(androidProcessLookupAvailable = false)), noGeo)
        for (engine in KernelEngine.entries) {
            assertFalse(ambiguous.inspect(engine).any { it.code == "SHADOWED" })
            assertFalse(unsupported.inspect(engine).any { it.code == "SHADOWED" })
        }
        val complement = diagnostics(app.copy(invert = true), uid, video.copy(sortOrder = 2))
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO)) {
            val issue = complement.inspect(engine).single()
            assertEquals(3, issue.number)
            assertEquals("SHADOWED", issue.code)
        }
    }

    @Test fun cidrsAndLanBypassFollowGuardsAndUserRules() {
        val rule = RouteRule("lan", RuleType.IP_CIDR, "10.12.0.0/16,2001:db8::/32", outbound = OutboundRefs.BLOCK)
        val test = diagnostics(rule)
        test.simulate("10.12.3.4").expect(OutboundRefs.BLOCK, 1)
        test.simulate("[2001:DB8::1]").expect(OutboundRefs.BLOCK, 1)
        test.simulate("10.13.3.4").expect(OutboundRefs.DIRECT)
        test.simulate("198.18.0.1").expect(OutboundRefs.BLOCK)
        test.simulate("fc00::1").expect(OutboundRefs.BLOCK)
        test.simulate("router.home.arpa").expect(OutboundRefs.DIRECT)
        RoutingDiagnostics(base.copy(platform = base.platform.copy(lanDnsServers = emptyList())), noGeo)
            .simulate("router.home.arpa").expect(OutboundRefs.BLOCK)
        RoutingDiagnostics(base.copy(settings = base.settings.copy(ipv6Mode = Ipv6Mode.AUTO), platform = base.platform.copy(ipv6Available = false)), noGeo)
            .simulate("2001:db8::1").expect(OutboundRefs.BLOCK)
    }

    @Test fun privateDnsAndFakeIpResolutionAreEngineSpecific() {
        val dns = diagnostics().simulate("192.168.1.1", port = 53, protocol = "dns")
        assertEquals(listOf("direct", "dns", "direct"), dns.map { it.outbound })
        val rule = RouteRule("ip", RuleType.GEOIP, "cn", outbound = OutboundRefs.DIRECT)
        val test = RoutingDiagnostics(base.copy(rules = listOf(rule), settings = base.settings.copy(dns = base.settings.dns.copy(fakeIp = true)))) { _, tag, ip ->
            tag == "geoip-cn" && ip == "192.0.2.1"
        }
        test.simulate("192.0.2.1").expect(OutboundRefs.DIRECT, 1)
        val domain = test.simulate("example.org")
        assertEquals(listOf(null, selected, selected), domain.map { it.outbound })
        // Only sing-box inserts resolve, evaluating all DNS answers together before the first IP rule.
        val mixed = listOf("203.0.113.1", "192.0.2.1")
        for (resolved in listOf(test.simulate("example.org", resolvedIps = mixed), test.simulateProbe("example.org", mixed))) {
            assertEquals(listOf(OutboundRefs.DIRECT, selected, selected), resolved.map { it.outbound })
        }
        test.simulate("example.org", port = 853).expect(OutboundRefs.BLOCK)
    }

    @Test fun noAnswerNeverMeansIpMissEvenForInverseRulesOrImplicitLanBypass() {
        val test = diagnostics(network)
        for (ips in listOf(emptyList(), listOf("198.18.0.1"), listOf("bad"), listOf("192.0.2.1", "fc00::1"))) {
            val matches = test.simulate("example.org", resolvedIps = ips)
            matches.expect(null)
            assertTrue(matches.all { "DNS" in it.reason && "example.org" !in it.reason })
        }
        diagnostics(network.copy(invert = true)).simulate("example.org").expect(null)
        diagnostics().simulate("example.org").expect(null)
        diagnostics(app, network.copy(sortOrder = 1)).simulate("example.org", app.value).expect(OutboundRefs.DIRECT, 1)
        test.simulate("203.0.113.4", resolvedIps = answer).expect(selected)
        test.simulate("", app.value, resolvedIps = answer).expect(null)
    }

    @Test fun tunKeepsRealDestinationAndXrayWithoutSniffingSeesOnlyTheIp() {
        val name = RouteRule("host", RuleType.DOMAIN, "example.org", outbound = OutboundRefs.DIRECT)
        val request = base.copy(settings = base.settings.copy(sniffEnabled = false), rules = listOf(network))
        val test = RoutingDiagnostics(request, noGeo)
        test.simulate("example.org", resolvedIps = answer).expect(OutboundRefs.BLOCK, 1)
        test.simulate("example.org", resolvedIps = listOf("192.168.0.7")).expect(OutboundRefs.DIRECT)
        test.simulate("example.org", resolvedIps = listOf("203.0.113.1")).expect(selected)
        val withName = RoutingDiagnostics(request.copy(rules = listOf(name, network.copy(sortOrder = 1))), noGeo)
        assertEquals(listOf(1, 1, 2), withName.simulate("example.org", resolvedIps = answer).map { it.number })
    }

    @Test fun xrayChecksTheEntireFirstPassBeforeAnyIpRuleAndMihomoSniffCanRemoveTheAddress() {
        val name = RouteRule("host", RuleType.DOMAIN, "example.org", outbound = OutboundRefs.DIRECT, sortOrder = 1)
        val test = diagnostics(network, name)
        val matches = test.simulate("example.org", resolvedIps = answer)
        assertEquals(listOf(1, null, 2), matches.map { it.number })
        assertTrue("嗅探" in matches.single { it.engine == KernelEngine.MIHOMO }.reason)
        assertNull(RoutingDiagnostics.agreement(matches))
        assertEquals(listOf(null, null, 2), test.simulate("example.org").map { it.number })
        test.simulate("example.org", resolvedIps = listOf("203.0.113.1")).expect(OutboundRefs.DIRECT, 2)
        val appAfterIp = diagnostics(network, app.copy(sortOrder = 2))
        val routed = appAfterIp.simulate("example.org", app.value, resolvedIps = answer)
        assertEquals(app.id, routed.single { it.engine == KernelEngine.XRAY }.rule?.id)
    }

    @Test fun multiAddressTunCannotPickOneResultButXraySecondPassMatchesAnyAnswer() {
        val ips = listOf("2001:db8::1", "192.0.2.1")
        val test = diagnostics(network)
        for (ordered in listOf(ips, ips.reversed())) {
            val verdicts = test.simulate("example.org", resolvedIps = ordered)
            assertEquals(listOf(null, null, OutboundRefs.BLOCK), verdicts.map { it.outbound })
            assertTrue(verdicts.take(2).all { "多个地址" in it.reason })
            val probe = test.simulateProbe("example.org", ordered)
            assertEquals(listOf(selected, selected, OutboundRefs.BLOCK), probe.map { it.outbound })
        }
        val settings = base.settings.copy(sniffEnabled = false, dns = base.settings.dns.copy(strategy = IpStrategy.IPV4_ONLY))
        val ipv4 = RoutingDiagnostics(base.copy(settings = settings, rules = listOf(network)), noGeo)
        ipv4.simulate("example.org", resolvedIps = ips).expect(OutboundRefs.BLOCK, 1)
        ipv4.simulate("example.org", resolvedIps = ips.take(1)).expect(null)
        ipv4.simulate("example.org", resolvedIps = answer + "192.0.2.2").expect(OutboundRefs.BLOCK, 1)
    }

    @Test fun geoipReceivesRealAddressesAndBypassCnChecksBothHalves() {
        val china = RouteRule("cn", RuleType.GEOIP, "cn", outbound = OutboundRefs.DIRECT)
        val geo = RoutingGeoMatcher { _, tag, target ->
            when (tag) {
                "geosite-cn" -> target == "cn.example.org"
                "geoip-cn" -> {
                    assertTrue(FakeIpRangeGuard.isIpLiteral(target))
                    if (target == "192.0.2.2") null else target == answer.single()
                }
                else -> error(tag)
            }
        }
        val settings = base.settings.copy(bypassLan = false, sniffEnabled = false)
        for (request in listOf(base.copy(settings = settings, rules = listOf(china)),
                base.copy(settings = settings.copy(bypassCn = true)))) {
            val test = RoutingDiagnostics(request, geo)
            test.simulate("example.org").expect(null)
            val hits = test.simulate("example.org", resolvedIps = answer)
            hits.expect(OutboundRefs.DIRECT, if (request.rules.isEmpty()) null else 1)
            assertTrue(hits.all { it.category == RoutingCategory.CHINA })
            test.simulate("example.org", resolvedIps = listOf("203.0.113.1")).expect(selected)
            val missing = test.simulate("example.org", resolvedIps = listOf("192.0.2.2"))
            missing.expect(null)
            assertTrue(missing.all { "Geo" in it.reason })
        }
        val byName = RoutingDiagnostics(base.copy(settings = settings.copy(sniffEnabled = true, bypassCn = true)), geo)
        byName.simulate("cn.example.org").expect(OutboundRefs.DIRECT)
        byName.simulate("example.org").expect(null)
        val probe = byName.simulateProbe("example.org", answer)
        assertEquals(listOf(selected, selected, OutboundRefs.DIRECT), probe.map { it.outbound })
    }

    @Test fun suffixBoundaryRegexAndPortRanges() {
        val test = diagnostics(
            RouteRule("s", RuleType.DOMAIN_SUFFIX, "example.org", outbound = OutboundRefs.DIRECT),
            RouteRule("r", RuleType.DOMAIN_REGEX, """^api[0-9]+[.]example[.]com$""", outbound = OutboundRefs.BLOCK, sortOrder = 1),
            RouteRule("p", RuleType.PORT, "440-445", sortOrder = 2),
        )
        test.simulate("a.example.org").expect(OutboundRefs.DIRECT, 1)
        test.simulate("api10.example.com").expect(OutboundRefs.BLOCK, 2)
        test.simulate("badexample.org").expect(selected, 3)
        test.simulate("example.net", port = 4444, resolvedIps = answer).expect(selected)
        diagnostics(RouteRule("nested", RuleType.DOMAIN_REGEX, "(a+)+$")).simulate("example.org").expect(null)
    }

    @Test fun globalDirectAndProxyOnlyCannotClaimUserRuleHits() {
        val request = base.copy(rules = listOf(RouteRule("all", RuleType.PORT, "1-65535", outbound = OutboundRefs.BLOCK)))
        for (mode in listOf(RouteMode.DIRECT, RouteMode.GLOBAL)) {
            val test = RoutingDiagnostics(request.copy(settings = base.settings.copy(routeMode = mode)), noGeo)
            test.simulate("example.org").expect(if (mode == RouteMode.DIRECT) OutboundRefs.DIRECT else selected)
            assertTrue(test.inspect(KernelEngine.MIHOMO).any { !it.failed })
        }
        RoutingDiagnostics(request.copy(settings = base.settings.copy(serviceMode = ServiceMode.PROXY_ONLY)), noGeo)
            .simulate("example.org").expect(selected)
    }

    @Test fun routedProbeUsesMixedInboundWithoutInventingAppOwnership() {
        val tun = RouteRule("tun", RuleType.INBOUND, "tun-in", outbound = OutboundRefs.DIRECT, sortOrder = 1)
        val mixed = RouteRule("mixed", RuleType.INBOUND, "mixed-in", outbound = OutboundRefs.BLOCK, sortOrder = 2)
        val test = diagnostics(app, tun, mixed)
        test.simulate("example.org").expect(OutboundRefs.DIRECT, 2)
        test.simulateProbe("example.org").expect(OutboundRefs.BLOCK, 3)
        val proxyOnly = RoutingDiagnostics(base.copy(rules = listOf(mixed), settings = base.settings.copy(serviceMode = ServiceMode.PROXY_ONLY)), noGeo)
        proxyOnly.simulate("example.org").expect(selected)
        proxyOnly.simulateProbe("example.org").expect(OutboundRefs.BLOCK, 1)
        val privateOnly = base.copy(settings = base.settings.copy(localMixedEnabled = false),
            platform = base.platform.copy(routeProbe = RouteProbeListener(2081, "a".repeat(64))),
            rules = listOf(app, tun, mixed))
        RoutingDiagnostics(privateOnly, noGeo).simulateProbe("example.org").expect(OutboundRefs.BLOCK, 3)
        for (mode in listOf(RouteMode.DIRECT, RouteMode.GLOBAL)) {
            RoutingDiagnostics(privateOnly.copy(settings = privateOnly.settings.copy(routeMode = mode)), noGeo)
                .simulateProbe("example.org").expect(null)
        }
    }

    @Test fun xrayUnreachableRulesReferToEditorRowsWithoutBlockingOtherMatches() {
        val protocol = RouteRule("private-protocol", RuleType.PROTOCOL, "tls", name = "private-label", outbound = OutboundRefs.BLOCK)
        val mixed = RouteRule("private-inbound", RuleType.INBOUND, "mixed-in", outbound = OutboundRefs.BLOCK, sortOrder = 1)
        val fallback = network.copy(id = "fallback", outbound = OutboundRefs.DIRECT, sortOrder = 2)
        val settings = base.settings.copy(localMixedEnabled = false, sniffEnabled = false)
        val request = base.copy(settings = settings, rules = listOf(mixed, fallback, app.copy(enabled = false, sortOrder = -1), protocol))
        val test = RoutingDiagnostics(request, noGeo)
        val issues = test.inspect(KernelEngine.XRAY)
        assertEquals(listOf(protocol, mixed), issues.map { it.rule })
        assertEquals(listOf(2, 3), issues.map { it.number })
        assertTrue(issues.all { it.failed && it.code == "CONFIG" && "private" !in it.reason })
        assertTrue(test.inspect(KernelEngine.SING_BOX).isEmpty())
        val hit = test.simulate("example.org", resolvedIps = answer).single { it.engine == KernelEngine.XRAY }
        assertEquals(4, hit.number)
        assertEquals(OutboundRefs.DIRECT, hit.outbound)

        // FakeIP enables Xray sniffing even when the explicit sniff switch is off.
        val restored = RoutingDiagnostics(request.copy(settings = settings.copy(
            localMixedEnabled = true, dns = settings.dns.copy(fakeIp = true),
        )), noGeo)
        assertTrue(restored.inspect(KernelEngine.XRAY).isEmpty())
        assertEquals(protocol, restored.simulateProbe("example.org").single { it.engine == KernelEngine.XRAY }.rule)
    }

    @Test fun xrayMissingOneOfSeveralInboundsWarnsAndPreservesTheAvailableCondition() {
        val inbound = RouteRule("in", RuleType.INBOUND, "mixed-in,tun-in", outbound = OutboundRefs.DIRECT)
        val request = base.copy(rules = listOf(inbound), settings = base.settings.copy(localMixedEnabled = false))
        val test = RoutingDiagnostics(request, noGeo)
        val issue = test.inspect(KernelEngine.XRAY).single()
        assertFalse(issue.failed)
        assertEquals(inbound, issue.rule)
        assertEquals(1, issue.number)
        test.simulate("example.org").expect(OutboundRefs.DIRECT, 1)
        val both = RoutingDiagnostics(request.copy(settings = base.settings), noGeo)
        assertTrue(both.inspect(KernelEngine.XRAY).isEmpty())
        both.simulateProbe("example.org").expect(OutboundRefs.DIRECT, 1)
    }

    @Test fun mihomoUsesCaseInsensitiveRegexButXrayAndSingBoxPreservePattern() {
        val test = diagnostics(RouteRule("case", RuleType.DOMAIN_REGEX, "^EXAMPLE[.]ORG$", outbound = OutboundRefs.BLOCK))
        val matches = test.simulate("example.org", resolvedIps = answer)
        assertEquals(listOf(selected, OutboundRefs.BLOCK, selected), matches.map { it.outbound })
        assertEquals(false, RoutingDiagnostics.agreement(matches))
    }

    @Test fun safeDatAndSrsRegexSupportBoundedLabelsAndRejectUntrustedBacktracking() {
        fun matches(pattern: String, target: String) = RoutingDiagnostics.compileRegex(pattern)!!.containsMatchIn(target)
        assertTrue(matches("""^(.+\.)*example\.org$""", "one.two.example.org"))
        assertTrue(matches("""(^|\.)host[a-z]{0,2}\.org$""", "hostab.org"))
        assertTrue(matches("""^r+[0-9]+(---|\.)sn-(2x3|ni5|j5o)\w{5}\.example\.com$""", "r12---sn-ni5abcde.example.com"))
        assertFalse(matches("^EXAMPLE[.]ORG$", "example.org"))
        for (pattern in listOf("(a+)+$", "(a|aa){2,6}", "a{1,100000}", "a{64}", "abc[", "a+b*c?")) {
            assertNull(pattern, RoutingDiagnostics.compileRegex(pattern))
        }
    }

    @Test fun missingOutboundCannotYieldDefaultOrLeakProfileId() {
        val test = diagnostics(app.copy(outbound = OutboundRefs.profile("missing-private-id")))
        test.simulate("example.org").expect(null)
        for (engine in KernelEngine.entries) {
            val issues = test.inspect(engine)
            assertTrue(issues.toString(), issues.any { it.code == "OUTBOUND" && it.failed && it.number == 1 })
            assertFalse(issues.any { "missing-private-id" in it.reason })
        }
    }

    @Test fun builtinsAndCombinationsOfEarlierRangesCanShadowLaterRules() {
        val test = diagnostics(
            RouteRule("private", RuleType.DOMAIN, "router.home.arpa"),
            RouteRule("fake", RuleType.IP_CIDR, "198.19.1.1/32"),
            RouteRule("low", RuleType.PORT, "440-444"),
            RouteRule("high", RuleType.PORT, "445-450"),
            RouteRule("hidden", RuleType.PORT, "443-447"),
            RouteRule("partial", RuleType.PORT, "449-451"),
            RouteRule("any", RuleType.DOMAIN_REGEX, "^.*$"),
            RouteRule("exact", RuleType.DOMAIN_SUFFIX, "example.org"),
        )
        for (engine in KernelEngine.entries) {
            val issues = test.inspect(engine)
            assertEquals(listOf("private", "fake", "hidden", "exact"), issues.map { it.rule?.id })
            assertTrue(issues.all { it.failed && it.code == "SHADOWED" })
        }
    }

    @Test fun duplicateAndShadowAuditDistinguishesPartialOverlapInverseAndDisabled() {
        val rules = listOf(
            video.copy(id = "off", enabled = false), video,
            video.copy(id = "dup", name = "another name"),
            video.copy(id = "shadow", outbound = OutboundRefs.DIRECT),
            video.copy(id = "partial", value = "google, youtube"),
            video.copy(id = "covered", value = "google"),
            RouteRule("suffix", RuleType.DOMAIN_SUFFIX, "example.net"),
            RouteRule("host", RuleType.DOMAIN, "api.example.net"),
            RouteRule("any", RuleType.PORT, "1-65535"), app,
        ).mapIndexed { i, r -> r.copy(sortOrder = i) }
        val test = RoutingDiagnostics(base.copy(rules = rules), noGeo)
        for (engine in KernelEngine.entries) {
            val issues = test.inspect(engine)
            assertEquals(listOf(3, 4, 5, 6, 8, 10), issues.map { it.number })
            assertEquals(listOf(3, 5), issues.filter { it.code == "DUPLICATE" && !it.failed }.map { it.number })
            assertEquals(listOf(4, 6, 8, 10), issues.filter { it.code == "SHADOWED" && it.failed }.map { it.number })
        }
        assertTrue(diagnostics(video, video.copy(id = "negated", invert = true)).inspect(KernelEngine.MIHOMO).isEmpty())
    }
}
