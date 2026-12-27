package com.yuybox.app.util

import java.io.File
import java.net.InetAddress

/**
 * Android 10+ ConnectivityManager.getConnectionOwnerUid 失败时的 best-effort procfs 回退：
 * /proc/net/{tcp,tcp6,udp,udp6} 查 socket inode，再扫描 /proc/<pid>/fd 匹配 owner。
 * 现代 Android 可能限制 /proc/net 或他进程 fd 访问；失败返回 null，不抛异常。
 */
object ProcFsSocketOwner {
    fun findUid(protocol: Int, sourceAddress: String, sourcePort: Int, destinationAddress: String, destinationPort: Int): Int? {
        val source = runCatching { InetAddress.getByName(sourceAddress).address }.getOrNull() ?: return null
        val isV6 = source.size == 16
        val files = when (protocol) {
            6 -> if (isV6) listOf("/proc/net/tcp6", "/proc/net/tcp") else listOf("/proc/net/tcp", "/proc/net/tcp6")
            17 -> if (isV6) listOf("/proc/net/udp6", "/proc/net/udp") else listOf("/proc/net/udp", "/proc/net/udp6")
            else -> return null
        }
        val dest = runCatching { InetAddress.getByName(destinationAddress).address }.getOrNull()
        for (path in files) {
            val inode = findSocketInode(File(path), source, sourcePort, dest, destinationPort) ?: continue
            findPidUidForInode(inode)?.let { return it }
        }
        return null
    }

    private fun findSocketInode(file: File, source: ByteArray, sourcePort: Int, dest: ByteArray?, destPort: Int): String? {
        if (!file.isFile) return null
        val lines = runCatching { file.readLines() }.getOrNull() ?: return null
        for (line in lines.drop(1)) {
            val t = line.trim().split(Regex("\\s+"))
            if (t.size < 10) continue
            val local = parseProcAddress(t[1]) ?: continue
            if (!local.address.contentEquals(source) || local.port != sourcePort) continue
            val remote = parseProcAddress(t[2])
            if (dest != null && remote != null && remote.port != 0 && remote.port != destPort) continue
            if (dest != null && remote != null && remote.port != 0 && !remote.address.contentEquals(dest)) continue
            val inode = t[9]
            if (inode.isNotBlank() && inode != "0") return inode
        }
        return null
    }

    internal data class ProcAddr(val address: ByteArray, val port: Int)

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

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        return runCatching {
            ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }.getOrNull()
    }

    private fun findPidUidForInode(inode: String): Int? {
        val target = "socket:[$inode]"
        val proc = File("/proc")
        val pids = proc.listFiles()?.filter { it.isDirectory && it.name.all(Char::isDigit) } ?: return null
        for (pidDir in pids) {
            val fdDir = File(pidDir, "fd")
            val fds = runCatching { fdDir.listFiles() }.getOrNull() ?: continue
            for (fd in fds) {
                val link = runCatching { java.nio.file.Files.readSymbolicLink(fd.toPath()).toString() }.getOrNull() ?: continue
                if (link == target) {
                    val uid = readUid(File(pidDir, "status")) ?: continue
                    return uid
                }
            }
        }
        return null
    }

    private fun readUid(status: File): Int? {
        val lines = runCatching { status.readLines() }.getOrNull() ?: return null
        for (line in lines) {
            if (line.startsWith("Uid:")) {
                return line.removePrefix("Uid:").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
            }
        }
        return null
    }
}
