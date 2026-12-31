package com.yuybox.app.service

import com.yuybox.app.data.latencyTargetKey
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyProfile

/** Both the generated mapping and the measured target belong to the running engine generation. */
internal data class UrlTestSession(
    val engine: KernelEngine,
    val generation: Long,
    val tags: Map<String, String>,
    val mixedExit: String?,
    val targetKeys: Map<String, String>,
    val startedSeconds: Long = System.currentTimeMillis() / 1000L,
) {
    private val ids = tags.entries.associate { (id, tag) -> tag to id }

    override fun toString() = "UrlTestSession(engine=$engine, generation=$generation, nodes=${targetKeys.size})"

    fun tagFor(profile: ProxyProfile): String? {
        val tag = tags[profile.id]?.takeIf { it.isNotBlank() } ?: return null
        if (!profile.usable || targetKeys[profile.id] != profile.latencyTargetKey()) return null
        return tag
    }

    fun profileId(sample: DelayInfo): String? = ids[sample.tag]?.takeIf {
        generation == sample.generation && it in targetKeys
    }

    fun accepts(sample: DelayInfo, history: Boolean): Boolean =
        sample.generation == generation && (!history || sample.timeSeconds > startedSeconds)

    fun matchingTags(profiles: List<ProxyProfile>) = buildMap {
        profiles.forEach { profile -> tagFor(profile)?.let { put(profile.id, it) } }
    }

    /** Xray can only test the live mixed-inbound exit. */
    fun targets(eligible: List<ProxyProfile>, settings: AppSettings): List<ProxyProfile> = eligible.filter { profile ->
        val tag = tagFor(profile)
        tag != null && EngineSelection.forProfile(profile, settings) == engine &&
            (engine != KernelEngine.XRAY || tag == mixedExit)
    }.distinctBy { tags[it.id] }

    /** Recheck each queued row and the session after any suspending read. */
    suspend fun dispatch(
        targets: List<ProxyProfile>,
        current: () -> UrlTestSession?,
        eligible: suspend (ProxyProfile) -> Boolean = { true },
        test: suspend (String) -> String?,
    ): Int? {
        var errors = 0
        for (profile in targets) {
            val tag = tagFor(profile) ?: return null
            if (!eligible(profile) || current() !== this) return null
            if (test(tag) != null) errors++
        }
        return errors.takeIf { current() === this }
    }
}
