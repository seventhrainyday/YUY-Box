package com.yuybox.app.logging

import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLogClassifierTest {
    @Test
    fun directTimeoutsExplainTheAppliedModeAcrossAllThreeKernels() {
        val lines = listOf(
            "outbound/direct[direct]: outbound connection to sample.example:443: i/o timeout",
            "[TCP] dial DIRECT (match Match/) --> sample.example:443 error: i/o timeout",
            "[Warning] proxy/freedom: failed to open connection to tcp:sample.example:443 > context deadline exceeded",
            "accepted tcp:sample.example:443 [tun-in >> direct] i/o timeout",
        )
        for (raw in lines) {
            val classified = NetworkLogClassifier.classify(raw, RouteMode.DIRECT)
            assertTrue(classified, classified.startsWith("直连连接超时"))
            assertTrue(classified, classified.contains("routeMode=direct"))
            assertTrue(classified, classified.contains("当前为全直连模式"))
            assertFalse(classified, classified.contains("代理服务器不可达"))
            assertTrue(classified, classified.endsWith(raw))
            for (mode in listOf(RouteMode.RULE, RouteMode.GLOBAL)) {
                val otherMode = NetworkLogClassifier.classify(raw, mode)
                assertTrue(otherMode, otherMode.startsWith("直连连接超时"))
                assertFalse(otherMode, otherMode.contains("当前为全直连模式"))
            }
        }
    }

    @Test
    fun proxyNamesContainingDirectDoNotImplyADirectFailure() {
        for (raw in listOf(
            "outbound/vless[direct-fast]: connection refused to sample.example:443",
            "[TCP] dial direct-fast[p_proxy] (match Domain/) --> sample.example:443 error: i/o timeout",
            "accepted tcp:sample.example:443 [tun-in >> direct-fast] i/o timeout",
            "[TCP] dial group[p_direct-fast] (match Match/) --> sample.example:443 error: i/o timeout",
        )) {
            val classified = NetworkLogClassifier.classify(raw, RouteMode.DIRECT)
            assertFalse(classified, classified.startsWith("直连"))
            assertFalse(classified, classified.contains("当前为全直连模式"))
            assertTrue(classified, classified.endsWith(raw))
        }
    }

    @Test
    fun directRefusalsAndGroupMembersUseNativeOutboundEvidence() {
        for (raw in listOf(
            "\u001B[31moutbound/direct[custom_tag]: connection refused to sample.example:443\u001B[0m",
            "[TCP] dial group[DIRECT] (match Match/) --> sample.example:443 error: connection refused",
            "accepted tcp:sample.example:443 [tun-in -> direct-lan] connection refused",
        )) {
            val classified = NetworkLogClassifier.classify(raw, RouteMode.RULE)
            assertTrue(classified, classified.startsWith("直连连接被拒绝"))
            assertTrue(classified, classified.contains("routeMode=rule"))
            assertTrue(classified, classified.contains(raw))
        }
    }

    @Test
    fun unsupportedPatternsKeepOriginalLogWithoutCrashing() {
        val failed = NetworkLogPatterns { pattern ->
            throw java.util.regex.PatternSyntaxException("unsupported fixture", pattern, 0)
        }
        val raw = "outbound/vless[p_node]: connection refused to example.com:443"
        assertEquals(raw, NetworkLogClassifier.classify(raw, failed))
        assertFalse(NetworkLogClassifier.isXrayOutboundFailure("failed to process outbound", failed))
    }

    @Test
    fun oneUnsupportedPatternDoesNotDisableCompatibleAnnotations() {
        val patterns = NetworkLogPatterns { pattern ->
            if (pattern.startsWith("outbound/")) {
                throw java.util.regex.PatternSyntaxException("unsupported fixture", pattern, 0)
            }
            Regex(pattern)
        }
        val raw = "outbound/vless[p_node]: connection refused to example.com:443"
        val classified = NetworkLogClassifier.classify(raw, patterns)
        assertTrue(classified.contains("连接被拒绝"))
        assertTrue(classified.contains("target=example.com:443"))
        assertFalse(classified.contains("outbound=p_node"))
        assertTrue(classified.contains(raw))
    }

    @Test
    fun annotatesConnectionRefusedWithOutboundAndTarget() {
        val raw = "outbound/vless[p_node]: connection refused to example.com:443"
        val out = NetworkLogClassifier.classify(raw)
        assertTrue(out.contains("连接被拒绝"))
        assertTrue(out.contains("outbound=p_node"))
        assertTrue(out.contains("target=example.com:443"))
        assertTrue(out.contains(raw))
    }

    @Test
    fun leavesNormalMessagesUntouched() {
        val raw = "outbound/vless[p_node]: outbound connection to example.com:443"
        assertTrue(NetworkLogClassifier.classify(raw) == raw)
    }

    @Test
    fun recognizesXrayOutboundFailureWithPrefixCaseAndAnsi() {
        assertTrue(
            NetworkLogClassifier.isXrayOutboundFailure(
                "2026/12/27 00:00:01 [Info] [123456] app/proxyman/outbound: failed to process outbound traffic > EOF",
            ),
        )
        assertTrue(NetworkLogClassifier.isXrayOutboundFailure("prefix FAILED TO PROCESS OUTBOUND suffix"))
        assertTrue(
            NetworkLogClassifier.isXrayOutboundFailure(
                "\u001B[31mfailed to \u001B[0mprocess outbound traffic",
            ),
        )
        assertFalse(NetworkLogClassifier.isXrayOutboundFailure("ordinary outbound connection"))
        assertFalse(NetworkLogClassifier.isXrayOutboundFailure("failed to process inbound traffic"))
    }
}
