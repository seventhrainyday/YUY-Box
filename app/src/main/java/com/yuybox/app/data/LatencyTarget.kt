package com.yuybox.app.data

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.ProxyProfile
import java.security.MessageDigest
import java.util.Base64

/** Keep edits to names, ordering and group labels independent of the measured endpoint. */
private fun ProxyProfile.latencyTarget() = ProxyProfile(
    id = "", type = type, server = server, port = port, fields = fields.toSortedMap(),
    detourProfileId = detourProfileId, subscriptionId = subscriptionId, source = source,
    engineOverride = engineOverride,
)

internal fun ProxyProfile.sameLatencyTarget(other: ProxyProfile) = latencyTarget() == other.latencyTarget()

internal fun ProxyProfile.latencyTargetKey(): String {
    val encoded = AppJson.encodeToString(ProxyProfile.serializer(), latencyTarget())
    val digest = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray())
    return "$latencyGeneration:" + Base64.getEncoder().encodeToString(digest)
}
