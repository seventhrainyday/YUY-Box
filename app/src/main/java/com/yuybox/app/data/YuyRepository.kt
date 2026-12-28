package com.yuybox.app.data

import android.util.Log
import androidx.room.withTransaction
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionRemap
import com.yuybox.app.service.NodeTrafficStore
import com.yuybox.app.sub.SubscriptionUpdateStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.util.UUID

data class LatencyRecord(
    val profileId: String,
    val tcpMs: Int?,
    val urlMs: Int?,
    val testedAt: Long,
    /** 最近若干次延迟（毫秒），用于延迟历史小图。 */
    val history: List<Int> = emptyList(),
)

data class RepoSnapshot(
    val profiles: List<ProxyProfile> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RouteRule> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
)

/**
 * 节点/分组/规则/订阅/延迟的统一仓库。Room 只负责存储与响应式查询；
 * payload 字段加密保存，明文列只作排序与快速索引。
 */
class YuyRepository(
    private val db: AppDatabase,
    private val cipher: SecretCipher,
    private val settingsRepository: SettingsRepository,
    private val nodeTrafficStore: NodeTrafficStore? = null,
) : SubscriptionUpdateStore {
    private val profileDao = db.profileDao()
    private val groupDao = db.groupDao()
    private val ruleDao = db.ruleDao()
    private val subscriptionDao = db.subscriptionDao()
    private val latencyDao = db.latencyDao()

    /** 进程内节点流量库；兼容未通过构造注入的现有调用方，JVM 单测/初始化前返回 null。 */
    private fun trafficStore(): NodeTrafficStore? =
        nodeTrafficStore ?: runCatching { com.yuybox.app.YuyBoxApp.instance.nodeTrafficStore }.getOrNull()

    // ---------- 解密读取 ----------
    private fun decodeProfile(entity: ProfileEntity): ProxyProfile {
        return try {
            AppJson.decodeFromString(ProxyProfile.serializer(), cipher.decrypt(entity.payload))
        } catch (t: Throwable) {
            Log.w(TAG, "profile ${entity.id} unreadable: ${t.javaClass.simpleName}")
            ProxyProfile(
                id = entity.id,
                type = entity.type,
                name = entity.name,
                enabled = false,
                unsupportedReason = "本地数据无法解密（密钥可能已变更），该节点已禁用",
            )
        }
    }

    private fun decodeProfileOrNull(entity: ProfileEntity): ProxyProfile? =
        try {
            AppJson.decodeFromString(ProxyProfile.serializer(), cipher.decrypt(entity.payload))
        } catch (t: Throwable) {
            Log.w(TAG, "profile ${entity.id} unreadable: ${t.javaClass.simpleName}")
            null
        }

    private fun decodeGroup(entity: GroupEntity): ProxyGroup {
        return try {
            AppJson.decodeFromString(ProxyGroup.serializer(), cipher.decrypt(entity.payload))
        } catch (t: Throwable) {
            ProxyGroup(id = entity.id, name = entity.name, type = GroupType.FOLDER)
        }
    }

    private fun decodeSubscription(entity: SubscriptionEntity): Subscription {
        return try {
            AppJson.decodeFromString(Subscription.serializer(), cipher.decrypt(entity.payload))
        } catch (t: Throwable) {
            Subscription(id = entity.id, name = entity.name, url = "", lastError = "本地数据无法解密")
        }
    }

    private fun decodeRule(entity: RuleEntity): RouteRule? {
        return try {
            AppJson.decodeFromString(RouteRule.serializer(), entity.payload)
        } catch (t: Throwable) {
            null
        }
    }

    private fun decodeLatency(entity: LatencyEntity): LatencyRecord =
        LatencyRecord(
            profileId = entity.profileId,
            tcpMs = entity.tcpMs,
            urlMs = entity.urlMs,
            testedAt = entity.testedAt,
            history = entity.historyCsv?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty(),
        )

    // ---------- 加密写入 ----------
    private fun profileEntity(profile: ProxyProfile): ProfileEntity {
        val payload = AppJson.encodeToString(ProxyProfile.serializer(), profile)
        return ProfileEntity(
            id = profile.id,
            payload = cipher.encrypt(payload),
            name = profile.name,
            type = profile.type,
            sortOrder = profile.sortOrder,
            groupId = profile.groupId,
            subscriptionId = profile.subscriptionId,
            updatedAt = System.currentTimeMillis(),
        )
    }

    private fun groupEntity(group: ProxyGroup): GroupEntity =
        GroupEntity(
            id = group.id,
            payload = cipher.encrypt(AppJson.encodeToString(ProxyGroup.serializer(), group)),
            name = group.name,
            sortOrder = group.sortOrder,
        )

    private fun subscriptionEntity(subscription: Subscription): SubscriptionEntity =
        SubscriptionEntity(
            id = subscription.id,
            payload = cipher.encrypt(AppJson.encodeToString(Subscription.serializer(), subscription)),
            name = subscription.name,
            lastUpdatedAt = subscription.lastUpdatedAt,
        )

    private fun ruleEntity(rule: RouteRule): RuleEntity =
        RuleEntity(
            id = rule.id,
            payload = AppJson.encodeToString(RouteRule.serializer(), rule),
            sortOrder = rule.sortOrder,
        )

    // ---------- 响应式数据 ----------
    val profiles: Flow<List<ProxyProfile>> =
        profileDao.observeAll().map { list -> list.map(::decodeProfile) }.flowOn(Dispatchers.Default)

    val groups: Flow<List<ProxyGroup>> =
        groupDao.observeAll().map { list -> list.map(::decodeGroup) }.flowOn(Dispatchers.Default)

    val rules: Flow<List<RouteRule>> =
        ruleDao.observeAll().map { list -> list.mapNotNull(::decodeRule) }.flowOn(Dispatchers.Default)

    val subscriptions: Flow<List<Subscription>> =
        subscriptionDao.observeAll().map { list -> list.map(::decodeSubscription) }.flowOn(Dispatchers.Default)

    val latencies: Flow<Map<String, LatencyRecord>> =
        latencyDao.observeAll().map { list -> list.associate { it.profileId to decodeLatency(it) } }
            .flowOn(Dispatchers.Default)

    // ---------- 快照读取（配置生成/备份/服务） ----------
    suspend fun snapshotProfiles(): List<ProxyProfile> = profileDao.getAll().map(::decodeProfile)
    suspend fun snapshotGroups(): List<ProxyGroup> = groupDao.getAll().map(::decodeGroup)
    suspend fun snapshotRules(): List<RouteRule> = ruleDao.getAll().mapNotNull(::decodeRule)
    override suspend fun snapshotSubscriptions(): List<Subscription> =
        subscriptionDao.getAll().map(::decodeSubscription)

    /** 一次性读取全部节点延迟（健康检查故障转移按延迟挑选候选；仅内存快照，不写库）。 */
    suspend fun snapshotLatencies(): Map<String, LatencyRecord> =
        latencyDao.getAll().associate { it.profileId to decodeLatency(it) }

    suspend fun snapshot(): RepoSnapshot = RepoSnapshot(
        profiles = snapshotProfiles(),
        groups = snapshotGroups(),
        rules = snapshotRules(),
        subscriptions = snapshotSubscriptions(),
    )

    /**
     * 恢复备份：单事务清空并写入节点/分组/规则/订阅与延迟缓存。
     * 调用方（ViewModel）在事务成功后写入设置；任何一步失败都会抛出，旧数据在事务回滚后保留。
     */
    suspend fun restoreAll(snapshot: RepoSnapshot, now: Long = System.currentTimeMillis()) {
        db.withTransaction {
            profileDao.clearAll()
            groupDao.clearAll()
            ruleDao.clearAll()
            subscriptionDao.clearAll()
            latencyDao.clearAll()
            if (snapshot.profiles.isNotEmpty()) {
                profileDao.upsertAll(snapshot.profiles.map { profileEntity(it.copy(updatedAt = now)) })
            }
            if (snapshot.groups.isNotEmpty()) {
                groupDao.upsertAll(snapshot.groups.map { groupEntity(it) })
            }
            if (snapshot.rules.isNotEmpty()) {
                ruleDao.upsertAll(snapshot.rules.map { ruleEntity(it) })
            }
            if (snapshot.subscriptions.isNotEmpty()) {
                subscriptionDao.upsertAll(snapshot.subscriptions.map { subscriptionEntity(it) })
            }
        }
    }

    // ---------- 节点 ----------
    suspend fun nextTopSortOrder(count: Int): Int {
        val min = profileDao.minSortOrder()
        return if (min == null) 0 else min - count
    }

    /** 批量导入：按传入顺序排在列表顶部。 */
    suspend fun insertProfiles(profiles: List<ProxyProfile>, now: Long = System.currentTimeMillis()) {
        if (profiles.isEmpty()) return
        var order = nextTopSortOrder(profiles.size)
        val entities = profiles.map { profile ->
            val stamped = profile.copy(
                id = profile.id.ifBlank { UUID.randomUUID().toString() },
                sortOrder = order++,
                createdAt = if (profile.createdAt == 0L) now else profile.createdAt,
                updatedAt = now,
            )
            profileEntity(stamped)
        }
        profileDao.upsertAll(entities)
    }

    suspend fun saveProfile(profile: ProxyProfile, now: Long = System.currentTimeMillis()) {
        val stamped = profile.copy(
            id = profile.id.ifBlank { UUID.randomUUID().toString() },
            createdAt = if (profile.createdAt == 0L) now else profile.createdAt,
            updatedAt = now,
        )
        profileDao.upsert(profileEntity(stamped))
    }

    suspend fun setProfileEnabled(id: String, enabled: Boolean) {
        val existing = profileDao.getAll().firstOrNull { it.id == id } ?: return
        val decoded = decodeProfile(existing).copy(enabled = enabled, updatedAt = System.currentTimeMillis())
        profileDao.upsert(profileEntity(decoded))
    }

    suspend fun cloneProfile(id: String): ProxyProfile? {
        val existing = profileDao.getAll().firstOrNull { it.id == id } ?: return null
        val decoded = decodeProfile(existing)
        val clone = decoded.copy(
            id = UUID.randomUUID().toString(),
            name = decoded.name + " (copy)",
            source = ProfileSource.MANUAL,
            subscriptionId = null,
            sortOrder = nextTopSortOrder(1),
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
        )
        profileDao.upsert(profileEntity(clone))
        return clone
    }

    suspend fun deleteProfiles(ids: Set<String>) {
        if (ids.isEmpty()) return
        val idList = ids.toList()
        db.withTransaction {
            profileDao.deleteByIds(idList)
            latencyDao.deleteByIds(idList)
        }
        clearSelectedIfDeleted(ids)
        clearDetoursIfDeleted(ids)
        pruneNodeTraffic()
    }

    private suspend fun clearSelectedIfDeleted(deleted: Set<String>) {
        settingsRepository.update { settings ->
            if (settings.selectedProfileId in deleted) settings.copy(selectedProfileId = null) else settings
        }
    }

    private suspend fun clearDetoursIfDeleted(deleted: Set<String>) {
        val all = snapshotProfiles()
        val affected = all.filter { it.detourProfileId in deleted }
        if (affected.isEmpty()) return
        profileDao.upsertAll(affected.map { profileEntity(it.copy(detourProfileId = null)) })
    }

    /**
     * 持久化排序：把传入的 id 顺序写回 sortOrder（payload 与索引列一起更新，重启后保持）。
     * 传入全部节点时按传入顺序重编号；只传过滤后的部分节点时，仅重排这些 id 原本占用的槽位，
     * 其他节点保持原位，避免搜索/分组过滤下误写跨组顺序。
     */
    suspend fun reorderProfiles(orderedIds: List<String>) {
        if (orderedIds.isEmpty()) return
        val entities = profileDao.getAll()
        if (entities.isEmpty()) return
        val currentOrder = entities
            .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
            .map { it.id }
        val effectiveOrder = ProfileOrder.mergeSubset(currentOrder, orderedIds)
        val byId = entities.associateBy { it.id }
        db.withTransaction {
            effectiveOrder.forEachIndexed { index, id ->
                val entity = byId[id] ?: return@forEachIndexed
                val decodedOrNull = decodeProfileOrNull(entity)
                if (decodedOrNull == null) {
                    // 1.0.14 #8：解密失败节点只更新排序列，绝不能用占位符重写 payload（会覆盖原始密文）。
                    if (entity.sortOrder != index) profileDao.upsert(entity.copy(sortOrder = index))
                    return@forEachIndexed
                }
                if (decodedOrNull.sortOrder != index || entity.sortOrder != index) {
                    profileDao.upsert(profileEntity(decodedOrNull.copy(sortOrder = index)))
                }
            }
        }
    }

    /** 按连接参数去重（忽略名称/标签/排序/id），保留每组第一个，返回删除数量。 */
    suspend fun dedupeProfiles(): Int {
        val profiles = snapshotProfiles().sortedWith(compareBy({ it.sortOrder }, { it.createdAt }))
        val seen = HashSet<String>()
        val duplicates = ArrayList<String>()
        for (profile in profiles) {
            val key = buildString {
                append(profile.type).append('\u0001')
                append(profile.server.lowercase()).append('\u0001')
                append(profile.port).append('\u0001')
                profile.fields.toSortedMap().forEach { (k, v) -> append(k).append('=').append(v).append('\u0002') }
                append(profile.detourProfileId ?: "").append('\u0001').append(profile.groupId ?: "")
            }
            if (!seen.add(key)) duplicates += profile.id
        }
        if (duplicates.isNotEmpty()) {
            db.withTransaction {
                profileDao.deleteByIds(duplicates)
                latencyDao.deleteByIds(duplicates)
            }
            clearSelectedIfDeleted(duplicates.toSet())
            pruneNodeTraffic()
        }
        return duplicates.size
    }

    /** 批量重命名：可选查找替换 + 前后缀；返回修改的节点数。 */
    suspend fun renameProfiles(
        ids: Set<String>,
        find: String = "",
        replace: String = "",
        prefix: String = "",
        suffix: String = "",
        now: Long = System.currentTimeMillis(),
    ): Int {
        if (ids.isEmpty()) return 0
        val targets = snapshotProfiles().filter { it.id in ids }
        var changed = 0
        val updated = targets.mapNotNull { profile ->
            var newName = profile.name
            if (find.isNotEmpty()) newName = newName.replace(find, replace)
            newName = prefix + newName + suffix
            if (newName == profile.name) return@mapNotNull null
            changed++
            profile.copy(name = newName, updatedAt = now)
        }
        if (updated.isNotEmpty()) profileDao.upsertAll(updated.map(::profileEntity))
        return changed
    }

    // ---------- 分组 ----------
    suspend fun saveGroup(group: ProxyGroup, now: Long = System.currentTimeMillis()) {
        val stamped = group.copy(
            id = group.id.ifBlank { UUID.randomUUID().toString() },
            createdAt = if (group.createdAt == 0L) now else group.createdAt,
        )
        groupDao.upsert(groupEntity(stamped))
    }

    suspend fun deleteGroup(groupId: String) {
        val groupProfiles = snapshotProfiles().filter { it.groupId == groupId }
        db.withTransaction {
            groupDao.deleteByIds(listOf(groupId))
            if (groupProfiles.isNotEmpty()) {
                profileDao.upsertAll(groupProfiles.map { profileEntity(it.copy(groupId = null)) })
            }
            val rules = ruleDao.getAll()
            val affected = rules.mapNotNull { entity ->
                val rule = decodeRule(entity) ?: return@mapNotNull null
                if (rule.outbound == OutboundRefs.group(groupId)) rule.copy(outbound = OutboundRefs.PROXY) else null
            }
            if (affected.isNotEmpty()) ruleDao.upsertAll(affected.map(::ruleEntity))
        }
    }

    // ---------- 规则 ----------
    suspend fun saveRule(rule: RouteRule) {
        ruleDao.upsert(ruleEntity(rule))
    }

    suspend fun deleteRules(ids: Set<String>) {
        if (ids.isNotEmpty()) ruleDao.deleteByIds(ids.toList())
    }

    suspend fun reorderRules(orderedIds: List<String>) {
        orderedIds.forEachIndexed { index, id -> ruleDao.updateSortOrder(id, index) }
    }

    // ---------- 订阅 ----------
    suspend fun saveSubscription(subscription: Subscription) {
        subscriptionDao.upsert(subscriptionEntity(subscription))
    }

    override suspend fun updateSubscription(subscription: Subscription) {
        subscriptionDao.upsert(subscriptionEntity(subscription))
    }

    /**
     * 用新解析出的节点列表替换某个订阅的节点（事务）：只删除该订阅名下节点，
     * 绝不触碰手动节点或其他订阅；失败时事务回滚，旧节点保留。
     */
    override suspend fun replaceSubscriptionProfiles(
        subscriptionId: String,
        profiles: List<ProxyProfile>,
        now: Long,
    ): List<ProxyProfile> {
        // 解析器生成的 detourProfileId 指向同批节点的随机 UUID；改确定性 id 时同步重映射，
        // 并让 ID 哈希纳入 detour 目标（审计残留修复第 2 项）。
        val remapped = com.yuybox.core.model.SubscriptionIds.remapForSubscription(subscriptionId, profiles)
        val oldProfiles = snapshotProfiles().filter { it.subscriptionId == subscriptionId }
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        val oldIds = oldProfiles.map { it.id }.toSet()
        val otherSortOrders = snapshotProfiles().filter { it.subscriptionId != subscriptionId }.map { it.sortOrder }
        val orderMap = SubscriptionSortOrder.assign(oldProfiles, idMap, remapped, otherSortOrders)
        db.withTransaction {
            profileDao.deleteBySubscription(subscriptionId)
            val entities = remapped.mapIndexed { index, profile ->
                profileEntity(
                    profile.copy(
                        subscriptionId = subscriptionId,
                        source = ProfileSource.SUBSCRIPTION,
                        sortOrder = orderMap[profile.id] ?: index,
                        createdAt = if (profile.createdAt == 0L) now else profile.createdAt,
                        updatedAt = now,
                    ),
                )
            }
            if (entities.isNotEmpty()) profileDao.upsertAll(entities)
            if (idMap.isNotEmpty()) {
                // 订阅刷新后保留 CHAIN 组跳引用、规则 profile:<old>、其他节点 detour 引用。
                val allGroups = groupDao.getAll().map(::decodeGroup)
                val remappedGroups = SubscriptionRemap.remapChainGroups(allGroups, idMap)
                val changedGroups = remappedGroups.filterIndexed { index, group -> group != allGroups[index] }
                if (changedGroups.isNotEmpty()) groupDao.upsertAll(changedGroups.map(::groupEntity))

                val allRules = ruleDao.getAll().mapNotNull(::decodeRule)
                val remappedRules = SubscriptionRemap.remapRules(allRules, idMap)
                val changedRules = remappedRules.filterIndexed { index, rule -> rule != allRules[index] }
                if (changedRules.isNotEmpty()) ruleDao.upsertAll(changedRules.map(::ruleEntity))

                val otherProfiles = profileDao.getAll()
                    .filter { it.subscriptionId != subscriptionId }
                    .map(::decodeProfile)
                val remappedOthers = SubscriptionRemap.remapProfileDetours(otherProfiles, idMap)
                val changedOthers = remappedOthers.filterIndexed { index, p -> p != otherProfiles[index] }
                if (changedOthers.isNotEmpty()) profileDao.upsertAll(changedOthers.map(::profileEntity))
            }
        }
        // 订阅刷新换确定性 id：累计流量随 idMap 迁移到新 id（旧键删除、目标键已有记录则合并），
        // 刷新后消失的旧节点记录一并清理；手动节点/其他订阅记录不受影响。
        val newIds = remapped.mapTo(HashSet()) { it.id }
        val removedIds = oldIds - newIds
        if (idMap.isNotEmpty() || removedIds.isNotEmpty()) {
            trafficStore()?.remapProfileIds(idMap, removedIds)
        }
        if (oldIds.isNotEmpty()) {
            val settings = settingsRepository.current()
            val selectedId = settings.selectedProfileId
            // 选中项是 CHAIN 组 id 时保持不变（组 id 不随订阅刷新变化，即使恰好与旧节点 id 同名也优先按链组处理）。
            val selectedIsChain = selectedId != null &&
                snapshotGroups().any { it.id == selectedId && it.type == GroupType.CHAIN }
            if (!selectedIsChain) {
                val newSelected = SubscriptionRemap.remapSelected(
                    selectedProfileId = selectedId,
                    idMap = idMap,
                    replacedOldIds = oldIds,
                    fallbackId = remapped.firstOrNull()?.id,
                )
                if (newSelected != selectedId) {
                    settingsRepository.update { it.copy(selectedProfileId = newSelected) }
                }
            }
        }
        return remapped
    }

    /**
     * 订阅节点 id 由订阅 + 全部连接要素确定：同一节点（协议/服务器/端口/全部 fields 排序后）
     * 更新后 id 稳定，便于保留当前选中节点；任何字段变化（含传输、TLS、SNI、证书 pin 等）
     * 都会得到新 id，避免不同节点因只比较 uuid/password 而撞 id 互相覆盖。
     */
    fun deterministicSubscriptionProfileId(subscriptionId: String, profile: ProxyProfile): String =
        com.yuybox.core.model.SubscriptionIds.profileId(subscriptionId, profile)

    suspend fun deleteSubscription(subscriptionId: String) {
        val affectedIds = snapshotProfiles()
            .filter { it.subscriptionId == subscriptionId }
            .map { it.id }
            .toSet()
        db.withTransaction {
            profileDao.deleteBySubscription(subscriptionId)
            subscriptionDao.deleteById(subscriptionId)
        }
        latencyDao.deleteOrphans()
        if (affectedIds.isNotEmpty()) clearSelectedIfDeleted(affectedIds)
        pruneNodeTraffic()
    }

    /** 删除节点/订阅、去重后清理已不存在的 profileId 的累计流量记录。 */
    private suspend fun pruneNodeTraffic() {
        val store = trafficStore() ?: return
        val valid = snapshotProfiles().map { it.id }.toSet()
        store.prune(valid)
    }

    // ---------- 延迟 ----------
    suspend fun recordTcpLatency(profileId: String, ms: Int?, now: Long = System.currentTimeMillis()) {
        val existing = latencyDao.get(profileId)
        val history = (existing?.let(::decodeLatency)?.history.orEmpty() + listOfNotNull(ms)).takeLast(HISTORY_SIZE)
        latencyDao.upsert(
            LatencyEntity(
                profileId = profileId,
                tcpMs = ms,
                urlMs = existing?.urlMs,
                testedAt = now,
                historyCsv = history.joinToString(","),
            ),
        )
    }

    suspend fun recordUrlLatency(profileId: String, ms: Int?, now: Long = System.currentTimeMillis()) {
        val existing = latencyDao.get(profileId)
        val history = (existing?.let(::decodeLatency)?.history.orEmpty() + listOfNotNull(ms)).takeLast(HISTORY_SIZE)
        latencyDao.upsert(
            LatencyEntity(
                profileId = profileId,
                tcpMs = existing?.tcpMs,
                urlMs = ms,
                testedAt = now,
                historyCsv = history.joinToString(","),
            ),
        )
    }

    suspend fun clearLatencies(ids: Set<String>?) {
        if (ids == null) {
            latencyDao.deleteOrphans()
        } else if (ids.isNotEmpty()) {
            latencyDao.deleteByIds(ids.toList())
        }
    }

    companion object {
        private const val TAG = "YuyRepository"
        private const val HISTORY_SIZE = 20
    }
}
