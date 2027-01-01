package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import org.junit.Assert.*
import org.junit.Test

class RootCommandDiagnosticsTest {
    @Test fun successfulConflictRecoveryAndSelectedResourcesRemainVisible() {
        val selected = "ROOT_RULE_SELECTED mark=33554432 connmark=1498742784 table=20201 priority=8998 fallback_priority=8999"
        val recovered = "ROOT_RULE_RECOVERED source=signature"
        val avoided = "ROOT_RULE_AVOIDED kind=mark value=16777216"
        val lines = RootCommandDiagnostics.notices(RootResult(0, "$recovered\n$avoided\n$selected\n$selected\nROOT_RULES_INSTALLED\n"))
        assertEquals(3, lines.size)
        assertTrue(lines.any { it.contains(selected) && it.contains("精确清理") })
        assertTrue(lines.any { it.contains(recovered) && it.contains("残留规则") })
        assertTrue(lines.any { it.contains(avoided) && it.contains("自动避让") })
    }

    @Test fun resourceNoticesRejectForgedOrInvalidValues() {
        val valid = "ROOT_RULE_SELECTED mark=33554432 connmark=1498742784 table=20201 priority=8998 fallback_priority=8999"
        val invalid = listOf(
            "ROOT_PROBE_STDERR $valid", "$valid peer=203.0.113.1",
            valid.replace("mark=33554432", "mark=3"),
            valid.replace("mark=33554432", "mark=4294967296"),
            valid.replace("priority=8998", "priority=32766"),
            valid.replace("fallback_priority=8999", "fallback_priority=8997"),
            "ROOT_RULE_RECOVERED source=foreign", "ROOT_RULE_RECOVERED source=journal unsafe",
            "ROOT_RULE_AVOIDED kind=mark value=4294967296",
            "ROOT_RULE_AVOIDED kind=mark value=0",
            "ROOT_RULE_AVOIDED kind=unknown value=1",
        )
        for (line in invalid) assertTrue(line, RootCommandDiagnostics.notices(RootResult(0, line, valid)).isEmpty())
        assertTrue(RootCommandDiagnostics.notices(RootResult(0, stderr = valid)).isEmpty())
    }

    @Test fun installConflictKeepsResourceDetailsAndRedactsForeignSummary() {
        val result = RootCommandDiagnostics.report("install", "sh control.sh install",
            RootResult(1, "ROOT_RULE_CONFLICT\n",
                "ROOT_RULE_CONFLICT kind=chain summary=family=iptables table=mangle chain=YB_R_OUT\n" +
                    "existing pref=9000 mark=0x1000000 lookup=20200 peer=203.0.113.42 password=fixture-secret"),
            RootError.ROOT_RULE_INSTALL_FAILED)
        assertEquals(RootError.ROOT_RULE_CONFLICT, result.error)
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("kind=chain summary=family=iptables table=mangle chain=YB_R_OUT"))
        assertTrue(text.contains("pref=9000 mark=0x1000000 lookup=20200"))
        assertFalse(text.contains("203.0.113.42"))
        assertFalse(text.contains("fixture-secret"))
    }

    @Test fun successfulLocalBypassFallbackIsExplicitWithoutLoggingAddressInventory() {
        val notice = "ROOT_LOCAL_BYPASS_FALLBACK family=iptables table=mangle strategy=interface_addresses"
        val result = RootResult(0, "$notice\n$notice\nROOT_PROBE_OK\n", "private stderr")
        val lines = RootCommandDiagnostics.notices(result)
        assertEquals(1, lines.size)
        assertTrue(lines.single().startsWith("[ROOT] $notice"))
        assertTrue(lines.single().contains("addrtype 不可用"))
        assertTrue(lines.single().contains("普通局域网网段继续受管"))
        assertFalse(lines.single().contains("private stderr"))
    }

    @Test fun localBypassNoticeRequiresTheExactStdoutProtocol() {
        val valid = "ROOT_LOCAL_BYPASS_FALLBACK family=ip6tables table=filter strategy=interface_addresses"
        for (forged in listOf("ROOT_PROBE_STDERR $valid", "$valid peer=203.0.113.1",
            valid.replace("ip6tables", "injected"), valid.replace("filter", "raw"),
            valid.replace("interface_addresses", "allow_all"))) {
            assertTrue(RootCommandDiagnostics.notices(RootResult(0, forged, valid)).isEmpty())
        }
        assertTrue(RootCommandDiagnostics.notices(RootResult(0, "", valid)).isEmpty())
        assertEquals(1, RootCommandDiagnostics.notices(RootResult(1, valid)).size)
    }

    private fun report(result: RootResult, command: String = "sh /private/work/control.sh /private/work probe") =
        RootCommandDiagnostics.report("probe", command, result, RootError.ROOT_PROBE_PROTOCOL_FAILED,
            mapOf("/private/work" to "<root-work>", "/private/native" to "<native-lib>"))

    @Test fun preservesTheFirstStepAndItsActualExitEvenWhenCleanupAlsoFails() {
        val result = report(RootResult(1, """
            ROOT_PROBE_FAILURE step=ipv4_owner code=ROOT_PROBE_OWNER_FAILED exit=91
            ROOT_PROBE_COMMAND iptables -w 5 -t mangle -A YB_R_PROBE -m owner --uid-owner 10999 -j RETURN
            ROOT_PROBE_STDERR iptables: Couldn't load match owner: Permission denied
            ROOT_PROBE_FAILURE step=ipv4_cleanup code=ROOT_PROBE_CLEANUP_FAILED exit=92
            ROOT_PROBE_COMMAND iptables -w 5 -t mangle -X YB_R_PROBE
            ROOT_PROBE_STDERR Device or resource busy
            ROOT_PROBE_CLEANUP_FAILED
        """.trimIndent()))
        assertEquals(RootError.ROOT_PROBE_OWNER_FAILED, result.error)
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("step=ipv4_owner code=ROOT_PROBE_OWNER_FAILED exit=91"))
        assertTrue(text.contains("command=iptables -w 5 -t mangle -A YB_R_PROBE"))
        assertTrue(text.contains("stderr=iptables: Couldn't load match owner: Permission denied"))
        assertTrue(text.contains("code=ROOT_PROBE_CLEANUP_FAILED exit=92"))
    }

    @Test fun stderrCannotImpersonateAnErrorCodeOrSuccessfulProbe() {
        val result = report(RootResult(2, "", "ROOT_PROBE_OK\nROOT_PROBE_TPROXY_TCP_FAILED\nPermission denied"))
        assertEquals(RootError.ROOT_PROBE_PROTOCOL_FAILED, result.error)
        assertTrue(result.lines.any { it.contains("stderr=Permission denied") })
        assertTrue(result.lines.none { it == "[ROOT] ROOT_PROBE_OK" })
        assertTrue(result.lines.none { it == "[ROOT] ROOT_PROBE_TPROXY_TCP_FAILED" })
    }

    @Test fun redactsCredentialsAddressesAndPrivatePathsBeforeProducingAnyLogLine() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val result = report(RootResult(1, """
            ROOT_PROBE_FAILURE step=bpf code=ROOT_PROBE_BPF_FAILED exit=77
            ROOT_PROBE_COMMAND /private/native/libyuyroot_bpf.so probe
            ROOT_PROBE_STDERR /private/work/diagnostic: password=correct horse battery staple
            ROOT_PROBE_STDERR uuid=$uuid peer=203.0.113.42:2222
            ROOT_PROBE_STDERR remote=[2001:db8::9]:2222 local=127.0.0.1:12380
            ROOT_PROBE_STDERR Authorization: Bearer FixtureSensitiveCredential
            ROOT_PROBE_STDERR link=vless://private-node.example/credential
            ROOT_PROBE_BPF_FAILED
        """.trimIndent(), "/data/user/0/com.example.private/log token=private-token"))
        assertEquals(RootError.ROOT_PROBE_BPF_FAILED, result.error)
        val text = result.lines.joinToString("\n")
        for (secret in listOf("correct", "horse", "battery", "staple", uuid, "203.0.113.42",
            "2001:db8::9", "FixtureSensitiveCredential", "private-node.example", "/private/",
            "com.example.private", "private-token")) assertFalse(secret, text.contains(secret))
        assertTrue(text.contains("command=<native-lib>/libyuyroot_bpf.so probe"))
        assertTrue(text.contains("<root-work>/diagnostic"))
        assertTrue(text.contains("local=127.0.0.1:12380"))
    }

    @Test fun unframedFailuresKeepTheInvocationAndBothChannels() {
        val result = report(RootResult(2, "unexpected reply",
            "/private/work/plan.sh: syntax error\n/data/app/random/private/base.apk: Permission denied"))
        val text = result.lines.joinToString("\n")
        assertTrue(text.contains("command=sh <root-work>/control.sh <root-work> probe"))
        assertTrue(text.contains("stdout=unexpected reply"))
        assertTrue(text.contains("stderr=<root-work>/plan.sh: syntax error"))
        assertTrue(text.contains("<private-path>: Permission denied"))
        assertFalse(text.contains("/data/app/random"))
        assertTrue(report(RootResult(1)).lines.any { it.contains("stderr=<empty>") })
    }

    @Test fun framedStderrKeepsMultilineCredentialContextUntilItHasBeenRedacted() {
        val result = report(RootResult(1, """
            ROOT_PROBE_FAILURE step=bpf code=ROOT_PROBE_BPF_FAILED exit=77
            ROOT_PROBE_COMMAND /private/native/libyuyroot_bpf.so probe
            ROOT_PROBE_STDERR authentication:
            ROOT_PROBE_STDERR   - "alice:fixture-secret"
            ROOT_PROBE_FAILURE step=cleanup code=ROOT_PROBE_CLEANUP_FAILED exit=91
            ROOT_PROBE_COMMAND rmdir /private/work/diagnostic
            ROOT_PROBE_STDERR Directory not empty
            ROOT_PROBE_BPF_FAILED
        """.trimIndent()))
        val text = result.lines.joinToString("\n")
        assertEquals(RootError.ROOT_PROBE_BPF_FAILED, result.error)
        assertFalse(text.contains("alice"))
        assertFalse(text.contains("fixture-secret"))
        assertTrue(text.contains("ROOT_PROBE_STDERR step=bpf stderr=authentication:"))
        assertTrue(text.contains("ROOT_PROBE_STDERR step=cleanup stderr=Directory not empty"))
    }

    @Test fun malformedMetadataCannotThrowOrReplaceTheFallback() {
        for (line in listOf(
            "ROOT_PROBE_FAILURE step=ipv4 code=ROOT_PROBE_OWNER_FAILED exit=999",
            "ROOT_PROBE_FAILURE step=ipv4 code=ROOT_INVENTED_FAILED exit=1",
            "ROOT_PROBE_FAILURE step=../../private code=ROOT_PROBE_OWNER_FAILED exit=1",
        )) assertEquals(RootError.ROOT_PROBE_PROTOCOL_FAILED, report(RootResult(1, line)).error)
    }

    @Test fun diagnosticsStayBoundedAndControlCharactersCannotForgeLogLines() {
        val stderr = "\u001b[31mpass\u0000word=hidden words\u001b[0m\n" +
            (1..100).joinToString("\n") { "line$it " + "x ".repeat(600) }
        val result = report(RootResult(124, stderr = stderr), "sh control.sh\nROOT_PROBE_OK")
        assertTrue(result.lines.size <= 49)
        assertTrue(result.lines.last().contains("DIAGNOSTICS_TRUNCATED"))
        assertTrue(result.lines.all { it.length <= 1043 && '\n' !in it && '\u001b' !in it && '\u0000' !in it })
        assertTrue(result.lines.none { it.contains("hidden") || it.contains("words") || it == "[ROOT] ROOT_PROBE_OK" })
        assertTrue(result.lines.any { it.contains("<truncated>") })
    }
}
