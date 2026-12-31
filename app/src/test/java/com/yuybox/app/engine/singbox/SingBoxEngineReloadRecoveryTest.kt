package com.yuybox.app.engine.singbox

import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.HealthProbeResponse
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.service.EngineCommands
import com.yuybox.app.service.HealthProbeErrorCode
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.PlatformInterface
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 1.0.16 #5d：sing-box 全重启（VPN↔代理模式切换）失败后必须真正恢复旧内核
 * （重新 start 旧配置 / 恢复 TUN 入口 / 状态与字段回滚），不能只回滚 session/settings 字段。
 *
 * JVM 单测：通过 [SingBoxBridge] fake（不加载 libbox native 库）驱动 start / reload，
 * 并用 [SingBoxEngine.localMixedVerify] 钩子替代真实 /proc 探测。
 */
class SingBoxEngineReloadRecoveryTest {
    private class FakeServer : SingBoxCommandServer {
        val ops = CopyOnWriteArrayList<String>()

        /** 返回 true 时该配置的 startOrReloadService 抛错（模拟新内核/旧内核启动失败）。 */
        var failWhen: (String) -> Boolean = { false }

        var health: (String, String, Int) -> HealthProbeResponse = { _, _, _ -> error("unexpected probe") }

        override fun probeHealth(tag: String, url: String, timeoutMs: Int) = health(tag, url, timeoutMs)

        override fun start() {
            ops += "start"
        }

        override fun startOrReloadService(config: String) {
            ops += "startOrReload:$config"
            if (failWhen(config)) throw IllegalStateException("fake sing-box start failed: $config")
        }

        override fun closeService() {
            ops += "closeService"
        }

        override fun close() {
            ops += "close"
        }

        override fun updateWIFIState() {
            ops += "updateWifiState"
        }
    }

    private class FakeBridge : SingBoxBridge {
        val server = FakeServer()
        override fun newCommandServer(handler: CommandServerHandler, platform: PlatformInterface): SingBoxCommandServer =
            server
    }

    private class FakeHost : EngineHost {
        override fun openTun(request: TunRequest): Int = 42
        override fun closeTun() = Unit
        override fun protectSocket(fd: Int): Boolean = true
        override fun findConnectionOwner(
            ipProtocol: Int,
            sourceAddress: String,
            sourcePort: Int,
            destinationAddress: String,
            destinationPort: Int,
        ): SocketOwner? = null

        override fun interfaces(): List<HostInterface> = emptyList()
        override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) = Unit
        override fun registerTunInterface(name: String) = Unit
        override fun underlyingNetwork(): HostNetwork? = null
    }

    private val oldConfig = """{"inbounds":[{"type":"mixed","listen_port":2080}],"log":{"level":"warn"}}"""
    private val newConfig = """{"inbounds":[{"type":"mixed","listen_port":2080}],"log":{"level":"debug"}}"""
    private val oldConfigSameMode = """{"inbounds":[{"type":"mixed","listen_port":2080}],"log":{"level":"error"}}"""

    private fun session(config: String, mode: ServiceMode) = EngineSession(
        engine = KernelEngine.SING_BOX,
        config = config,
        format = ConfigFormat.SING_BOX_JSON,
        configPath = "/files/active/config.json",
        workingDir = "/files",
        settings = AppSettings(serviceMode = mode, localMixedEnabled = true, localSocksPort = 2080),
        profileTags = mapOf("p" to "p_exit"),
        tagProfiles = mapOf("p_exit" to "p"),
        finalTag = "p_exit",
    )

    @Test
    fun healthWaitsForItsOwnResponseAndIgnoresUnrelatedDelayHistory() = runBlocking {
        val bridge = FakeBridge()
        val engine = SingBoxEngine(bridge = bridge, localMixedVerify = { _, _ -> })
        val previous = EngineCommands.engine
        try {
            engine.start(session(oldConfig, ServiceMode.VPN), FakeHost())
            EngineCommands.engine = engine
            suspend fun probe() = EngineCommands.urlTestForHealth("p_exit", "https://health.example/", 1500)
            bridge.server.health = { tag, target, timeout ->
                assertEquals("p_exit", tag)
                assertEquals("https://health.example/", target)
                assertEquals(1500, timeout)
                HealthProbeResponse(204, 17)
            }
            repeat(2) { assertNull(probe().second) }
            bridge.server.health = { _, _, _ -> HealthProbeResponse(503, 0) }
            assertEquals(HealthProbeErrorCode.TARGET_HTTP_STATUS, HealthProbeErrorCode.parse(probe().second))
            bridge.server.health = { _, _, _ -> HealthProbeResponse(0, 0) }
            assertNotNull(probe().second)
            bridge.server.health = { tag, _, _ ->
                EngineCommands.beginUrlTestRequest(tag)
                HealthProbeResponse(200, 17)
            }
            assertEquals(HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, HealthProbeErrorCode.parse(probe().second))
            bridge.server.health = { _, _, _ ->
                engine.advanceGeneration()
                HealthProbeResponse(204, 17)
            }
            assertEquals(HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED, HealthProbeErrorCode.parse(probe().second))
        } finally {
            EngineCommands.engine = previous
            engine.stop()
        }
    }

    @Test
    fun unverifiedSavedRuleSetCannotReachNativeStartOrDisruptAnExistingService() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = SingBoxEngine(bridge = bridge, localMixedVerify = { _, _ -> })
        val config = """{"route":{"rule_set":[{"tag":"geosite-cn","type":"local","format":"binary","path":"/files/rulesets/geosite-cn.srs"}]}}"""
        val invalid = session(config, ServiceMode.PROXY_ONLY)
        val old = session(oldConfig, ServiceMode.VPN)
        try {
            val failure = runCatching { engine.start(invalid, host) }.exceptionOrNull()
            assertTrue(failure?.message.orEmpty().contains("geosite-cn"))
            assertTrue(bridge.server.ops.isEmpty())
            engine.start(old, host)
            bridge.server.ops.clear()
            for (mode in listOf(ServiceMode.VPN, ServiceMode.PROXY_ONLY)) {
                val error = runCatching { engine.reload(session(config, mode)) }.exceptionOrNull()
                assertTrue((error as? com.yuybox.app.engine.EngineReloadException)?.oldConfigRestored == true)
                assertEquals(old, engine.attachedSessionForTest())
                assertTrue(bridge.server.ops.isEmpty())
            }
        } finally {
            engine.stop()
        }
    }

    @Test
    fun fullRestartFailureRestartsOldKernelAndRollsBackState() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = SingBoxEngine(bridge = bridge, localMixedVerify = { _, _ -> })
        val old = session(oldConfig, ServiceMode.VPN)
        val new = session(newConfig, ServiceMode.PROXY_ONLY)
        try {
            engine.start(old, host)
            bridge.server.ops.clear()
            // 新内核启动失败（VPN → 代理全重启）
            bridge.server.failWhen = { it == new.config }
            val thrown = runCatching { engine.reload(new) }.exceptionOrNull()
            val reloadException = thrown as? com.yuybox.app.engine.EngineReloadException
            assertNotNull("全重启失败必须抛错：$thrown", reloadException)
            val restored = reloadException!!
            assertTrue("引擎已真正恢复旧内核，服务层不得再二次 reload", restored.oldConfigRestored)
            assertTrue(restored.message.orEmpty().contains("已恢复旧配置"))

            // 关键：不只回滚字段，必须关掉半启动的新服务并重新 start 旧配置。
            assertEquals(
                listOf(
                    "closeService", // 全重启前关闭旧服务
                    "startOrReload:${new.config}", // 新配置启动（失败）
                    "closeService", // 清理失败的新服务
                    "startOrReload:${old.config}", // 真正重新拉起旧内核
                ),
                bridge.server.ops.toList(),
            )
            // 状态字段回滚到旧会话 / 旧设置（VPN 模式，TUN 由旧内核重新 start 时经 host.openTun 重建）。
            assertEquals(old, engine.attachedSessionForTest())
            assertEquals(old.settings, engine.currentSettingsForTest())
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun fullRestartPostcheckFailureRestoresPreviousKernelAndProxyModeState() = runBlocking {
        // 反向切换：代理 → VPN 全重启，新内核起来了但本地入站后验失败，同样必须恢复旧内核。
        val bridge = FakeBridge()
        val host = FakeHost()
        var failVerifyFor = ""
        val engine = SingBoxEngine(
            bridge = bridge,
            localMixedVerify = { _, config ->
                if (config == failVerifyFor) throw IllegalStateException("local postcheck failed: $config")
            },
        )
        val old = session(oldConfig, ServiceMode.PROXY_ONLY)
        val new = session(newConfig, ServiceMode.VPN)
        try {
            engine.start(old, host)
            bridge.server.ops.clear()
            failVerifyFor = new.config
            val thrown = runCatching { engine.reload(new) }.exceptionOrNull()
            val reloadException = thrown as? com.yuybox.app.engine.EngineReloadException
            assertNotNull("后验失败必须回滚并上抛：$thrown", reloadException)
            val failed = reloadException!!
            assertTrue(failed.oldConfigRestored)
            assertTrue(failed.message.orEmpty().contains("local postcheck failed"))
            assertEquals(
                listOf(
                    "closeService",
                    "startOrReload:${new.config}",
                    "closeService",
                    "startOrReload:${old.config}",
                ),
                bridge.server.ops.toList(),
            )
            assertEquals(old, engine.attachedSessionForTest())
            assertEquals(ServiceMode.PROXY_ONLY, engine.currentSettingsForTest().serviceMode)

            // 恢复旧内核后同一引擎仍可继续正常 reload（不是停在半死状态）。
            failVerifyFor = ""
            val next = session(oldConfigSameMode, ServiceMode.PROXY_ONLY)
            engine.reload(next)
            assertEquals(next, engine.attachedSessionForTest())
            assertTrue(bridge.server.ops.contains("startOrReload:${next.config}"))
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun fullRestartRestoreFailureIsExplicitAndClearsHalfState() = runBlocking {
        val bridge = FakeBridge()
        val host = FakeHost()
        val engine = SingBoxEngine(bridge = bridge, localMixedVerify = { _, _ -> })
        val old = session(oldConfig, ServiceMode.VPN)
        val new = session(newConfig, ServiceMode.PROXY_ONLY)
        try {
            engine.start(old, host)
            bridge.server.ops.clear()
            // 新配置启动失败且恢复旧配置也失败（不能假装旧配置仍在运行）。
            bridge.server.failWhen = { it == new.config || it == old.config }
            val thrown = runCatching { engine.reload(new) }.exceptionOrNull()
            assertTrue("恢复失败必须明确抛错：$thrown", thrown is IllegalStateException)
            val restoreFailed = thrown!!
            assertTrue(restoreFailed.message.orEmpty().contains("旧配置恢复失败"))
            assertTrue(restoreFailed.message.orEmpty().contains("sing-box 全重启失败"))
            // 半状态已清理：commandServer 关闭并置空，会话清空。
            assertTrue(bridge.server.ops.contains("close"))
            assertNull(engine.attachedSessionForTest())
            // 旧配置恢复失败后引擎不再声称已启动（服务层二次 reload 会被明确拒绝）。
            val secondReload = runCatching { engine.reload(old) }.exceptionOrNull()
            assertNotNull(secondReload)
            assertTrue(secondReload!!.message.orEmpty().contains("尚未启动"))
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun fullRestartRestoreRunsLocalMixedPostcheckOnOldConfig() = runBlocking {
        // 1.0.16 第三轮：恢复旧内核成功后同样要跑 LocalMixedPostcheck 后验（不能只 start 完就报已恢复）。
        val bridge = FakeBridge()
        val host = FakeHost()
        val verified = ArrayList<String>()
        val engine = SingBoxEngine(
            bridge = bridge,
            localMixedVerify = { _, config -> verified += config },
        )
        val old = session(oldConfig, ServiceMode.VPN)
        val new = session(newConfig, ServiceMode.PROXY_ONLY)
        try {
            engine.start(old, host)
            verified.clear()
            bridge.server.ops.clear()
            bridge.server.failWhen = { it == new.config }
            val thrown = runCatching { engine.reload(new) }.exceptionOrNull()
            assertNotNull(thrown)
            // 新配置在 startOrReload 阶段就失败（未进入后验），恢复旧内核后必须对旧配置做本地入站后验。
            assertEquals(
                "恢复旧内核后必须对旧配置做本地入站后验",
                listOf(oldConfig),
                verified.toList(),
            )
            assertEquals(old, engine.attachedSessionForTest())
        } finally {
            runCatching { engine.stop() }
        }
    }

    @Test
    fun fullRestartRestorePostcheckFailureIsExplicitAndClearsHalfState() = runBlocking {
        // 1.0.16 第三轮：旧内核重新起来但本地入站后验仍失败 → 必须明确报「旧配置恢复失败」，不能假报已恢复。
        val bridge = FakeBridge()
        val host = FakeHost()
        var failVerify = false
        val engine = SingBoxEngine(
            bridge = bridge,
            localMixedVerify = { _, config ->
                if (failVerify && (config == newConfig || config == oldConfig)) {
                    throw IllegalStateException("local postcheck failed: $config")
                }
            },
        )
        val old = session(oldConfig, ServiceMode.VPN)
        val new = session(newConfig, ServiceMode.PROXY_ONLY)
        try {
            engine.start(old, host)
            failVerify = true
            bridge.server.ops.clear()
            val thrown = runCatching { engine.reload(new) }.exceptionOrNull()
            assertTrue("恢复后验失败必须明确抛错：$thrown", thrown is IllegalStateException)
            val message = thrown!!.message.orEmpty()
            assertTrue("必须说明旧配置恢复失败: $message", message.contains("旧配置恢复失败"))
            assertTrue("必须带出后验失败原因: $message", message.contains("local postcheck failed"))
            assertTrue("必须尝试过重新拉起旧配置", bridge.server.ops.contains("startOrReload:${old.config}"))
            assertNull("恢复后验失败必须清掉半状态，不能声称旧配置在运行", engine.attachedSessionForTest())
        } finally {
            runCatching { engine.stop() }
        }
    }

}
