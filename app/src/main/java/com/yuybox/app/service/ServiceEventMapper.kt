package com.yuybox.app.service

import com.yuybox.app.engine.EngineConnection
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineGroup
import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogSeqGate
import com.yuybox.app.engine.EngineTrafficTracker
import com.yuybox.app.logging.PersistentLog
import com.yuybox.core.config.LogRedactor

/**
 * 把 Engine 事件映射进 ServiceState（纯逻辑，便于 JVM 单测）。
 * 返回 true 表示遥测事件已处理；返回 false 表示事件由服务编排层处理
 * （TunRegistered/Failed/StopRequested/ReloadRequested 需要服务动作或写 pinned 生命周期日志）。
 */
object ServiceEventMapper {
    fun applyTelemetry(event: EngineEvent, gate: EngineLogSeqGate, traffic: EngineTrafficTracker): Boolean {
        when (event) {
            is EngineEvent.Logs -> applyLogs(event.entries, gate)
            EngineEvent.LogsCleared -> {
                // 内核启动/reload/重连会清它自己的旧日志；保留 pinned 生命周期行，并重置 seq 高水位。
                flushLogSamples(gate)
                gate.reset()
                ServiceState.clearLogs(keepPinned = true)
            }
            is EngineEvent.Traffic -> {
                val t = event.traffic
                val totals = traffic.onTraffic(t.uploadTotal, t.downloadTotal)
                ServiceState.onStatusMessage(
                    uplink = t.uplinkBps,
                    downlink = t.downlinkBps,
                    uploadTotal = totals.uploadTotal,
                    downloadTotal = totals.downloadTotal,
                    connectionsIn = t.connectionsIn,
                    connectionsOut = t.connectionsOut,
                    memory = t.memory,
                    goroutines = t.goroutines,
                    trafficAvailable = t.available,
                )
            }
            is EngineEvent.Groups -> {
                ServiceState.groups.value = event.groups.mapValues { (key, group) -> group.toView(key) }
            }
            is EngineEvent.Delays -> {
                val samples = event.delays.mapValues { (key, delay) -> delay.toInfo(key, event.generation) }
                ServiceState.publishDelays(samples, event.generation, event.history)
            }
            is EngineEvent.Connections -> {
                var map = ServiceState.connections.value
                if (event.reset) map = emptyMap()
                for (connection in event.upsert) {
                    map = map + (connection.id to connection.toView())
                }
                for (id in event.closedIds) {
                    map = map - id
                }
                ServiceState.connections.value = map
            }
            is EngineEvent.OutboundTraffic -> {
                ServiceState.onOutboundTraffic(event.tag, event.uplinkTotal, event.downloadTotal)
            }
            else -> return false
        }
        return true
    }

    /** 内核日志 → ServiceState：seq 高水位去重；pinned 行强制保留（内核 clearLogs 不清）。 */
    internal const val FAKEIP_MISSING_LOG_INTERVAL_MS = 5_000L
    private val fakeIpMissingGate = LogRateLimitGate(FAKEIP_MISSING_LOG_INTERVAL_MS)

    fun applyLogs(entries: List<EngineLog>, gate: EngineLogSeqGate) {
        val now = System.currentTimeMillis()
        // 跨内核切换后旧 FakeIP 记录缺失可能每个连接刷一条；限频为每 5 秒一条（带 suppressed 计数），
        // 且连接不会因为缺记录被静默改走错误出站（内核按错误丢弃/失败）。
        val filtered = entries.mapNotNull { entry ->
            if (!isFakeIpMissingLog(entry.message)) return@mapNotNull entry
            val verdict = fakeIpMissingGate.check(now)
            if (!verdict.allowed) return@mapNotNull null
            entry.copy(
                message = entry.message + if (verdict.suppressed > 0) " (suppressed=${verdict.suppressed})" else "",
            )
        }
        val accepted = gate.filter(filtered, ServiceState.logLevelThreshold, ServiceState.engine.value.wire, now)
        appendAcceptedLogs(accepted, now)
    }

    /** Persist the final partial sampling window before clearing or replacing an engine session. */
    fun flushLogSamples(gate: EngineLogSeqGate) {
        val now = System.currentTimeMillis()
        appendAcceptedLogs(gate.flushSamples(ServiceState.logLevelThreshold, now), now)
    }

    private fun appendAcceptedLogs(accepted: List<EngineLog>, now: Long) {
        if (accepted.isEmpty()) return
        // 按原始顺序成批追加；pinned 与普通行分段，pinned 段 force=true 以绕过日志级别阈值。
        var buffer = ArrayList<LogLine>()
        var bufferPinned = false
        fun flush() {
            if (buffer.isEmpty()) return
            ServiceState.appendLogs(buffer, force = bufferPinned)
            buffer = ArrayList()
        }
        for (entry in accepted) {
            val line = entry.toLogLine(now)
            if (buffer.isNotEmpty() && bufferPinned != entry.pinned) flush()
            bufferPinned = entry.pinned
            buffer += line
        }
        flush()
    }

    fun EngineLog.toLogLine(now: Long): LogLine {
        val level = level.ordinal
        return LogLine(
            time = if (time > 0L) time else now,
            level = level,
            levelName = ServiceState.levelName(level),
            message = LogRedactor.redact(message),
            pinned = pinned,
        )
    }

    fun EngineConnection.toView(): ConnectionView = ConnectionView(
        id = id,
        network = network,
        source = source,
        destination = destination,
        displayDestination = displayDestination,
        domain = domain,
        protocol = protocol,
        inbound = inbound,
        outbound = outbound,
        outboundType = outboundType,
        rule = rule,
        chain = chain,
        userId = userId,
        packageName = packageName,
        uplink = uplink,
        downlink = downlink,
        uploadTotal = uploadTotal,
        downloadTotal = downloadTotal,
        createdAt = createdAt,
        closedAt = closedAt,
    )

    fun EngineGroup.toView(key: String): GroupView = GroupView(
        tag = tag.ifBlank { key },
        type = type,
        selectedTag = selectedTag,
        selectable = selectable,
    )

    fun EngineDelay.toInfo(key: String, generation: Long = 0L): DelayInfo = DelayInfo(
        tag = tag.ifBlank { key },
        type = type,
        delayMs = delayMs,
        timeSeconds = timeSeconds,
        generation = generation,
    )
}

/**
 * 运行中切内核时必须做的状态清理（纯逻辑，便于单测验证「流量连续 / 日志不重复 / 会话重置」）：
 * - 清非 pinned 日志（pinned 生命周期行保留）、重置日志 seq 高水位——新引擎日志从 seq 1 重新计数也不会被误丢，
 *   旧引擎日志不会重复；
 * - 重置内核级会话状态（连接/延迟/分组/出站流量/exitIp）；
 * - 不重置 traffic 与 startedAt：会话总流量由 EngineTrafficTracker 跨内核保持连续。
 */
object EngineSwitchPolicy {
    fun prepareEngineSwitch(gate: EngineLogSeqGate) {
        ServiceEventMapper.flushLogSamples(gate)
        ServiceState.clearLogs(keepPinned = true)
        gate.reset()
        // 新内核的连接 ID 可能复用旧值：清掉落盘侧重放去重表，避免把新连接日志当成旧日志重放。
        PersistentLog.resetReplayDedup()
        ServiceState.resetEngineSession()
    }
}

/**
 * 跨内核切换后 FakeIP 记录缺失/找不到会按连接刷日志。识别 sing-box/Mihomo/Xray 的
 * "fakeip record / fake dns record / fake-ip ... not found|missing" 一类失败日志；
 * 普通 fakeip 配置/启动日志不匹配，避免误限频。
 */
internal fun isFakeIpMissingLog(message: String): Boolean {
    val lower = message.lowercase()
    if (lower.contains("fakeip record") || lower.contains("fake dns record") || lower.contains("fake-ip record")) {
        return true
    }
    val mentionsFakeIp = lower.contains("fakeip") || lower.contains("fake ip") ||
        lower.contains("fake-ip") || lower.contains("fake dns") || lower.contains("fake-dns")
    if (!mentionsFakeIp) return false
    return lower.contains("missing") || lower.contains("not found") ||
        lower.contains("no record") || lower.contains("not exist")
}

/**
 * 同一类日志的间隔限频器：首条放行，窗口内的后续日志只累计 suppressed；
 * 下次放行时一次性带上累计条数（纯逻辑，便于 JVM 单测）。
 */
internal class LogRateLimitGate(private val intervalMs: Long) {
    data class Verdict(val allowed: Boolean, val suppressed: Int = 0)

    private var lastAt = 0L
    private var suppressed = 0

    @Synchronized
    fun check(now: Long): Verdict {
        if (lastAt <= 0L || now < lastAt || now - lastAt >= intervalMs) {
            val carried = suppressed
            suppressed = 0
            lastAt = now
            return Verdict(allowed = true, suppressed = carried)
        }
        suppressed++
        return Verdict(allowed = false)
    }
}
