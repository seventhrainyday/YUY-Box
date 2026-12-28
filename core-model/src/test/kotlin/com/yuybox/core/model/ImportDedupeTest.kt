package com.yuybox.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F 线 31：导入节点按连接参数去重、添加订阅按 URL 去重（纯 JVM）。 */
class ImportDedupeTest {
    private fun profile(
        id: String = "x",
        name: String = "node",
        type: String = Protocols.VLESS,
        server: String = "example.com",
        port: Int = 443,
        fields: Map<String, String> = mapOf(FieldKeys.UUID to "11111111-2222-3333-4444-555555555555"),
    ) = ProxyProfile(id = id, type = type, name = name, server = server, port = port, fields = fields)

    @Test
    fun importSkipsProfilesWithSameConnectionAsExisting() {
        val existing = listOf(profile(id = "old", name = "我的改名", server = "example.com", port = 443))
        val incoming = listOf(
            profile(id = "new", name = "上游名称", server = "EXAMPLE.com", port = 443), // 同连接（大小写/名称无关）
            profile(id = "n2", name = "另一节点", server = "other.example.com", port = 443),
        )
        val (kept, skipped) = ProfileImportDedupe.filter(existing, incoming)
        assertEquals(1, skipped)
        assertEquals(1, kept.size)
        assertEquals("other.example.com", kept.first().server)
    }

    @Test
    fun importSkipsDuplicatesInsideSameBatch() {
        val incoming = listOf(profile(id = "a", name = "A"), profile(id = "b", name = "B"))
        val (kept, skipped) = ProfileImportDedupe.filter(emptyList(), incoming)
        assertEquals(1, skipped)
        assertEquals(listOf("a"), kept.map { it.id })
    }

    @Test
    fun importKeepsNodesDifferingInAnyFieldPortOrProtocol() {
        val base = profile(id = "a")
        val otherPort = base.copy(id = "b", port = 8443)
        val otherType = base.copy(id = "c", type = Protocols.TROJAN)
        val otherField = base.copy(id = "d", fields = base.fields + (FieldKeys.SNI to "sni.example.com"))
        assertTrue(ProfileImportDedupe.connectionKey(base) != ProfileImportDedupe.connectionKey(otherPort))
        assertTrue(ProfileImportDedupe.connectionKey(base) != ProfileImportDedupe.connectionKey(otherType))
        assertTrue(ProfileImportDedupe.connectionKey(base) != ProfileImportDedupe.connectionKey(otherField))
        val (kept, skipped) = ProfileImportDedupe.filter(emptyList(), listOf(base, otherPort, otherType, otherField))
        assertEquals(0, skipped)
        assertEquals(4, kept.size)
    }

    @Test
    fun subscriptionDedupeFindsSameUrlAfterTrim() {
        val existing = Subscription(id = "s1", name = "已有", url = "https://sub.example.com/a")
        val list = listOf(existing, Subscription(id = "s2", name = "另一个", url = "https://sub.example.com/b"))
        val dup = SubscriptionDedupe.duplicateOf(list, "  https://sub.example.com/a  ")
        assertNotNull(dup)
        assertEquals("s1", dup?.id)
        assertNull(SubscriptionDedupe.duplicateOf(list, "https://sub.example.com/c"))
        assertNull(SubscriptionDedupe.duplicateOf(list, "   "))
    }
}
