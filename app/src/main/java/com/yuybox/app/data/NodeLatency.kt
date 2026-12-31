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
    /** A TCP success cannot prove a replayed URL sample came after a failure in the same second. */
    internal fun acceptsLiveDelay(timeSeconds: Long): Boolean {
        val last = testedAt / 1000L
        return timeSeconds > last || (timeSeconds == last && (urlMs ?: 0) > 0)
    }

    /** Engine timestamps have second precision. A failure wins a tie, whichever callback arrives first. */
    internal fun withUrlSample(ms: Int?, now: Long, historySize: Int): LatencyRecord? {
        val sample = ms?.takeIf { it > 0 }
        val seconds = now / 1000L
        if (seconds < testedAt / 1000L || (sample != null && !acceptsLiveDelay(seconds))) return null
        return copy(
            tcpMs = tcpMs.takeIf { sample != null },
            urlMs = sample,
            testedAt = maxOf(testedAt, now),
            history = if (sample == null) history else (history + sample).takeLast(historySize),
        )
    }
}

internal fun ProxyProfile.sameLatencyTarget(other: ProxyProfile) =
    server == other.server && port == other.port && type == other.type

/** Shared by the filtered list and the repository immediately before a queued test dials. */
internal fun ProxyProfile.eligibleForProbe(subscription: Subscription?): Boolean = usable &&
    if (subscriptionId == null) source == ProfileSource.MANUAL
    else subscription != null && subscription.id == subscriptionId && subscription.enabled && subscription.url.isNotBlank()
