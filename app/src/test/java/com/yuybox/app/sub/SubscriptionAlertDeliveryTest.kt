package com.yuybox.app.sub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SubscriptionAlertDeliveryTest {
    @Test fun collidingSubscriptionHashesHaveIndependentNotificationIdentities() {
        assertEquals("FB".hashCode(), "Ea".hashCode())
        assertNotEquals(SubscriptionAlertIdentity.failureTag("FB"), SubscriptionAlertIdentity.failureTag("Ea"))
        assertNotEquals(SubscriptionAlertIdentity.SELECTION_TAG, SubscriptionAlertIdentity.failureTag("worker"))
    }

    @Test fun blockedOrFailedPostFallsBackAndRecoveryClearsOnlyItsOwnAlert() {
        val banners = mutableMapOf("other" to "unrelated alert")
        var cancelled = 0
        var allowed = false
        var throwOnPost = false
        val delivery = SubscriptionAlertDelivery(
            post = { if (throwOnPost) error("notification manager unavailable") else allowed },
            cancel = { cancelled++ },
            fallback = { if (it == null) banners.remove("target") else banners["target"] = it },
        )
        delivery.failure("channel blocked")
        assertEquals("channel blocked", banners["target"])
        throwOnPost = true
        delivery.failure("post failed")
        assertEquals("post failed", banners["target"])
        delivery.recovered()
        assertEquals(1, cancelled)
        assertEquals(mapOf("other" to "unrelated alert"), banners)
        throwOnPost = false
        allowed = true
        delivery.failure("posted successfully")
        assertNull(banners["target"])
    }
}
