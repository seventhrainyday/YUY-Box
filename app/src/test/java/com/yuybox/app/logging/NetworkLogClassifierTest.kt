package com.yuybox.app.logging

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
}
