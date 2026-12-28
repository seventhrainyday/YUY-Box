package com.yuybox.app.system

/**
 * 启动关键路径计时（纯 Kotlin，可在 JVM 单测中注入时钟）。
 * 只记录阶段名和毫秒数，不含设备标识、网络、节点或配置内容，满足脱敏要求。
 */
class StartupTimeline(
    private val clockMs: () -> Long,
    private val processStartMs: Long? = null,
) {
    private val marks = LinkedHashMap<String, Long>()

    /** 记录一个阶段（同名只保留第一次，避免重复进入覆盖首帧时间）。 */
    fun mark(name: String) {
        if (name.isBlank()) return
        marks.putIfAbsent(name, clockMs())
    }

    /** 从某个阶段到现在经过的毫秒数；未记录返回 null。 */
    fun elapsedMs(name: String): Long? {
        val started = marks[name] ?: return null
        return (clockMs() - started).coerceAtLeast(0L)
    }

    /** 每个阶段距上一个打点的耗时（按记录顺序；首阶段为 0ms），与 [summary] 的 `+Δms` 一致。 */
    fun stageDurations(): List<Pair<String, Long>> {
        var previous: Long? = null
        return marks.entries.map { (name, time) ->
            val delta = previous?.let { (time - it).coerceAtLeast(0L) } ?: 0L
            previous = time
            name to delta
        }
    }

    /** 从第一个阶段到现在的总耗时。 */
    fun totalMs(): Long? {
        val first = marks.values.firstOrNull() ?: return null
        return (clockMs() - first).coerceAtLeast(0L)
    }

    /** 进程启动到第一个打点（Application.onCreate 首行）的耗时。 */
    fun processToFirstMarkMs(): Long? {
        val first = marks.values.firstOrNull() ?: return null
        val start = processStartMs ?: return null
        return (first - start).coerceAtLeast(0L)
    }

    /** 单行摘要，例如 `[startup] processToFirstMark=120ms app_create=0ms db=+35ms total=180ms`。 */
    fun summary(prefix: String): String {
        if (marks.isEmpty()) return "$prefix no-marks"
        val firstKey = marks.keys.first()
        val firstTime = marks.values.first()
        val parts = ArrayList<String>()
        processToFirstMarkMs()?.let { parts += "processToFirstMark=${it}ms" }
        var previous = firstTime
        for ((name, time) in marks) {
            if (name == firstKey) {
                parts += "$name=0ms"
            } else {
                parts += "$name=+${(time - previous).coerceAtLeast(0L)}ms"
            }
            previous = time
        }
        totalMs()?.let { parts += "total=${it}ms" }
        return "$prefix " + parts.joinToString(" ")
    }
}

/** 启动日志开关策略：摘要始终一行；明细只在 debug 或明显慢启动时输出。 */
object StartupLogPolicy {
    const val SLOW_START_THRESHOLD_MS = 1_500L

    fun shouldLogSummary(): Boolean = true

    fun shouldLogDetail(isDebug: Boolean, elapsedMs: Long?): Boolean =
        isDebug || (elapsedMs ?: 0L) >= SLOW_START_THRESHOLD_MS
}
