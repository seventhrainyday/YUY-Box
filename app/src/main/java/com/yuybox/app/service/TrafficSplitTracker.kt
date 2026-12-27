package com.yuybox.app.service

/**
 * 按出站类型（direct vs 其它=代理链路）汇总会话拆分流量。
 * 依赖三引擎将 OutboundTraffic 作为「本进程内该出站累计值」上报；只累加正增量，
 * 计数器归零/引擎重启时新增量从 0 重新累计，不把已累计总量清零、不重复计。
 *
 * 可用性按数据源分别判定：
 * - [TrafficSplit.directKnown]：本代引擎上报过 direct 出站事件；
 * - [TrafficSplit.proxyKnown]：本代引擎上报过非 direct 出站事件；
 * - [TrafficSplit.available]：总流量可用且 direct/proxy 数据源都出现过。
 * 只有代理数据、缺少 direct 数据时不可用，通知退回总速度，绝不把总流量全部算作代理。
 */
class TrafficSplitTracker {
    private val lastDirect = LinkedHashMap<String, Pair<Long, Long>>()
    private var directUpload = 0L
    private var directDownload = 0L
    private var seenDirect = false
    private var seenProxy = false
    private var lastSampleAt = 0L
    private var lastSampleDirectUpload = 0L
    private var lastSampleDirectDownload = 0L

    @Synchronized
    fun reset() {
        lastDirect.clear()
        directUpload = 0L
        directDownload = 0L
        seenDirect = false
        seenProxy = false
        lastSampleAt = 0L
        lastSampleDirectUpload = 0L
        lastSampleDirectDownload = 0L
    }

    /**
     * 新引擎从 0 计数（冷启动/切内核）：清空上一代 per-tag 基线与数据源标记，
     * 但保留会话已累计的直连总量；新代 direct/proxy 事件出现后重新判定可用性。
     */
    @Synchronized
    fun resetBaseline() {
        lastDirect.clear()
        seenDirect = false
        seenProxy = false
        lastSampleAt = 0L
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
    }

    @Synchronized
    fun onOutbound(tag: String, uploadTotal: Long, downloadTotal: Long) {
        if (tag.isBlank()) return
        if (!isDirectTag(tag)) {
            seenProxy = true
            return
        }
        seenDirect = true
        val up = uploadTotal.coerceAtLeast(0L)
        val down = downloadTotal.coerceAtLeast(0L)
        val prev = lastDirect[tag]
        val du = when {
            prev == null -> up
            up >= prev.first -> up - prev.first
            else -> up // 计数器归零（reload/重启）：只加正增量
        }
        val dd = when {
            prev == null -> down
            down >= prev.second -> down - prev.second
            else -> down
        }
        lastDirect[tag] = Pair(up, down)
        directUpload += du
        directDownload += dd
    }

    @Synchronized
    fun snapshot(total: TrafficStats, nowMs: Long): TrafficSplit {
        val dtMs = if (lastSampleAt > 0) (nowMs - lastSampleAt).coerceAtLeast(1L) else 0L
        val directUpBps = if (dtMs > 0) {
            ((directUpload - lastSampleDirectUpload).coerceAtLeast(0L) * 1000L / dtMs)
        } else 0L
        val directDownBps = if (dtMs > 0) {
            ((directDownload - lastSampleDirectDownload).coerceAtLeast(0L) * 1000L / dtMs)
        } else 0L
        lastSampleAt = nowMs
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
        val directKnown = seenDirect
        val proxyKnown = seenProxy
        val available = total.available && directKnown && proxyKnown
        if (!available) {
            // 数据源不完整或总流量不可用：不输出任何拆分值，避免把缺失的直连算进代理。
            return TrafficSplit(
                available = false,
                directKnown = directKnown,
                proxyKnown = proxyKnown,
            )
        }
        val totalUpBps = total.uplinkBps.coerceAtLeast(0L)
        val totalDownBps = total.downlinkBps.coerceAtLeast(0L)
        val totalUp = total.uploadTotal.coerceAtLeast(0L)
        val totalDown = total.downloadTotal.coerceAtLeast(0L)
        // direct 累计来自独立的 per-tag 上报，可能瞬时领先于总流量采样（跨 reload/事件顺序）。
        // 以总流量为上界钳制 direct，保证 proxy = total - direct 非负，且 proxy+direct 不超过总量。
        val directUpBpsClamped = directUpBps.coerceAtMost(totalUpBps)
        val directDownBpsClamped = directDownBps.coerceAtMost(totalDownBps)
        val directUpTotalClamped = directUpload.coerceAtMost(totalUp)
        val directDownTotalClamped = directDownload.coerceAtMost(totalDown)
        return TrafficSplit(
            available = true,
            directKnown = directKnown,
            proxyKnown = proxyKnown,
            proxyUpBps = totalUpBps - directUpBpsClamped,
            proxyDownBps = totalDownBps - directDownBpsClamped,
            directUpBps = directUpBpsClamped,
            directDownBps = directDownBpsClamped,
            proxyUploadTotal = totalUp - directUpTotalClamped,
            proxyDownloadTotal = totalDown - directDownTotalClamped,
            directUploadTotal = directUpTotalClamped,
            directDownloadTotal = directDownTotalClamped,
        )
    }

    companion object {
        fun isDirectTag(tag: String): Boolean = tag.trim().equals("direct", ignoreCase = true)
    }
}
