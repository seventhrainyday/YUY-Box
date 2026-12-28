package com.yuybox.app.util

import java.io.File
import java.net.InetAddress

/**
 * Android 10+ ConnectivityManager.getConnectionOwnerUid 失败时的 best-effort procfs 回退：
 * 直接读 /proc/net/{tcp,tcp6,udp,udp6}，按 4 元组匹配连接并取该行的 uid 列（第 8 列）。
 *
 * 1.0.16 起不再全量扫描 /proc/<pid>/fd 反查 inode（贵、常被 SELinux 拒绝、还会全局同步）；
 * /proc/net/* 行内自带 uid，一次文件读取即可。失败返回 null，不抛异常。
 */
object ProcFsSocketOwner {
    /** 同一连接命中结果的正缓存 TTL。未命中（null）不缓存，避免应用刚启动时漏命中被放大。 */
    internal const val CACHE_TTL_MS = 5_000L
    private const val MAX_CACHE_ENTRIES = 256
    private const val STATE_LISTEN = 0x0A
    private const val STATE_TIME_WAIT = 0x06

    private data class Cached(val uid: Int, val at: Long)
    private val cache = LinkedHashMap<String, Cached>()
    private val cacheLock = Any()

    /** 正缓存 TTL 命中；时钟回拨视为失效，避免旧结果被无限复用。 */
    internal fun isCacheFresh(cachedAt: Long, now: Long): Boolean =
        now >= cachedAt && now - cachedAt < CACHE_TTL_MS

    internal data class ProcAddr(val address: ByteArray, val port: Int)

    /** /proc/net/* 一行解析后的连接条目（uid 列直接来自内核，不再扫 pid/fd）。 */
    internal data class ProcEntry(
        val local: ProcAddr,
        val remote: ProcAddr,
        val state: Int,
        val uid: Int,
        val inode: String,
    )

    fun findUid(protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): Int? {
        val key = "$protocol|$sourceAddress:$sourcePort|$destinationAddress:$destinationPort"
        val now = System.currentTimeMillis()
        synchronized(cacheLock) {
            cache[key]?.let { if (isCacheFresh(it.at, now)) return it.uid }
        }
        val uid = scan(protocol, sourceAddress, sourcePort, destinationAddress, destinationPort) ?: return null
        synchronized(cacheLock) {
            if (cache.size >= MAX_CACHE_ENTRIES) {
                val oldest = cache.entries.minByOrNull { it.value.at }?.key
                if (oldest != null) cache.remove(oldest)
            }
            cache[key] = Cached(uid, now)
        }
        return uid
    }

    private fun scan(protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): Int? {
        val source = normalizeAddress(runCatching { InetAddress.getByName(sourceAddress).address }.getOrNull() ?: return null)
        val isV6 = source.size == 16
        val files = when (protocol) {
            6 -> if (isV6) listOf("/proc/net/tcp6", "/proc/net/tcp") else listOf("/proc/net/tcp", "/proc/net/tcp6")
            17 -> if (isV6) listOf("/proc/net/udp6", "/proc/net/udp") else listOf("/proc/net/udp", "/proc/net/udp6")
            else -> return null
        }
        val dest = runCatching { InetAddress.getByName(destinationAddress).address }
            .getOrNull()?.let { normalizeAddress(it) }
        for (path in files) {
            val uid = findUidInFile(File(path), source, sourcePort, dest, destinationPort) ?: continue
            return uid
        }
        return null
    }

    private fun findUidInFile(file: File, source: ByteArray, sourcePort: Int, dest: ByteArray?, destPort: Int): Int? {
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        for (line in lines.drop(1)) {
            val entry = parseProcNetLine(line) ?: continue
            // 连接状态过滤：LISTEN / TIME_WAIT 不是当前活跃连接，不能拿去归属。
            if (entry.state == STATE_LISTEN || entry.state == STATE_TIME_WAIT) continue
            val local = normalizeAddress(entry.local.address)
            if (!local.contentEquals(source) || entry.local.port != sourcePort) continue
            val remote = normalizeAddress(entry.remote.address)
            if (dest != null) {
                if (entry.remote.port != 0 && entry.remote.port != destPort) continue
                if (entry.remote.port != 0 && dest.isNotEmpty() && !remote.contentEquals(dest)) continue
            }
            if (entry.uid >= 0) return entry.uid
        }
        return null
    }

    /** 解析一行 /proc/net/{tcp,tcp6,udp,udp6}：local、remote、state、uid 列（下标 7）、inode。 */
    internal fun parseProcNetLine(line: String): ProcEntry? {
        val t = line.trim().split(Regex("\\s+"))
        if (t.size < 10) return null
        val local = parseProcAddress(t[1]) ?: return null
        val remote = parseProcAddress(t[2]) ?: return null
        val state = t[3].toIntOrNull(16) ?: return null
        val uid = t[7].toIntOrNull() ?: return null
        return ProcEntry(local, remote, state, uid, t[9])
    }

    internal fun parseProcAddress(hex: String): ProcAddr? {
        val parts = hex.split(':')
        if (parts.size != 2) return null
        val addrHex = parts[0]
        val port = parts[1].toIntOrNull(16) ?: return null
        return when (addrHex.length) {
            8 -> {
                val raw = hexToBytes(addrHex) ?: return null
                ProcAddr(raw.reversedArray(), port)
            }
            32 -> {
                val out = ByteArray(16)
                for (word in 0 until 4) {
                    val chunk = addrHex.substring(word * 8, word * 8 + 8)
                    val bytes = hexToBytes(chunk) ?: return null
                    bytes.reversedArray().copyInto(out, word * 4)
                }
                ProcAddr(out, port)
            }
            else -> null
        }
    }

    /**
     * IPv4-mapped IPv6（::ffff:a.b.c.d，proc tcp6 里很常见）归一化为 4 字节 IPv4，
     * 否则 TUN 传入的 IPv4 源地址永远匹配不到 /proc/net/tcp6 里的映射地址。
     */
    internal fun normalizeAddress(bytes: ByteArray): ByteArray {
        if (bytes.size != 16) return bytes
        val firstTenZero = (0 until 10).all { bytes[it].toInt() == 0 }
        if (!firstTenZero) return bytes
        val b10 = bytes[10].toInt() and 0xFF
        val b11 = bytes[11].toInt() and 0xFF
        if ((b10 == 0xFF && b11 == 0xFF) || (b10 == 0 && b11 == 0)) {
            return byteArrayOf(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        return bytes
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return runCatching {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }
}
