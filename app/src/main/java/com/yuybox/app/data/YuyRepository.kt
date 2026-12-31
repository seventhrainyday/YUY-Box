package com.yuybox.app.data

import android.util.Log
import androidx.room.withTransaction
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionLocalSync
import com.yuybox.core.model.SubscriptionReferenceCleanup
import com.yuybox.core.model.SubscriptionRefreshPolicy
import com.yuybox.core.model.SubscriptionRefreshReports
import com.yuybox.core.model.SubscriptionRemap
import com.yuybox.app.service.NodeTrafficStore
import com.yuybox.app.sub.SubscriptionUpdateStore
import com.yuybox.app.test.TcpProbeOutcome
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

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

    /** 最近一次节点删除/订阅刷新/去重事务内的引用清理报告（不落库，供 UI/日志展示）。 */
    private val referenceReports = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())

    /**
     * 1.0.16 第八轮：按订阅独立的刷新 warning 存储。全局单例会让刷新 B 覆盖 A 尚未展示的 warning
     * （多订阅警告互相覆盖），这里改为每订阅一份，并保留全局最近报告给删除/去重路径。
     */
    private val subscriptionReports = SubscriptionReferenceReportStore()
    // Room 提交与其后的 DataStore 迁移/报告发布同序；不持锁下载订阅。
    private val subscriptionCommitLock = Mutex()

    /**
     * 1.0.16 第三轮：最近订阅刷新产生/累积的「旧 id → remap 后新 id」映射（不落库）。
     * 供后台 Worker 与手动更新在刷新后判断选中节点是「同一节点 id 变了」还是真正被删，
     * 避免升级首刷换 id 时误弹「节点已删除已切换」通知。
     */
    private val lastReplaceIdMapRef =
        java.util.concurrent.atomic.AtomicReference<Map<String, String>>(emptyMap())

    override suspend fun countProfiles(subscriptionId: String): Int =
        profileDao.getAll().count { it.subscriptionId == subscriptionId }

    override suspend fun lastReferenceReport(): List<String> = referenceReports.get()

    /** 1.0.16 第八轮：按订阅读取刷新 warning（多订阅互不覆盖）。 */
    override suspend fun lastReferenceReportFor(subscriptionId: String): List<String> =
        subscriptionReports.forSubscription(subscriptionId)

    /** 最近订阅刷新累积的旧 id → 新 id 映射（无刷新时为空）。 */
    fun lastReplaceIdMap(): Map<String, String> = lastReplaceIdMapRef.get()

    /** 进程内节点流量库；兼容未通过构造注入的现有调用方，JVM 单测/初始化前返回 null。 */
    private fun trafficStore(): NodeTrafficStore? =
        nodeTrafficStore ?: runCatching { com.yuybox.app.YuyBoxApp.instance.nodeTrafficStore }.getOrNull()

    // All target writes run in Room transactions. A batch can share a stamp because keys include the ID.
    // Keep the high-water mark across deletion and wall-clock rollback while the engine is running.
    private var lastTargetStamp: Long? = null

    private suspend fun nextTargetStamp(): Long {
        val previous = lastTargetStamp ?: profileDao.latestTargetStamp() ?: 0L
        return maxOf(System.currentTimeMillis(), previous + 1L).also { lastTargetStamp = it }
    }

    // ---------- 解密读取 ----------
    private fun decodeProfile(entity: ProfileEntity): ProxyProfile {
        return try {
            AppJson.decodeFromString(ProxyProfile.serializer(), cipher.decrypt(entity.payload))
                .copy(latencyGeneration = entity.updatedAt)
        } catch (t: Throwable) {
            Log.w(TAG, LogRedactor.redact("profile ${entity.id} unreadable: ${t.javaClass.simpleName}"))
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
                .copy(latencyGeneration = entity.updatedAt)
        } catch (t: Throwable) {
            Log.w(TAG, LogRedactor.redact("profile ${entity.id} unreadable: ${t.javaClass.simpleName}"))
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

    /**
     * 规则 payload 用同一 [cipher] 加密落盘；旧版明文 payload 由 [SecretCipher.decrypt] 原样返回（兼容读取，
     * 由 [migratePlaintextRulePayloads] 一次性迁移为密文，不涉及数据库 schema 变更）。
     * 解码失败绝不静默丢弃：返回 unreadable 占位（禁用、UI 标记、WARN 日志），原密文不被覆盖。
     */
    private fun decodeRule(entity: RuleEntity): RouteRule {
        return try {
            AppJson.decodeFromString(RouteRule.serializer(), cipher.decrypt(entity.payload))
        } catch (t: Throwable) {
            Log.w(TAG, LogRedactor.redact("rule ${entity.id} unreadable: ${t.javaClass.simpleName}"))
            RouteRule(
                id = entity.id,
                type = RuleType.DOMAIN_SUFFIX,
                value = "",
                outbound = OutboundRefs.PROXY,
                enabled = false,
                sortOrder = entity.sortOrder,
                unreadable = true,
            )
        }
    }

    /**
     * 仅迁移旧版明文 JSON；所有已加密或损坏的条目保留原样。
     * 不改变表结构/不升 Room schemaVersion；返回迁移条数。失败条目跳过并保留原样。
     */
    suspend fun migratePlaintextRulePayloads(): Int {
        var migrated = 0
        for (entity in ruleDao.getAll()) {
            if (cipher.isEncrypted(entity.payload)) continue
            val readable = runCatching {
                AppJson.decodeFromString(RouteRule.serializer(), entity.payload)
            }.isSuccess
            if (!readable) continue
            val encrypted = runCatching { cipher.encrypt(entity.payload) }.getOrNull() ?: continue
            runCatching { ruleDao.upsert(entity.copy(payload = encrypted)) }
                .onSuccess { migrated++ }
        }
        return migrated
    }

    private fun decodeLatency(entity: LatencyEntity): LatencyRecord =
        LatencyRecord(
            profileId = entity.profileId,
            tcpMs = entity.tcpMs,
            urlMs = entity.urlMs,
            testedAt = entity.testedAt,
            failedAt = entity.failedAt,
            history = entity.historyCsv?.split(',')?.mapNotNull { it.trim().toIntOrNull() }.orEmpty(),
        )

    private fun invalidatedLatency(id: String, now: Long, historyCsv: String? = null) =
        LatencyEntity(id, tcpMs = null, urlMs = null, testedAt = now, historyCsv = historyCsv, failedAt = now)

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
            updatedAt = profile.latencyGeneration,
        )
    }

    private data class TargetWrite(val rows: List<ProxyProfile>, val invalidated: Set<String>)

    /** [previous] must include all potentially affected rows, even outside the edited subscription. */
    private suspend fun writeTargets(
        profiles: List<ProxyProfile>, now: Long, previous: Map<String, ProxyProfile>,
    ): TargetWrite {
        if (profiles.isEmpty()) return TargetWrite(emptyList(), emptySet())
        val invalidated = changedLatencyTargets(profiles, previous)
        val stamp = nextTargetStamp()
        val stamped = profiles.map { profile ->
            val generation = if (profile.id in invalidated) stamp else previous.getValue(profile.id).latencyGeneration
            profile.copy(latencyGeneration = generation)
        }
        profileDao.upsertAll(stamped.map(::profileEntity))
        if (invalidated.isNotEmpty()) {
            // Only the local generation changes on dependent nodes. Keep their encrypted payloads intact.
            val dependents = invalidated - profiles.mapTo(HashSet()) { it.id }
            dependents.chunked(900).forEach { profileDao.updateTargetStamp(it, stamp) }
            latencyDao.upsertAll(invalidated.map { invalidatedLatency(it, now) })
        }
        return TargetWrite(stamped, invalidated)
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
            payload = cipher.encrypt(AppJson.encodeToString(RouteRule.serializer(), rule.copy(unreadable = false))),
            sortOrder = rule.sortOrder,
        )

    // ---------- 响应式数据 ----------
    val profiles: Flow<List<ProxyProfile>> =
        profileDao.observeAll().map { list -> list.map(::decodeProfile) }.flowOn(Dispatchers.Default)

    val groups: Flow<List<ProxyGroup>> =
        groupDao.observeAll().map { list -> list.map(::decodeGroup) }.flowOn(Dispatchers.Default)

    val rules: Flow<List<RouteRule>> =
        ruleDao.observeAll().map { list -> list.map(::decodeRule) }.flowOn(Dispatchers.Default)

    val subscriptions: Flow<List<Subscription>> =
        subscriptionDao.observeAll().map { list -> list.map(::decodeSubscription) }.flowOn(Dispatchers.Default)

    val latencies: Flow<Map<String, LatencyRecord>> =
        latencyDao.observeAll().map { list -> list.associate { it.profileId to decodeLatency(it) } }
            .flowOn(Dispatchers.Default)

    // ---------- 快照读取（配置生成/备份/服务） ----------
    suspend fun snapshotProfiles(): List<ProxyProfile> = profileDao.getAll().map(::decodeProfile)
    suspend fun snapshotGroups(): List<ProxyGroup> = groupDao.getAll().map(::decodeGroup)
    suspend fun snapshotRules(): List<RouteRule> = ruleDao.getAll().map(::decodeRule)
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
     * 返回备份内重复 ID 的报告（重复项只保留首个，不静默覆盖）；调用方（ViewModel）在事务成功后写入设置；
     * 任何一步失败都会抛出，旧数据在事务回滚后保留。
     */
    suspend fun restoreAll(snapshot: RepoSnapshot, now: Long = System.currentTimeMillis()): List<String> {
        val reports = ArrayList<String>()
        fun <T> dedupe(items: List<T>, idOf: (T) -> String, label: String): List<T> {
            val seen = HashSet<String>()
            val out = ArrayList<T>()
            var duplicates = 0
            for (item in items) {
                val id = idOf(item)
                if (id.isNotBlank() && !seen.add(id)) {
                    duplicates++
                    continue
                }
                out += item
            }
            if (duplicates > 0) reports += "备份中 $label 有 $duplicates 个重复 ID，已只保留首个并跳过其余重复项"
            return out
        }
        val profiles = dedupe(snapshot.profiles, { it.id }, "节点")
        val groups = dedupe(snapshot.groups, { it.id }, "分组")
        val rulePlan = RestorePolicy.prepareRules(snapshot.rules)
        val rules = rulePlan.rows
        if (rulePlan.duplicates > 0) reports += "备份中规则有 ${rulePlan.duplicates} 个重复 ID，已只保留首个并跳过其余重复项"
        val subscriptions = dedupe(snapshot.subscriptions, { it.id }, "订阅")
        db.withTransaction {
            nextTargetStamp() // Seed the watermark before clearing the old database.
            profileDao.clearAll()
            groupDao.clearAll()
            ruleDao.clearAll()
            ruleDao.clearUndo()
            subscriptionDao.clearAll()
            latencyDao.clearAll()
            writeTargets(profiles.map { it.copy(updatedAt = now) }, now, emptyMap())
            if (groups.isNotEmpty()) {
                groupDao.upsertAll(groups.map { groupEntity(it) })
            }
            if (rules.isNotEmpty()) {
                ruleDao.upsertAll(rules.map { ruleEntity(it) })
            }
            if (subscriptions.isNotEmpty()) {
                subscriptionDao.upsertAll(subscriptions.map { subscriptionEntity(it) })
            }
        }
        // 1.0.16 第三轮：清掉旧备份/旧 id 的 remap 记录，避免删除/恢复后残留映射误判「同一节点」。
        lastReplaceIdMapRef.set(emptyMap())
        return reports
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
        val imported = profiles.map { profile ->
            profile.copy(
                id = profile.id.ifBlank { UUID.randomUUID().toString() },
                sortOrder = order++,
                createdAt = if (profile.createdAt == 0L) now else profile.createdAt,
                updatedAt = now,
            )
        }
        db.withTransaction {
            // Even an identical import reusing an ID starts a new measurement generation.
            val replaced = imported.mapTo(HashSet()) { it.id }
            val retained = profileDao.getAll().asSequence().filterNot { it.id in replaced }
                .mapNotNull(::decodeProfileOrNull).associateBy { it.id }
            writeTargets(imported, now, retained)
        }
    }

    suspend fun saveProfile(profile: ProxyProfile, now: Long = System.currentTimeMillis()) {
        val stamped = profile.copy(
            id = profile.id.ifBlank { UUID.randomUUID().toString() },
            createdAt = if (profile.createdAt == 0L) now else profile.createdAt,
            updatedAt = now,
        )
        db.withTransaction {
            val old = profileDao.get(stamped.id)?.let(::decodeProfileOrNull)
            // A cosmetic edit cannot invalidate other nodes. Avoid decrypting the entire list for it.
            val prior = if (old != null && old.sameLatencyTarget(stamped)) mapOf(old.id to old)
            else profileDao.getAll().asSequence().mapNotNull(::decodeProfileOrNull).associateBy { it.id }
            writeTargets(listOf(stamped), now, prior)
        }
    }

    suspend fun setProfileEnabled(id: String, enabled: Boolean) = db.withTransaction {
        val existing = profileDao.get(id)?.let(::decodeProfileOrNull) ?: return@withTransaction
        val decoded = existing.copy(enabled = enabled, updatedAt = System.currentTimeMillis())
        profileDao.upsert(profileEntity(decoded))
    }

    suspend fun cloneProfile(id: String): ProxyProfile? {
        val existing = profileDao.get(id) ?: return null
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
        // The freshly generated clone UUID has no existing dependents.
        return db.withTransaction { writeTargets(listOf(clone), clone.updatedAt, emptyMap()).rows.single() }
    }

    internal suspend fun deleteProfiles(confirmed: ConfirmedProfiles): Boolean {
        val cleanup = db.withTransaction {
            val current = snapshotProfiles()
            if (!confirmed.matches(current)) return@withTransaction null
            deleteProfilesInTransaction(confirmed.ids, current)
        } ?: return false
        publishDeletedProfiles(confirmed.ids, cleanup)
        return true
    }

    private suspend fun deleteProfilesInTransaction(ids: Set<String>, profiles: List<ProxyProfile>): SubscriptionReferenceCleanup.Result {
        nextTargetStamp()
        val remaining = profiles.filter { it.id !in ids }.associateBy { it.id }
        val groups = snapshotGroups()
        val rules = snapshotRules()
        val cleanup = SubscriptionReferenceCleanup.clean(
            removedProfileIds = ids,
            groups = groups,
            rules = rules,
            profiles = remaining.values.toList(),
            selectedProfileId = settingsRepository.current().selectedProfileId,
        )
        ids.chunked(900).forEach {
            profileDao.deleteByIds(it)
            latencyDao.deleteByIds(it)
        }
        val changedGroups = cleanup.groups.filterIndexed { i, g -> g != groups.getOrNull(i) }
        if (changedGroups.isNotEmpty()) groupDao.upsertAll(changedGroups.map(::groupEntity))
        val changedRules = cleanup.rules.filterIndexed { i, r -> r != rules.getOrNull(i) }
        if (changedRules.isNotEmpty()) ruleDao.upsertAll(changedRules.map(::ruleEntity))
        writeTargets(cleanup.profiles.filter { remaining[it.id] != it }, System.currentTimeMillis(), remaining)
        return cleanup
    }

    private suspend fun publishDeletedProfiles(ids: Set<String>, cleanup: SubscriptionReferenceCleanup.Result) {
        clearSelectedIfDeleted(ids)
        referenceReports.set(cleanup.reports)
        pruneNodeTraffic()
    }

    private suspend fun clearSelectedIfDeleted(deleted: Set<String>) {
        settingsRepository.update { settings ->
            if (settings.selectedProfileId in deleted) settings.copy(selectedProfileId = null) else settings
        }
    }

    /**
     * 持久化排序：把传入的 id 顺序写回 sortOrder（payload 与索引列一起更新，重启后保持）。
     * 传入全部节点时按传入顺序重编号；只传过滤后的部分节点时，仅重排这些 id 原本占用的槽位，
     * 其他节点保持原位，避免搜索/分组过滤下误写跨组顺序。
     */
    suspend fun reorderProfiles(orderedIds: List<String>) {
        if (orderedIds.isEmpty()) return
        db.withTransaction {
            val entities = profileDao.getAll()
            if (entities.isEmpty()) return@withTransaction
            val currentOrder = entities
                .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
                .map { it.id }
            val effectiveOrder = ProfileOrder.mergeSubset(currentOrder, orderedIds)
            val byId = entities.associateBy { it.id }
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
        val (ids, cleanup) = db.withTransaction {
            val profiles = snapshotProfiles()
            val seen = HashSet<String>()
            val duplicates = LinkedHashSet<String>()
            for (profile in profiles.sortedWith(compareBy({ it.sortOrder }, { it.createdAt }))) {
                val key = buildString {
                    append(profile.type).append('\u0001')
                    append(profile.server.lowercase()).append('\u0001')
                    append(profile.port).append('\u0001')
                    profile.fields.toSortedMap().forEach { (k, v) -> append(k).append('=').append(v).append('\u0002') }
                    append(profile.detourProfileId ?: "").append('\u0001').append(profile.groupId ?: "")
                }
                if (!seen.add(key)) duplicates += profile.id
            }
            if (duplicates.isEmpty()) return@withTransaction null
            duplicates to deleteProfilesInTransaction(duplicates, profiles)
        } ?: return 0
        publishDeletedProfiles(ids, cleanup)
        return ids.size
    }

    /** 批量重命名：可选查找替换 + 前后缀；返回修改的节点数。 */
    suspend fun renameProfiles(
        ids: Set<String>,
        find: String = "",
        replace: String = "",
        prefix: String = "",
        suffix: String = "",
        now: Long = System.currentTimeMillis(),
    ): Int = db.withTransaction {
        if (ids.isEmpty()) return@withTransaction 0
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
        changed
    }

    // ---------- 分组 ----------
    /** Compare the whole group so a health switch cannot overwrite an edit or recreate a deleted group. */
    internal suspend fun compareAndSetSelectorDefault(expected: ProxyGroup, memberId: String?): Boolean =
        db.withTransaction {
            val current = groupDao.getAll().firstOrNull { it.id == expected.id }?.let(::decodeGroup)
            if (current == null || current != expected || current.type != GroupType.SELECTOR) return@withTransaction false
            groupDao.upsert(groupEntity(current.copy(defaultMemberId = memberId)))
            true
        }

    suspend fun saveGroup(group: ProxyGroup, now: Long = System.currentTimeMillis()) {
        val existing = groupDao.getAll().firstOrNull { it.id == group.id }?.let(::decodeGroup)
        val memberIds = if (existing != null && existing.type != group.type) {
            snapshotProfiles().filter { it.groupId == group.id }.map { it.id }
        } else {
            emptyList()
        }
        val migrated = if (existing != null && existing.type != group.type) {
            com.yuybox.core.model.GroupTypeMigration.migrate(existing, group, memberIds)
        } else {
            group
        }
        val stamped = migrated.copy(
            id = migrated.id.ifBlank { UUID.randomUUID().toString() },
            createdAt = if (migrated.createdAt == 0L) now else migrated.createdAt,
        )
        groupDao.upsert(groupEntity(stamped))
    }

    suspend fun deleteGroup(groupId: String) {
        val groupSnapshot = groupDao.getAll().map(::decodeGroup)
        val cleaned = SubscriptionReferenceCleanup.removeGroupRefs(groupSnapshot, setOf(groupId))
        db.withTransaction {
            val groupProfiles = snapshotProfiles().filter { it.groupId == groupId }
            groupDao.deleteByIds(listOf(groupId))
            // 清链式组里引用被删分组的跳（否则生成配置时报 CHAIN_HOP_MISSING 悬空整条连接）。
            val allGroups = groupDao.getAll().map(::decodeGroup)
            val byId = allGroups.associateBy { it.id }
            val changedGroups = cleaned.first.filter { g ->
                g.id in byId && byId[g.id] != g
            }
            if (changedGroups.isNotEmpty()) groupDao.upsertAll(changedGroups.map(::groupEntity))
            if (groupProfiles.isNotEmpty()) {
                profileDao.upsertAll(groupProfiles.map { profileEntity(it.copy(groupId = null)) })
            }
            val rules = ruleDao.getAll()
            val affected = rules.mapNotNull { entity ->
                val rule = decodeRule(entity)
                if (rule.unreadable) return@mapNotNull null
                if (rule.outbound == OutboundRefs.group(groupId)) rule.copy(outbound = OutboundRefs.PROXY) else null
            }
            if (affected.isNotEmpty()) ruleDao.upsertAll(affected.map(::ruleEntity))
        }
        if (cleaned.second.isNotEmpty()) referenceReports.set(cleaned.second)
    }

    // ---------- 规则 ----------
    val ruleUndoAvailable: Flow<Boolean> = ruleDao.observeUndoAvailable()

    /** null means no undo point. An empty list is a valid undo back to a clean installation. */
    internal suspend fun ruleUndoSnapshot(): List<RouteRule>? {
        val chunks = ruleDao.undoChunks()
        if (chunks.isEmpty()) return null
        val encrypted = chunks.joinToString("") { it.ciphertext }
        check(cipher.isEncrypted(encrypted)) { "规则恢复点损坏" }
        return AppJson.decodeFromString(ListSerializer(RouteRule.serializer()), cipher.decrypt(encrypted))
    }

    /**
     * Verify the exact preview in the write transaction. A subscription sync or rule edit during a
     * resource download invalidates the preview. Never overwrite unreadable data with placeholders.
     */
    internal suspend fun commitRuleBatch(
        expected: RepoSnapshot,
        replacement: List<RouteRule>,
        restore: Boolean = false,
        stillAuthorized: () -> Boolean = { true },
    ) = db.withTransaction {
        val before = snapshotRules().sortedWith(compareBy({ it.sortOrder }, { it.id }))
        check(before.none { it.unreadable } && replacement.none { it.unreadable }) { "规则无法解密，请先恢复数据" }
        check(before == expected.rules.sortedWith(compareBy({ it.sortOrder }, { it.id })) &&
            snapshotProfiles().sortedBy { it.id } == expected.profiles.sortedBy { it.id } &&
            snapshotGroups().sortedBy { it.id } == expected.groups.sortedBy { it.id } &&
            snapshotSubscriptions().associate { it.id to it.enabled } == expected.subscriptions.associate { it.id to it.enabled }
        ) { "预览后规则、节点、分组或订阅已更改，请重新预览" }
        check(replacement.all { it.id.isNotBlank() } && replacement.distinctBy { it.id }.size == replacement.size) {
            "规则 ID 无效，已取消写入"
        }
        val undo = ruleUndoSnapshot()
        if (restore) check(undo == replacement) { "恢复点已变化，请重新预览" }
        ruleDao.clearUndo()
        if (!restore) {
            val encoded = AppJson.encodeToString(ListSerializer(RouteRule.serializer()), before)
            val chunks = cipher.encrypt(encoded).chunked(128 * 1024).mapIndexed { index, chunk -> RuleUndoChunk(index, chunk) }
            ruleDao.saveUndo(chunks)
        }
        ruleDao.clearAll()
        if (replacement.isNotEmpty()) ruleDao.upsertAll(replacement.map(::ruleEntity))
        check(stillAuthorized()) { "应用已锁定或设置已更改，已取消写入" }
    }

    suspend fun saveRule(rule: RouteRule) {
        val existing = ruleDao.getAll().firstOrNull { it.id == rule.id }
        if (existing != null && decodeRule(existing).unreadable) {
            // 占位规则（解码失败）绝不能被保存覆盖原密文。
            Log.w(TAG, LogRedactor.redact("refusing to overwrite unreadable rule ${rule.id}"))
            return
        }
        ruleDao.upsert(ruleEntity(rule))
    }

    suspend fun deleteRules(ids: Set<String>) {
        if (ids.isNotEmpty()) ruleDao.deleteByIds(ids.toList())
    }

    suspend fun reorderRules(orderedIds: List<String>) {
        if (orderedIds.isEmpty()) return
        val entities = ruleDao.getAll()
        if (entities.isEmpty()) return
        // 单一事实源：payload 内 sortOrder 与索引列必须同时写回（与 reorderProfiles 双写一致），
        // 否则生成器（读 payload）、DAO 排序（读列）与 UI 列表会出现三套不同顺序。
        // 只传过滤后的部分 id 时仅重排这些 id 原占的槽位，未列出的规则保持原位。
        val currentOrder = entities.sortedWith(compareBy({ it.sortOrder }, { it.id })).map { it.id }
        val effectiveOrder = ProfileOrder.mergeSubset(currentOrder, orderedIds)
        val byId = entities.associateBy { it.id }
        db.withTransaction {
            effectiveOrder.forEachIndexed { index, id ->
                val entity = byId[id] ?: return@forEachIndexed
                val decoded = decodeRule(entity)
                if (decoded.unreadable) {
                    // payload 无法解析：只更新索引列，绝不能用占位数据重写 payload。
                    if (entity.sortOrder != index) ruleDao.upsert(entity.copy(sortOrder = index))
                    return@forEachIndexed
                }
                if (decoded.sortOrder != index || entity.sortOrder != index) {
                    ruleDao.upsert(ruleEntity(decoded.copy(sortOrder = index)))
                }
            }
        }
    }

    // ---------- 订阅 ----------
    suspend fun saveSubscription(subscription: Subscription) {
        db.withTransaction { upsertSubscriptionClearingCache(subscription) }
    }

    override suspend fun updateSubscription(subscription: Subscription) {
        db.withTransaction {
            val current = snapshotSubscriptions().firstOrNull { it.id == subscription.id } ?: return@withTransaction
            // UI 编辑只覆盖用户字段，不能用旧草稿抹掉刚刚提交的条件缓存和刷新报告。
            val edited = current.copy(
                name = subscription.name, url = subscription.url, enabled = subscription.enabled,
                autoUpdate = subscription.autoUpdate, intervalHours = subscription.intervalHours,
                updateViaProxy = subscription.updateViaProxy,
            )
            subscriptionDao.upsert(subscriptionEntity(SubscriptionRefreshPolicy.clearedConditionalCacheOnUrlChange(current.url, edited)))
        }
    }

    override suspend fun commitRefresh(
        expected: Subscription,
        profiles: List<ProxyProfile>?,
        now: Long,
        metadata: (List<String>) -> Subscription,
    ): Boolean = subscriptionCommitLock.withLock {
        val token = SubscriptionRefreshPolicy.UpdateToken.of(expected)
        var replacement: Replacement? = null
        var committedMetadata: Subscription? = null
        val committed = db.withTransaction {
            val current = snapshotSubscriptions().firstOrNull { it.id == expected.id }
            if (!token.matches(current)) return@withTransaction false
            check(profiles == null || current?.pendingLocalSync == null) { "Previous subscription synchronization must finish first" }
            replacement = profiles?.let { replaceInTransaction(expected.id, it, now) }
            val metadataUpdate = metadata(replacement?.report.orEmpty())
            val pending = replacement?.localSync?.copy(warningAfterReplay = metadataUpdate.lastError)
                ?: current?.pendingLocalSync
            val updated = metadataUpdate.copy(pendingLocalSync = pending)
            check(updated.id == expected.id)
            subscriptionDao.upsert(subscriptionEntity(updated))
            committedMetadata = updated
            true
        }
        if (committed) {
            com.yuybox.app.sub.SubscriptionPostCommit.run(checkNotNull(committedMetadata)) {
                if (replacement != null) replayPendingLocalSyncLocked(expected.id)
            }
        }
        committed
    }

    private data class Replacement(
        val profiles: List<ProxyProfile>,
        val report: List<String>,
        val localSync: SubscriptionLocalSync,
    )

    override suspend fun replayPendingLocalSync(subscriptionId: String) = subscriptionCommitLock.withLock {
        replayPendingLocalSyncLocked(subscriptionId)
    }

    private suspend fun replayPendingLocalSyncLocked(subscriptionId: String) {
        val subscription = snapshotSubscriptions().firstOrNull { it.id == subscriptionId } ?: return
        val pending = subscription.pendingLocalSync ?: return
        com.yuybox.app.sub.SubscriptionLocalSyncReplay.run(
            pending = pending,
            migrateSelection = { before, after ->
                settingsRepository.update { latest ->
                    if (latest.selectedProfileId == before) latest.copy(selectedProfileId = after) else latest
                }
            },
            migrateTraffic = { sync ->
                if (sync.idMap.isNotEmpty() || sync.removedIds.isNotEmpty()) {
                    checkNotNull(trafficStore()) { "Node traffic storage unavailable for committed synchronization" }
                        .replaySubscriptionRemap(subscriptionId, sync.operationId, sync.idMap, sync.removedIds)
                }
            },
            publishReports = { sync ->
                SubscriptionRefreshWarningPipeline.publish(subscriptionId, sync.reports, subscriptionReports, referenceReports)
                if (sync.idMap.isNotEmpty()) lastReplaceIdMapRef.set(lastReplaceIdMapRef.get() + sync.idMap)
            },
            acknowledge = {
                db.withTransaction {
                    val latest = snapshotSubscriptions().firstOrNull { it.id == subscriptionId }
                    if (latest?.pendingLocalSync?.operationId == pending.operationId) {
                        subscriptionDao.upsert(subscriptionEntity(latest.copy(
                            pendingLocalSync = null, lastError = pending.warningAfterReplay,
                        )))
                    }
                }
            },
        )
    }

    /** 改 URL 必须清掉旧 ETag/Last-Modified：旧条件缓存对新地址无效，可能拿到 304 掩盖节点未更新。 */
    private suspend fun upsertSubscriptionClearingCache(subscription: Subscription) {
        val existing = subscriptionDao.getAll().firstOrNull { it.id == subscription.id }?.let(::decodeSubscription)
        val toSave = if (existing != null) {
            SubscriptionRefreshPolicy.clearedConditionalCacheOnUrlChange(existing.url, subscription.copy(pendingLocalSync = existing.pendingLocalSync))
        } else {
            subscription
        }
        subscriptionDao.upsert(subscriptionEntity(toSave))
    }

    /**
     * 用新解析出的节点列表替换某个订阅的节点（事务）：只删除该订阅名下节点，
     * 绝不触碰手动节点或其他订阅；失败时事务回滚，旧节点保留。
     * - 保留本地定制（名称/enabled/tags/engineOverride/groupId/detour/sortOrder），只合并远端字段；
     *   detour 按 [ProxyProfile.detourSource] 区分来源：订阅下发（UPSTREAM）跟随上游更新、
     *   本地手动（LOCAL）保留、用户显式清空（CLEARED）刷新不复活（1.0.16 第四轮）；
     * - 消失的旧节点在事务内清理规则/链/detour/选中引用（改指/移除并报告），不留下悬空连接；
     * - 同目标的延迟历史与累计流量随 idMap 迁移到新确定性 id，新标签须重新测速。
     */
    override suspend fun replaceSubscriptionProfiles(
        subscriptionId: String,
        profiles: List<ProxyProfile>,
        now: Long,
    ): List<ProxyProfile> = subscriptionCommitLock.withLock {
        replayPendingLocalSyncLocked(subscriptionId)
        val replacement = db.withTransaction {
            val current = checkNotNull(snapshotSubscriptions().firstOrNull { it.id == subscriptionId }) { "订阅已删除" }
            val replaced = replaceInTransaction(subscriptionId, profiles, now)
            subscriptionDao.upsert(subscriptionEntity(current.copy(
                pendingLocalSync = replaced.localSync.copy(warningAfterReplay = current.lastError),
            )))
            replaced
        }
        replayPendingLocalSyncLocked(subscriptionId)
        replacement.profiles
    }

    private suspend fun replaceInTransaction(
        subscriptionId: String,
        profiles: List<ProxyProfile>,
        now: Long,
    ): Replacement {
        // 解析器生成的 detourProfileId 指向同批节点的随机 UUID；改确定性 id 时同步重映射，
        // 并让 ID 哈希纳入 detour 目标（审计残留修复第 2 项）。
        val remapped = com.yuybox.core.model.SubscriptionIds.remapForSubscription(subscriptionId, profiles)
        val (oldProfiles, otherProfilesSnapshot) = snapshotProfiles().partition { it.subscriptionId == subscriptionId }
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, remapped)
        val oldIds = oldProfiles.map { it.id }.toSet()
        val oldById = oldProfiles.associateBy { it.id }
        val oldIdByNewId = HashMap<String, String>()
        for ((oldId, newId) in idMap) oldIdByNewId.putIfAbsent(newId, oldId)
        val newIds = remapped.mapTo(HashSet()) { it.id }
        // 本次刷新中真正消失的旧订阅节点：只有它作为 detour 目标时才允许清除；
        // 指向手动节点/其他订阅的 detour 不属于本订阅（1.0.16 #5a）必须原样保留。
        val removedOldIds = oldIds - idMap.keys
        // 本地定制合并：上游同名节点保留用户的改名/禁用状态/分组/标签/内核覆盖/detour/排序；
        // detour 来源（UPSTREAM/LOCAL/CLEARED/LEGACY）决定上游更新、本地保留还是清空不复活。
        val merged = remapped.map { remote ->
            val old = oldIdByNewId[remote.id]?.let { oldById[it] }
            SubscriptionRefreshPolicy.mergeLocalCustomization(remote, old, idMap, newIds, removedOldIds)
        }
        // 1.0.16 第五轮：存量 LEGACY detour 被保守冻结时，若远端 detour 已与本地不同，
        // 产出可迁移提示（编辑页可一键「采用上游 / 标记为本地 / 清除」）。
        // 1.0.16 第六轮：服务端身份字段（publicKey/peerPublicKey/hostKey）不是客户端凭据，
        // 上游变化时不会继承本地定制；必须产出 warning（写 referenceReports → UI 警告/日志），不得静默。
        // 1.0.16 第七轮：歧义拒绝映射（同端点多个仅凭据不同的节点 / 多候选争同一新节点）时本地定制不会继承
        // （见 SubscriptionRemap.buildProfileIdMap 的 credentialOnlyAmbiguous）；必须产出 warning，不许静默丢。
        // 1.0.16 第八轮：以上 warning 的组装统一走纯函数 [SubscriptionRefreshReports.build]（便于行为测试），
        // 并在事务内与引用清理报告合并；结果按 subscriptionId 独立保存，多订阅互不覆盖。
        // 消失的旧节点：扫描规则/链/detour/选中引用并在事务内改指/移除/报告。
        val orderMap = SubscriptionSortOrder.assign(oldProfiles, idMap, merged, otherProfilesSnapshot.map { it.sortOrder })
        val oldLatencies = latencyDao.getAll().associateBy { it.profileId }
        val selectedBefore = settingsRepository.current().selectedProfileId
        val selectedIsChain = selectedBefore != null &&
            groupDao.getAll().map(::decodeGroup).any { it.id == selectedBefore && it.type == GroupType.CHAIN }
        val cleanupSelected = if (selectedIsChain) null else selectedBefore
        val (finalProfiles, report) = run {
            nextTargetStamp()
            profileDao.deleteBySubscription(subscriptionId)
            val allGroups = groupDao.getAll().map(::decodeGroup)
            // CHAIN members + 分组 defaultMemberId 一起随 idMap 迁移，不留悬空旧 id。
            val remappedGroups = SubscriptionRemap.remapChainGroups(allGroups, idMap)
            val allRules = ruleDao.getAll().mapNotNull(::decodeRule)
            val remappedRules = SubscriptionRemap.remapRules(allRules, idMap)
            val otherProfiles = otherProfilesSnapshot
            val remappedOthers = SubscriptionRemap.remapProfileDetours(otherProfiles, idMap)
            val cleanup = SubscriptionReferenceCleanup.clean(
                removedProfileIds = removedOldIds,
                groups = remappedGroups,
                rules = remappedRules,
                profiles = merged + remappedOthers,
                selectedProfileId = cleanupSelected,
            )
            val cleanupById = cleanup.profiles.associateBy { it.id }
            val prepared = merged.mapIndexed { index, mergedProfile ->
                val profile = cleanupById[mergedProfile.id] ?: mergedProfile
                profile.copy(
                    subscriptionId = subscriptionId,
                    source = ProfileSource.SUBSCRIPTION,
                    sortOrder = orderMap[profile.id] ?: index,
                    createdAt = if (profile.createdAt == 0L) now else profile.createdAt,
                    updatedAt = now,
                )
            }
            // Stamp the entire refresh in one pass: the detour and its dependents may belong to
            // different subscriptions, and the remap can edit both ends of an edge together.
            val finalOthers = remappedOthers.map { p -> cleanupById[p.id] ?: p }
            val changedOthers = finalOthers.filterIndexed { i, p -> p != otherProfiles.getOrNull(i) }
            val retained = (otherProfiles + oldProfiles.filter { it.id in newIds }).associateBy { it.id }
            val written = writeTargets(prepared + changedOthers, now, retained)
            val finalMerged = written.rows.take(prepared.size)
            val groupByIdBefore = allGroups.associateBy { it.id }
            val changedGroups = cleanup.groups.filter { g -> groupByIdBefore[g.id] != g }
            if (changedGroups.isNotEmpty()) groupDao.upsertAll(changedGroups.map(::groupEntity))
            val ruleByIdBefore = allRules.associateBy { it.id }
            val changedRules = cleanup.rules.filter { r -> ruleByIdBefore[r.id] != r }
            if (changedRules.isNotEmpty()) ruleDao.upsertAll(changedRules.map(::ruleEntity))
            // A remapped ID has a new engine tag. Preserve chart history for an unchanged target,
            // but leave its current reading empty until the new tag has been measured.
            for (updated in finalMerged) {
                val oldId = oldIdByNewId[updated.id] ?: continue
                if (oldId == updated.id || updated.id in oldIds) continue
                val old = oldById[oldId] ?: continue
                val history = oldLatencies[oldId]?.historyCsv ?: continue
                if (old.sameLatencyTarget(updated) && updated.detourProfileId?.trim() !in written.invalidated) {
                    latencyDao.upsert(invalidatedLatency(updated.id, now, history))
                }
            }
            (oldIds - newIds).chunked(900).forEach { latencyDao.deleteByIds(it) }
            finalMerged to SubscriptionRefreshWarningPipeline.generate(
                oldProfiles = oldProfiles,
                remapped = remapped,
                idMap = idMap,
                cleanupReports = cleanup.reports,
            )
        }
        val selectedToMigrate = cleanupSelected?.takeIf { it in oldIds && idMap[it] != it }
        return Replacement(finalProfiles, report, SubscriptionLocalSync(
            operationId = UUID.randomUUID().toString(),
            selectedBefore = selectedToMigrate,
            selectedAfter = selectedToMigrate?.let { idMap[it] },
            idMap = idMap,
            removedIds = oldIds - finalProfiles.mapTo(HashSet()) { it.id },
            reports = report,
        ))
    }

    /**
     * 订阅节点 id 由订阅 + 全部连接要素确定：同一节点（协议/服务器/端口/全部 fields 排序后）
     * 更新后 id 稳定，便于保留当前选中节点；任何字段变化（含传输、TLS、SNI、证书 pin 等）
     * 都会得到新 id，避免不同节点因只比较 uuid/password 而撞 id 互相覆盖。
     */
    fun deterministicSubscriptionProfileId(subscriptionId: String, profile: ProxyProfile): String =
        com.yuybox.core.model.SubscriptionIds.profileId(subscriptionId, profile)

    suspend fun deleteSubscription(subscriptionId: String) = subscriptionCommitLock.withLock {
        val (affectedIds, cleanup) = db.withTransaction {
            val profiles = snapshotProfiles()
            val affectedIds = profiles.filter { it.subscriptionId == subscriptionId }.map { it.id }.toSet()
            val cleanup = SubscriptionReferenceCleanup.clean(
                removedProfileIds = affectedIds,
                groups = groupDao.getAll().map(::decodeGroup),
                rules = ruleDao.getAll().mapNotNull(::decodeRule),
                profiles = profiles.filter { it.id !in affectedIds },
                selectedProfileId = settingsRepository.current().selectedProfileId,
            )
            nextTargetStamp()
            profileDao.deleteBySubscription(subscriptionId)
            subscriptionDao.deleteById(subscriptionId)
            val allGroups = groupDao.getAll().map(::decodeGroup)
            val changedGroups = cleanup.groups.filterIndexed { i, g -> g != allGroups.getOrNull(i) }
            if (changedGroups.isNotEmpty()) groupDao.upsertAll(changedGroups.map(::groupEntity))
            val allRules = ruleDao.getAll().mapNotNull(::decodeRule)
            val changedRules = cleanup.rules.filterIndexed { i, r -> r != allRules.getOrNull(i) }
            if (changedRules.isNotEmpty()) ruleDao.upsertAll(changedRules.map(::ruleEntity))
            val remaining = snapshotProfiles().associateBy { it.id }
            writeTargets(cleanup.profiles.filter { remaining[it.id] != it }, System.currentTimeMillis(), remaining)
            latencyDao.deleteOrphans()
            affectedIds to cleanup
        }
        clearSelectedIfDeleted(affectedIds)
        referenceReports.set(cleanup.reports)
        // 1.0.16 第八轮：删除订阅同时清掉其 warning 记录，避免同 id 重建后读到旧报告。
        subscriptionReports.removeSubscription(subscriptionId)
        pruneNodeTrafficLocked()
    }

    /** Keep pending outbox source records until their durable remap has completed. */
    suspend fun pruneNodeTraffic() = subscriptionCommitLock.withLock {
        pruneNodeTrafficLocked()
    }

    private suspend fun pruneNodeTrafficLocked() {
        val store = trafficStore() ?: return
        val valid = snapshotProfiles().mapTo(HashSet()) { it.id }
        snapshotSubscriptions().forEach { subscription ->
            subscription.pendingLocalSync?.let { valid.addAll(it.idMap.keys) }
        }
        store.prune(valid)
    }

    // ---------- 延迟 ----------
    // Each encrypted payload changes on a rewrite, even if a row is deleted and recreated with
    // identical fields and timestamps. Keep the exact rows in memory only while the probe runs.
    internal class TcpTarget(val profile: ProfileEntity, val subscription: SubscriptionEntity?)

    internal suspend fun tcpTarget(expected: ProxyProfile): TcpTarget? = db.withTransaction {
        val profile = profileDao.get(expected.id) ?: return@withTransaction null
        if (profile.subscriptionId != expected.subscriptionId || decodeProfileOrNull(profile) != expected) {
            return@withTransaction null
        }
        val subscription = expected.subscriptionId?.let { subscriptionDao.get(it) }
        if (!expected.eligibleForProbe(subscription?.let(::decodeSubscription))) return@withTransaction null
        TcpTarget(profile, subscription)
    }

    private class StaleProbe : Exception()

    internal suspend fun recordTcpLatency(
        target: TcpTarget, outcome: TcpProbeOutcome, current: () -> Boolean,
    ): Boolean = try {
        db.withTransaction {
            val id = target.profile.id
            if (!current() || profileDao.get(id) != target.profile ||
                target.subscription?.let { subscriptionDao.get(it.id) != it } == true) return@withTransaction false
            val existing = latencyDao.get(id)
            val ms = (outcome as? TcpProbeOutcome.Ok)?.ms
            val history = (existing?.let(::decodeLatency)?.history.orEmpty() + listOfNotNull(ms)).takeLast(HISTORY_SIZE)
            // The health check uses testedAt to age the URL result. A TCP probe cannot refresh it.
            val url = existing?.urlMs?.takeUnless { outcome == TcpProbeOutcome.ProtectFailed }
            val testedAt = existing?.testedAt?.takeIf { url != null }
                ?: maxOf(existing?.testedAt ?: 0L, System.currentTimeMillis())
            // Ordinary TCP errors leave a measured URL intact. Only invalidate live URL replays
            // when no usable result survives. A later TCP success retains the original barrier.
            val failedAt = if (ms == null && url == null) testedAt else existing?.failedAt ?: 0L
            if (!current()) return@withTransaction false
            latencyDao.upsert(LatencyEntity(id, ms, url, testedAt, history.joinToString(","), failedAt))
            if (!current()) throw StaleProbe() // Roll back if superseded during the write.
            true
        }
    } catch (_: StaleProbe) {
        false
    }

    internal suspend fun recordUrlLatency(
        profileId: String, ms: Int?, now: Long, current: (ProxyProfile) -> Boolean,
    ): Boolean = try {
        db.withTransaction {
            val profile = profileDao.get(profileId)?.let(::decodeProfileOrNull) ?: return@withTransaction false
            if (!current(profile)) return@withTransaction false
            val subscription = profile.subscriptionId?.let { subscriptionDao.get(it) }?.let(::decodeSubscription)
            if (!profile.eligibleForProbe(subscription)) return@withTransaction false
            val existing = latencyDao.get(profileId)?.let(::decodeLatency) ?: LatencyRecord(profileId, null, null, 0L)
            val next = existing.withUrlSample(ms, now, HISTORY_SIZE) ?: return@withTransaction false
            latencyDao.upsert(
                LatencyEntity(
                    profileId = profileId,
                    tcpMs = next.tcpMs,
                    urlMs = next.urlMs,
                    testedAt = next.testedAt,
                    failedAt = next.failedAt,
                    historyCsv = next.history.joinToString(","),
                ),
            )
            if (!current(profile)) throw StaleProbe()
            true
        }
    } catch (_: StaleProbe) {
        false
    }

    suspend fun clearLatencies(ids: Set<String>?) {
        if (ids == null) {
            latencyDao.deleteOrphans()
        } else if (ids.isNotEmpty()) {
            db.withTransaction {
                val now = System.currentTimeMillis()
                val reset = profileDao.getAll().filter { it.id in ids }.map { invalidatedLatency(it.id, now) }
                if (reset.isNotEmpty()) latencyDao.upsertAll(reset)
                latencyDao.deleteOrphans()
            }
        }
    }

    companion object {
        private const val TAG = "YuyRepository"
        private const val HISTORY_SIZE = 20
    }
}

/**
 * 1.0.16 第十轮追加审计：订阅刷新 warning 的生成与发布（YuyRepository 与集成测试共用）。
 *
 * YuyRepository 依赖 Room，JVM 单测无法直接实例化；把「报告生成 + 全局/按订阅发布」抽成纯函数后，
 * 生产事务与测试 fake repository 调用同一实现，避免测试绕过生产生成路径手工塞 warning 字符串。
 */
object SubscriptionRefreshWarningPipeline {
    /** 与 YuyRepository.replaceSubscriptionProfiles 事务内使用的报告生成完全一致。 */
    fun generate(
        oldProfiles: List<ProxyProfile>,
        remapped: List<ProxyProfile>,
        idMap: Map<String, String>,
        cleanupReports: List<String>,
    ): List<String> = SubscriptionRefreshReports.build(
        oldProfiles = oldProfiles,
        remapped = remapped,
        idMap = idMap,
        cleanupReports = cleanupReports,
    )

    /** 事务提交后发布报告：全局最近报告 + 按订阅独立存储（多订阅互不覆盖）。 */
    fun publish(
        subscriptionId: String,
        report: List<String>,
        store: SubscriptionReferenceReportStore,
        globalReports: java.util.concurrent.atomic.AtomicReference<List<String>>,
    ) {
        globalReports.set(report)
        store.setForSubscription(subscriptionId, report)
    }

    /** 测试/单次调用便捷入口：生成并发布，返回生成的报告。 */
    fun generateAndPublish(
        subscriptionId: String,
        oldProfiles: List<ProxyProfile>,
        remapped: List<ProxyProfile>,
        idMap: Map<String, String>,
        cleanupReports: List<String>,
        store: SubscriptionReferenceReportStore,
        globalReports: java.util.concurrent.atomic.AtomicReference<List<String>>,
    ): List<String> {
        val report = generate(oldProfiles, remapped, idMap, cleanupReports)
        publish(subscriptionId, report, store, globalReports)
        return report
    }
}
