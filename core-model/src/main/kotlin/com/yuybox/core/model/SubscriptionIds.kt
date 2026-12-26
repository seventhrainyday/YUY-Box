package com.yuybox.core.model

import java.util.UUID

/**
 * 订阅节点 id：由订阅 + 全部连接要素（协议、服务器、端口、全部 fields 排序后）确定。
 * 任何字段变化都会得到新 id，避免不同节点因只比较 uuid/password 而撞 id 互相覆盖。
 */
object SubscriptionIds {
    fun profileId(subscriptionId: String, profile: ProxyProfile): String {
        val fields = profile.fields.entries
            .sortedBy { it.key }
            .joinToString("\u0002") { "${it.key}\u0003${it.value}" }
        val raw = "sub\u0001$subscriptionId\u0001${profile.type.lowercase()}\u0001${profile.server.lowercase()}" +
            "\u0001${profile.port}\u0001$fields"
        return "s-" + UUID.nameUUIDFromBytes(raw.toByteArray(Charsets.UTF_8)).toString()
    }
}
