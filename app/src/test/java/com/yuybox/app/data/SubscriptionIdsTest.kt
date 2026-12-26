package com.yuybox.app.data

import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.SubscriptionIds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 审计第 9 项：订阅去重 ID 必须纳入全部 fields，避免不同节点互相覆盖。 */
class SubscriptionIdsTest {
    private fun profile(fields: Map<String, String>) = ProxyProfile(
        id = "ignored",
        type = "vless",
        name = "node",
        server = "example.com",
        port = 443,
        fields = fields,
    )

    @Test
    fun sameServerAndSecretDifferentTransportGetDifferentIds() {
        val a = profile(mapOf("uuid" to "11111111-2222-3333-4444-555555555555", "network" to "ws", "path" to "/a"))
        val b = profile(mapOf("uuid" to "11111111-2222-3333-4444-555555555555", "network" to "ws", "path" to "/b"))
        assertNotEquals(SubscriptionIds.profileId("sub", a), SubscriptionIds.profileId("sub", b))
    }

    @Test
    fun fieldOrderDoesNotChangeIdButValuesDo() {
        val a = profile(mapOf("uuid" to "11111111-2222-3333-4444-555555555555", "sni" to "a.example.com", "path" to "/x"))
        val b = profile(mapOf("path" to "/x", "sni" to "a.example.com", "uuid" to "11111111-2222-3333-4444-555555555555"))
        assertEquals(SubscriptionIds.profileId("sub", a), SubscriptionIds.profileId("sub", b))
        val c = profile(mapOf("uuid" to "11111111-2222-3333-4444-555555555555", "sni" to "b.example.com", "path" to "/x"))
        assertNotEquals(SubscriptionIds.profileId("sub", a), SubscriptionIds.profileId("sub", c))
    }
}
