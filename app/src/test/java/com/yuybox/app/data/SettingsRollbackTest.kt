package com.yuybox.app.data

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 24/25 并发设置回滚回归：快速连改 / 通知栏切模式 / 健康检查改选中节点并发时，
 * 失败回滚不得覆盖别人已经写入的新值。
 */
class SettingsRollbackTest {
    @Test
    fun routeModeRollbackOnlyTouchesValueWrittenByThisAttempt() {
        val original = AppSettings(routeMode = RouteMode.RULE)
        // 本次写入 GLOBAL，但期间用户已经把 routeMode 改成 DIRECT：回滚不得覆盖 DIRECT
        val concurrent = original.copy(routeMode = RouteMode.DIRECT)
        val rolled = SettingsRollback.routeMode(concurrent, written = RouteMode.GLOBAL, previous = RouteMode.RULE)
        assertEquals(RouteMode.DIRECT, rolled.routeMode)

        // 没有并发修改：正常回滚
        val written = original.copy(routeMode = RouteMode.GLOBAL)
        assertEquals(RouteMode.RULE, SettingsRollback.routeMode(written, RouteMode.GLOBAL, RouteMode.RULE).routeMode)
    }

    @Test
    fun notificationModeRollbackDoesNotClobberConcurrentBypassCnOrProfileChange() {
        val before = AppSettings(routeMode = RouteMode.RULE, bypassCn = false, selectedProfileId = "p1")
        val written = before.copy(routeMode = RouteMode.GLOBAL, bypassCn = true)
        // 健康检查同时把选中节点改成 p2（并保留本次 routeMode/bypassCn）
        val concurrent = written.copy(selectedProfileId = "p2", bypassCn = false)
        val rolled = SettingsRollback.notificationMode(
            current = concurrent,
            writtenRouteMode = RouteMode.GLOBAL,
            previousRouteMode = RouteMode.RULE,
            writtenBypassCn = true,
            previousBypassCn = false,
        )
        // routeMode 仍等于本次写入 → 回滚；bypassCn 已被别人改过 → 保持 false；selectedProfileId 不动
        assertEquals(RouteMode.RULE, rolled.routeMode)
        assertEquals(false, rolled.bypassCn)
        assertEquals("p2", rolled.selectedProfileId)
    }

    @Test
    fun healthFailoverRollbackKeepsUserSelectionMadeDuringProbe() {
        val before = AppSettings(selectedProfileId = "old")
        val written = before.copy(selectedProfileId = "candidate")
        // 用户手动切到 "user" （覆盖候选）
        val concurrent = written.copy(selectedProfileId = "user")
        val rolled = SettingsRollback.selectedProfileId(concurrent, written = "candidate", previous = "old")
        assertEquals("user", rolled.selectedProfileId)

        // 仍是候选值：回滚到 previous
        assertEquals("old", SettingsRollback.selectedProfileId(written, "candidate", "old").selectedProfileId)
    }

    @Test
    fun writtenFieldsRollbackIsPerFieldNotWholeObject() {
        val before = AppSettings(routeMode = RouteMode.RULE, bypassCn = false, selectedProfileId = "p1")
        val written = before.copy(routeMode = RouteMode.GLOBAL, bypassCn = true, selectedProfileId = "p2")
        // 并发修改：selectedProfileId 已是 p3
        val concurrent = written.copy(selectedProfileId = "p3")
        val rolled = SettingsRollback.writtenFields(concurrent, written, before)
        assertEquals(RouteMode.RULE, rolled.routeMode)
        assertEquals(false, rolled.bypassCn)
        assertEquals("p3", rolled.selectedProfileId)
    }

    @Test
    fun kernelFieldsRollbackOnlyRevertsFieldsStillEqualToAttempted() {
        val previous = AppSettings(routeMode = RouteMode.RULE, tunMtu = 9000, tunStack = com.yuybox.core.model.TunStack.MIXED)
        val attempted = previous.copy(
            routeMode = RouteMode.GLOBAL,
            tunMtu = 1400,
            tunStack = com.yuybox.core.model.TunStack.GVISOR,
        )
        // 并发：用户又把 tunMtu 改成 1500（不按本次尝试值）；其余保持尝试值
        val concurrent = attempted.copy(tunMtu = 1500)
        val rolled = SettingsRollback.kernelFields(concurrent, attempted, previous)
        assertEquals("routeMode 仍是本次写入值 → 回滚", RouteMode.RULE, rolled.routeMode)
        assertEquals("tunStack 仍是本次写入值 → 回滚", com.yuybox.core.model.TunStack.MIXED, rolled.tunStack)
        assertEquals("tunMtu 已被并发修改 → 保持最新 1500", 1500, rolled.tunMtu)

        // 无并发：全部回到 previous
        val clean = SettingsRollback.kernelFields(attempted, attempted, previous)
        assertEquals(previous, clean)
    }
}
