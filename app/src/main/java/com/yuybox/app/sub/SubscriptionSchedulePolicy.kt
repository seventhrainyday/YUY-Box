package com.yuybox.app.sub

import com.yuybox.core.model.AppSettings

/** 冷启动与设置页共用，调度不得用默认 24h 覆盖已保存的开关和间隔。 */
internal object SubscriptionSchedulePolicy {
    fun apply(settings: AppSettings, schedule: (Int) -> Unit, cancel: () -> Unit) {
        if (settings.subscriptionAutoUpdate) schedule(settings.subscriptionIntervalHours.coerceAtLeast(1)) else cancel()
    }
}
