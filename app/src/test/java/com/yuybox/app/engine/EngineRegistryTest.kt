package com.yuybox.app.engine

import android.content.Context
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import android.content.ContextWrapper

/** EngineRegistry 的注册/不可用错误暴露/配置校验路由（不触碰原生内核）。 */
    private class TestContext : ContextWrapper(null) {
        override fun getApplicationContext(): android.content.Context? = null
    }

class EngineRegistryTest {
    private class FakeEngine(override val id: KernelEngine) : Engine {
        override val version: String = "fake-1"
        override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML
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

    private class FakeFactory(
        override val id: KernelEngine,
        override val initError: String?,
        private val validateError: String? = null,
    ) : EngineFactory {
        override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML
        override val displayName: String = "FakeMihomo"
        override val version: String = "1.0"
        var initializeCalls: Int = 0
            private set

        override fun initialize(context: Context) {
            initializeCalls++
        }

        override fun create(): Engine = FakeEngine(id)

        override fun validateConfig(config: String): String? = validateError
    }

    @Test
    fun unregisteredEngineReportsExplicitUnavailableError() {
        val previous = EngineRegistry.factory(KernelEngine.XRAY)
        try {
            EngineRegistry.unregisterForTest(KernelEngine.XRAY)
            val error = EngineRegistry.initError(KernelEngine.XRAY)
            assertTrue(error != null && error.contains("未注册"))
            assertFalse(EngineRegistry.isAvailable(KernelEngine.XRAY))
            assertEquals(error, EngineRegistry.validateConfig(KernelEngine.XRAY, "{}"))
            val thrown = runCatching { EngineRegistry.create(KernelEngine.XRAY) }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException)
        } finally {
            if (previous != null) EngineRegistry.register(previous) else EngineRegistry.unregisterForTest(KernelEngine.XRAY)
        }
    }

    @Test
    fun factoryInitErrorIsExposedAndBlocksCreateWithoutAffectingRegistryLookup() {
        val previous = EngineRegistry.factory(KernelEngine.MIHOMO)
        val fake = FakeFactory(id = KernelEngine.MIHOMO, initError = "Mihomo 内核初始化失败：test", validateError = "yaml invalid")
        try {
            EngineRegistry.register(fake)
            assertSame(fake, EngineRegistry.factory(KernelEngine.MIHOMO))
            assertEquals("Mihomo 内核初始化失败：test", EngineRegistry.initError(KernelEngine.MIHOMO))
            assertFalse(EngineRegistry.isAvailable(KernelEngine.MIHOMO))
            assertEquals("Mihomo 内核初始化失败：test", EngineRegistry.validateConfig(KernelEngine.MIHOMO, "mixed-port: 7890"))
            val thrown = runCatching { EngineRegistry.create(KernelEngine.MIHOMO) }.exceptionOrNull()
            assertTrue(thrown is IllegalStateException)
        } finally {
            if (previous != null) EngineRegistry.register(previous) else EngineRegistry.unregisterForTest(KernelEngine.MIHOMO)
        }
    }

    @Test
    fun availableFactoryValidatesConfigThroughItsOwnImplementation() {
        val previous = EngineRegistry.factory(KernelEngine.MIHOMO)
        val fake = FakeFactory(id = KernelEngine.MIHOMO, initError = null, validateError = null)
        try {
            EngineRegistry.register(fake)
            assertTrue(EngineRegistry.isAvailable(KernelEngine.MIHOMO))
            assertNull(EngineRegistry.validateConfig(KernelEngine.MIHOMO, "mixed-port: 7890"))
            assertEquals(KernelEngine.MIHOMO, EngineRegistry.create(KernelEngine.MIHOMO).id)
        } finally {
            if (previous != null) EngineRegistry.register(previous) else EngineRegistry.unregisterForTest(KernelEngine.MIHOMO)
        }
    }

    @Test
    fun singBoxFactoryIsRegisteredByDefault() {
        assertSame(com.yuybox.app.engine.singbox.SingBoxFactory, EngineRegistry.factory(KernelEngine.SING_BOX))
    }

    @Test
    fun onlyOneNativeEngineMayBeLoadedPerProcessAndSwitchRequiresRestart() {
        val previousMihomo = EngineRegistry.factory(KernelEngine.MIHOMO)
        val previousXray = EngineRegistry.factory(KernelEngine.XRAY)
        val mihomo = FakeFactory(id = KernelEngine.MIHOMO, initError = null)
        val xray = FakeFactory(id = KernelEngine.XRAY, initError = null)
        try {
            EngineRegistry.resetInitializationState()
            EngineRegistry.register(mihomo)
            EngineRegistry.register(xray)
            EngineRegistry.ensureInitialized(KernelEngine.MIHOMO, TestContext())
            assertEquals(KernelEngine.MIHOMO, EngineRegistry.loadedEngine())
            assertFalse(EngineRegistry.requiresProcessRestart(KernelEngine.MIHOMO))
            assertTrue(EngineRegistry.requiresProcessRestart(KernelEngine.XRAY))
            // 同进程尝试加载第二个内核原生库：不调用 initialize，记录明确错误。
            EngineRegistry.ensureInitialized(KernelEngine.XRAY, TestContext())
            assertEquals(0, xray.initializeCalls)
            assertTrue(EngineRegistry.initError(KernelEngine.XRAY).orEmpty().contains("重启"))
        } finally {
            EngineRegistry.resetInitializationState()
            if (previousMihomo != null) EngineRegistry.register(previousMihomo) else EngineRegistry.unregisterForTest(KernelEngine.MIHOMO)
            if (previousXray != null) EngineRegistry.register(previousXray) else EngineRegistry.unregisterForTest(KernelEngine.XRAY)
        }
    }

    @Test
    fun engineProcessPolicyRequiresRestartOnlyOnCrossEngineSwitch() {
        assertFalse(EngineProcessPolicy.requiresRestart(null, KernelEngine.XRAY, loadedEngine = null))
        assertFalse(EngineProcessPolicy.requiresRestart(KernelEngine.SING_BOX, KernelEngine.SING_BOX, KernelEngine.SING_BOX))
        assertTrue(EngineProcessPolicy.requiresRestart(KernelEngine.SING_BOX, KernelEngine.MIHOMO, KernelEngine.SING_BOX))
        assertTrue(EngineProcessPolicy.requiresRestart(KernelEngine.MIHOMO, KernelEngine.SING_BOX, loadedEngine = KernelEngine.MIHOMO))
        assertFalse(EngineProcessPolicy.requiresRestart(KernelEngine.XRAY, KernelEngine.XRAY, loadedEngine = KernelEngine.XRAY))
    }
}
