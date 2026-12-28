package com.yuybox.app.logging

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkLogClassifierTest {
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
