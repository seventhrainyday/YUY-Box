package com.yuybox.app.data

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LatencyTargetTest {
    private val node = ProxyProfile("id", Protocols.VLESS, "Test", "one.example", 443,
        fields = mapOf("transport" to "ws", "path" to "/test"), latencyGeneration = 123L)

    @Test fun targetKeepsCosmeticChangesAndInvalidatesConnectionChanges() {
        val renamed = node.copy(name = "Other", sortOrder = 3, updatedAt = 99L,
            fields = mapOf("path" to "/test", "transport" to "ws"))
        assertTrue(node.sameLatencyTarget(renamed))
        assertEquals(node.latencyTargetKey(), renamed.latencyTargetKey())
        for (target in listOf(node.copy(fields = emptyMap()), node.copy(detourProfileId = "other"),
            node.copy(subscriptionId = "sub"), node.copy(server = "two.example"))) {
            assertFalse(node.sameLatencyTarget(target))
            assertNotEquals(node.latencyTargetKey(), target.latencyTargetKey())
        }
    }

    @Test fun localGenerationMustMatchTheSessionAndCannotBeRestoredFromSerializedInput() {
        val restored = node.copy(latencyGeneration = 124L)
        assertTrue(node.sameLatencyTarget(restored))
        assertNotEquals(node.latencyTargetKey(), restored.latencyTargetKey())
        val encoded = AppJson.encodeToString(ProxyProfile.serializer(), node)
        assertFalse(encoded.contains("latencyGeneration"))
        assertEquals(node.copy(latencyGeneration = 0L), AppJson.decodeFromString(ProxyProfile.serializer(), encoded))
    }
}
