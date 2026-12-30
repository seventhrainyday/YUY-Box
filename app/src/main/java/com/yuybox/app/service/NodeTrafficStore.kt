package com.yuybox.app.service

import com.yuybox.core.model.AppJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.io.FileOutputStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

@Serializable
private data class NodeTrafficSnapshot(
    val formatVersion: Int,
    val records: Map<String, NodeTrafficRecord>,
    val completedSubscriptionSyncs: Map<String, String> = emptyMap(),
)

@Serializable
data class NodeTrafficRecord(
    val profileId: String,
    val uploadTotal: Long = 0L,
    val downloadTotal: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * 订阅刷新换 id 时的累计流量迁移纯逻辑（可单测）：
 * - idMap: oldProfileId -> newProfileId；旧键迁移到新键并删除旧键；
 * - 目标键已有记录（如多个旧节点映射到同一新 id，或新 id 自身已有累计）时合并累加，
 *   updatedAt 取较新值；
 * - removedIds: 本次刷新后消失且没有映射目标的旧节点 id，清理其记录；
 * - 未出现在 idMap/removedIds 的键（手动节点/其他订阅）原样保留。
 */
internal fun migrateNodeTrafficRecords(
    records: Map<String, NodeTrafficRecord>,
    idMap: Map<String, String>,
    removedIds: Set<String> = emptySet(),
): Map<String, NodeTrafficRecord> {
    if (records.isEmpty() || (idMap.isEmpty() && removedIds.isEmpty())) return records
    val updated = LinkedHashMap<String, NodeTrafficRecord>()
    for ((id, rec) in records) {
        val target = idMap[id]?.takeIf { it.isNotBlank() }
        if (target == null && id in removedIds) continue
        val destination = target ?: id
        val source = if (rec.profileId == destination) rec else rec.copy(profileId = destination)
        val existing = updated[destination]
        updated[destination] = if (existing == null) {
            source
        } else {
            NodeTrafficRecord(
                profileId = destination,
                uploadTotal = existing.uploadTotal + source.uploadTotal,
                downloadTotal = existing.downloadTotal + source.downloadTotal,
                updatedAt = maxOf(existing.updatedAt, source.updatedAt),
            )
        }
    }
    return updated
}

/**
 * 节点累计流量落盘（files/node-traffic.json），key=profileId：
 * 跨会话/重启/切内核保留，订阅更新或改名不丢：订阅刷新改确定性 id 时由
 * [remapProfileIds] 把旧 profileId 的累计迁移到新 id；删节点/删订阅时由 prune() 清理。
 */
class NodeTrafficStore(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
    private var completedSubscriptionSyncs: Map<String, String> = emptyMap()
    private var loadFailure: Exception? = null
    private val _records = MutableStateFlow<Map<String, NodeTrafficRecord>>(emptyMap())
    val records: StateFlow<Map<String, NodeTrafficRecord>> = _records.asStateFlow()

    init {
        _records.value = load()
    }

    @Synchronized
    fun addDeltas(deltas: Map<String, Pair<Long, Long>>) {
        if (deltas.isEmpty()) return
        val timestamp = now()
        val updated = _records.value.toMutableMap()
        var changed = false
        for ((profileId, delta) in deltas) {
            if (profileId.isBlank()) continue
            val du = delta.first.coerceAtLeast(0L)
            val dd = delta.second.coerceAtLeast(0L)
            if (du == 0L && dd == 0L) continue
            val old = updated[profileId] ?: NodeTrafficRecord(profileId)
            updated[profileId] = old.copy(
                uploadTotal = old.uploadTotal + du,
                downloadTotal = old.downloadTotal + dd,
                updatedAt = timestamp,
            )
            changed = true
        }
        if (!changed) return
        _records.value = updated
        persist(updated)
    }

    @Synchronized
    fun reset(profileId: String) {
        val old = _records.value[profileId] ?: return
        val updated = _records.value + (profileId to old.copy(uploadTotal = 0L, downloadTotal = 0L, updatedAt = now()))
        _records.value = updated
        persist(updated)
    }

    @Synchronized
    fun resetAll() {
        val updated = _records.value.mapValues { (_, rec) -> rec.copy(uploadTotal = 0L, downloadTotal = 0L, updatedAt = now()) }
        _records.value = updated
        persist(updated)
    }

    @Synchronized
    fun prune(validProfileIds: Set<String>) {
        val updated = _records.value.filterKeys { it in validProfileIds }
        if (updated.size == _records.value.size) return
        _records.value = updated
        persist(updated)
    }

    /**
     * 订阅刷新导致节点 profileId 变化时迁移累计流量：
     * 旧键迁移/合并到新键后删除；removedIds 为刷新后消失的旧节点 id（清理）；
     * 映射与清理均幂等，没有实际变化时不落盘。
     */
    @Synchronized
    fun remapProfileIds(idMap: Map<String, String>, removedIds: Set<String> = emptySet()) {
        if (idMap.isEmpty() && removedIds.isEmpty()) return
        val updated = migrateNodeTrafficRecords(_records.value, idMap, removedIds)
        if (updated == _records.value) return
        persistStrict(updated)
        _records.value = updated
    }

    /** The receipt and totals share one atomic write, so a Room outbox replay cannot double-migrate. */
    @Synchronized
    fun replaySubscriptionRemap(
        subscriptionId: String,
        operationId: String,
        idMap: Map<String, String>,
        removedIds: Set<String>,
    ) {
        loadFailure?.let { throw IllegalStateException("Cannot migrate unreadable node traffic", it) }
        if (completedSubscriptionSyncs[subscriptionId] == operationId) return
        val updated = migrateNodeTrafficRecords(_records.value, idMap, removedIds)
        val receipts = completedSubscriptionSyncs + (subscriptionId to operationId)
        persistStrict(updated, receipts)
        completedSubscriptionSyncs = receipts
        _records.value = updated
    }

    private fun load(): Map<String, NodeTrafficRecord> = runCatching {
        if (!file.isFile) return@runCatching emptyMap()
        val text = file.readText()
        val version = AppJson.parseToJsonElement(text).jsonObject["formatVersion"] as? JsonPrimitive
        val map = if (version?.intOrNull != null) {
            val snapshot = AppJson.decodeFromString(NodeTrafficSnapshot.serializer(), text)
            check(snapshot.formatVersion == 1) { "Unsupported node traffic format" }
            completedSubscriptionSyncs = snapshot.completedSubscriptionSyncs
            snapshot.records
        } else AppJson.decodeFromString(
            MapSerializer(String.serializer(), NodeTrafficRecord.serializer()), text,
        )
        map.mapValues { (id, rec) -> rec.copy(profileId = id) }
    }.onFailure { loadFailure = it as? Exception ?: IllegalStateException(it) }.getOrDefault(emptyMap())

    private fun persist(map: Map<String, NodeTrafficRecord>) {
        runCatching { persistStrict(map) }
    }

    private fun persistStrict(
        map: Map<String, NodeTrafficRecord>,
        receipts: Map<String, String> = completedSubscriptionSyncs,
    ) {
        loadFailure?.let { throw IllegalStateException("Node traffic data is unreadable; preserving it", it) }
        val text = AppJson.encodeToString(NodeTrafficSnapshot.serializer(), NodeTrafficSnapshot(formatVersion = 1, records = map, completedSubscriptionSyncs = receipts))
        val tmp = File.createTempFile(file.name + ".", ".tmp", file.absoluteFile.parentFile)
        try {
            FileOutputStream(tmp).use { output ->
                output.write(text.toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            java.nio.file.Files.move(tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }
}

/**
 * 节点流量归因：输入三引擎按 tag 上报的「本进程累计值」，只累加正增量并映射到 profileId。
 * 计数器归零（reload/重启）时把新值作为新增量，绝不清零已累计、绝不重复计。
 */
class NodeTrafficAccumulator {
    private var tagToProfile: Map<String, String> = emptyMap()
    private val lastByTag = LinkedHashMap<String, Pair<Long, Long>>()
    /** 当前接受的引擎代次 token；旧代次累计值不得串入新会话。 */
    private var activeGeneration = 0L

    @Synchronized
    fun bind(mapping: Map<String, String>, resetBaseline: Boolean) {
        bind(mapping, resetBaseline, activeGeneration)
    }

    @Synchronized
    fun bind(mapping: Map<String, String>, resetBaseline: Boolean, generation: Long) {
        activeGeneration = generation
        tagToProfile = mapping
        if (resetBaseline) lastByTag.clear()
    }

    @Synchronized
    fun beginGeneration(generation: Long) {
        activeGeneration = generation
    }

    @Synchronized
    fun onCumulative(
        tag: String,
        uploadTotal: Long,
        downloadTotal: Long,
        generation: Long = 0L,
    ): Map<String, Pair<Long, Long>> {
        if (tag.isBlank() || generation != activeGeneration) return emptyMap()
        val up = uploadTotal.coerceAtLeast(0L)
        val down = downloadTotal.coerceAtLeast(0L)
        val prev = lastByTag[tag]
        val du = when {
            prev == null -> up
            up >= prev.first -> up - prev.first
            else -> up // 计数器归零/重启
        }
        val dd = when {
            prev == null -> down
            down >= prev.second -> down - prev.second
            else -> down
        }
        lastByTag[tag] = Pair(up, down)
        if (du == 0L && dd == 0L) return emptyMap()
        val profileId = tagToProfile[tag] ?: return emptyMap()
        return mapOf(profileId to Pair(du, dd))
    }

    @Synchronized
    fun resetBaseline() {
        lastByTag.clear()
    }
}
