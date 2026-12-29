package com.yuybox.app.sub

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.UpdatePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 订阅更新失败通知策略：只在失败且未关闭通知时提示，内容含原因/保留旧节点/路径/订阅页入口。 */
class SubscriptionUpdateNotificationPolicyTest {
    @Test
    fun failureNoticeRedactsCredentialsInNameAndReasonBeforeFormatting() {
        val notice = SubscriptionUpdateNotificationPolicy.buildFailureNotice(
            subscriptionName = "Test subscription password=fixture-name-secret",
            reason = "HTTP 500 access_token=fixture-error-secret",
            path = UpdatePath.PROXY,
        )
        assertTrue(notice.title.contains("Test subscription"))
        assertTrue(notice.contentText.contains("HTTP 500"))
        for (text in listOf(notice.title, notice.contentText, notice.bigText)) {
            assertFalse(text.contains("fixture-name-secret"))
            assertFalse(text.contains("fixture-error-secret"))
        }
    }

    @Test
    fun shouldNotifyOnlyWhenNotificationsEnabled() {
        assertTrue(SubscriptionUpdateNotificationPolicy.shouldNotify(AppSettings()))
        assertFalse(
            SubscriptionUpdateNotificationPolicy.shouldNotify(AppSettings(notificationEnabled = false)),
        )
    }

    @Test
    fun chineseFailureNoticeNamesReasonOldProfilesPathAndTarget() {
        val notice = SubscriptionUpdateNotificationPolicy.buildFailureNotice(
            subscriptionName = "主力订阅",
            reason = "服务器返回 HTTP 500（旧节点已保留）",
            path = UpdatePath.PROXY,
            isChinese = true,
        )
        assertTrue(notice.title.contains("订阅更新失败"))
        assertTrue(notice.title.contains("主力订阅"))
        assertTrue(notice.contentText.contains("HTTP 500"))
        assertTrue(notice.bigText.contains("旧节点已保留"))
        assertTrue(notice.bigText.contains("经代理 (proxy)"))
        assertEquals("subscriptions", notice.targetScreen)
    }

    @Test
    fun englishFailureNoticeKeepsPathAndRetentionInfo() {
        val notice = SubscriptionUpdateNotificationPolicy.buildFailureNotice(
            subscriptionName = "Main",
            reason = "Connection refused",
            path = UpdatePath.DIRECT,
            isChinese = false,
        )
        assertTrue(notice.title.contains("Subscription update failed"))
        assertTrue(notice.bigText.contains("Old profiles kept"))
        assertTrue(notice.bigText.contains("Direct (direct)"))
        assertEquals("subscriptions", notice.targetScreen)
    }

    @Test
    fun blankReasonStillProducesExplicitFailureText() {
        val notice = SubscriptionUpdateNotificationPolicy.buildFailureNotice(
            subscriptionName = "",
            reason = "   ",
            path = UpdatePath.PROXY,
            isChinese = true,
        )
        assertTrue(notice.bigText.contains("未知错误"))
        assertTrue(notice.bigText.contains("经代理 (proxy)"))
    }
}
