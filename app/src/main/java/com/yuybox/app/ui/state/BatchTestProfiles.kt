package com.yuybox.app.ui.state

import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription

/** A missing or unreadable subscription must not make its nodes eligible for a batch probe. */
internal fun batchTestProfiles(
    profiles: List<ProxyProfile>,
    subscriptions: List<Subscription>,
    requested: Set<String>? = null,
): List<ProxyProfile> {
    // YuyRepository decodes unreadable subscriptions as placeholders with an empty URL.
    val enabled = subscriptions.filter { it.enabled && it.url.isNotBlank() }.mapTo(hashSetOf()) { it.id }
    return profiles.filter { profile ->
        (requested == null || profile.id in requested) && profile.usable &&
            (profile.subscriptionId?.let { it in enabled } ?: (profile.source == ProfileSource.MANUAL))
    }
}

/** A stale live tag alone is insufficient after disabling a node or switching engines. */
internal fun batchUrlTags(
    eligible: List<ProxyProfile>,
    settings: AppSettings,
    engine: KernelEngine,
    liveTags: Map<String, String>,
): List<String> = eligible.mapNotNull { profile ->
    if (EngineSelection.forProfile(profile, settings) == engine) liveTags[profile.id]?.takeIf { it.isNotBlank() }
    else null
}.distinct()
