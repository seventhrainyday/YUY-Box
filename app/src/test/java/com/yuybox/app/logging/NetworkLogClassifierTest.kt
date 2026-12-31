package com.yuybox.app.logging

import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLogClassifierTest {
    @Test
    fun proxySocketFailuresAreDistinctFromTlsFirstResponseTimeouts() {
        for (endpoint in listOf("192.0.2.10:8443", "[2001:db8::10]:8443", "node.example:8443")) {
            val raw = "[123456 5.0s] connection: open connection to cdn.example:443 using outbound/vless[p_node]: dial tcp $endpoint: i/o timeout"
            val classified = NetworkLogClassifier.classify(raw, RouteMode.GLOBAL)
            assertTrue(classified, classified.startsWith("代理端点 TCP 连接超时"))
            assertTrue(classified, classified.contains("routeMode=global"))
            assertTrue(classified, classified.endsWith(raw))
            val refused = NetworkLogClassifier.classify(raw.replace("i/o timeout", "connect: connection refused"))
            assertTrue(refused, refused.startsWith("代理端点 TCP 连接被拒绝"))
        }
        val response = "[123456 15s] connection: [proxy-stage] stage=tls-first-response outcome=timeout outbound=p_node destination=domain budgetMs=15000 TLS first response timed out after sending client payload; proxy transport was ready"
        val classified = NetworkLogClassifier.classify(response, RouteMode.RULE)
        assertTrue(classified, classified.startsWith("TLS 首次响应超时"))
        assertTrue(classified, classified.contains("代理传输已建立且已发送客户端数据"))
        assertTrue(classified, classified.endsWith(response))
        val direct = NetworkLogClassifier.classify("outbound/direct[direct]: dial tcp 192.0.2.10:443: i/o timeout", RouteMode.DIRECT)
        assertTrue(direct, direct.startsWith("直连连接超时"))
        val unknown = NetworkLogClassifier.classify("outbound/vless[p_node]: context deadline exceeded")
        assertFalse(unknown, unknown.startsWith("代理端点 TCP"))
        for (stage in listOf("transport outcome=ready", "tls-client-payload outcome=sent", "tls-first-response outcome=received")) {
            val ready = "[proxy-stage] stage=$stage outbound=p_node destination=domain"
            assertEquals(ready, NetworkLogClassifier.classify(ready))
        }
    }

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
