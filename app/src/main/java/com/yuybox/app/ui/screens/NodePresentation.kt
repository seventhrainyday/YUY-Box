package com.yuybox.app.ui.screens

import com.yuybox.app.data.ProfileOrder
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import java.util.Locale

/** Live telemetry wins; unavailable and failed samples never become a successful measurement. */
internal fun measuredNodeLatency(live: Int?, url: Int?, tcp: Int?): Int? =
    live?.takeIf { it > 0 } ?: url?.takeIf { it > 0 } ?: tcp?.takeIf { it > 0 }

/** Country is shown only when the imported name explicitly supplies a flag, never guessed from IP. */
internal fun explicitNodeFlag(name: String): String {
    val codePoints = name.codePoints().toArray()
    for (index in 0 until codePoints.size - 1) {
        if (codePoints[index] in 0x1F1E6..0x1F1FF && codePoints[index + 1] in 0x1F1E6..0x1F1FF) {
            return String(codePoints, index, 2)
        }
    }
    return "◎"
}

/** Keep the transport visible. Only an explicit security setting adds the Reality label. */
internal fun nodeProtocolLabel(profile: ProxyProfile): String {
    val protocol = Protocols.displayName(profile.type)
    val reality = profile.fieldBool(FieldKeys.REALITY) || profile.field(FieldKeys.SECURITY).trim().equals("reality", true)
    return if (reality && profile.type in setOf(Protocols.VLESS, Protocols.VMESS, Protocols.TROJAN)) {
        "$protocol · Reality"
    } else protocol
}

/** A flag in the imported name can be searched in both supported UI languages. */
internal fun matchesNodeSearch(profile: ProxyProfile, query: String): Boolean {
    val term = query.trim()
    if (term.isEmpty() || profile.name.contains(term, true) || profile.server.contains(term, true) ||
        nodeProtocolLabel(profile).contains(term, true) || profile.tags.any { it.contains(term, true) }) return true
    val flag = explicitNodeFlag(profile.name)
    if (flag == "◎") return false
    val iso = flag.codePoints().toArray().map { 'A' + (it - 0x1F1E6) }.joinToString("")
    val region = Locale.Builder().setRegion(iso).build()
    return iso.equals(term, true) || region.getDisplayCountry(Locale.SIMPLIFIED_CHINESE).contains(term, true) ||
        region.getDisplayCountry(Locale.ENGLISH).contains(term, true)
}

internal const val UNGROUPED = "__ungrouped__"

/** Keep the asynchronously filtered list paired with the query and source rows that produced it. */
internal data class NodeFilter(val profiles: List<ProxyProfile>, val query: String, val group: String?) {
    fun matching(): List<ProxyProfile> = profiles.filter { profile ->
        val inGroup = when (group) {
            null -> true
            UNGROUPED -> profile.groupId == null
            else -> profile.groupId == group
        }
        inGroup && matchesNodeSearch(profile, query)
    }
}

internal data class NodeRows(val filter: NodeFilter, val rows: List<ProxyProfile>) {
    fun batchIds(current: NodeFilter, eligible: Set<String>, selected: Set<String>? = null): List<String> {
        if (filter != current) return emptyList()
        return rows.mapNotNull { row -> row.id.takeIf { it in eligible && (selected == null || it in selected) } }
    }
}

/** No expiry information is not an expired subscription. */
internal fun subscriptionRemainingDays(expireEpochSeconds: Long?, nowMillis: Long): Long? =
    subscriptionExpiryMillis(expireEpochSeconds)?.let { expiryMillis ->
        val secondsLeft = expiryMillis / 1000 - nowMillis / 1000
        if (secondsLeft <= 0) 0 else (secondsLeft + 86_399) / 86_400
    }

/** The bars describe latency bands, not radio reception. Unknown or failed probes remain empty. */
internal fun nodeLatencyBars(delay: Int?): Int = when {
    delay == null || delay <= 0 -> 0
    delay <= 150 -> 3
    delay <= 400 -> 2
    else -> 1
}

/** A flag already shown in the avatar should not repeat in the row title. */
internal fun nodeDisplayName(name: String, flag: String): String =
    if (flag == "◎") name else name.replaceFirst(flag, "").trim().ifBlank { name }

internal fun subscriptionExpiryMillis(epochSeconds: Long?): Long? =
    epochSeconds?.takeIf { it in 1L..(Long.MAX_VALUE / 1000L) }?.times(1000L)

// The subscription card and section heading occupy the first two LazyColumn slots.
internal const val NODE_LIST_HEADER_COUNT = 2

internal fun reorderVisibleNodes(all: List<String>, visible: List<String>, from: Int, to: Int): List<String> {
    if (from < NODE_LIST_HEADER_COUNT || to < 0) return all
    // A mode change or a repository update can leave stale, sorted rows during filtering.
    val ids = visible.toHashSet()
    if (all.filter { it in ids } != visible) return all
    return ProfileOrder.moveVisible(all, visible, from - NODE_LIST_HEADER_COUNT, (to - NODE_LIST_HEADER_COUNT).coerceAtLeast(0))
}
