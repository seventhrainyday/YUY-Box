package com.yuybox.app.data

import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription

data class LatencyRecord(
    val profileId: String,
    val tcpMs: Int?,
    val urlMs: Int?,
    val testedAt: Long,
    /** 最近若干次延迟（毫秒），用于延迟历史小图。 */
    val history: List<Int> = emptyList(),
) {
    /** Engines replay old samples. On a tie with a failed test, wait for a demonstrably later sample. */
    internal fun acceptsLiveDelay(timeSeconds: Long): Boolean {
        val last = testedAt / 1000L
        return timeSeconds > last || (timeSeconds == last && (tcpMs != null || urlMs != null))
    }
}

internal fun ProxyProfile.sameLatencyTarget(other: ProxyProfile) =
    server == other.server && port == other.port && type == other.type

/** Shared by the filtered list and the repository immediately before a queued test dials. */
internal fun ProxyProfile.eligibleForProbe(subscription: Subscription?): Boolean = usable &&
    if (subscriptionId == null) source == ProfileSource.MANUAL
    else subscription != null && subscription.id == subscriptionId && subscription.enabled && subscription.url.isNotBlank()
