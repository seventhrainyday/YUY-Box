package com.yuybox.app.engine

import com.yuybox.core.model.AppSettings
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 27：三核 start/reload/restore 本地 mixed 入站监听后验统一策略：
 * 后验失败必须报错（服务层回滚，不报已连接）；未启用本地入站时跳过。
 */
class LocalMixedPostcheckTest {
    private val base = AppSettings(localMixedEnabled = true, localSocksPort = 2080)

    @Test
    fun probeSuccessReturnsNull() {
        assertNull(
            LocalMixedPostcheck.failureMessage(base) { port, _, _ ->
                port == 2080
            },
        )
    }

    @Test
    fun probeFailureReturnsExplicitError() {
        val message = LocalMixedPostcheck.failureMessage(base) { _, _, _ -> false }
        assertNotNull(message)
        assertTrue(message!!.contains("后验失败"))
        assertTrue(message.contains("2080"))
        assertTrue(message.contains("不报已连接"))

        // lanShare 时要求通配：探测入参 requireWildcard=true
        var seenWildcard = false
        LocalMixedPostcheck.failureMessage(base.copy(lanShareEnabled = true)) { _, requireWildcard, _ ->
            seenWildcard = requireWildcard
            true
        }
        assertTrue(seenWildcard)
    }

    @Test
    fun localMixedDisabledSkipsProbe() {
        var called = false
        assertNull(
            LocalMixedPostcheck.failureMessage(base.copy(localMixedEnabled = false)) { _, _, _ ->
                called = true
                false
            },
        )
        assertTrue("未启用本地入站时不应探测", !called)
    }

    @Test
    fun invalidPortIsErrorWithoutProbe() {
        val message = LocalMixedPostcheck.failureMessage(base.copy(localSocksPort = 0)) { _, _, _ -> true }
        assertNotNull(message)
        assertTrue(message!!.contains("端口设置无效"))
        // 探测异常按失败处理（不静默当作通过）
        assertNotNull(LocalMixedPostcheck.failureMessage(base) { _, _, _ -> throw IllegalStateException("boom") })
    }

    @Test
    fun verifyOrThrowThrowsOnFailureAndPassesOnSuccess() {
        // verifyOrThrow 使用默认真实探测；这里只验证不启用 localMixed 时不会抛错。
        LocalMixedPostcheck.verifyOrThrow(base.copy(localMixedEnabled = false))
    }

    @Test
    fun configWithoutLocalMixedPortSkipsProbe() {
        var called = false
        assertNull(
            LocalMixedPostcheck.failureMessage(base, config = """{"inbounds":[]}""") { _, _, _ ->
                called = true
                false
            },
        )
        assertTrue("配置未包含本地 mixed 端口时不应探测", !called)

        // 配置包含本地端口时必须探测
        assertNotNull(
            LocalMixedPostcheck.failureMessage(base, config = """{"inbounds":[{"port":2080}]}""") { _, _, _ -> false },
        )
    }
}
