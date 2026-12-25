package com.yuybox.app.service

import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandServer

/**
 * Activity 与运行中的 libbox 会话之间的命令桥（同一进程）。
 * 内核未运行时所有调用安全返回错误字符串，不抛异常到 UI。
 */
object BoxCommands {
    @Volatile
    var server: CommandServer? = null
    @Volatile
    var client: CommandClient? = null

    @Volatile
    var reloadHandler: (() -> Unit)? = null

    fun selectOutbound(groupTag: String, outboundTag: String): String? {
        return runCatching { client?.selectOutbound(groupTag, outboundTag) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "选择出站失败" })
    }

    fun urlTest(outboundTag: String): String? {
        return runCatching { client?.urlTest(outboundTag) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "测速失败" })
    }

    fun closeConnection(id: String): String? {
        return runCatching { client?.closeConnection(id) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "关闭连接失败" })
    }

    fun closeAllConnections(): String? {
        return runCatching { client?.closeConnections() }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "关闭全部连接失败" })
    }

    fun clearLogs() {
        runCatching { client?.clearLogs() }
        ServiceState.clearLogs()
    }

    fun reload() {
        reloadHandler?.invoke()
    }
}
