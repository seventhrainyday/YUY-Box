package com.yuybox.app.service

import com.yuybox.core.model.AppJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File

@Serializable
data class NodeTrafficRecord(
    val profileId: String,
    val uploadTotal: Long = 0L,
    val downloadTotal: Long = 0L,
    val updatedAt: Long = 0L,
)

/**
 * 节点累计流量落盘（files/node-traffic.json），key=profileId：
 * 跨会话/重启/切内核保留，订阅更新或改名不丢，删节点时由 prune() 清理。
 */
class NodeTrafficStore(private val file: File, private val now: () -> Long = System::currentTimeMillis) {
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

    private fun load(): Map<String, NodeTrafficRecord> = runCatching {
        if (!file.isFile) return@runCatching emptyMap()
        val map = AppJson.decodeFromString(
            MapSerializer(String.serializer(), NodeTrafficRecord.serializer()),
            file.readText(),
        )
        map.mapValues { (id, rec) -> rec.copy(profileId = id) }
    }.getOrDefault(emptyMap())

    private fun persist(map: Map<String, NodeTrafficRecord>) {
        runCatching {
            val text = AppJson.encodeToString(
                MapSerializer(String.serializer(), NodeTrafficRecord.serializer()),
                map,
            )
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                tmp.copyTo(file, overwrite = true)
                tmp.delete()
            }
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

    @Synchronized
    fun bind(mapping: Map<String, String>, resetBaseline: Boolean) {
        tagToProfile = mapping
        if (resetBaseline) lastByTag.clear()
    }

    @Synchronized
    fun onCumulative(tag: String, uploadTotal: Long, downloadTotal: Long): Map<String, Pair<Long, Long>> {
        if (tag.isBlank()) return emptyMap()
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
