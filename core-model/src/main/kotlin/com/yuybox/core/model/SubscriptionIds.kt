package com.yuybox.core.model

import java.util.UUID

/**
 * 订阅节点 id：由订阅 + 全部连接要素（协议、名称、服务器、端口、全部 fields 排序后、detour 目标）确定。
 * 任何字段变化都会得到新 id，避免不同节点因只比较 uuid/password 而撞 id 互相覆盖。
 * 名称纳入哈希：同一连接但不同名称的两条节点不再被静默合并成同一条（各自保留，UI 可见）。
 * 旧版 id 不含名称：升级首刷的旧 id → 新 id 迁移由 [SubscriptionRemap.buildProfileIdMap]
 * 按连接指纹（协议 + 服务器 + 端口 + 非凭据 fields，忽略名称）完成，保住本地定制。
 * 1.0.16 第五轮：上游轮换 password/uuid/psk 等凭据时确定性 id 会变，但连接指纹不含凭据，
 * 仍按唯一候选把旧 id 迁移到新 id（selected/groups/defaultMember/detour/traffic 一起迁移）。
 * 1.0.16 第六轮：凭据字段补上 username/pluginOpts；publicKey/peerPublicKey/hostKey 属服务端身份，
 * **不**算凭据（上游变化不迁移、要提示）；同端点仅凭据区分的多节点改名互换时不得按名称串配（宁可不迁移）。
 */
object SubscriptionIds {
    /**
     * @param detourRef detour 目标的稳定引用（默认 profile.detourProfileId）。
     *   在 [remapForSubscription] 中会传入目标节点重映射后的稳定 id，保证订阅刷新时 id 不随随机 UUID 漂移。
     */
    fun profileId(subscriptionId: String, profile: ProxyProfile, detourRef: String? = profile.detourProfileId): String {
        val fields = profile.fields.entries
            .sortedBy { it.key }
            .joinToString("\u0002") { "${it.key}\u0003${it.value}" }
        val detour = detourRef?.trim().orEmpty()
        val name = profile.name.trim()
        val raw = "sub\u0001$subscriptionId\u0001${profile.type.lowercase()}\u0001$name\u0001${profile.server.lowercase()}" +
            "\u0001${profile.port}\u0001$fields\u0001detour\u0003$detour"
        return "s-" + UUID.nameUUIDFromBytes(raw.toByteArray(Charsets.UTF_8)).toString()
    }

    /**
     * 订阅落库时重映射 id 与 detourProfileId（审计残留修复第 2 项）。
     * 解析器给链式节点分配的 detourProfileId 指向同一批节点里的随机 UUID；
     * 改为确定性 id 后必须把引用同步改成目标节点的新 id，否则配置生成时 detour 会指向不存在的出站。
     */
    fun remapForSubscription(subscriptionId: String, profiles: List<ProxyProfile>): List<ProxyProfile> {
        if (profiles.isEmpty()) return profiles
        val byOldId = profiles.associateBy { it.id }
        // 没有 detour 的基础 id（用于环/缺失引用时的稳定回退）
        val baseIds = profiles.associate { it.id to profileId(subscriptionId, it, detourRef = null) }
        val resolved = HashMap<String, String>()

        fun resolve(oldId: String, visiting: MutableSet<String>): String {
            resolved[oldId]?.let { return it }
            val profile = byOldId[oldId] ?: return oldId
            val targetOld = profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() && byOldId.containsKey(it) }
            val detourRef: String? = when {
                targetOld == null -> null
                targetOld == oldId -> baseIds[oldId]
                !visiting.add(targetOld) -> baseIds[targetOld]
                else -> resolve(targetOld, visiting).also { visiting.remove(targetOld) }
            }
            val newId = profileId(subscriptionId, profile, detourRef = detourRef)
            resolved[oldId] = newId
            return newId
        }

        for (profile in profiles) resolve(profile.id, mutableSetOf(profile.id))

        return profiles.map { profile ->
            val oldDetour = profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
            val newDetour = oldDetour?.let { old ->
                val targetNew = resolved[old]
                if (targetNew != null) targetNew
                else byOldId[old]?.let { profileId(subscriptionId, it, detourRef = null) }
                    ?: old
            }
            profile.copy(
                id = resolved.getValue(profile.id),
                detourProfileId = newDetour,
            )
        }
    }
}
