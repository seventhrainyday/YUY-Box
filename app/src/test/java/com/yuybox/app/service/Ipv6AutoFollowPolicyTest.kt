package com.yuybox.app.service

import com.yuybox.core.model.Ipv6Mode
import org.junit.Assert.assertEquals
import org.junit.Test

class Ipv6AutoFollowPolicyTest {
    private var now = 0L
    private var policy = Ipv6AutoFollowPolicy(debounceMs = 1_000L) { now }

    private fun state(
        configured: Ipv6Mode,
        effective: Ipv6Mode?,
        available: Boolean,
    ) = Ipv6AutoFollowPolicy.State(
        configuredMode = configured,
        effectiveMode = effective,
        ipv6Available = available,
    )

    @Test
    fun onlyAutoModeCanFollow() {
        now = 0L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.ENABLED, Ipv6Mode.ENABLED, available = false)),
        )
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.DISABLED, Ipv6Mode.DISABLED, available = true)),
        )
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.PROXY_ONLY, Ipv6Mode.PROXY_ONLY, available = true)),
        )
        // 即使时间过去很久，非 AUTO 也不产生 Wait/Reload。
        now = 60_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.DISABLED, Ipv6Mode.DISABLED, available = true)),
        )
    }

    @Test
    fun noReloadWithoutIpv6CapabilityChange() {
        now = 0L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = true)),
        )
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.DISABLED, available = false)),
        )
    }

    @Test
    fun unresolvedEffectiveModeIsNotGuessed() {
        now = 0L
        for (effective in listOf(null, Ipv6Mode.AUTO, Ipv6Mode.PROXY_ONLY)) {
            assertEquals(
                "有效模式未知($effective)不得触发跟随",
                Ipv6AutoFollowPolicy.Decision.None,
                policy.evaluate(state(Ipv6Mode.AUTO, effective, available = false)),
            )
        }
    }

    @Test
    fun capabilityChangeDebouncesThenReloadsOnce() {
        now = 0L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 400L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 600L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 999L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 1_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        // 同一能力变化在重载成功后/失败后都不重复产出 reload。
        now = 5_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
    }

    @Test
    fun callbackStormForSameTargetProducesSingleReload() {
        now = 0L
        var reloadCount = 0
        var waitCount = 0
        // 每 100ms 一次相同能力的回调风暴；去抖窗口从首次观察开始算，不因风暴重置。
        for (tick in 0..20) {
            now = tick * 100L
            when (policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false))) {
                Ipv6AutoFollowPolicy.Decision.None -> Unit
                is Ipv6AutoFollowPolicy.Decision.Wait -> waitCount++
                is Ipv6AutoFollowPolicy.Decision.Reload -> reloadCount++
            }
        }
        assertEquals(10, waitCount)
        assertEquals(1, reloadCount)
    }

    @Test
    fun targetFlipWithinWindowResetsDebounce() {
        now = 0L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        // 500ms 后能力回到当前会话生效模式：取消待处理跟随。
        now = 500L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = true)),
        )
        // 再次丢失 IPv6：必须从新的时间点重新等待完整窗口。
        now = 600L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 1_599L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 1_600L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
    }

    @Test
    fun failedReloadDoesNotRetryUntilCapabilityChangesAgain() {
        now = 0L
        policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false))
        now = 1_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        policy.onReloadFailed()
        now = 2_000L
        assertEquals(
            "失败后同一能力不重复触发（旧会话继续运行）",
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        // 网络带 IPv6 回来后与当前生效模式一致：清空失败标记。
        now = 2_500L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = true)),
        )
        // 真正的再次能力变化才重新允许跟随。
        now = 2_600L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 3_600L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
    }

    @Test
    fun followsBothDirectionsAfterEffectiveModeUpdates() {
        now = 0L
        policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false))
        now = 1_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        // 重载成功：active meta 的 effective 变为 DISABLED；能力未变不再跟随。
        now = 1_500L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.DISABLED, available = false)),
        )
        // 之后获得全局 IPv6：反向跟随。
        now = 2_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.ENABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.DISABLED, available = true)),
        )
        now = 3_000L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.DISABLED, Ipv6Mode.ENABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.DISABLED, available = true)),
        )
        policy.onReloadSucceeded()
        now = 3_100L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = true)),
        )
    }

    @Test
    fun switchingAwayFromAutoCancelsPendingFollow() {
        now = 0L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 500L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.None,
            policy.evaluate(state(Ipv6Mode.ENABLED, Ipv6Mode.ENABLED, available = false)),
        )
        // 切回 AUTO 必须重新从零去抖，不沿用之前残留的待处理状态。
        now = 600L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Wait(Ipv6Mode.DISABLED, 1_000L),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
        now = 1_600L
        assertEquals(
            Ipv6AutoFollowPolicy.Decision.Reload(Ipv6Mode.ENABLED, Ipv6Mode.DISABLED),
            policy.evaluate(state(Ipv6Mode.AUTO, Ipv6Mode.ENABLED, available = false)),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonPositiveDebounceIsRejected() {
        Ipv6AutoFollowPolicy(debounceMs = 0L)
    }
}
