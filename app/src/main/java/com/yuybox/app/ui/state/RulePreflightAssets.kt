package com.yuybox.app.ui.state

import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class RulePreflightAssets(
    val cachedSrs: Set<String> = emptySet(),
    val missingDat: Set<String> = emptySet(),
    val includeGfw: Boolean = false,
)

/** Called on IO for an unsaved candidate. READY for the base DAT does not imply it contains GFW. */
internal fun rulePreflightAssets(
    engine: KernelEngine,
    rule: RouteRule,
    hasSrs: (String) -> Boolean,
    datTags: () -> Set<String>,
): RulePreflightAssets {
    val tags = RuleSets.requiredTags(rule)
    if (tags.isEmpty()) return RulePreflightAssets()
    if (engine == KernelEngine.SING_BOX) return RulePreflightAssets(cachedSrs = tags.filterTo(mutableSetOf(), hasSrs))
    val available = try {
        datTags()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptySet()
    }
    val required = tags.mapTo(linkedSetOf()) {
        if (it.startsWith("geosite-")) it.substringBefore('@').lowercase() else it.lowercase()
    }
    return RulePreflightAssets(missingDat = required - available, includeGfw = tags.any(RuleSets::isGfwTag))
}

internal enum class DraftSrsResult { READY, FAILED, STALE, BUSY }

/** Only the explicit download button can reach this path. Check between requests so a dismissed
 * editor, locked app, or changed proxy session cannot start another transfer or report success. */
internal suspend fun fetchDraftSrs(
    rule: RouteRule,
    mode: GeoDataMode,
    isCurrent: () -> Boolean,
    verified: (String) -> Boolean,
    ensure: suspend (Set<String>, GeoDataMode) -> List<String>,
): DraftSrsResult {
    val tags = RuleSets.requiredTags(rule)
    if (tags.isEmpty()) return DraftSrsResult.STALE
    return try {
        for (tag in tags) {
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return DraftSrsResult.STALE
            if (verified(tag)) continue
            currentCoroutineContext().ensureActive()
            if (!isCurrent()) return DraftSrsResult.STALE
            if (ensure(setOf(tag), mode).isNotEmpty()) return DraftSrsResult.FAILED
        }
        currentCoroutineContext().ensureActive()
        if (!isCurrent()) return DraftSrsResult.STALE
        val complete = tags.all(verified)
        currentCoroutineContext().ensureActive()
        when {
            !isCurrent() -> DraftSrsResult.STALE
            !complete -> DraftSrsResult.FAILED
            else -> DraftSrsResult.READY
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        DraftSrsResult.FAILED
    }
}
