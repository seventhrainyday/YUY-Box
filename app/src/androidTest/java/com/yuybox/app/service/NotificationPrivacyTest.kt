package com.yuybox.app.service

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.app.BuildConfig
import com.yuybox.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NotificationPrivacyTest {
    @Test
    fun alertPublicVersionsContainOnlyFixedTextAndNoActionsOrPrivateDetails() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (kind in YuyNotifications.PublicAlert.entries) {
            val channel = if (kind == YuyNotifications.PublicAlert.GUARD) "yuy_guard" else YuyNotifications.CHANNEL_MISC
            for (isChinese in listOf(true, false)) {
                val builder = NotificationCompat.Builder(context, channel)
                    .setSmallIcon(R.drawable.ic_stat_yuy)
                    .setContentTitle("Private fixture node")
                    .setContentText("Private fixture technical error")
                    .setStyle(NotificationCompat.BigTextStyle().bigText("Private fixture expanded error"))
                    .addAction(0, "Private action", null)
                val notification = YuyNotifications.protectAlert(builder, context, channel, kind, isChinese).build()
                assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
                assertEquals("Private fixture node", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals("v${BuildConfig.VERSION_NAME}", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
                val public = requireNotNull(notification.publicVersion)
                assertEquals(Notification.VISIBILITY_PUBLIC, public.visibility)
                assertEquals("YUY-Box", public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
                assertEquals(if (isChinese) kind.zh else kind.en, public.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                assertNull(public.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
                assertNull(public.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
                assertTrue(public.actions.isNullOrEmpty())
                assertNull(public.contentIntent)
            }
        }
    }

    @Test
    fun statusNotificationShowsCompleteVersionWithoutChangingPublicContent() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val notification = YuyNotifications.buildStatusNotification(context)
        assertEquals("v${BuildConfig.VERSION_NAME}", notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT).toString())
        val public = requireNotNull(notification.publicVersion)
        assertEquals(YuyNotifications.PUBLIC_TITLE, public.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertNull(public.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertTrue(public.actions.isNullOrEmpty())
    }
}
