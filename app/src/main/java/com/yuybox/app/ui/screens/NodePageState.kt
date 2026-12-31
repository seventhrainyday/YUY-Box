package com.yuybox.app.ui.screens

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.yuybox.core.model.ProxyProfile

/** Scoped to unlocked navigation. Keep search text and potentially thousands of IDs out of the Bundle. */
internal class NodePageState {
    val list = LazyListState()
    var query by mutableStateOf("")
    var group by mutableStateOf<NodeGroup?>(null)
        private set
    var sort by mutableStateOf(ProfileSort.MANUAL)
    private var displayedQuery = ""
    private var displayedSort = ProfileSort.MANUAL

    // Keep each selected ID tied to its local generation across subscription refreshes.
    // null exits multi-select, an empty map keeps it open without selecting any nodes.
    var selection by mutableStateOf<Map<String, Long>?>(null)

    // Reset only for a new result. A tab return reruns the producer with the same criteria.
    fun onRowsReady(query: String, sort: ProfileSort) {
        if (displayedQuery != query || displayedSort != sort) list.requestScrollToItem(0)
        displayedQuery = query
        displayedSort = sort
    }

    fun filterBy(next: NodeGroup?) {
        if (group != next) list.requestScrollToItem(0)
        group = next
    }

    fun toggle(profile: ProxyProfile) {
        val selected = selection.orEmpty()
        selection = if (profile.id in selected) selected - profile.id else selected + (profile.id to profile.latencyGeneration)
    }
}

@Composable
internal fun rememberNodePageState(profiles: List<ProxyProfile>): NodePageState {
    val page = remember { NodePageState() }
    // Subscription management can remove nodes while the list is no longer in the composition.
    LaunchedEffect(profiles) {
        val selected = page.selection ?: return@LaunchedEffect
        if (profiles.isEmpty()) page.selection = null
        else if (selected.isNotEmpty()) page.selection = profiles.asSequence()
            .filter { selected[it.id] == it.latencyGeneration }
            .associate { it.id to it.latencyGeneration }
    }
    return page
}
