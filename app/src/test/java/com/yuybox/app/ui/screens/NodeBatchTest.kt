package com.yuybox.app.ui.screens

import com.yuybox.app.ui.state.batchTestProfiles
import com.yuybox.app.ui.state.batchUrlTags
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeBatchTest {
    private val manual = ProxyProfile("manual", Protocols.VLESS, "Manual", "manual.example", 443)
    private val sub = Subscription("sub", "Subscription", "https://subscription.example")
    private val remote = manual.copy(id = "remote", name = "Remote", server = "remote.example", groupId = "work",
        source = ProfileSource.SUBSCRIPTION, subscriptionId = sub.id)
    private val nodes = listOf(manual, remote)
    private val both = setOf(manual.id, remote.id)

    @Test fun searchAndGroupRestrictTheFloatingAndMultiSelectTargets() {
        val filter = NodeFilter(nodes, "remote", "work")
        val rows = NodeRows(filter, filter.matching())
        assertEquals(listOf("remote"), rows.batchIds(filter, both))
        assertEquals(listOf("remote"), rows.batchIds(filter, both, both))
        assertTrue(rows.batchIds(filter, both, setOf("manual")).isEmpty())
        assertTrue(rows.batchIds(filter, setOf("manual"), both).isEmpty())
        assertTrue(filter.copy(group = UNGROUPED).matching().isEmpty())
        assertEquals(listOf(manual), filter.copy(query = "", group = UNGROUPED).matching())
    }

    @Test fun pendingDebouncedSearchAndRepositoryChangesCannotProbeOldRows() {
        val filter = NodeFilter(nodes, "", null)
        val rows = NodeRows(filter, nodes)
        for (next in listOf(filter.copy(query = "new"), filter.copy(group = "work"),
            filter.copy(profiles = listOf(manual, remote.copy(name = "changed"))))) {
            assertTrue(rows.batchIds(next, both).isEmpty())
            assertTrue(rows.batchIds(next, both, both).isEmpty())
        }
    }

    @Test fun dispatchRechecksDisabledMissingAndUnreadableSubscriptionsEvenWithLiveTags() {
        val settings = AppSettings(defaultEngine = KernelEngine.SING_BOX)
        val tags = mapOf("manual" to "local", "remote" to "cached")
        assertEquals(nodes, batchTestProfiles(nodes, listOf(sub), both))
        for (current in listOf(listOf(sub.copy(enabled = false)), emptyList(), listOf(sub.copy(url = "")))) {
            val targets = batchTestProfiles(nodes, current, both)
            assertEquals(listOf(manual), targets)
            assertEquals(listOf("local"), batchUrlTags(targets, settings, KernelEngine.SING_BOX, tags))
        }
        assertTrue(batchTestProfiles(listOf(remote.copy(subscriptionId = null)), listOf(sub)).isEmpty())
    }

    @Test fun dispatchNeverExpandsAnEmptyOrPartiallyUnavailableSelection() {
        val profiles = nodes + listOf(manual.copy(id = "disabled", enabled = false),
            manual.copy(id = "unsupported", unsupportedReason = "unsupported"), manual.copy(id = "bad", port = 0))
        assertTrue(batchTestProfiles(profiles, listOf(sub), emptySet()).isEmpty())
        val requested = setOf("remote", "gone", "disabled", "unsupported", "bad")
        assertEquals(listOf(remote), batchTestProfiles(profiles, listOf(sub), requested))
    }

    @Test fun urlTestsKeepOnlyTheActiveEngineAndDistinctNonBlankTags() {
        val settings = AppSettings(defaultEngine = KernelEngine.MIHOMO)
        val profiles = listOf(manual.copy(engineOverride = KernelEngine.XRAY), remote,
            remote.copy(id = "copy"), remote.copy(id = "blank"), remote.copy(id = "missing"))
        val tags = mapOf("manual" to "different", "remote" to "current", "copy" to "current", "blank" to " ")
        assertEquals(listOf("current"), batchUrlTags(profiles, settings, KernelEngine.MIHOMO, tags))
        assertEquals(listOf("different"), batchUrlTags(profiles, settings, KernelEngine.XRAY, tags))
    }
}
