package com.yuybox.app.engine

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import kotlinx.coroutines.flow.Flow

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

    /** 用 [session] 启动内核（会通过 EngineHost 建立 TUN）。 */
    suspend fun start(session: EngineSession, host: EngineHost)

    /** 用新配置热重载（不重建 TUN 优先）。失败时抛异常，由服务决定是否恢复旧配置。 */
    suspend fun reload(session: EngineSession)

    suspend fun stop()

    suspend fun selectOutbound(groupTag: String, outboundTag: String)

    suspend fun urlTest(targetTag: String, url: String? = null, timeoutMs: Int? = null)

    suspend fun closeConnection(id: String)

    suspend fun closeConnections()

    suspend fun clearLogs()
}
