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
     * 热重载前的增量预检：只检查新配置里会新占用/改地址的本地入站监听。
     *
     * 旧引擎在预检时仍在运行，因此新旧完全相同的监听（同为开启、端口相同、lanShare 相同）
     * 必须跳过，否则会把旧引擎自己的监听当成端口占用。以下变化会触发对新端口的真实探测：
     * - 旧 [AppSettings.localSocksPort] != 新端口；
     * - [AppSettings.localMixedEnabled] 从 false -> true；
     * - [AppSettings.lanShareEnabled] 变化导致监听地址从回环变为通配（或相反）。
     *
     * 返回 null 表示可以继续 reload；非 null 为明确可操作的错误说明。
     * 调用方必须在停止旧引擎/提交新配置之前调用，失败时保持旧配置继续运行。
     */
    fun reloadFailureMessage(old: AppSettings, new: AppSettings): String? {
        if (!new.localMixedEnabled) return null
        val port = new.localSocksPort
        invalidPortMessage(port)?.let { return it }
        val sameListener = old.localMixedEnabled &&
            old.localSocksPort == port &&
            old.lanShareEnabled == new.lanShareEnabled
        if (sameListener) return null
        return conflictMessage(port, lanShare = new.lanShareEnabled)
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
