package com.yuybox.app.root

import com.yuybox.core.config.root.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class RootSessionControllerTest {
    private class Effects : RootSessionController.Effects {
        val calls = mutableListOf<String>()
        var owned = false
        var failure: String? = null
        var claimFailureAfterWrite = false
        var cleanupWithoutCapabilityProbe = false
        var discarded = 0
        var pause: CompletableDeferred<Unit>? = null
        private fun effect(name: String) { calls += name; if (failure == name) throw RootFailure(RootError.ROOT_RULE_INSTALL_FAILED) }
        override fun residual() = owned
        override suspend fun probe() = effect("probe")
        override suspend fun authorizeCleanup() { if (cleanupWithoutCapabilityProbe) effect("authorize"); else probe() }
        override suspend fun prepare(): String { effect("prepare"); return "RULE" }
        override suspend fun discardPrepared() { discarded++ }
        override fun engineName() = "MIHOMO"
        override suspend fun claim() { effect("claim"); owned = true; if (claimFailureAfterWrite) throw RootFailure(RootError.ROOT_STORAGE_FAILED) }
        override suspend fun install() { effect("install"); pause?.await() }
        override suspend fun handoff() = effect("handoff")
        override suspend fun launch() = effect("launch")
        override suspend fun confirm() = effect("confirm")
        override suspend fun release() = effect("release")
        override suspend fun block() = effect("block")
        override suspend fun stop() { effect("stop"); owned = false }
    }
    @Test fun noSuccessUntilListenAndRulesConfirmed() = runTest {
        val effects = Effects(); val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.start(c.accept())
        assertEquals(listOf("prepare", "probe", "claim", "install", "handoff", "launch", "confirm", "release"), effects.calls)
        assertEquals(RootPhase.RUNNING, states.last().phase)
        assertEquals("MIHOMO", states.last().engine)
        c.stop(c.accept()); c.stop(c.accept())
        assertEquals(RootPhase.STOPPED, states.last().phase)
    }
    @Test fun everyFailureAfterClaimKeepsBlockAndNeverStopsAutomatically() = runTest {
        for (stage in listOf("install", "handoff", "launch", "confirm", "release")) {
            val effects = Effects().apply { failure = stage }; val states = mutableListOf<RootStatus>()
            val c = RootSessionController(effects, states::add)
            c.start(c.accept())
            assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
            assertEquals("block", effects.calls.last()); assertFalse("stop" in effects.calls)
            assertTrue(effects.owned); assertTrue(states.none { it.phase == RootPhase.RUNNING })
        }
    }
    @Test fun rejectionBeforeOwnershipNeverPretendsNetworkIsBlocked() = runTest {
        val effects = Effects().apply { failure = "probe" }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.start(c.accept())
        assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
        assertFalse(states.last().blocksVpn); assertEquals(listOf("prepare", "probe"), effects.calls)
        assertEquals(1, effects.discarded)
    }
    @Test fun invalidSelectionNeverRequestsSuOrDisturbsVpn() = runTest {
        val effects = Effects().apply { failure = "prepare" }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.start(c.accept())
        assertEquals(listOf("prepare"), effects.calls)
        assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
    }
    @Test fun handoffFailureNeverLaunchesAndKeepsPersistentBlock() = runTest {
        val effects = Effects().apply { failure = "handoff" }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.start(c.accept())
        assertEquals(listOf("prepare", "probe", "claim", "install", "handoff", "block"), effects.calls)
        assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
    }
    @Test fun faultRetainsAppliedModeAndEngine() = runTest {
        val effects = Effects(); val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); val token = c.accept()
        c.start(token); c.fault(token, RootError.ROOT_PROCESS_DIED)
        assertEquals("RULE", states.last().mode)
        assertEquals("MIHOMO", states.last().engine)
    }
    @Test fun persistedClaimSurvivesPartialStorageFailure() = runTest {
        val effects = Effects().apply { claimFailureAfterWrite = true }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.start(c.accept())
        assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
        assertEquals(RootError.ROOT_STORAGE_FAILED, states.last().error)
        assertEquals("block", effects.calls.last())
        assertTrue(effects.owned)
    }
    @Test fun acceptedStopInvalidatesInFlightStartBeforeRelease() = runTest {
        val gate = CompletableDeferred<Unit>()
        val effects = Effects().apply { pause = gate }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        val first = c.accept()
        val start = launch { c.start(first) }
        testScheduler.runCurrent()
        val stopToken = c.accept()
        val stop = launch { c.stop(stopToken) }
        gate.complete(Unit); start.join(); stop.join()
        assertFalse("launch" in effects.calls); assertFalse("release" in effects.calls)
        assertTrue("block" in effects.calls); assertEquals(RootPhase.STOPPED, states.last().phase)
        c.fault(first, RootError.ROOT_PROCESS_DIED)
        assertEquals(RootPhase.STOPPED, states.last().phase)
    }
    @Test fun successfulProbeReportsCapabilityWithoutClaimingTraffic() = runTest {
        val effects = Effects(); val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.probeOnly(c.accept())
        assertTrue(states.last().probePassed)
        assertFalse(states.last().blocksVpn)
        assertEquals(listOf("probe"), effects.calls)
    }
    @Test fun failedProbeBlocksExistingOwnershipBeforePublishingFailure() = runTest {
        val effects = Effects().apply { owned = true; failure = "probe" }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects) { state ->
            assertEquals("block", effects.calls.last())
            states += state
        }
        c.probeOnly(c.accept())
        assertEquals(listOf("probe", "block"), effects.calls)
        assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
        assertFalse(states.last().probePassed)
        assertTrue(effects.owned)
    }
    @Test fun notificationFailureBlocksExistingSessionAndPreservesCleanupOwnership() = runTest {
        val effects = Effects().apply { owned = true }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects) { state ->
            assertEquals(listOf("block"), effects.calls)
            states += state
        }
        c.fault(c.accept(), RootError.ROOT_NOTIFICATION_DENIED)
        assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
        assertEquals(RootError.ROOT_NOTIFICATION_DENIED, states.last().error)
        assertTrue(effects.owned)
    }
    @Test fun notificationFailureWithoutOwnershipDoesNotClaimNetworkBlocked() = runTest {
        val effects = Effects(); val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.fault(c.accept(), RootError.ROOT_NOTIFICATION_DENIED)
        assertTrue(effects.calls.isEmpty())
        assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
        assertFalse(states.last().blocksVpn)
    }
    @Test fun stopWithoutRootOwnershipDoesNotRequestSuOrBlockVpn() = runTest {
        val effects = Effects().apply { failure = "probe" }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.stop(c.accept())
        assertTrue(effects.calls.isEmpty())
        assertEquals(RootPhase.STOPPED, states.last().phase)
        assertFalse(states.last().blocksVpn)
    }
    @Test fun cleanupDoesNotRequireLostTproxyCapabilities() = runTest {
        val effects = Effects().apply { owned = true; failure = "probe"; cleanupWithoutCapabilityProbe = true }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.stop(c.accept())
        assertEquals(listOf("authorize", "stop"), effects.calls)
        assertEquals(RootPhase.STOPPED, states.last().phase)
    }
    @Test fun failedCleanupDoesNotPublishStopped() = runTest {
        val effects = Effects().apply { owned = true; failure = "stop" }; val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add); c.stop(c.accept())
        assertEquals("block", effects.calls.last())
        assertEquals(RootError.ROOT_CLEANUP_FAILED, states.last().error)
        assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
    }
}
