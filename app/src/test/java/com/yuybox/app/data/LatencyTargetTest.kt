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

    @Test fun invalidationIncludesOnlyDirectAndTransitiveDetourDependents() {
        val relay = node.copy(id = "relay", detourProfileId = node.id)
        val exit = node.copy(id = "exit", detourProfileId = relay.id)
        val sibling = node.copy(id = "sibling", detourProfileId = " ${node.id} ")
        val other = node.copy(id = "other")
        val previous = listOf(exit, sibling, other, node, relay).associateBy { it.id }
        val renamed = relay.copy(name = "Renamed", groupId = "work")
        assertTrue(changedLatencyTargets(listOf(renamed), previous).isEmpty())
        val expected = setOf(node.id, relay.id, exit.id, sibling.id)
        for (edited in listOf(node.copy(server = "other.example"), node.copy(port = 8443), node.copy(fields = emptyMap()))) {
            assertEquals(expected, changedLatencyTargets(listOf(renamed, edited), previous))
        }
        // Re-import or first appearance resolves every reference to that ID, even with identical fields.
        assertEquals(expected, changedLatencyTargets(listOf(node), previous - node.id))
        assertEquals(setOf(relay.id, exit.id), changedLatencyTargets(listOf(relay.copy(detourProfileId = null)), previous))
    }

    @Test fun longAndCyclicDetourChainsDoNotRecurse() {
        val chain = List(5000) { index -> node.copy(id = index.toString(), detourProfileId = (index - 1).toString()) }
        val first = chain.first().copy(detourProfileId = chain.last().id)
        val previous = (chain + first).associateBy { it.id }
        assertEquals(previous.keys, changedLatencyTargets(listOf(first.copy(port = 8443)), previous))
        assertTrue(changedLatencyTargets(listOf(first.copy(name = "cosmetic")), previous).isEmpty())
    }
}
