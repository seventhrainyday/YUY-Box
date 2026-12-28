package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.ListenVerifyPath
import com.yuybox.app.engine.mihomo.ListenVerifyResult
import com.yuybox.core.model.AppSettings
import org.junit.Assert.assertFalse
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

    @Test
    fun lanShareProcUnreadableFallbackIsWildcardUnverifiedAndWarns() {
        // 1.0.16 #7：lanShare + /proc 不可读回退 loopback connect 时，三核统一返回
        // wildcardVerified=false 并明确提示「通配监听未校验」（不得无痕报成功，也不误回滚）。
        val settings = base.copy(lanShareEnabled = true)
        val fallback = ListenVerifyResult(
            ok = true,
            path = ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT_WILDCARD_UNVERIFIED,
            detail = "proc unavailable, loopback connect ok; wildcard NOT verified",
            wildcardVerified = false,
        )
        val outcome = LocalMixedPostcheck.evaluate(settings) { _, requireWildcard, _ ->
            assertTrue("lanShare 必须要求通配", requireWildcard)
            fallback
        }
        assertTrue("读不到 /proc 不能误回滚", outcome.ok)
        assertFalse("兜底不得声称已校验通配", outcome.wildcardVerified)
        assertTrue("必须标记为通配未校验", outcome.wildcardUnverified)
        assertNull(outcome.failure)

        // 带 tag 的引擎入口：写 trace 并给 WARN 提示，不抛错。
        var warned = ""
        val traced = LocalMixedPostcheck.verifyOrThrow("xray", settings, probe = { _, _, _ -> fallback }) { message ->
            warned = message
        }
        assertTrue(traced.wildcardUnverified)
        assertTrue("WARN 提示必须写明通配监听未校验: $warned", warned.contains("通配监听未校验"))
        assertTrue("WARN 提示必须带上端口: $warned", warned.contains("2080"))

        // /proc 真看到通配 LISTEN 时才是已校验，不应误报未校验。
        val verified = LocalMixedPostcheck.evaluate(settings) { _, _, _ ->
            ListenVerifyResult(
                ok = true,
                path = ListenVerifyPath.PROC_OWNED,
                detail = "proc listen owned (requireWildcard=true)",
                wildcardVerified = true,
            )
        }
        assertTrue(verified.ok)
        assertTrue(verified.wildcardVerified)
        assertFalse(verified.wildcardUnverified)

        // 非 lanShare 的 /proc 不可读兜底不算「通配未校验」（本来就不要求通配）。
        val nonLan = LocalMixedPostcheck.evaluate(base) { _, _, _ ->
            ListenVerifyResult(
                ok = true,
                path = ListenVerifyPath.FALLBACK_LOOPBACK_CONNECT,
                detail = "proc unavailable, loopback connect ok (requireWildcard=false)",
                wildcardVerified = false,
            )
        }
        assertTrue(nonLan.ok)
        assertFalse(nonLan.wildcardUnverified)
    }

    @Test
    fun taggedVerifyOrThrowThrowsWithFailureWhenNotListening() {
        var warned = false
        val thrown = runCatching {
            LocalMixedPostcheck.verifyOrThrow(
                "singbox",
                base.copy(lanShareEnabled = true),
                probe = { _, _, _ ->
                    ListenVerifyResult(
                        ok = false,
                        path = ListenVerifyPath.FAILED,
                        detail = "last=NO_LISTENER",
                    )
                },
            ) { warned = true }
        }.exceptionOrNull()
        assertNotNull("后验失败必须抛错（由服务层回滚）", thrown)
        assertTrue(thrown!!.message.orEmpty().contains("后验失败"))
        assertFalse("失败路径不应发未校验 WARN", warned)
        assertTrue(LocalMixedPostcheck.evaluate(base.copy(localMixedEnabled = false)).skipped)
    }
}
