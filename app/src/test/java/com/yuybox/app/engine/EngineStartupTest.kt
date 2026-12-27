package com.yuybox.app.engine

import android.content.Context
import android.content.ContextWrapper
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 冷启动恢复回归：YuyVpnService.startEngine 使用 EngineStartup，必须先 ensureInitialized。 */
    private class TestContext : ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context? = null
    }

class EngineStartupTest {
    private class FakeEngine : Engine {
        override val id: KernelEngine = KernelEngine.XRAY
        override val version: String = "26.9.30"
        override val format: ConfigFormat = ConfigFormat.XRAY_JSON
        override val events: Flow<EngineEvent> = emptyFlow()
        override suspend fun start(session: EngineSession, host: EngineHost) = Unit
        override suspend fun reload(session: EngineSession) = Unit
        override suspend fun stop() = Unit
        override suspend fun selectOutbound(groupTag: String, outboundTag: String) = Unit
        override suspend fun urlTest(targetTag: String, url: String?, timeoutMs: Int?) = Unit
        override suspend fun closeConnection(id: String) = Unit
        override suspend fun closeConnections() = Unit
        override suspend fun clearLogs() = Unit
    }

    private class FakeFactory(private val failure: String? = null) : EngineFactory {
        override val id: KernelEngine = KernelEngine.XRAY
        override val format: ConfigFormat = ConfigFormat.XRAY_JSON
        override val displayName: String = "FakeXray"
        override val version: String = "26.9.30"
        override var initError: String? = null
            private set
        var initializeCalls = 0
            private set

        override fun initialize(context: Context) {
            initializeCalls++
            initError = failure
        }

        override fun create(): Engine = FakeEngine()
        override fun validateConfig(config: String): String? = null
    }

    @Test
    fun coldStartInitializesBeforeCreateAndReturnsEngine() {
        val previous = EngineRegistry.factory(KernelEngine.XRAY)
        val fake = FakeFactory()
        try {
            EngineRegistry.resetInitializationState()
            EngineRegistry.register(fake)
            assertFalse("未初始化时直接 create 应失败（旧回归）", runCatching { EngineRegistry.create(KernelEngine.XRAY) }.isSuccess)
            val engine = EngineStartup.createForStart(KernelEngine.XRAY, TestContext())
            assertEquals(KernelEngine.XRAY, engine.id)
            assertEquals(1, fake.initializeCalls)
        } finally {
            EngineRegistry.resetInitializationState()
            if (previous != null) EngineRegistry.register(previous) else EngineRegistry.unregisterForTest(KernelEngine.XRAY)
        }
    }

    @Test
    fun coldStartSurfacesInitializationFailureWithReason() {
        val previous = EngineRegistry.factory(KernelEngine.XRAY)
        val fake = FakeFactory(failure = "xray native init failed: libxray.so missing")
        try {
            EngineRegistry.resetInitializationState()
            EngineRegistry.register(fake)
            val thrown = runCatching { EngineStartup.createForStart(KernelEngine.XRAY, TestContext()) }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException)
            assertTrue(thrown!!.message.orEmpty().contains("libxray.so missing"))
            assertEquals(1, fake.initializeCalls)
        } finally {
            EngineRegistry.resetInitializationState()
            if (previous != null) EngineRegistry.register(previous) else EngineRegistry.unregisterForTest(KernelEngine.XRAY)
        }
    }
}
