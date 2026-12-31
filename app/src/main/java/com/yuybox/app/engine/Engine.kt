package com.yuybox.app.engine

import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.atomic.AtomicLong

/**
 * 进程内全局单调的引擎代次 token 源：跨引擎实例/切内核也不会复用同一 token，
 * 旧引擎在途事件不会因新引擎 token 数值碰巧相同而被误收。
 */
object EngineGenerationSource {
    private val nextValue = AtomicLong(0L)

    fun next(): Long = nextValue.incrementAndGet()
}

/**
 * 一次内核会话的全部输入。配置文本按 [format] 写出到 [configPath]（位于 [workingDir]），
 * tag 映射来自配置生成器，节点/分组测速与切换都只能用这些 tag，不得手拼。
 */
data class EngineSession(
    val engine: KernelEngine,
    val config: String,
    val format: ConfigFormat,
    val configPath: String,
    val workingDir: String,
    val settings: AppSettings,
    val profileTags: Map<String, String>,
    val tagProfiles: Map<String, String>,
    val finalTag: String,
    val chainHopTags: Map<String, List<String>> = emptyMap(),
    /** groupId -> 各跳节点 profileId（与 chainHopTags 同序），节点流量按跳归因用。 */
    val chainHopProfiles: Map<String, List<String>> = emptyMap(),
    /** groupId -> group tag（与 profileTags 同源，来自生成器）。 */
    val groupTags: Map<String, String> = emptyMap(),
    /** The authenticated listener belongs to this exact configuration generation. */
    val routeProbe: RouteProbeListener? = null,
)

/**
 * 统一内核接口。所有引擎通过 [events] 上报日志/流量/分组/延迟/连接，不直接触碰 ServiceState；
 * YuyVpnService 负责订阅事件并映射进 ServiceState。
 *
 * 线程约定：[start]/[reload]/[stop] 由服务在 sessionMutex 内调用；命令方法可并发调用。
 */
interface Engine {
    val id: KernelEngine
    val version: String
    val format: ConfigFormat
    val events: Flow<EngineEvent>

    /**
     * 当前引擎代次 token。服务在每次 start/reload 前调用 [advanceGeneration] 递增；
     * 旧代次的事件（尤其累计量）会被服务、流量拆分与节点累计丢弃。
     * 默认 0：兼容尚未实现代次的引擎与旧测试 fake。
     *
     * 约定（1.0.15 #1-B）：引擎上报带代次的累计事件（OutboundTraffic）时必须
     * 「取数前捕获 generation 快照、emit 前复检同代」，不一致就在引擎内整批丢弃，
     * 不得在 emit 时现读 [generation] 给旧代次数据盖新戳。
     */
    val generation: Long get() = 0L

    /** 开始新一代会话：递增并返回 token。默认 0 表示不支持代次。 */
    fun advanceGeneration(): Long = 0L

    /** 用 [session] 启动内核（会通过 EngineHost 建立 TUN）。 */
    suspend fun start(session: EngineSession, host: EngineHost)

    /** 用新配置热重载（不重建 TUN 优先）。失败时抛异常，由服务决定是否恢复旧配置。 */
    suspend fun reload(session: EngineSession)

    suspend fun stop()

    suspend fun selectOutbound(groupTag: String, outboundTag: String)

    suspend fun urlTest(targetTag: String, url: String? = null, timeoutMs: Int? = null)

    /** A completed single-node check. Positive milliseconds mean success, zero means transport failure. */
    suspend fun urlTestForHealth(targetTag: String, url: String?, timeoutMs: Int?): Int =
        throw healthError(HealthProbeErrorCode.UNSUPPORTED, "内核未提供独立探活结果")

    suspend fun closeConnection(id: String)

    suspend fun closeConnections()

    suspend fun clearLogs()
}
