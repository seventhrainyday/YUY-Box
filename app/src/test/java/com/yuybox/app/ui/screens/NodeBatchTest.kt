package com.yuybox.app.ui.screens

import com.yuybox.app.data.LatencyRecord
import com.yuybox.app.data.latencyTargetKey
import com.yuybox.app.data.sameLatencyTarget
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.ui.state.BatchUrlSession
import com.yuybox.app.ui.state.TcpSession
import com.yuybox.app.ui.state.TcpTestRuns
import com.yuybox.app.ui.state.batchTestProfiles
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.Subscription
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeBatchTest {
    private val manual = ProxyProfile("manual", Protocols.VLESS, "Manual", "manual.example", 443)
    private val sub = Subscription("sub", "Subscription", "https://subscription.example")
    private val remote = manual.copy(id = "remote", name = "Remote", server = "remote.example", groupId = "work",
        source = ProfileSource.SUBSCRIPTION, subscriptionId = sub.id)
    private val nodes = listOf(manual, remote)
    private val keys = nodes.associate { it.id to it.latencyTargetKey() }
    private val work = NodeGroup("work")
    private val both = setOf(manual.id, remote.id)

    @Test fun searchAndGroupRestrictTheFloatingAndMultiSelectTargets() {
        val matches = NodeMatches(nodes, "remote")
        val rows = matches.rows(work)
        val filter = rows.filter
        assertEquals(listOf(remote), rows.batchProfiles(filter, both))
        assertEquals(listOf(remote), rows.batchProfiles(filter, both, both))
        assertTrue(rows.batchProfiles(filter, both, setOf("manual")).isEmpty())
        assertTrue(rows.batchProfiles(filter, setOf("manual"), both).isEmpty())
        assertEquals(1, matches.count(null))
        assertEquals(1, matches.count(work))
        assertEquals(0, matches.count(UNGROUPED))
        assertTrue(matches.rows(UNGROUPED).rows.isEmpty())
        assertEquals(listOf(manual), NodeMatches(nodes, "").rows(UNGROUPED).rows)
    }

    @Test fun groupCountsIncludeDisabledNodesAndMatchSortedRowsEvenForEmptyGroups() {
        val legacyId = NodeGroup("__ungrouped__")
        val disabled = remote.copy(id = "disabled", enabled = false)
        val extra = remote.copy(id = "legacy", groupId = legacyId.id)
        val matches = NodeMatches(nodes + disabled + extra, "") { it.reversed() }
        assertEquals(4, matches.count(null))
        assertEquals(1, matches.count(UNGROUPED))
        assertEquals(listOf(extra), matches.rows(legacyId).rows)
        assertEquals(listOf(disabled, remote), matches.rows(work).rows)
        assertEquals(2, matches.count(work))
        assertEquals(0, matches.count(NodeGroup("empty")))
        assertEquals(0, NodeMatches(emptyList(), "").count(null))
    }

    @Test fun filterBarUsesAssignedUrlTestMembersAndSkipsRoutingOnlyChains() {
        val chain = ProxyGroup("chain", "Chain", GroupType.CHAIN, members = listOf(manual.id, remote.id))
        val auto = ProxyGroup("work", "Auto", GroupType.URL_TEST)
        val emptyAuto = auto.copy(id = "empty", members = listOf(manual.id))
        val folder = ProxyGroup("folder", "Folder")
        val selector = ProxyGroup("selector", "Selector", GroupType.SELECTOR)
        val groups = listOf(chain, folder, auto, emptyAuto, selector)
        assertEquals(listOf(folder, auto, selector), nodeFilterGroups(groups, nodes))
        assertEquals(listOf(folder, selector), nodeFilterGroups(groups, listOf(manual)))

        val matches = NodeMatches(nodes, "")
        assertEquals(1, matches.count(work))
        assertEquals(listOf(remote), matches.rows(work).rows)
        assertEquals(listOf(manual), matches.rows(UNGROUPED).rows)
        val search = NodeMatches(nodes, "manual")
        assertEquals(0, search.count(work))
        val rows = search.rows(work)
        assertTrue(rows.batchProfiles(rows.filter, both).isEmpty())
    }

    @Test fun pendingDebouncedSearchAndRepositoryChangesCannotProbeOldRows() {
        val filter = NodeFilter(nodes, "", null)
        val rows = NodeRows(filter, nodes)
        for (next in listOf(filter.copy(query = "new"), filter.copy(group = work),
            filter.copy(profiles = listOf(manual, remote.copy(name = "changed"))))) {
            assertTrue(rows.batchProfiles(next, both).isEmpty())
            assertTrue(rows.batchProfiles(next, both, both).isEmpty())
        }
    }

    @Test fun dispatchRechecksDisabledMissingAndUnreadableSubscriptionsEvenWithLiveTags() {
        val settings = AppSettings(defaultEngine = KernelEngine.SING_BOX)
        val tags = mapOf("manual" to "local", "remote" to "cached")
        assertEquals(nodes, batchTestProfiles(nodes, listOf(sub), nodes))
        for (current in listOf(listOf(sub.copy(enabled = false)), emptyList(), listOf(sub.copy(url = "")))) {
            val targets = batchTestProfiles(nodes, current, nodes)
            assertEquals(listOf(manual), targets)
            assertEquals(listOf(manual), BatchUrlSession(KernelEngine.SING_BOX, 3, tags, null, keys).targets(targets, settings))
        }
        assertTrue(batchTestProfiles(listOf(remote.copy(subscriptionId = null)), listOf(sub)).isEmpty())
    }

    @Test fun dispatchNeverExpandsAnEmptyOrPartiallyUnavailableSelection() {
        val profiles = nodes + listOf(manual.copy(id = "disabled", enabled = false),
            manual.copy(id = "unsupported", unsupportedReason = "unsupported"), manual.copy(id = "bad", port = 0))
        assertTrue(batchTestProfiles(profiles, listOf(sub), emptyList()).isEmpty())
        val requested = profiles.drop(1) + remote.copy(id = "gone")
        assertEquals(listOf(remote), batchTestProfiles(profiles, listOf(sub), requested))
    }

    @Test fun urlTestsKeepOnlyTheActiveEngineAndDistinctNonBlankTags() {
        val settings = AppSettings(defaultEngine = KernelEngine.MIHOMO)
        val profiles = listOf(manual.copy(engineOverride = KernelEngine.XRAY), remote,
            remote.copy(id = "copy"), remote.copy(id = "blank"), remote.copy(id = "missing"))
        val tags = mapOf("manual" to "different", "remote" to "current", "copy" to "current", "blank" to " ")
        val session = BatchUrlSession(KernelEngine.MIHOMO, 3, tags, null, profiles.associate { it.id to it.latencyTargetKey() })
        assertEquals(listOf(remote), session.targets(profiles, settings))
        val xray = session.copy(engine = KernelEngine.XRAY, mixedExit = "different")
        assertEquals(listOf(profiles.first()), xray.targets(profiles, settings))
    }

    @Test fun sameIdCannotSubstituteAChangedOrHiddenNodeAfterTheTap() {
        val rows = NodeMatches(nodes, "remote").rows(work)
        val selected = rows.batchProfiles(rows.filter, both, both)
        for (replacement in listOf(remote.copy(groupId = null), remote.copy(server = "other.example"),
            remote.copy(port = 8080), remote.copy(name = "replacement"), remote.copy(engineOverride = KernelEngine.XRAY))) {
            assertTrue(batchTestProfiles(listOf(manual, replacement), listOf(sub), selected).isEmpty())
        }
        assertEquals(listOf(remote), batchTestProfiles(nodes, listOf(sub), selected))
    }

    @Test fun xrayMayOnlyProbeTheSelectedLiveExitWithAnActiveMixedInbound() {
        val settings = AppSettings(defaultEngine = KernelEngine.XRAY, selectedProfileId = "remote")
        val session = BatchUrlSession(KernelEngine.XRAY, 9, mapOf("manual" to "live", "remote" to "idle"), "live", keys)
        // Pending UI settings can already point to another node. Honor only the committed exit.
        assertEquals(listOf(manual), session.targets(nodes, settings))
        assertTrue(session.targets(listOf(remote), settings).isEmpty())
        assertTrue(session.copy(mixedExit = null).targets(nodes, settings).isEmpty())
        assertTrue(session.copy(mixedExit = "chain").targets(nodes, settings).isEmpty())
    }

    @Test fun connectionChangesStopQueuedTestsEvenIfTheNewSessionReusesTheSameTags() = runBlocking {
        val session = BatchUrlSession(KernelEngine.MIHOMO, 9, mapOf("manual" to "first", "remote" to "second"), null, keys)
        for (replacement in listOf(null, session.copy(generation = 10), session.copy(engine = KernelEngine.SING_BOX))) {
            var current: BatchUrlSession? = session
            val called = mutableListOf<String>()
            val result = session.dispatch(nodes, { current }) { tag ->
                called += tag
                current = replacement
                null
            }
            assertNull(result)
            assertEquals(listOf("first"), called)
        }
        assertEquals(1, session.dispatch(nodes, { session }) { if (it == "first") "failed" else null })
    }

    @Test fun editedAndRestoredRowsStayUnmeasurableUntilTheirOwnConfigIsRunning() = runBlocking {
        val tags = mapOf("manual" to "first", "remote" to "second")
        for (engine in KernelEngine.entries) {
            val settings = AppSettings(defaultEngine = engine)
            val old = BatchUrlSession(engine, 3, tags, "first", keys)
            assertEquals("first", old.tagFor(manual.copy(name = "renamed")))
            assertNull(old.copy(targetKeys = emptyMap()).tagFor(manual))
            for (changed in listOf(manual.copy(server = "changed.example"), manual.copy(port = 444),
                manual.copy(fields = mapOf("transport" to "ws")), manual.copy(latencyGeneration = 1L))) {
                assertNull(old.tagFor(changed))
                assertTrue(old.targets(listOf(changed), settings).isEmpty())
                assertEquals(mapOf("remote" to "second"), old.matchingTags(listOf(changed, remote)))
                assertNull(old.dispatch(listOf(changed), { old }) { error("dispatched against old engine") })
                val applied = old.copy(generation = 4, targetKeys = keys + (changed.id to changed.latencyTargetKey()))
                assertEquals(listOf(changed), applied.targets(listOf(changed), settings))
                assertNull(applied.tagFor(manual))
            }
        }
    }

    @Test fun batchRechecksEachRowAfterEarlierRequestsComplete() = runBlocking {
        val session = BatchUrlSession(KernelEngine.MIHOMO, 9, mapOf("manual" to "first", "remote" to "second"), null, keys)
        val calls = mutableListOf<String>()
        val result = session.dispatch(nodes, { session }, { profile -> profile == manual }) { calls += it; null }
        assertNull(result)
        assertEquals(listOf("first"), calls)
    }

    @Test fun tcpResultsExpireOnReloadSwitchAndVpnTransitions() = runBlocking {
        val start = TcpSession(9, ConnectionStatus.STARTED, KernelEngine.SING_BOX, ServiceMode.VPN)
        var session = start
        val runs = TcpTestRuns { session }
        for (changed in listOf(start.copy(generation = 10), start.copy(status = ConnectionStatus.STOPPING),
            start.copy(engine = KernelEngine.MIHOMO), start.copy(mode = ServiceMode.PROXY_ONLY))) {
            session = start
            runs.run(nodes) { current ->
                assertTrue(current(manual.id))
                session = changed
                assertFalse(current(manual.id))
                assertFalse(current(remote.id))
            }
        }
        session = start.copy(status = ConnectionStatus.STOPPED, generation = 0)
        runs.run(nodes) { current ->
            assertTrue(current(manual.id))
            session = session.copy(status = ConnectionStatus.STARTING)
            assertFalse(current(manual.id))
        }
    }

    @Test fun failedProbeRejectsEarlierAndSameSecondReplaysButAllowsTheNextLiveReading() {
        val cleared = LatencyRecord(manual.id, null, null, testedAt = 50_321, history = listOf(40), failedAt = 50_321)
        assertFalse(cleared.acceptsLiveDelay(49))
        assertFalse(cleared.acceptsLiveDelay(50))
        assertTrue(cleared.acceptsLiveDelay(51))
        assertFalse(cleared.copy(tcpMs = 20).acceptsLiveDelay(50))
        assertTrue(cleared.copy(tcpMs = 20, failedAt = 0).acceptsLiveDelay(50))
        assertTrue(manual.sameLatencyTarget(manual.copy(name = "new name")))
        assertFalse(manual.sameLatencyTarget(manual.copy(server = "replaced.example")))
        assertFalse(manual.sameLatencyTarget(manual.copy(port = 8443)))
    }

    @Test fun supersededOrCancelledTcpResultsCannotOverwriteTheNewerTest() = runBlocking {
        val runs = TcpTestRuns { TcpSession(3, ConnectionStatus.STARTED, KernelEngine.XRAY, ServiceMode.VPN) }
        val ready = CompletableDeferred<(String) -> Boolean>()
        val first = launch { runs.run(nodes) { current -> ready.complete(current); awaitCancellation() } }
        val old = ready.await()
        assertTrue(old(remote.id))
        runs.run(listOf(remote)) { fresh ->
            assertFalse(old(remote.id))
            assertTrue(old(manual.id))
            assertTrue(fresh(remote.id))
            assertFalse(fresh(manual.id))
            first.cancelAndJoin()
            assertFalse(old(manual.id))
            assertTrue(fresh(remote.id))
        }
        assertFalse(old(remote.id))
    }
}
