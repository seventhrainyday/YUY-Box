package com.yuybox.app.sub

import com.yuybox.core.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Test

class SubscriptionSchedulePolicyTest {
    @Test fun startupHonorsStoredSwitchAndInterval() {
        val scheduled = mutableListOf<Int>()
        var cancelled = 0
        fun apply(settings: AppSettings) = SubscriptionSchedulePolicy.apply(settings, { scheduled += it }, { cancelled++ })
        apply(AppSettings(subscriptionAutoUpdate = false, subscriptionIntervalHours = 48))
        assertEquals(emptyList<Int>(), scheduled)
        assertEquals(1, cancelled)
        apply(AppSettings(subscriptionAutoUpdate = true, subscriptionIntervalHours = 48))
        assertEquals(listOf(48), scheduled)
        apply(AppSettings(subscriptionAutoUpdate = true, subscriptionIntervalHours = 0))
        assertEquals(listOf(48, 1), scheduled)
    }
}
