package com.yuybox.app.logging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLogClassifierTest {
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
