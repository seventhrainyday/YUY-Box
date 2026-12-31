package com.yuybox.app.ui.state

import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsSettings

/** Stable sorting retains the input index for ties, as in all three config generators. */
internal fun DnsSettings.orderedRules(): List<DnsRule> = rules.sortedBy { it.sortOrder }

internal fun DnsSettings.moveRule(id: String, up: Boolean): DnsSettings {
    val ordered = orderedRules().toMutableList()
    val index = ordered.indexOfFirst { it.id == id }
    val target = if (up) index - 1 else index + 1
    if (index < 0 || target !in ordered.indices) return this
    ordered.add(target, ordered.removeAt(index))
    return copy(rules = ordered.mapIndexed { i, rule -> rule.copy(sortOrder = i) })
}
