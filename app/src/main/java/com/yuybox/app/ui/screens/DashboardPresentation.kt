package com.yuybox.app.ui.screens

import com.yuybox.app.ui.theme.formatDuration

/** No clock is shown until the service supplies a valid start timestamp. */
internal fun dashboardUptime(connected: Boolean, startedAt: Long, now: Long): String =
    if (connected && startedAt > 0 && now >= startedAt) formatDuration(now - startedAt) else "—"
