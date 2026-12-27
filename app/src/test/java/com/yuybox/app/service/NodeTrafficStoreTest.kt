package com.yuybox.app.service

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NodeTrafficStoreTest {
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
}
