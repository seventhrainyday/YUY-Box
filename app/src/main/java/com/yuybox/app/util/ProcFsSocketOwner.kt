package com.yuybox.app.util

import java.io.File
import java.net.InetAddress

/** Android 8/9 没有系统 owner API。跨连接缓存会在源端口被复用后把流量判给旧 UID。 */
object ProcFsSocketOwner {
    private val tcp = listOf(File("/proc/net/tcp"), File("/proc/net/tcp6"))
    private val udp = listOf(File("/proc/net/udp"), File("/proc/net/udp6"))

    fun available(): Boolean = (tcp + udp).all { file ->
        runCatching { file.bufferedReader().use { it.readLine()?.contains("local_address") == true } }.getOrDefault(false)
    }

    internal data class ProcAddr(val address: ByteArray, val port: Int)

    /** /proc/net 表一行解析后的连接条目（uid 列直接来自内核，不再扫 pid/fd）。 */
    internal data class ProcEntry(
        val local: ProcAddr,
        val remote: ProcAddr,
        val state: Int,
        val uid: Int,
        val inode: String,
    )

    fun findUid(protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): Int? {
        val files = when (protocol) {
            6 -> tcp
            17 -> udp
            else -> return null
        }
        return lookup(protocol, sourceAddress, sourcePort, destinationAddress, destinationPort, files) { Thread.sleep(8) }
    }

    internal fun lookup(
        protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int,
        files: List<File>, waitForSyn: () -> Unit,
    ): Int? = try {
        val source = InetAddress.getByName(sourceAddress).address
        val dest = InetAddress.getByName(destinationAddress).address
        // 两张表均须可读，排除 IPv4-mapped IPv6 上同端口的其他应用。
        fun snapshot() = files.flatMap { file ->
            file.bufferedReader().use { reader ->
                check(reader.readLine()?.contains("local_address") == true)
                reader.lineSequence().filter { it.isNotBlank() }.map { checkNotNull(parseProcNetLine(it)) }
                    .filter { it.local.port == sourcePort }.toList()
            }
        }
        val first = snapshot()
        // 首个 SYN 可早于 procfs 条目。仅在源端口完全缺席时重读一次，绝不重试歧义、过期或权限错误。
        val entries = if (protocol == 6 && first.isEmpty()) {
            waitForSyn()
            snapshot()
        } else first
        uniqueOwner(protocol, source, sourcePort, dest, destinationPort, entries)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (_: Exception) {
        null
    }

    /** 已连接 socket 必须匹配对端，未连接 UDP 可绑定通配地址。歧义或过期条目不能用于路由。 */
    internal fun uniqueOwner(
        protocol: Int, source: ByteArray, sourcePort: Int, dest: ByteArray, destinationPort: Int,
        entries: List<ProcEntry>,
    ): Int? {
        val local = normalizeAddress(source)
        val remote = normalizeAddress(dest)
        val uids = mutableSetOf<Int>()
        for (entry in entries) {
            if (entry.local.port != sourcePort || (entry.inode.toULongOrNull() ?: 0uL) == 0uL) continue
            val isUdp = protocol == 17
            if (!isUdp && (protocol != 6 || entry.state !in 1..3)) continue
            val localAddress = normalizeAddress(entry.local.address)
            if (!localAddress.contentEquals(local) && !(isUdp && localAddress.all { it == 0.toByte() })) continue
            if (isUdp && entry.remote.port == 0) {
                if (entry.remote.address.any { it != 0.toByte() }) continue
            } else if (entry.remote.port != destinationPort || !normalizeAddress(entry.remote.address).contentEquals(remote)) {
                continue
            }
            uids += entry.uid
        }
        return uids.singleOrNull()?.takeIf { it > 0 }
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
        if (b10 == 0xFF && b11 == 0xFF) {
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
