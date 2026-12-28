package com.yuybox.app.sub

import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.0.16 #5b：后台订阅更新删掉当前选中节点并自动切 fallback 时必须通知用户（通知 + 日志），
 * 不允许静默改选。这里验证纯逻辑判定与文案（Android 层只负责落日志/发通知）。
 */
class BackgroundSelectionFallbackPolicyTest {
    private fun profile(id: String, name: String) = ProxyProfile(
        id = id,
        type = "vless",
        name = name,
        server = "example.com",
        port = 443,
    )

    @Test
    fun deletedSelectedNodeSwitchedToFallbackProducesNotice() {
        val notice = BackgroundSelectionFallbackPolicy.evaluate(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            previousStillExists = false,
            currentSelectedId = "fallback-id",
            currentSelectedName = "备用节点",
        )
        assertNotNull("被删改选必须产生通知（不得静默）", notice)
        val noticeValue = notice!!
        assertTrue(noticeValue.title.contains("已切换到"))
        assertTrue(noticeValue.contentText.contains("旧节点"))
        assertTrue(noticeValue.contentText.contains("备用节点"))
        assertTrue("日志必须标明来源与改选前后", noticeValue.logMessage.contains("subscription-worker"))
        assertTrue(noticeValue.logMessage.contains("旧节点"))
        assertTrue(noticeValue.logMessage.contains("fallback-id"))
        assertEquals("profiles", noticeValue.targetScreen)
    }

    @Test
    fun deletedSelectedNodeWithNoFallbackProducesClearedNotice() {
        val notice = BackgroundSelectionFallbackPolicy.evaluate(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            previousStillExists = false,
            currentSelectedId = null,
            currentSelectedName = null,
        )
        assertNotNull(notice)
        val cleared = notice!!
        assertTrue(cleared.title.contains("清空"))
        assertTrue(cleared.bigText.contains("旧节点"))
        assertTrue(cleared.logMessage.contains("null"))
    }

    @Test
    fun selectedNodeStillExistingOrUnchangedProducesNoNotice() {
        // 选中节点仍在：不应打扰。
        assertNull(
            BackgroundSelectionFallbackPolicy.evaluate(
                source = "subscription-worker",
                previousSelectedId = "keep-id",
                previousSelectedName = "保留节点",
                previousStillExists = true,
                currentSelectedId = "keep-id",
                currentSelectedName = "保留节点",
            ),
        )
        // 本来就没选节点：不通知。
        assertNull(
            BackgroundSelectionFallbackPolicy.evaluate(
                source = "subscription-worker",
                previousSelectedId = null,
                previousSelectedName = null,
                previousStillExists = false,
                currentSelectedId = "fallback-id",
                currentSelectedName = "备用节点",
            ),
        )
        // 选中项没变化：不通知（即使外部传入 previousStillExists=false 的异常组合）。
        assertNull(
            BackgroundSelectionFallbackPolicy.evaluate(
                source = "subscription-worker",
                previousSelectedId = "same-id",
                previousSelectedName = "同节点",
                previousStillExists = false,
                currentSelectedId = "same-id",
                currentSelectedName = "同节点",
            ),
        )
    }

    @Test
    fun resolveReadsProfilesToDecideAndNameFallback() {
        val profiles = listOf(profile("fallback-id", "备用节点"))
        val notice = BackgroundSelectionFallbackPolicy.resolve(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "fallback-id",
            profiles = profiles,
        )
        assertNotNull(notice)
        assertTrue(notice!!.contentText.contains("备用节点"))

        // 旧选中节点仍在 profiles 中 → 不是「被删改选」，不通知。
        val kept = BackgroundSelectionFallbackPolicy.resolve(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "fallback-id",
            profiles = profiles + profile("old-id", "旧节点"),
        )
        assertNull(kept)
    }

    @Test
    fun handleAlwaysLogsAndNotifiesWhenEnabled() {
        val logs = ArrayList<Pair<String, String>>()
        val notified = ArrayList<BackgroundSelectionFallbackPolicy.Notice>()
        val handled = BackgroundSelectionFallbackPolicy.handle(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "fallback-id",
            profiles = listOf(profile("fallback-id", "备用节点")),
            notificationsEnabled = true,
            log = { level, message -> logs += level to message },
            notify = { notified += it },
        )
        assertTrue(handled)
        assertTrue("必须写日志（WARN）", logs.any { it.first == "WARN" && it.second.contains("subscription-worker") })
        assertEquals(1, notified.size)
        assertTrue(notified.single().contentText.contains("备用节点"))

        // 通知被用户关闭也必须写日志（不能静默），只是不弹通知。
        val disabledLogs = ArrayList<Pair<String, String>>()
        var disabledNotified = 0
        val handledDisabled = BackgroundSelectionFallbackPolicy.handle(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "fallback-id",
            profiles = listOf(profile("fallback-id", "备用节点")),
            notificationsEnabled = false,
            log = { level, message -> disabledLogs += level to message },
            notify = { disabledNotified++ },
        )
        assertTrue(handledDisabled)
        assertTrue(disabledLogs.any { it.first == "WARN" })
        assertTrue(disabledLogs.any { it.second.contains("notifications disabled") })
        assertEquals(0, disabledNotified)
    }
}
