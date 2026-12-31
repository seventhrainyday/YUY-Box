package com.yuybox.app.ui.screens

import com.yuybox.app.data.ConfirmedProfiles
import com.yuybox.app.data.ProfileOrder
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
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

/** A null selection means all nodes. A selected null group ID means only ungrouped nodes. */
internal data class NodeGroup(val id: String?)
internal val UNGROUPED = NodeGroup(null)

/** Chain hops are routing references. URL test groups own nodes through groupId like selectors.
 * Determine membership before search, so a query with zero hits keeps its active filter. */
internal fun nodeFilterGroups(groups: List<ProxyGroup>, profiles: List<ProxyProfile>): List<ProxyGroup> {
    val assigned = profiles.mapNotNullTo(hashSetOf()) { it.groupId }
    return groups.filter { group ->
        when (group.type) {
            GroupType.CHAIN -> false
            GroupType.URL_TEST -> group.id in assigned
            GroupType.FOLDER, GroupType.SELECTOR -> true
        }
    }
}

/** Keep the asynchronously filtered list paired with the query and source rows that produced it. */
internal data class NodeFilter(val profiles: List<ProxyProfile>, val query: String, val group: NodeGroup?)

/** Search and sort once. A group tap can switch rows immediately, including during a pending search. */
internal class NodeMatches(
    private val profiles: List<ProxyProfile>,
    private val query: String,
    sort: (List<ProxyProfile>) -> List<ProxyProfile> = { it },
) {
    private val matches = sort(if (query.isBlank()) profiles else profiles.filter { matchesNodeSearch(it, query) })
    private val byGroup = matches.groupBy { it.groupId }

    private fun members(group: NodeGroup?) = if (group == null) matches else byGroup[group.id].orEmpty()
    fun count(group: NodeGroup?): Int = members(group).size
    fun rows(group: NodeGroup?) = NodeRows(NodeFilter(profiles, query, group), members(group))
}

internal data class NodeRows(val filter: NodeFilter, val rows: List<ProxyProfile>) {
    fun batchProfiles(current: NodeFilter, eligible: Set<String>, selected: Set<String>? = null): List<ProxyProfile> {
        if (filter != current) return emptyList()
        return rows.filter { it.id in eligible && (selected == null || it.id in selected) }
    }

    fun deletion(current: NodeFilter, selection: Map<String, Long>): NodeDeletion? {
        if (filter != current || selection.isEmpty()) return null
        val targets = current.profiles.filter { selection[it.id] == it.latencyGeneration }
        if (targets.size != selection.size) return null
        val visible = rows.count { it.id in selection }
        // Assign nodes hidden by both filters to the group count exactly once.
        val otherGroups = current.group?.let { group -> targets.count { it.groupId != group.id } } ?: 0
        return NodeDeletion(ConfirmedProfiles(targets), otherGroups, targets.size - visible - otherGroups)
    }
}

internal class NodeDeletion(val confirmed: ConfirmedProfiles, val otherGroups: Int, val hiddenBySearch: Int)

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

internal fun reorderVisibleNodes(all: List<String>, visible: List<String>, from: Int, to: Int): List<String> {
    // The group bar sits outside the list. Manual order has no section headers.
    if (from !in visible.indices || to !in visible.indices) return all
    // A mode change or a repository update can leave stale, sorted rows during filtering.
    val ids = visible.toHashSet()
    if (all.filter { it in ids } != visible) return all
    return ProfileOrder.moveVisible(all, visible, from, to)
}
