package com.yuybox.app.engine

import com.yuybox.core.model.AppSettings
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * 启动前本地混合入站（SOCKS/HTTP）端口占用预检（纯 JVM，便于单测）。
 *
 * 三核生成的配置都会在 `localMixedEnabled` 时监听 `localSocksPort`（默认 2080）。
 * Mihomo 的 mixed 监听绑定失败只写自身日志仍可能报告启动成功，Xray/sing-box 的报错也
 * 不一定能直观看出是端口占用，因此在实际启动内核前先用同样的回环地址（开启局域网共享时
 * 再加通配地址）做 TCP 探测 + 实际 bind，把占用变成明确、可操作的错误提示。
 *
 * 冷启动时在「旧引擎已经停止、新引擎尚未启动」后调用；同引擎热重载时旧引擎仍在监听，
 * 因此额外提供 [reloadFailureMessage]：只检查与旧监听不重合的新监听，避免把当前引擎
 * 自己占用的同一监听误报为冲突。
 *
 * 监听地址按设置模型只有两种范围：lanShare=false 时只监听回环 127.0.0.1；
 * lanShare=true 时 Mihomo 用 bind-address="*"、Xray/sing-box 用 0.0.0.0，统一视为
 * 覆盖 IPv4/IPv6 全部本机地址的通配范围（现有设置没有单独的本机监听 IPv6 字段）。
 * 同端口的回环与通配范围必然重叠：热重载关闭旧监听后新监听才能绑定，因此重叠时
 * （典型是同端口切换 lanShare false↔true）跳过预检，不能把旧引擎自己的监听当占用。
 */
object LocalMixedPortPreflight {
    private const val LOOPBACK = "127.0.0.1"
    private const val WILDCARD = "0.0.0.0"
    private const val PROBE_TIMEOUT_MS = 300

    /**
     * 返回设置对应的启动前错误信息；null 表示预检通过。
     * `localMixedEnabled=false` 时不监听本地端口，直接通过。
     */
    fun failureMessage(settings: AppSettings): String? {
        if (!settings.localMixedEnabled) return null
        val port = settings.localSocksPort
        invalidPortMessage(port)?.let { return it }
        return conflictMessage(port, lanShare = settings.lanShareEnabled)
    }

    /**
     * 热重载前的增量预检：只检查新配置里与旧监听不重叠的本地入站监听。
     *
     * 旧引擎在预检时仍在运行，因此新旧监听地址范围有重叠（同端口，含只切换 lanShare
     * false↔true 导致回环/通配变化）时必须跳过，否则会把旧引擎自己的监听当成端口占用。
     * 只有新监听与旧监听不重叠时才做真实 connect+bind 探测：
     * - 旧 [AppSettings.localSocksPort] != 新端口；
     * - [AppSettings.localMixedEnabled] 从 false -> true；
     * 新端口被其它程序占用仍会返回错误并拒绝 reload。
     *
     * 返回 null 表示可以继续 reload；非 null 为明确可操作的错误说明。
     * 调用方必须在停止旧引擎/提交新配置之前调用，失败时保持旧配置继续运行。
     */
    fun reloadFailureMessage(old: AppSettings, new: AppSettings): String? {
        if (!new.localMixedEnabled) return null
        val port = new.localSocksPort
        invalidPortMessage(port)?.let { return it }
        if (listenersOverlap(old, new)) return null
        return conflictMessage(port, lanShare = new.lanShareEnabled)
    }

    /** 本地入站监听的地址范围（现有设置只通过 lanShareEnabled 在两者间切换）。 */
    internal enum class ListenerScope {
        /** 仅回环 127.0.0.1（lanShare=false）。 */
        LOOPBACK_V4,

        /** 通配：Mihomo "*"、Xray/sing-box "0.0.0.0"，覆盖本机全部 IPv4/IPv6 地址。 */
        WILDCARD_ALL,
    }

    internal fun listenerScope(lanShare: Boolean): ListenerScope =
        if (lanShare) ListenerScope.WILDCARD_ALL else ListenerScope.LOOPBACK_V4

    /** 同一端口上两个监听地址范围是否有交集。 */
    internal fun scopesOverlap(a: ListenerScope, b: ListenerScope): Boolean =
        a == b || a == ListenerScope.WILDCARD_ALL || b == ListenerScope.WILDCARD_ALL

    /**
     * 新旧配置是否会监听同一端口且地址范围重叠。
     * 旧配置未开启 localMixed 或端口无效时没有旧监听，返回 false（新监听需要正常探测）。
     */
    fun listenersOverlap(old: AppSettings, new: AppSettings): Boolean {
        if (!old.localMixedEnabled || !new.localMixedEnabled) return false
        val oldPort = old.localSocksPort
        if (oldPort != new.localSocksPort) return false
        if (oldPort !in 1..65535) return false
        return scopesOverlap(
            listenerScope(old.lanShareEnabled),
            listenerScope(new.lanShareEnabled),
        )
    }

    /**
     * 检测指定端口：返回 null 表示可以绑定；否则返回占用/绑定失败的说明。
     * lanShare=true 时内核会绑定通配地址，额外按 `0.0.0.0` 预检，避免只绑定在
     * 局域网地址上的占用被回环检查漏掉。
     */
    fun conflictMessage(port: Int, lanShare: Boolean = false): String? {
        invalidPortMessage(port)?.let { return it }
        val hosts = if (lanShare) listOf(LOOPBACK, WILDCARD) else listOf(LOOPBACK)
        for (host in hosts) {
            probe(host, port)?.let { return it }
        }
        return null
    }

    private fun invalidPortMessage(port: Int): String? =
        if (port in 1..65535) null else "本地入站端口设置无效：$port（必须在 1 到 65535 之间）"

    private fun probe(host: String, port: Int): String? {
        // 1) connect 探测：连上说明已有程序在监听。失败只代表可能没有监听者，继续 bind 精确判断。
        try {
            Socket().use { socket ->
                socket.soTimeout = PROBE_TIMEOUT_MS
                socket.connect(InetSocketAddress(host, port), PROBE_TIMEOUT_MS)
            }
            return portInUseMessage(host, port, "已有程序在监听")
        } catch (_: ConnectException) {
            // 没有监听者，继续 bind。
        } catch (_: SocketTimeoutException) {
            // 本机 connect 超时很罕见；交给 bind 判断，避免误报。
        } catch (_: IOException) {
            // 同上。
        }

        // 2) 实际 bind：与内核监听一致。SO_REUSEADDR 避免上一实例遗留的 TIME_WAIT 造成误报，
        //    但已有监听 socket 占用同一地址/端口时仍会失败（EADDRINUSE）。
        try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName(host), port), 1)
            }
        } catch (t: IOException) {
            return portInUseMessage(host, port, t.message ?: t.javaClass.simpleName)
        }
        return null
    }

    private fun portInUseMessage(host: String, port: Int, detail: String): String =
        "本地入站端口 $host:$port 已被占用，无法启动本地 SOCKS/HTTP 入站（$detail）。" +
            "请关闭占用该端口的其它应用，或在设置里改用其它端口后重试。"
}
