package com.yuybox.app.service

/**
 * 按出站类型（direct vs 其它=代理链路）汇总会话拆分流量。
 * 依赖三引擎将 OutboundTraffic 作为「本进程内该出站累计值」上报；只累加正增量，
 * 计数器归零/引擎重启时新增量从 0 重新累计，不把已累计总量清零、不重复计。
 */
class TrafficSplitTracker {
    private val lastDirect = LinkedHashMap<String, Pair<Long, Long>>()
    private var directUpload = 0L
    private var directDownload = 0L
    private var seenOutbound = false
    private var lastSampleAt = 0L
    private var lastSampleDirectUpload = 0L
    private var lastSampleDirectDownload = 0L

    @Synchronized
    fun reset() {
        lastDirect.clear()
        directUpload = 0L
        directDownload = 0L
        seenOutbound = false
        lastSampleAt = 0L
        lastSampleDirectUpload = 0L
        lastSampleDirectDownload = 0L
    }

    /** 新引擎从 0 计数：清空上一引擎的基线，但保留会话已累计的直连总量。 */
    @Synchronized
    fun resetBaseline() {
        lastDirect.clear()
        lastSampleAt = 0L
        lastSampleDirectUpload = directUpload
        lastSampleDirectDownload = directDownload
    }

    @Synchronized
    fun onOutbound(tag: String, uploadTotal: Long, downloadTotal: Long) {
        if (tag.isBlank()) return
        seenOutbound = true
        if (!isDirectTag(tag)) return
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
        val available = seenOutbound && total.available
        val proxyUp = (total.uplinkBps - directUpBps).coerceAtLeast(0L)
        val proxyDown = (total.downlinkBps - directDownBps).coerceAtLeast(0L)
        val proxyUploadTotal = (total.uploadTotal - directUpload).coerceAtLeast(0L)
        val proxyDownloadTotal = (total.downloadTotal - directDownload).coerceAtLeast(0L)
        return TrafficSplit(
            available = available,
            proxyUpBps = proxyUp,
            proxyDownBps = proxyDown,
            directUpBps = directUpBps,
            directDownBps = directDownBps,
            proxyUploadTotal = proxyUploadTotal,
            proxyDownloadTotal = proxyDownloadTotal,
            directUploadTotal = directUpload,
            directDownloadTotal = directDownload,
        )
    }

    companion object {
        fun isDirectTag(tag: String): Boolean = tag.trim().equals("direct", ignoreCase = true)
    }
}
