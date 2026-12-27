package com.yuybox.app.system

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 项守卫 VPN 失败状态机 / 进程退出握手 / UI busy 恢复的纯 JVM 生命周期审计测试。
 * 不依赖 Android 真机、Context 或 Gradle instrumented 环境。
 */
class GuardSwitchLifecycleAuditTest {
    @Test
    fun guardTimeoutOnlyNotifiesAndNeverReleasesBlockingTunnel() {
        assertEquals(
            EngineSwitchGuardPolicy.GuardTimeoutAction.NOTIFY_KEEP_BLOCKING,
            EngineSwitchGuardPolicy.guardTimeoutAction(blocking = true),
        )
        assertEquals(
            EngineSwitchGuardPolicy.GuardTimeoutAction.NOTHING,
            EngineSwitchGuardPolicy.guardTimeoutAction(blocking = false),
        )
    }

    @Test
    fun abortNeverStopsGuardThatAlreadyOwnsTunnel() {
        assertFalse(EngineSwitchGuardPolicy.shouldStopGuardOnAbort(guardBlocking = true))
        assertTrue(EngineSwitchGuardPolicy.shouldStopGuardOnAbort(guardBlocking = false))
    }

    @Test
    fun existingGuardBlocksEvenWhenLocalTunIsAlreadyGone() {
        assertEquals(
            EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_GUARD,
            EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode = true, tunActive = false, guardReady = true),
        )
        // 仅代理模式（非 VPN）不建立全局 TUN，失败走普通清理。
        assertEquals(
            EngineSwitchGuardPolicy.FailureOutcome.NORMAL_FAILURE,
            EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode = false, tunActive = true, guardReady = true),
        )
    }

    @Test
    fun vpnEngineStartFailureDefersCloseTunUntilFailureOutcomeDecides() {
        assertTrue(EngineSwitchGuardPolicy.deferTunCloseForEngineStart(vpnMode = true))
        assertFalse(EngineSwitchGuardPolicy.deferTunCloseForEngineStart(vpnMode = false))

        // 守卫接管成功后守卫拥有 VPN，可以关闭本服务的旧 TUN（由 onSessionFailure 清理）。
        assertFalse(
            EngineSwitchGuardPolicy.failureKeepsDeferredTunClose(
                EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_GUARD,
            ),
        )
        // 守卫失败时必须继续保留唯一 TUN，直到用户手动停止或下次重试成功。
        assertTrue(
            EngineSwitchGuardPolicy.failureKeepsDeferredTunClose(
                EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_EXISTING_TUN,
            ),
        )
        assertFalse(
            EngineSwitchGuardPolicy.failureKeepsDeferredTunClose(
                EngineSwitchGuardPolicy.FailureOutcome.NORMAL_FAILURE,
            ),
        )
    }

    @Test
    fun reloadFailureKeepsDeferUntilOldConfigIsRestored() {
        assertTrue(EngineSwitchGuardPolicy.deferTunCloseForReload(vpnMode = true))
        assertFalse(EngineSwitchGuardPolicy.deferTunCloseForReload(vpnMode = false))

        // 恢复失败 -> 保留 defer，下一步 onEngineFailure 才能走守卫/保留现有 TUN。
        assertTrue(EngineSwitchGuardPolicy.deferredTunCloseAfterReload(vpnMode = true, restored = false))
        // EngineReloadException.oldConfigRestored 或 reload(oldSession) 成功 -> 必须复位。
        assertFalse(EngineSwitchGuardPolicy.deferredTunCloseAfterReload(vpnMode = true, restored = true))
        // 非 VPN 模式不进入延迟关闭状态。
        assertFalse(EngineSwitchGuardPolicy.deferredTunCloseAfterReload(vpnMode = false, restored = false))
    }

    @Test
    fun reloadFailureSequenceNeverClosesOnlyTunBeforeGuardDecision() {
        // 模拟：VPN 模式 reload 失败且旧配置未恢复
        val deferBeforeFailure = EngineSwitchGuardPolicy.deferTunCloseForReload(vpnMode = true)
        val deferAfterFailedRestore = EngineSwitchGuardPolicy.deferredTunCloseAfterReload(
            vpnMode = true,
            restored = false,
        )
        assertTrue(deferBeforeFailure)
        assertTrue(deferAfterFailedRestore)

        // 守卫不可用 -> 保留现有 TUN，defer 保持 true
        val blocked = EngineSwitchGuardPolicy.evaluateEngineFailure(
            vpnMode = true,
            tunActive = true,
            guardReady = false,
        )
        assertEquals(EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_EXISTING_TUN, blocked)
        assertTrue(EngineSwitchGuardPolicy.failureKeepsDeferredTunClose(blocked))

        // 守卫接管成功 -> 交由守卫清理旧 TUN，defer 复位
        val guarded = EngineSwitchGuardPolicy.evaluateEngineFailure(
            vpnMode = true,
            tunActive = true,
            guardReady = true,
        )
        assertEquals(EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_GUARD, guarded)
        assertFalse(EngineSwitchGuardPolicy.failureKeepsDeferredTunClose(guarded))
    }

    @Test
    fun abortAndFailurePathsAllRequestUiBusyClear() {
        // 取消切内核通过回调清 busy + 展示错误。
        assertEquals(
            EngineSwitchGuardPolicy.BlockedUiExit.CLEAR_BUSY_AND_SHOW_ERROR,
            EngineSwitchGuardPolicy.blockedUiExit(aborted = true),
        )
        // 未取消（正常继续重启）不需要额外清 busy。
        assertEquals(
            EngineSwitchGuardPolicy.BlockedUiExit.NONE,
            EngineSwitchGuardPolicy.blockedUiExit(aborted = false),
        )
    }
}
