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

    // null exits multi-select, an empty set keeps it open without selecting any nodes.
    var selection by mutableStateOf<Set<String>?>(null)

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

    fun toggle(id: String) {
        val ids = selection.orEmpty()
        selection = if (id in ids) ids - id else ids + id
    }
}

@Composable
internal fun rememberNodePageState(profiles: List<ProxyProfile>): NodePageState {
    val page = remember { NodePageState() }
    // Subscription management can remove nodes while the list is no longer in the composition.
    LaunchedEffect(profiles) {
        val selected = page.selection ?: return@LaunchedEffect
        if (profiles.isEmpty()) page.selection = null
        else if (selected.isNotEmpty()) page.selection = selected.intersect(profiles.mapTo(hashSetOf()) { it.id })
    }
    return page
}
