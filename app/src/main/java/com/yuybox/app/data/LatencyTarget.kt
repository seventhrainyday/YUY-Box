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

/**
 * [previous] contains all rows retaining their IDs. A changed detour reference already makes its
 * own row a seed, so only unchanged edges are needed to reach every dependent, even in cycles.
 * Bump their persisted generations together so a later change back cannot revive old live samples.
 */
internal fun changedLatencyTargets(
    writes: List<ProxyProfile>,
    previous: Map<String, ProxyProfile>,
): Set<String> {
    val changed = HashSet<String>()
    for (profile in writes) {
        if (previous[profile.id]?.sameLatencyTarget(profile) != true) changed.add(profile.id)
    }
    if (changed.isEmpty() || previous.isEmpty()) return changed
    val dependents = HashMap<String, MutableList<String>>()
    for (profile in previous.values) {
        if (profile.id in changed) continue
        val detour = profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        dependents.getOrPut(detour) { ArrayList() }.add(profile.id)
    }
    val pending = ArrayDeque(changed)
    while (pending.isNotEmpty()) {
        for (id in dependents[pending.removeFirst()].orEmpty()) {
            if (changed.add(id)) pending.addLast(id)
        }
    }
    return changed
}

internal fun ProxyProfile.latencyTargetKey(): String {
    val encoded = AppJson.encodeToString(ProxyProfile.serializer(), latencyTarget())
    val digest = MessageDigest.getInstance("SHA-256").digest(encoded.toByteArray())
    return "$latencyGeneration:" + Base64.getEncoder().encodeToString(digest)
}
