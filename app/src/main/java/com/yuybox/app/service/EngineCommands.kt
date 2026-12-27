package com.yuybox.app.service

import com.yuybox.app.engine.Engine
import com.yuybox.app.logging.PersistentLog

/**
 * Activity 与运行中的内核之间的命令桥（同一进程）。
 * 只依赖 [Engine] 抽象（selectOutbound/urlTest/closeConnection(s)/clearLogs/reload），不暴露具体内核；
 * 内核未运行或工厂不可用时安全返回可读错误字符串，不把异常抛到 UI。
 */
object EngineCommands {
    @Volatile
    var engine: Engine? = null

    @Volatile
    var reloadHandler: (() -> Unit)? = null

    suspend fun selectOutbound(groupTag: String, outboundTag: String): String? {
        val current = engine ?: return "内核未运行，无法切换节点"
        return runCatching { current.selectOutbound(groupTag, outboundTag) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "选择出站失败" })
    }

    suspend fun urlTest(targetTag: String, url: String? = null, timeoutMs: Int? = null): String? {
        val current = engine ?: return "内核未运行，无法 URL 测速"
        return runCatching { current.urlTest(targetTag, url, timeoutMs) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "测速失败" })
    }

    suspend fun closeConnection(id: String): String? {
        val current = engine ?: return "内核未运行，无法关闭连接"
        return runCatching { current.closeConnection(id) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "关闭连接失败" })
    }

    suspend fun closeConnections(): String? {
        val current = engine ?: return "内核未运行，无法关闭全部连接"
        return runCatching { current.closeConnections() }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "关闭全部连接失败" })
    }

    /** 用户手动清空日志：内核日志缓冲与服务端日志（含 pinned）一起清空。 */
    suspend fun clearLogs() {
        runCatching { engine?.clearLogs() }
        ServiceState.clearLogs()
        PersistentLog.clear()
        PersistentLog.append("INFO", "[process] logs cleared by user (in-memory + persisted files)")
    }

    fun reload() {
        reloadHandler?.invoke()
    }
}
