package com.yuybox.app.ui.state

import com.yuybox.app.data.eligibleForProbe
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.Subscription
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

/** A missing or unreadable subscription must not make its nodes eligible for a batch probe. */
internal fun batchTestProfiles(
    profiles: List<ProxyProfile>,
    subscriptions: List<Subscription>,
    requested: List<ProxyProfile>? = null,
): List<ProxyProfile> {
    val byId = subscriptions.associateBy { it.id }
    // A subscription refresh or edit can reuse an ID for a different address or group.
    val visible = requested?.associateBy { it.id }
    return profiles.filter { profile ->
        (visible == null || visible[profile.id] == profile) && profile.eligibleForProbe(byId[profile.subscriptionId])
    }
}

internal data class TcpSession(
    val generation: Long,
    val status: ConnectionStatus,
    val engine: KernelEngine,
    val mode: ServiceMode,
)

/** A new single test can supersede one member of an older batch without cancelling its peers. */
internal class TcpTestRuns(private val session: () -> TcpSession) {
    private val owners = ConcurrentHashMap<String, Job>()

    suspend fun <T> run(profiles: List<ProxyProfile>, action: suspend ((String) -> Boolean) -> T): T {
        val start = session()
        val owner = currentCoroutineContext().job
        profiles.forEach { owners[it.id] = owner }
        try {
            return action { id -> owner.isActive && owners[id] === owner && session() == start }
        } finally {
            profiles.forEach { owners.remove(it.id, owner) }
        }
    }
}

/** UI counts and dispatch share the committed session. Xray can only test the live mixed-inbound exit. */
internal data class BatchUrlSession(
    val engine: KernelEngine,
    val generation: Long,
    val tags: Map<String, String>,
    val mixedExit: String?,
) {
    fun targets(eligible: List<ProxyProfile>, settings: AppSettings): List<ProxyProfile> = eligible.filter { profile ->
        val tag = tags[profile.id]
        !tag.isNullOrBlank() && EngineSelection.forProfile(profile, settings) == engine &&
            (engine != KernelEngine.XRAY || tag == mixedExit)
    }.distinctBy { tags[it.id] }

    /** Never continue a queued probe against a replacement session, even if it reuses the same tags. */
    suspend fun dispatch(
        targets: List<ProxyProfile>,
        current: () -> BatchUrlSession?,
        test: suspend (String) -> String?,
    ): Int? {
        var errors = 0
        for (profile in targets) {
            if (current() != this) return null
            if (test(tags.getValue(profile.id)) != null) errors++
        }
        return errors.takeIf { current() == this }
    }
}
