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

    /**
     * 1.0.16 探活请求身份：每次 URL 测速（健康探活/手动测速/候选复测）登记一个新 token。
     * 健康探活只认自己发起时拿到的 token——手动测速会登记新 token 使在途探活结果作废，
     * 防止手动测速的延迟被健康探活冒领（误判成节点健康或死亡）。
     */
    private val urlTestRequestSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastUrlTestRequest = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun beginUrlTestRequest(tag: String): Long {
        val token = urlTestRequestSeq.incrementAndGet()
        lastUrlTestRequest[tag] = token
        return token
    }

    /** 该 tag 最近一次 URL 测速请求的 token（null=从未测速）。 */
    fun latestUrlTestRequest(tag: String): Long? = lastUrlTestRequest[tag]

    /** 健康探活返回本次请求的结果，只有本次取得正延迟时错误才为空。 */
    suspend fun urlTestForHealth(targetTag: String, url: String? = null, timeoutMs: Int? = null): Pair<Long, String?> {
        val token = beginUrlTestRequest(targetTag)
        val current = engine ?: return token to HealthProbeErrorCode.encode(HealthProbeErrorCode.ENGINE_NOT_RUNNING, "内核未运行")
        val generation = current.generation
        val failure = try {
            if (current.urlTestForHealth(targetTag, url, timeoutMs) > 0) null else "节点探活失败或超时"
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            e.message ?: "节点探活失败"
        }
        return token to if (engine !== current || generation != current.generation || latestUrlTestRequest(targetTag) != token) {
            HealthProbeErrorCode.encode(HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, "探活期间会话或请求已更换")
        } else failure
    }

    suspend fun selectOutbound(groupTag: String, outboundTag: String): String? {
        val current = engine ?: return "内核未运行，无法切换节点"
        return runCatching { current.selectOutbound(groupTag, outboundTag) }
            .fold(onSuccess = { null }, onFailure = { it.message ?: "选择出站失败" })
    }

    suspend fun urlTest(targetTag: String, url: String? = null, timeoutMs: Int? = null): String? {
        beginUrlTestRequest(targetTag)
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
