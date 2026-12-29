package com.yuybox.app.sub

import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.SubscriptionIds
import com.yuybox.core.model.SubscriptionRemap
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
        assertTrue(noticeValue.title.contains("已被订阅删除"))
        assertTrue(!noticeValue.bigText.contains("自动切换到"))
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
        assertTrue(cleared.contentText.contains("请手动选择"))
        assertTrue(!cleared.bigText.contains("没有其他可用节点"))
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

    @Test
    fun remappedSelectedNodeIdChangeIsSameNodeAndProducesNoNotice() {
        // 1.0.16 第三轮：升级首刷同一节点 id 从旧变新（remap 后仍存在）→ 不是「被删改选」，不得通知/写 WARN。
        val newProfiles = listOf(profile("new-id", "旧节点"))
        val idMap = mapOf("old-id" to "new-id")
        assertNull(
            BackgroundSelectionFallbackPolicy.evaluate(
                source = "subscription-worker",
                previousSelectedId = "old-id",
                previousSelectedName = "旧节点",
                previousStillExists = false,
                currentSelectedId = "new-id",
                currentSelectedName = "旧节点",
                remappedPreviousId = "new-id",
            ),
        )
        assertNull(
            BackgroundSelectionFallbackPolicy.resolve(
                source = "subscription-worker",
                previousSelectedId = "old-id",
                previousSelectedName = "旧节点",
                currentSelectedId = "new-id",
                profiles = newProfiles,
                idMap = idMap,
            ),
        )
        val logs = ArrayList<Pair<String, String>>()
        var notified = 0
        val handled = BackgroundSelectionFallbackPolicy.handle(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "new-id",
            profiles = newProfiles,
            notificationsEnabled = true,
            log = { level, message -> logs += level to message },
            notify = { notified++ },
            idMap = idMap,
        )
        assertTrue("remap 同节点不得触发 handle", !handled)
        assertTrue("remap 同节点不得写 WARN 改选日志: $logs", logs.isEmpty())
        assertEquals("remap 同节点不得发通知", 0, notified)
    }

    @Test
    fun nodeTrulyDeletedAfterRemapStillNotifies() {
        // 真正消失（idMap 没有映射到新 id，当前 fallback 是别的节点）→ 仍然必须通知。
        val notice = BackgroundSelectionFallbackPolicy.resolve(
            source = "subscription-worker",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "fallback-id",
            profiles = listOf(profile("fallback-id", "备用节点")),
            idMap = emptyMap(),
        )
        assertNotNull("真正被删改选必须通知（不得静默）", notice)
        assertTrue(notice!!.contentText.contains("旧节点"))
        // idMap 里映射出的新 id 也不在 profiles（数据不一致）且当前选中不是它 → 按真正消失处理，仍通知。
        val noticeMismatch = BackgroundSelectionFallbackPolicy.resolve(
            source = "manual-update",
            previousSelectedId = "old-id",
            previousSelectedName = "旧节点",
            currentSelectedId = "fallback-id",
            profiles = listOf(profile("fallback-id", "备用节点")),
            idMap = mapOf("old-id" to "gone-new-id"),
        )
        assertNotNull("当前选中不是 remap 后的同一节点时必须通知", noticeMismatch)
    }

    @Test
    fun credentialRotationRemapDoesNotProduceDeletedNodeNotice() {
        // 1.0.16 第五轮：上游轮换密码/UUID 后同一节点确定性 id 改变，idMap 仍要给出旧→新映射，
        // fallback 判定用迁移后的 id 比较，绝不能误弹「选中节点已删除」。
        fun node(password: String) = ProxyProfile(
            id = "tmp",
            type = Protocols.SHADOWSOCKS,
            name = "Front",
            server = "front.example.com",
            port = 8388,
            fields = mapOf(FieldKeys.METHOD to "aes-256-gcm", FieldKeys.PASSWORD to password),
        )
        val oldProfiles = SubscriptionIds.remapForSubscription("sub-1", listOf(node("old-password")))
        val newProfiles = SubscriptionIds.remapForSubscription("sub-1", listOf(node("new-password")))
        val oldId = oldProfiles.single().id
        val newId = newProfiles.single().id
        assertTrue("凭据轮换后 id 必须变化", oldId != newId)
        val idMap = SubscriptionRemap.buildProfileIdMap(oldProfiles, newProfiles)
        assertEquals("同名改密码仍必须迁移旧 id → 新 id", mapOf(oldId to newId), idMap)
        assertNull(
            "凭据轮换是同一节点，不得误报被删改选",
            BackgroundSelectionFallbackPolicy.resolve(
                source = "subscription-worker",
                previousSelectedId = oldId,
                previousSelectedName = "Front",
                currentSelectedId = newId,
                profiles = newProfiles,
                idMap = idMap,
            ),
        )
        var notified = 0
        val logs = ArrayList<Pair<String, String>>()
        val handled = BackgroundSelectionFallbackPolicy.handle(
            source = "subscription-worker",
            previousSelectedId = oldId,
            previousSelectedName = "Front",
            currentSelectedId = newId,
            profiles = newProfiles,
            notificationsEnabled = true,
            log = { level, message -> logs += level to message },
            notify = { notified++ },
            idMap = idMap,
        )
        assertTrue("凭据轮换不得触发改选通知/日志", !handled && notified == 0 && logs.isEmpty())
    }
}
