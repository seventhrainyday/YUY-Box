package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Xray 单个 outbound 的累计统计（来自 JNI queryStats）。
 * 原生层返回 JSON 数字，这里同时兼容字符串数字；负数按 0 处理。
 */
data class XrayStats(
    val uplink: Long = 0L,
    val downlink: Long = 0L,
)

data class XrayStatsTotals(
    val uplink: Long = 0L,
    val downlink: Long = 0L,
)

data class XrayRates(
    val uplinkBps: Long = 0L,
    val downlinkBps: Long = 0L,
)

/**
 * queryStats JSON 解析：纯 JVM、不抛异常、不依赖 Android。
 */
object StatsParser {
    /**
     * 宽松解析：空白/非法 JSON/非对象返回空 map；单个 tag 的值非法时跳过该 tag。
     * 用于“解析失败只降级遥测”的场景。
     */
    fun parse(raw: String?): Map<String, XrayStats> = parseOrNull(raw) ?: emptyMap()

    /**
     * 严格解析：返回 null 表示输入不是合法统计对象（供遥测降级判断），
     * 返回空 map 表示合法对象但没有任何 tag（原生层 `{}` 语义）。
     */
    fun parseOrNull(raw: String?): Map<String, XrayStats>? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val root = runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return null
        val result = LinkedHashMap<String, XrayStats>()
        for ((tag, element) in root) {
            if (tag.isBlank()) continue
            val obj = element as? JsonObject ?: continue
            val uplink = obj["uplink"].longValue()?.coerceAtLeast(0L) ?: 0L
            val downlink = obj["downlink"].longValue()?.coerceAtLeast(0L) ?: 0L
            result[tag] = XrayStats(uplink = uplink, downlink = downlink)
        }
        return result
    }

    /** 汇总所有 outbound 的累计值（长整型饱和相加，避免溢出成负数）。 */
    fun total(stats: Map<String, XrayStats>): XrayStatsTotals {
        var uplink = 0L
        var downlink = 0L
        for (entry in stats.values) {
            uplink = safeAdd(uplink, entry.uplink.coerceAtLeast(0L))
            downlink = safeAdd(downlink, entry.downlink.coerceAtLeast(0L))
        }
        return XrayStatsTotals(uplink = uplink, downlink = downlink)
    }

    /**
     * Xray 生成器必须写入 `"stats": {}` 与
     * `"policy": {"system": {"statsOutboundUplink": true, "statsOutboundDownlink": true}}`
     * 才会产出统计；缺失时引擎发出 warning（不阻止启动）。
     */
    fun hasStatsConfiguration(config: String?): Boolean {
        val root = runCatching { Json.parseToJsonElement(config.orEmpty()) }.getOrNull() as? JsonObject ?: return false
        if (root["stats"] !is JsonObject) return false
        val policy = root["policy"] as? JsonObject ?: return false
        val system = policy["system"] as? JsonObject ?: return false
        val uplink = system["statsOutboundUplink"].booleanValue() == true
        val downlink = system["statsOutboundDownlink"].booleanValue() == true
        return uplink && downlink
    }

    private fun JsonElement?.longValue(): Long? {
        val primitive = this as? JsonPrimitive ?: return null
        primitive.longOrNull?.let { return it }
        if (primitive.isString) return primitive.content.trim().toLongOrNull()
        return null
    }

    private fun JsonElement?.booleanValue(): Boolean? {
        val primitive = this as? JsonPrimitive ?: return null
        primitive.booleanOrNull?.let { return it }
        if (primitive.isString) return primitive.content.trim().toBooleanStrictOrNull()
        return null
    }

    private fun safeAdd(a: Long, b: Long): Long {
        if (b <= 0L) return a
        return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    }
}

/**
 * 把相邻两次累计值换算成速率。计数器回退（内核重启/reload 重置）时按新值重新起算，
 * 首次采样只建立基线（bps = 0）。
 */
class XrayStatsAccumulator {
    private var hasPrevious = false
    private var lastUplink = 0L
    private var lastDownlink = 0L
    private var lastTimeMs = 0L

    @Synchronized
    fun reset() {
        hasPrevious = false
        lastUplink = 0L
        lastDownlink = 0L
        lastTimeMs = 0L
    }

    @Synchronized
    fun next(uplink: Long, downlink: Long, nowMs: Long): XrayRates {
        val currentUplink = uplink.coerceAtLeast(0L)
        val currentDownlink = downlink.coerceAtLeast(0L)
        if (!hasPrevious) {
            hasPrevious = true
            lastUplink = currentUplink
            lastDownlink = currentDownlink
            lastTimeMs = nowMs
            return XrayRates()
        }
        val uplinkDelta = if (currentUplink >= lastUplink) currentUplink - lastUplink else currentUplink
        val downlinkDelta = if (currentDownlink >= lastDownlink) currentDownlink - lastDownlink else currentDownlink
        val elapsedMs = nowMs - lastTimeMs
        val rates = if (elapsedMs > 0L) {
            XrayRates(
                uplinkBps = safeMulDiv(uplinkDelta, 1000L, elapsedMs),
                downlinkBps = safeMulDiv(downlinkDelta, 1000L, elapsedMs),
            )
        } else {
            XrayRates()
        }
        lastUplink = currentUplink
        lastDownlink = currentDownlink
        lastTimeMs = nowMs
        return rates
    }

    private fun safeMulDiv(value: Long, multiplier: Long, divisor: Long): Long {
        if (value <= 0L || divisor <= 0L) return 0L
        if (value > Long.MAX_VALUE / multiplier) return Long.MAX_VALUE
        return (value * multiplier) / divisor
    }
}

/**
 * Xray 的 stats tag 已经是生成器写进配置的 outbound tag（profile/group/chain hop tag），
 * 正常情况按原样透传；若原生层返回的是配置对象的 id（如 profileId/groupId/chainId），
 * 则用 EngineSession 的映射反查为生成器 tag，保证 UI 的 tagProfiles 能匹配。
 */
object XrayTagMapper {
    fun resolve(rawTag: String, session: EngineSession?): String {
        if (session == null || rawTag.isEmpty()) return rawTag
        val knownTags = HashSet<String>()
        knownTags.addAll(session.profileTags.values)
        knownTags.addAll(session.groupTags.values)
        for (hops in session.chainHopTags.values) knownTags.addAll(hops)
        if (rawTag in knownTags) return rawTag
        session.profileTags[rawTag]?.let { return it }
        session.groupTags[rawTag]?.let { return it }
        session.chainHopTags[rawTag]?.firstOrNull()?.let { return it }
        return rawTag
    }
}
