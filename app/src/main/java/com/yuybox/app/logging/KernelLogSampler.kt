package com.yuybox.app.logging

import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel

/**
 * Bound repetitive transport/DNS chatter before it reaches either the UI or persistent storage.
 * Only known successful low-level operations are sampled; decisions, failures and unknown text pass
 * through. A bucket keeps representative original lines and reports the remaining count without
 * copying a destination, process name or authentication detail into its summary.
 */
internal class KernelLogSampler(
    private val windowMs: Long = 10_000L,
    private val samplesPerWindow: Int = 2,
    private val maxBuckets: Int = 64,
) {
    private data class Key(val engine: String, val level: EngineLogLevel, val category: String)
    private data class Window(val started: Long, var samples: Int = 0, var suppressed: Long = 0)

    private val windows = LinkedHashMap<Key, Window>()

    init {
        require(windowMs > 0 && samplesPerWindow > 0 && maxBuckets > 0)
    }

    fun sample(entry: EngineLog, engine: String, now: Long): List<EngineLog> {
        val category = category(entry) ?: return listOf(entry)
        val source = when (engine) {
            "sing-box", "mihomo", "xray" -> engine
            else -> "kernel"
        }
        val key = Key(source, entry.level, category)
        val output = ArrayList<EngineLog>(2)
        var window = windows[key]
        if (window != null && expired(window, now)) {
            summary(key, window, now)?.let(output::add)
            windows.remove(key)
            window = null
        }
        if (window == null) {
            if (windows.size >= maxBuckets) {
                val oldest = windows.entries.iterator()
                val evicted = oldest.next()
                summary(evicted.key, evicted.value, now)?.let(output::add)
                oldest.remove()
            }
            window = Window(now)
            windows[key] = window
        }
        if (window.samples < samplesPerWindow) {
            window.samples += 1
            output += entry
        } else {
            window.suppressed += 1
        }
        return output
    }

    /** No timer: the next log batch, lifecycle boundary or explicit flush reports pending counts. */
    fun drain(now: Long, force: Boolean = false): List<EngineLog> {
        val output = ArrayList<EngineLog>()
        val iterator = windows.entries.iterator()
        while (iterator.hasNext()) {
            val (key, window) = iterator.next()
            if (!force && !expired(window, now)) continue
            summary(key, window, now)?.let(output::add)
            iterator.remove()
        }
        return output
    }

    fun reset() = windows.clear()

    internal fun bucketCount(): Int = windows.size

    private fun expired(window: Window, now: Long): Boolean =
        now < window.started || now - window.started >= windowMs

    private fun summary(key: Key, window: Window, now: Long): EngineLog? {
        if (window.suppressed == 0L) return null
        return EngineLog(
            level = key.level,
            message = "[log-sample] engine=${key.engine} level=${key.level.wire} category=${key.category} " +
                "samples=${window.samples} suppressed=${window.suppressed} windowMs=${(now - window.started).coerceAtLeast(0)}",
            time = now,
        )
    }

    private fun category(entry: EngineLog): String? {
        if (entry.pinned || entry.level.ordinal < EngineLogLevel.INFO.ordinal) return null
        val message = entry.message
        // Kernels also write failures at INFO/DEBUG. Never hide one inside a routine category.
        if (FAILURE_MARKERS.any { message.contains(it, ignoreCase = true) }) return null
        // Keep actual routing outcomes and application/probe evidence, even at DEBUG.
        if (message.contains("app-route", ignoreCase = true) ||
            message.contains("package_name", ignoreCase = true) ||
            message.contains("PACKAGE") || message.contains("route-probe", ignoreCase = true) ||
            message.contains("[ENGINE]") || message.contains("outbound/") ||
            message.contains("=> route(") || message.contains("=> reject")
        ) return null

        if (entry.level == EngineLogLevel.INFO) {
            return when {
                message.contains("router: found process path:") ||
                    message.contains("router: found package name:") ||
                    message.contains("router: found package names:") -> "owner-lookup"
                message.contains("inbound/") && (
                    message.contains("inbound connection from ") || message.contains("inbound connection to ") ||
                        message.contains("inbound packet connection from ") || message.contains("inbound DNS packet from ")
                    ) -> "tun-receive"
                message.contains("proxy/tun: processing from ") -> "tun-receive"
                message.contains("transport/internet/raw: dialing TCP to ") -> "transport-dial"
                message.contains("app/dispatcher: sniffed domain:") -> "sniff"
                message.contains("proxy/dns: handling DNS traffic to ") -> "dns-handle"
                else -> null
            }
        }
        return when {
            message.contains("router: found fakeip domain:") -> "fakeip-lookup"
            message.contains("router: sniffed protocol:") || message.contains("router: sniffed packet protocol:") -> "sniff"
            (message.contains("router: pre-match[") || message.contains("router: match[")) &&
                message.contains("=> sniff") -> "sniff-rule"
            message.contains("dns: exchanged ") || message.contains("dns: lookup ") ||
                message.contains("dns: cached ") || message.contains("dns: match[") ||
                message.contains("app/dns:") || message.contains("[DNS]") -> "dns-query"
            message.contains("[Rule] use default rules") -> "rule-evaluate"
            message.contains("transport/internet: dialing to ") -> "transport-dial"
            message.contains("XTLS Vision write padding:") || message.contains("XTLS Vision read padding:") ||
                message.contains("XTLS Vision found TLS ") || message.contains("XTLS Vision direct read start") ||
                message.contains("XTLS Vision direct write start") || message.contains("proxy: XtlsPadding ") ||
                message.contains("proxy: Xtls Unpadding new block") || message.contains("proxy: CopyRawConn (maybe) readv") ||
                message.contains("proxy: XtlsFilterTls found tls client hello!") -> "tls-padding"
            message.startsWith("use specified fingerprint:") ||
                (message.startsWith("REALITY localAddr:") && message.contains("for TLS' communication:")) ||
                message.startsWith("REALITY Authentication:") -> "tls-handshake-detail"
            else -> null
        }
    }

    private companion object {
        val FAILURE_MARKERS = listOf(
            "failed", "failure", "error", "timeout", "timed out", "deadline", "refused",
            "reject", "unreachable", "unavailable", "no such host", "not found", "missing",
            "canceled", "cancelled", "closed", "eof", "nxdomain", "servfail", "no address", "empty",
        )
    }
}
