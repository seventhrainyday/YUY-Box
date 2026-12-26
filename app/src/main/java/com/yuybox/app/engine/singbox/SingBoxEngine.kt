package com.yuybox.app.engine.singbox

import com.yuybox.app.engine.Engine
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineSession
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** 迁移中的占位实现：完整 libbox 会话/命令/遥测适配在下一单元落地。 */
class SingBoxEngine : Engine {
    override val id: KernelEngine = KernelEngine.SING_BOX
    override val version: String
        get() = SingBoxFactory.version
    override val format: ConfigFormat = ConfigFormat.SING_BOX_JSON
    override val events: Flow<EngineEvent> = emptyFlow()

    override suspend fun start(session: EngineSession, host: EngineHost) {
        throw UnsupportedOperationException("SingBoxEngine 尚未完成迁移")
    }

    override suspend fun reload(session: EngineSession) {
        throw UnsupportedOperationException("SingBoxEngine 尚未完成迁移")
    }

    override suspend fun stop() = Unit

    override suspend fun selectOutbound(groupTag: String, outboundTag: String) = Unit

    override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) = Unit

    override suspend fun closeConnection(id: String) = Unit

    override suspend fun closeConnections() = Unit

    override suspend fun clearLogs() = Unit
}
