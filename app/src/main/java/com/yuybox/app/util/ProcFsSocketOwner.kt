package com.yuybox.app.util

import java.io.File
import java.net.InetAddress

/** Android 8/9 没有系统 owner API。跨连接缓存会在源端口被复用后把流量判给旧 UID。 */
object ProcFsSocketOwner {
    private val tcp = listOf(File("/proc/net/tcp"), File("/proc/net/tcp6"))
    private val udp = listOf(File("/proc/net/udp"), File("/proc/net/udp6"))
    private val whitespace = Regex("\\s+")

    /** Only these categories may leave the resolver. Never log a raw row, address or port. */
    enum class Failure { TABLE_READ, TABLE_FORMAT, INTERRUPTED, PORT_ABSENT, NO_LIVE_MATCH, AMBIGUOUS, INVALID_UID, SYN_CHANGED }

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
        val inode: ULong,
    )

    fun findUid(
        protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int,
        onFailure: (Failure) -> Unit = {},
    ): Int? {
        val files = when (protocol) {
            6 -> tcp
            17 -> udp
            else -> return null
        }
        return lookup(protocol, sourceAddress, sourcePort, destinationAddress, destinationPort, files, { Thread.sleep(8) }, onFailure)
    }

    internal fun lookup(
        protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int,
        files: List<File>, waitForSyn: () -> Unit,
        onFailure: (Failure) -> Unit = {},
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
        // 首个 SYN 可早于条目或 tcp6 的本地映射地址就绪。通配地址只允许触发重读，不能直接认领连接。
        val pending = first.singleOrNull()?.takeIf {
            protocol == 6 && it.uid > 0 && it.isPendingMappedSyn(source, dest, destinationPort)
        }
        val entries = if (protocol == 6 && (first.isEmpty() || pending != null)) {
            waitForSyn()
            snapshot()
        } else first
        val current = entries.singleOrNull()
        if (pending != null && (current == null || current.uid != pending.uid || current.inode != pending.inode ||
                current.remote.port != pending.remote.port || !current.remote.address.contentEquals(pending.remote.address))) {
            onFailure(Failure.SYN_CHANGED)
            null
        } else {
            uniqueOwner(protocol, source, sourcePort, dest, destinationPort, entries, onFailure)
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        onFailure(Failure.INTERRUPTED)
        null
    } catch (_: IllegalStateException) {
        onFailure(Failure.TABLE_FORMAT)
        null
    } catch (_: Exception) {
        onFailure(Failure.TABLE_READ)
        null
    }

    private fun ProcEntry.isPendingMappedSyn(source: ByteArray, dest: ByteArray, destinationPort: Int): Boolean =
        state == 2 && inode != 0uL && remote.port == destinationPort &&
            source.size == 4 && source.any { it != 0.toByte() } && dest.size == 4 &&
            remote.address.size == 16 && normalizeAddress(remote.address).contentEquals(dest) &&
            normalizeAddress(local.address).all { it == 0.toByte() }

    /** 已连接 socket 必须匹配对端，未连接 UDP 可绑定通配地址。歧义或过期条目不能用于路由。 */
    internal fun uniqueOwner(
        protocol: Int, source: ByteArray, sourcePort: Int, dest: ByteArray, destinationPort: Int,
        entries: List<ProcEntry>,
        onFailure: (Failure) -> Unit = {},
    ): Int? {
        val local = normalizeAddress(source)
        val remote = normalizeAddress(dest)
        val uids = mutableSetOf<Int>()
        for (entry in entries) {
            if (entry.local.port != sourcePort || entry.inode == 0uL) continue
            val isUdp = protocol == 17
            if (!isUdp && (protocol != 6 || entry.state !in 1..3)) continue
            val localAddress = normalizeAddress(entry.local.address)
            // A competing mapped SYN with no published source cannot be ruled out by its address.
            if (entries.size > 1 && !isUdp && entry.isPendingMappedSyn(local, remote, destinationPort)) {
                onFailure(Failure.AMBIGUOUS)
                return null
            }
            if (!localAddress.contentEquals(local) && !(isUdp && localAddress.all { it == 0.toByte() })) continue
            if (isUdp && entry.remote.port == 0) {
                if (entry.remote.address.any { it != 0.toByte() }) continue
            } else if (entry.remote.port != destinationPort || !normalizeAddress(entry.remote.address).contentEquals(remote)) {
                continue
            }
            uids += entry.uid
        }
        val uid = uids.singleOrNull()
        if (uid != null && uid > 0) return uid
        onFailure(when {
            entries.isEmpty() -> Failure.PORT_ABSENT
            uids.isEmpty() -> Failure.NO_LIVE_MATCH
            uids.size > 1 -> Failure.AMBIGUOUS
            else -> Failure.INVALID_UID
        })
        return null
    }

    /** 解析一行 /proc/net/{tcp,tcp6,udp,udp6}：local、remote、state、uid 列（下标 7）、inode。 */
    internal fun parseProcNetLine(line: String): ProcEntry? {
        val t = line.trim().split(whitespace)
        if (t.size < 10) return null
        val local = parseProcAddress(t[1]) ?: return null
        val remote = parseProcAddress(t[2]) ?: return null
        if (local.address.size != remote.address.size || t[3].length != 2 || !t[3].isHex()) return null
        val state = t[3].toInt(16)
        // Zero is a valid closed socket. A corrupt inode could conceal a second, live owner.
        if (!t[7].all { it in '0'..'9' } || !t[9].all { it in '0'..'9' }) return null
        val uid = t[7].toIntOrNull() ?: return null
        val inode = t[9].toULongOrNull() ?: return null
        return ProcEntry(local, remote, state, uid, inode)
    }

    internal fun parseProcAddress(hex: String): ProcAddr? {
        val parts = hex.split(':')
        if (parts.size != 2) return null
        val addrHex = parts[0]
        if (parts[1].length != 4 || !parts[1].isHex() || !addrHex.isHex()) return null
        val port = parts[1].toInt(16)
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

    private fun String.isHex() = all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return runCatching {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }
}
