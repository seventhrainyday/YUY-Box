package com.yuybox.app.service

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.SubscriptionIds
import com.yuybox.core.model.SubscriptionRemap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NodeTrafficStoreTest {
    @Test fun legacyTrafficProfileNamedFormatVersionIsNotMistakenForEnvelope() {
        val root = Files.createTempDirectory("traffic-legacy-marker").toFile()
        try {
            val file = File(root, "traffic.json")
            file.writeText("""{"formatVersion":{"profileId":"formatVersion","uploadTotal":17}}""")
            val store = NodeTrafficStore(file)
            assertEquals(17L, store.records.value.getValue("formatVersion").uploadTotal)
            store.replaySubscriptionRemap("sub", "op", mapOf("formatVersion" to "new"), emptySet())
            assertEquals(17L, NodeTrafficStore(file).records.value.getValue("new").uploadTotal)
        } finally { root.deleteRecursively() }
    }

    @Test fun committedRemapReceiptSurvivesRestartAndPreventsChainRemappingTwice() {
        val root = Files.createTempDirectory("traffic-outbox").toFile()
        try {
            val file = File(root, "traffic.json")
            val first = NodeTrafficStore(file)
            first.addDeltas(mapOf("a" to (10L to 20L), "b" to (3L to 4L)))
            val mapping = mapOf("a" to "b", "b" to "c")
            first.replaySubscriptionRemap("sub", "op1", mapping, emptySet())
            val committed = first.records.value
            assertEquals(10L, committed.getValue("b").uploadTotal)
            assertEquals(3L, committed.getValue("c").uploadTotal)
            val restarted = NodeTrafficStore(file)
            restarted.replaySubscriptionRemap("sub", "op1", mapping, emptySet())
            assertEquals(committed, restarted.records.value)
            restarted.replaySubscriptionRemap("other-sub", "op1", mapOf("b" to "d"), emptySet())
            assertEquals(10L, restarted.records.value.getValue("d").uploadTotal)
        } finally { root.deleteRecursively() }
    }

    @Test fun failedOutboxWriteDoesNotPublishMemoryOrReceiptAndCanBeRetried() {
        val root = Files.createTempDirectory("traffic-outbox-failure").toFile()
        try {
            val file = File(root, "traffic.json")
            val saved = File(root, "previous.json")
            val store = NodeTrafficStore(file)
            store.addDeltas(mapOf("old" to (10L to 20L)))
            assertTrue(file.renameTo(saved))
            assertTrue(file.mkdir())
            val failed = runCatching { store.replaySubscriptionRemap("sub", "op", mapOf("old" to "new"), emptySet()) }
            assertTrue(failed.isFailure)
            assertEquals(setOf("old"), store.records.value.keys)
            assertTrue(file.delete())
            assertTrue(saved.renameTo(file))
            store.replaySubscriptionRemap("sub", "op", mapOf("old" to "new"), emptySet())
            assertEquals(10L, NodeTrafficStore(file).records.value.getValue("new").uploadTotal)
        } finally { root.deleteRecursively() }
    }

    @Test fun unreadableTrafficIsPreservedAndRejectsOutboxAcknowledgement() {
        val root = Files.createTempDirectory("traffic-outbox-corrupt").toFile()
        try {
            val file = File(root, "traffic.json").apply { writeText("broken payload") }
            val store = NodeTrafficStore(file)
            assertTrue(runCatching { store.replaySubscriptionRemap("sub", "op", emptyMap(), emptySet()) }.isFailure)
            assertEquals("broken payload", file.readText())
        } finally { root.deleteRecursively() }
    }

    @Test
    fun persistsAcrossRestartAndResetsOrPrunesById() {
        val dir = Files.createTempDirectory("node-traffic").toFile()
        val file = File(dir, "node-traffic.json")
        val store = NodeTrafficStore(file, now = { 1000L })
        store.addDeltas(mapOf("node-a" to Pair(100L, 200L), "node-b" to Pair(5L, 6L)))
        assertEquals(100L, store.records.value.getValue("node-a").uploadTotal)
        assertEquals(200L, store.records.value.getValue("node-a").downloadTotal)
        store.addDeltas(mapOf("node-a" to Pair(1L, 2L)))
        assertEquals(101L, store.records.value.getValue("node-a").uploadTotal)

        // 重启：重新从文件加载，累计不清零
        val reloaded = NodeTrafficStore(file, now = { 2000L })
        assertEquals(101L, reloaded.records.value.getValue("node-a").uploadTotal)
        assertEquals(202L, reloaded.records.value.getValue("node-a").downloadTotal)
        assertEquals(5L, reloaded.records.value.getValue("node-b").uploadTotal)

        // 改名/订阅更新不丢（按 ID 存储）
        assertEquals(setOf("node-a", "node-b"), reloaded.records.value.keys)

        reloaded.reset("node-a")
        assertEquals(0L, reloaded.records.value.getValue("node-a").uploadTotal)
        assertEquals(5L, reloaded.records.value.getValue("node-b").uploadTotal)

        reloaded.resetAll()
        assertEquals(0L, reloaded.records.value.getValue("node-b").uploadTotal)

        reloaded.addDeltas(mapOf("node-c" to Pair(7L, 8L)))
        reloaded.prune(setOf("node-a", "node-c"))
        assertEquals(setOf("node-a", "node-c"), reloaded.records.value.keys)
    }

    @Test
    fun remapMigratesTotalsMergesExistingTargetAndDropsOldKeys() {
        val dir = Files.createTempDirectory("node-traffic-remap").toFile()
        val file = File(dir, "node-traffic.json")
        val store = NodeTrafficStore(file, now = { 1000L })
        store.addDeltas(
            mapOf(
                "old-a" to Pair(10L, 20L),
                "new-a" to Pair(5L, 6L),
                "old-b" to Pair(1L, 2L),
                "keep" to Pair(3L, 4L),
                "dropped" to Pair(7L, 8L),
            ),
        )
        // new-a 自己也有累计（例如另一节点合并/目标键已有记录）：迁移必须累加而不是覆盖。
        store.remapProfileIds(
            idMap = mapOf("old-a" to "new-a", "old-b" to "new-b", "keep" to "keep"),
            removedIds = setOf("dropped"),
        )

        assertEquals(setOf("new-a", "new-b", "keep"), store.records.value.keys)
        assertNull(store.records.value["old-a"])
        assertFalse(store.records.value.containsKey("dropped"))
        val merged = store.records.value.getValue("new-a")
        assertEquals("new-a", merged.profileId)
        assertEquals(15L, merged.uploadTotal)
        assertEquals(26L, merged.downloadTotal)
        assertEquals(1L, store.records.value.getValue("new-b").uploadTotal)
        assertEquals(2L, store.records.value.getValue("new-b").downloadTotal)
        assertEquals(3L, store.records.value.getValue("keep").uploadTotal)

        // 迁移结果落盘，重启后仍在；旧键不复活。
        val reloaded = NodeTrafficStore(file, now = { 2000L })
        assertEquals(setOf("new-a", "new-b", "keep"), reloaded.records.value.keys)
        assertEquals(15L, reloaded.records.value.getValue("new-a").uploadTotal)
        assertEquals(26L, reloaded.records.value.getValue("new-a").downloadTotal)
    }

    @Test
    fun remapIsIdempotentAndEmptyInputKeepsRecords() {
        val dir = Files.createTempDirectory("node-traffic-idem").toFile()
        val store = NodeTrafficStore(File(dir, "node-traffic.json"), now = { 1000L })
        store.addDeltas(mapOf("old-a" to Pair(9L, 10L)))
        store.remapProfileIds(emptyMap(), emptySet())
        assertEquals(setOf("old-a"), store.records.value.keys)
        store.remapProfileIds(mapOf("old-a" to "new-a"))
        val once = store.records.value
        store.remapProfileIds(mapOf("old-a" to "new-a"))
        assertEquals(once, store.records.value)
        assertEquals(9L, store.records.value.getValue("new-a").uploadTotal)
        assertEquals(10L, store.records.value.getValue("new-a").downloadTotal)
    }

    @Test
    fun subscriptionRefreshMovesAccumulatedTrafficToNewDeterministicId() {
        fun node(name: String, password: String) = ProxyProfile(
            id = "tmp",
            type = Protocols.SHADOWSOCKS,
            name = name,
            server = "front.example.com",
            port = 8388,
            fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to password),
        )
        val subId = "sub-1"
        // 1.0.16 第五轮恢复原场景：同名改密码（上游轮换凭据）→ 确定性 id 变化，
        // 但仍按名称 + 非凭据连接指纹识别为同一节点，累计流量随 idMap 迁移到新 id。
        val oldProfiles = SubscriptionIds.remapForSubscription(subId, listOf(node("Front", "old-password")))
        val newProfiles = SubscriptionIds.remapForSubscription(subId, listOf(node("Front", "new-password")))
        val oldId = oldProfiles.single().id
        val newId = newProfiles.single().id
        assertNotEquals("同名改密码后订阅节点 id 必须改变", oldId, newId)
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, newProfiles)
        assertEquals("同名改密码仍必须迁移累计流量键", newId, idMap[oldId])

        val dir = Files.createTempDirectory("node-traffic-sub").toFile()
        val store = NodeTrafficStore(File(dir, "node-traffic.json"), now = { 1000L })
        store.addDeltas(mapOf(oldId to Pair(111L, 222L)))
        val newIds = newProfiles.map { it.id }.toSet()
        store.remapProfileIds(idMap, removedIds = oldProfiles.map { it.id }.toSet() - newIds)

        assertNull(store.records.value[oldId])
        assertTrue(store.records.value.containsKey(newId))
        assertEquals(111L, store.records.value.getValue(newId).uploadTotal)
        assertEquals(222L, store.records.value.getValue(newId).downloadTotal)
    }
}
