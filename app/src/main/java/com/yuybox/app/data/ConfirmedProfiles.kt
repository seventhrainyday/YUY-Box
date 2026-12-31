package com.yuybox.app.data

import com.yuybox.core.model.ProxyProfile

/** In-memory snapshot shared by the confirmation dialog and the Room deletion transaction. */
internal class ConfirmedProfiles(profiles: List<ProxyProfile>) {
    private val expected = profiles.associateBy { it.id }
    val ids: Set<String> get() = expected.keys

    // Room guarantees unique IDs. Changes to unrelated profiles or their order are immaterial.
    fun matches(current: List<ProxyProfile>): Boolean =
        expected.isNotEmpty() && current.count { expected[it.id] == it } == expected.size
}
