package com.yuybox.app.engine.mihomo

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket

/*
 * 本地入站监听后验（1.0.15 pre-tag 第三轮 #3 / #6 残余）。
 *
 * reload 后必须确认内核真的在监听配置要求的本地混合入站（mihomo 绑定失败只写自身日志仍返回成功）。
 * 判定以 /proc/net/tcp(6) 为准，但 Android 应用（10+）通常读不到 /proc/net，因此必须有兜底；
 * 兜底失败的代价是回滚旧会话、把用户在用的隧道打断，所以「读不到 /proc」绝不能判失败。
 *
 * 判定顺序（见 LocalListenVerifier.verify）：
 * 1. /proc/net/tcp(6) 可读且能解析 → 按 LocalListenProbe.evaluate 判定：
 *    LISTEN(0A) + 端口 + 地址范围（lanShare 要求通配 0.0.0.0/::/::ffff:0.0.0.0，否则要求回环），
 *    并尽量确认套接字属主（/proc 表里的 uid 列 == 本进程 uid，或 inode 命中本进程 /proc/self/fd 的
 *    `socket:[inode]`）。属主明确是别的进程/uid → 端口被占用，判失败。
 * 2. /proc 不可读（权限/格式差异/一行都解析不出）→ 回退 loopback TCP connect：能连通即视为通过。
 *    该回退无法区分「通配绑定成功」与「仅回环/被别的程序占用」，属已知限制（Android 上的常态路径）。
 *    1.0.16 #34：回退成功**不能**被当作「通配已校验」——`requireWildcard=true`（lanShare）时返回
 *    `FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED` 且 `wildcardVerified=false`，trace 文案也不再写
 *    “local mixed listener verified”；只有 /proc 真的看到通配 LISTEN 才置 `wildcardVerified=true`。
 *
 * UDP：mihomo 的 mixed 入站同端口也监听 UDP（Go 侧 listener.ReCreateMixed 同时关 TCP/UDP），
 * 但 /proc/net/udp(6) 同样可能不可读、UDP 没有 connect 语义可兜底、且是否绑 UDP 取决于内核实现，
 * 因此 UDP 只做参考记录（LocalListenProbe.evaluateWildcardUdpBound /
 * LocalListenVerifier.observeWildcardUdpBound），不参与 reload 成功/回滚判定，避免误回滚。
 */

/** /proc/net/{tcp,tcp6,udp,udp6} 的一行。 */
internal data class ProcNetSocket(
    /** 原始大写十六进制本地地址（IPv4 8 位、IPv6 32 位，按 /proc 的 32 位字分组、主机字节序）。 */
    val addressHex: String,
    /** 本地端口（已从十六进制换算）。 */
    val port: Int,
    /** 两字符状态码。 */
    val stateHex: String,
    /** 套接字创建者 uid；解析不到为 -1。 */
    val uid: Int,
    /** 套接字 inode；解析不到为 "0"。 */
    val inode: String,
) {
    /** TCP LISTEN（0A）。 */
    val isTcpListen: Boolean get() = stateHex == LocalListenProbe.STATE_TCP_LISTEN

    /** UDP 已绑定（07 = 未连接绑定，01 = 已连接）：UDP 没有 LISTEN 状态，绑定成功即在监听。 */
    val isUdpBound: Boolean get() = stateHex == LocalListenProbe.STATE_UDP_BOUND || stateHex == LocalListenProbe.STATE_UDP_CONNECTED

    val isWildcard: Boolean get() = addressHex in LocalListenProbe.WILDCARD_ADDRESS_HEX

    val isLoopback: Boolean get() = addressHex in LocalListenProbe.LOOPBACK_ADDRESS_HEX
}

/** /proc/net/tcp(6) 判定结果（[LocalListenProbe.evaluate] 的返回值）。 */
internal enum class ListenVerdict {
    /** 符合地址要求的 LISTEN，且属主已确认是本进程（uid 或 socket inode 命中）。 */
    LISTEN_OWNED,

    /** 符合地址要求的 LISTEN，但属主无法确认（信息不足）；按成功处理，不因缺信息回滚。 */
    LISTEN_CONFIRMED,

    /** 端口上有 LISTEN，但地址范围不符合要求（如 lanShare 要求通配却只看到 127.0.0.1）。 */
    ADDRESS_MISMATCH,

    /** 端口上符合要求的 LISTEN 明确属于其它进程/uid（端口被占用）。 */
    FOREIGN_LISTENER,

    /** 该端口没有任何 TCP LISTEN。 */
    NO_LISTENER,

    /** /proc 表不可读或无法解析（权限/格式差异）：不能据此下失败结论，交调用方回退 connect。 */
    PROC_UNAVAILABLE,
}

/** 后验通过路径（用于 trace 与单测断言）。 */
internal enum class ListenVerifyPath {
    /** /proc 确认 LISTEN 且属主是本进程。 */
    PROC_OWNED,

    /** /proc 确认 LISTEN，属主未知。 */
    PROC_CONFIRMED,

    /** /proc 不可读，回退 loopback TCP connect 成功（本次不要求通配）。 */
    FALLBACK_LOOPBACK_CONNECT,

    /**
     * 1.0.16 #34：/proc 不可读、lanShare 要求通配，回退 loopback TCP connect 成功。
     * 只证明「本地端口可连」，**没有**校验通配绑定（`wildcardVerified=false`）；调用方不得把它记成已校验通配。
     */
    FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED,

    /** 超时未确认 → 由调用方抛错回滚。 */
    FAILED,
}

internal data class ListenVerifyResult(
    val ok: Boolean,
    val path: ListenVerifyPath,
    val detail: String,
    /**
     * 是否真的确认了通配地址绑定（lanShare 要求）。只有 /proc 看到通配 LISTEN 才为 true；
     * `/proc` 不可读时的 loopback connect 兜底恒为 false（不能误报已校验通配）。
     */
    val wildcardVerified: Boolean = false,
)

internal object LocalListenProbe {
    /** /proc/net/tcp(6) 的 LISTEN 状态。 */
    const val STATE_TCP_LISTEN = "0A"

    /** /proc/net/udp(6) 已绑定未连接。 */
    const val STATE_UDP_BOUND = "07"

    /** /proc/net/udp(6) 已连接（也已绑定端口）。 */
    const val STATE_UDP_CONNECTED = "01"

    /** 通配地址（IPv4 0.0.0.0 / IPv6 :: / IPv4 映射形式 ::ffff:0.0.0.0）。 */
    val WILDCARD_ADDRESS_HEX: Set<String> = setOf(
        "00000000",
        "00000000000000000000000000000000",
        // IPv4-mapped IPv6：/proc/net/tcp6 按 32 位字、主机字节序打印，little-endian 下
        // ::ffff:0.0.0.0 的第三字是 0xFFFF0000 → "FFFF0000"（旧值 "0000FFFF" 是字节序写错，实际读不到）。
        "0000000000000000FFFF000000000000",
    )

    /** 回环地址（127.0.0.1 / ::1 / ::ffff:127.0.0.1）。 */
    val LOOPBACK_ADDRESS_HEX: Set<String> = setOf(
        "0100007F",
        "00000000000000000000000001000000",
        // ::ffff:127.0.0.1 → 第三字 FFFF0000 + 第四字 0100007F（little-endian /proc 实际输出）。
        "0000000000000000FFFF00000100007F",
    )

    private val WHITESPACE = Regex("\\s+")

    /**
     * 解析 /proc/net 表 的行（表头与畸形行跳过）。纯函数。
     *
     * 列：`sl local_address rem_address st tx_queue:rx_queue tr:tm->when retrnsmt uid timeout inode ...`
     * local_address 形如 `00000000:0820`（地址:端口，均为十六进制）。
     */
    fun parseSockets(lines: List<String>): List<ProcNetSocket> {
        val out = ArrayList<ProcNetSocket>()
        for (line in lines) {
            val parts = line.trim().split(WHITESPACE)
            if (parts.size < 10) continue
            // 第一列是 "0:" 这样的序号；表头第一列是 "sl"，不算数据行。
            val index = parts[0]
            if (index.length < 2 || !index.endsWith(":") || !index.dropLast(1).all { it.isDigit() }) continue
            val local = parts[1]
            val sep = local.lastIndexOf(':')
            if (sep <= 0 || sep == local.length - 1) continue
            val address = local.substring(0, sep).uppercase()
            if (address.length != 8 && address.length != 32) continue
            if (!address.all { it in '0'..'9' || it in 'A'..'F' }) continue
            val port = local.substring(sep + 1).toIntOrNull(16) ?: continue
            if (port !in 0..65535) continue
            val state = parts[3].uppercase()
            if (state.length != 2) continue
            val uid = parts[7].toIntOrNull() ?: -1
            val inode = parts[9].takeIf { token -> token.isNotEmpty() && token.all { it.isDigit() } } ?: "0"
            out += ProcNetSocket(
                addressHex = address,
                port = port,
                stateHex = state,
                uid = uid,
                inode = inode,
            )
        }
        return out
    }

    /** 是否存在「LISTEN(0A) + 通配地址 + 该端口」的 TCP 套接字。 */
    fun parseWildcardListener(lines: List<String>, port: Int): Boolean =
        parseSockets(lines).any { it.isTcpListen && it.port == port && it.isWildcard }

    /** 是否存在通配地址上的 UDP 已绑定套接字（mixed 同端口 UDP，仅参考）。 */
    fun parseWildcardUdpBound(lines: List<String>, port: Int): Boolean =
        parseSockets(lines).any { it.isUdpBound && it.port == port && it.isWildcard }

    /**
     * 纯判定：[tables] 为 /proc/net/tcp 与 /proc/net/tcp6 的原始行（null = 该表读不到）。
     *
     * 任一表读不到即返回 [ListenVerdict.PROC_UNAVAILABLE]：双栈监听可能正落在读不到的那张表里，
     * 不能据此判「没监听」；同理，读到了却一行都解析不出（格式差异/空表）也返回 PROC_UNAVAILABLE。
     *
     * [selfUid] 为本进程 uid（null = 未知），[inodeOwnedBySelf] 判断 socket inode 是否属于本进程
     * （false = 无法确认，不作为「属于别的进程」的证据）。
     */
    fun evaluate(
        tables: List<List<String>?>,
        port: Int,
        requireWildcard: Boolean,
        selfUid: Int? = null,
        inodeOwnedBySelf: (String) -> Boolean = { false },
    ): ListenVerdict {
        if (tables.isEmpty() || tables.any { it == null }) return ListenVerdict.PROC_UNAVAILABLE
        val sockets = tables.filterNotNull().flatMap { parseSockets(it) }
        if (sockets.isEmpty()) return ListenVerdict.PROC_UNAVAILABLE
        val listens = sockets.filter { it.isTcpListen && it.port == port }
        if (listens.isEmpty()) return ListenVerdict.NO_LISTENER
        val matching = if (requireWildcard) {
            listens.filter { it.isWildcard }
        } else {
            listens.filter { it.isWildcard || it.isLoopback }
        }
        if (matching.isEmpty()) return ListenVerdict.ADDRESS_MISMATCH
        if (matching.any { isOwnedBySelf(it, selfUid, inodeOwnedBySelf) }) return ListenVerdict.LISTEN_OWNED
        // 只要有任意一条匹配监听没有被判为「别的进程/uid」，就按成功处理。
        if (matching.any { !isForeign(it, selfUid) }) return ListenVerdict.LISTEN_CONFIRMED
        return ListenVerdict.FOREIGN_LISTENER
    }

    /**
     * 通配 UDP 绑定是否存在：null = /proc/net/udp(6) 不可读或解析不出（无法判定）。
     * 仅供参考记录，不参与 reload 成功/回滚判定。
     */
    fun evaluateWildcardUdpBound(tables: List<List<String>?>, port: Int): Boolean? {
        if (tables.isEmpty() || tables.any { it == null }) return null
        val sockets = tables.filterNotNull().flatMap { parseSockets(it) }
        if (sockets.isEmpty()) return null
        return sockets.any { it.isUdpBound && it.port == port && it.isWildcard }
    }

    private fun isOwnedBySelf(
        socket: ProcNetSocket,
        selfUid: Int?,
        inodeOwnedBySelf: (String) -> Boolean,
    ): Boolean =
        (selfUid != null && socket.uid >= 0 && socket.uid == selfUid) ||
            (socket.inode != "0" && inodeOwnedBySelf(socket.inode))

    /** 明确的「不是本进程」证据：uid 已知且不同。 */
    private fun isForeign(socket: ProcNetSocket, selfUid: Int?): Boolean =
        selfUid != null && socket.uid >= 0 && socket.uid != selfUid
}

/**
 * 本地入站监听后验执行器：/proc 优先，读不到时回退 loopback TCP connect（详见文件头说明）。
 * 依赖全部可注入，便于 JVM 单测（不要求真实 /proc 或真实端口）。
 */
internal class LocalListenVerifier(
    /** 读 /proc 文件行；null = 读不到（权限/不存在/格式差异）。 */
    private val readProcFile: (String) -> List<String>? = ::readProcLinesOrNull,
    /** 本进程 uid；null = 未知（仍可用 inode 判属主）。 */
    private val selfUid: () -> Int? = ::currentProcessUidOrNull,
    /** 本进程持有的 socket inode 集合；null = 无法枚举（不得据此判「不是本进程」）。 */
    private val ownSocketInodes: () -> Set<String>? = ::readOwnSocketInodesOrNull,
    /** 回退探测：连接 127.0.0.1:port 是否成功。 */
    private val loopbackConnect: (Int, Int) -> Boolean = ::connectLoopbackOrFalse,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleepMs: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
) {
    /**
     * 轮询直到 [timeoutMs]：[requireWildcard]=true（lanShare）要求通配监听，否则要求回环监听。
     *
     * 读得到 /proc 时以 /proc 结论为准、不再看 connect（避免「通配绑定失败但回环被别的程序监听」
     * 被误判成功）；读不到 /proc 时才用 connect 兜底，兜底成功即通过（不能因读不到 /proc 误回滚）。
     */
    fun verify(port: Int, requireWildcard: Boolean, timeoutMs: Long): ListenVerifyResult {
        val deadline = nowMs() + timeoutMs
        var lastVerdict = ListenVerdict.PROC_UNAVAILABLE
        var fallbackAttempted = false
        // 属主信息在一次后验内不变：只枚举一次本进程 fd / uid，避免每轮轮询都扫 /proc/self/fd。
        val ownedInodes = runCatching { ownSocketInodes() }.getOrNull()
        val uid = selfUid()
        while (true) {
            val tables = PROC_TCP_TABLES.map { path -> readProcFile(path) }
            val verdict = LocalListenProbe.evaluate(
                tables = tables,
                port = port,
                requireWildcard = requireWildcard,
                selfUid = uid,
                inodeOwnedBySelf = { inode -> ownedInodes?.contains(inode) == true },
            )
            lastVerdict = verdict
            when (verdict) {
                ListenVerdict.LISTEN_OWNED -> return ListenVerifyResult(
                    ok = true,
                    path = ListenVerifyPath.PROC_OWNED,
                    detail = "proc listen owned (requireWildcard=$requireWildcard)",
                    wildcardVerified = requireWildcard,
                )

                ListenVerdict.LISTEN_CONFIRMED -> return ListenVerifyResult(
                    ok = true,
                    path = ListenVerifyPath.PROC_CONFIRMED,
                    detail = "proc listen confirmed (requireWildcard=$requireWildcard)",
                    wildcardVerified = requireWildcard,
                )

                ListenVerdict.PROC_UNAVAILABLE -> {
                    fallbackAttempted = true
                    if (loopbackConnect(port, CONNECT_TIMEOUT_MS)) {
                        // 1.0.16 #34：connect 兜底只能证明「127.0.0.1:port 可连」。
                        // lanShare 要求通配时不能把它当成通配已校验，单独给 unverified 路径（ok 仍为 true，
                        // 不能因为读不到 /proc 就回滚打断用户隧道）。
                        if (requireWildcard) {
                            return ListenVerifyResult(
                                ok = true,
                                path = ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED,
                                detail = "proc unavailable, loopback connect ok; wildcard NOT verified (lanShare requires 0.0.0.0/::)",
                                wildcardVerified = false,
                            )
                        }
                        return ListenVerifyResult(
                            ok = true,
                            path = ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT,
                            detail = "proc unavailable, loopback connect ok (requireWildcard=$requireWildcard)",
                            wildcardVerified = false,
                        )
                    }
                }

                // NO_LISTENER / ADDRESS_MISMATCH / FOREIGN_LISTENER：继续等到超时。
                else -> Unit
            }
            if (nowMs() >= deadline) break
            sleepMs(pollIntervalMs)
        }
        val detail = buildString {
            append("last=").append(lastVerdict)
            if (fallbackAttempted) append(", fallback loopback connect failed")
        }
        return ListenVerifyResult(ok = false, path = ListenVerifyPath.FAILED, detail = detail)
    }

    /**
     * 通配 UDP 已绑定（mixed 同端口）：null = 无法判定。
     * 仅用于 trace 记录；**不参与** reload 成功/回滚判定（原因见文件头说明）。
     */
    fun observeWildcardUdpBound(port: Int): Boolean? {
        val tables = PROC_UDP_TABLES.map { path -> readProcFile(path) }
        return LocalListenProbe.evaluateWildcardUdpBound(tables, port)
    }
}

internal const val PROC_TCP_TABLE = "/proc/net/tcp"
internal const val PROC_TCP6_TABLE = "/proc/net/tcp6"
internal const val PROC_UDP_TABLE = "/proc/net/udp"
internal const val PROC_UDP6_TABLE = "/proc/net/udp6"
internal val PROC_TCP_TABLES = listOf(PROC_TCP_TABLE, PROC_TCP6_TABLE)
internal val PROC_UDP_TABLES = listOf(PROC_UDP_TABLE, PROC_UDP6_TABLE)
private const val CONNECT_TIMEOUT_MS = 200
private const val POLL_INTERVAL_MS = 50L

private fun readProcLinesOrNull(path: String): List<String>? =
    runCatching { File(path).readLines() }.getOrNull()

/** 本进程 uid：读 /proc/self/status 的 `Uid:` 行首字段（不依赖 android.*，JVM 可测）。 */
private fun currentProcessUidOrNull(): Int? {
    val lines = runCatching { File("/proc/self/status").readLines() }.getOrNull() ?: return null
    for (line in lines) {
        if (line.startsWith("Uid:")) {
            return line.removePrefix("Uid:").trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull()
        }
    }
    return null
}

/**
 * 本进程持有的 socket inode（/proc/self/fd 中 `socket:[inode]` 链接）。
 * 返回 null = 列不出 fd（权限/平台差异），调用方不得据此判「不是本进程」。
 */
private fun readOwnSocketInodesOrNull(): Set<String>? {
    val dir = File("/proc/self/fd")
    val names = dir.list() ?: return null
    if (names.isEmpty()) return null
    val inodes = HashSet<String>()
    var links = 0
    for (name in names) {
        val target = runCatching {
            java.nio.file.Files.readSymbolicLink(File(dir, name).toPath()).toString()
        }.getOrNull() ?: continue
        links++
        if (target.startsWith("socket:[") && target.endsWith("]")) {
            inodes += target.substring("socket:[".length, target.length - 1)
        }
    }
    return if (links == 0) null else inodes
}

private fun connectLoopbackOrFalse(port: Int, timeoutMs: Int): Boolean = runCatching {
    Socket().use { socket ->
        socket.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
    }
    true
}.getOrElse { false }
