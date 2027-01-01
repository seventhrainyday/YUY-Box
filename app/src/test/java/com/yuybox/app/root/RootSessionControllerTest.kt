package com.yuybox.app.root

import android.content.ContextWrapper
import com.yuybox.core.config.root.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RootSessionControllerTest {
    private class Effects : RootSessionController.Effects {
        val calls = mutableListOf<String>()
        var owned = false
        var probeResidual = false
        var failure: String? = null
        var failureCode = RootError.ROOT_RULE_INSTALL_FAILED
        var claimFailureAfterWrite = false
        var cleanupWithoutCapabilityProbe = false
        var discarded = 0
        var existingVpn = false
        var existingGuard = false
        var persistentGate = false
        var pause: CompletableDeferred<Unit>? = null
        private fun effect(name: String) { calls += name; if (failure == name) throw RootFailure(failureCode) }
        override fun residual() = owned || probeResidual
        override fun ownsNetwork() = owned
        override suspend fun probe() = effect("probe")
        override suspend fun authorizeCleanup() { if (cleanupWithoutCapabilityProbe) effect("authorize"); else probe() }
        override suspend fun prepare(): String { effect("prepare"); return "RULE" }
        override suspend fun discardPrepared() { discarded++ }
        override fun engineName() = "MIHOMO"
        override suspend fun claim() { effect("claim"); owned = true; if (claimFailureAfterWrite) throw RootFailure(RootError.ROOT_STORAGE_FAILED) }
        override suspend fun install() { effect("install"); persistentGate = true; pause?.await() }
        override suspend fun handoff() {
            effect("handoff"); check(persistentGate)
            existingVpn = false; existingGuard = false
        }
        override suspend fun launch() { effect("launch"); check(!existingVpn && !existingGuard) }
        override suspend fun confirm() = effect("confirm")
        override suspend fun release() = effect("release")
        override suspend fun block() = effect("block")
        override suspend fun stop() { effect("stop"); owned = false; probeResidual = false }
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
    @Test fun oneStartAutomaticallyHandsBothOwnVpnAndGuardToRootAfterGateInstallation() = runTest {
        val effects = Effects().apply { existingVpn = true; existingGuard = true }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.start(c.accept())
        assertEquals(RootPhase.RUNNING, states.last().phase)
        assertTrue(effects.persistentGate); assertFalse(effects.existingVpn); assertFalse(effects.existingGuard)
        assertEquals(1, effects.calls.count { it == "handoff" })
        assertTrue(effects.calls.indexOf("install") < effects.calls.indexOf("handoff"))
        assertTrue(effects.calls.indexOf("handoff") < effects.calls.indexOf("launch"))
    }
    @Test fun installFailurePreservesExistingVpnAndGuardWithoutAnUnprotectedHandoff() = runTest {
        val effects = Effects().apply { existingVpn = true; existingGuard = true; failure = "install" }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.start(c.accept())
        assertEquals(RootPhase.FAILED_BLOCKED, states.last().phase)
        assertTrue(effects.existingVpn); assertTrue(effects.existingGuard)
        assertFalse("handoff" in effects.calls); assertFalse("launch" in effects.calls)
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
    @Test fun probeTemporaryChainsKeepTheOriginalFailureWithoutClaimingNetworkOrBlocking() = runTest {
        for (starting in listOf(false, true)) {
            val effects = Effects().apply {
                probeResidual = true
                failure = "probe"
                failureCode = RootError.ROOT_PROBE_OWNER_FAILED
            }
            val states = mutableListOf<RootStatus>()
            val c = RootSessionController(effects, states::add)
            if (starting) c.start(c.accept()) else c.probeOnly(c.accept())
            assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
            assertEquals(RootError.ROOT_PROBE_OWNER_FAILED, states.last().error)
            assertFalse(states.last().blocksVpn)
            assertTrue(effects.residual())
            assertFalse("block" in effects.calls)
            assertFalse("claim" in effects.calls)
        }
    }
    @Test fun probeCleanupFailureRemainsUnownedAndCanStillBeStoppedAndRetried() = runTest {
        val effects = Effects().apply {
            probeResidual = true
            failure = "stop"
            cleanupWithoutCapabilityProbe = true
        }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.stop(c.accept())
        assertEquals(listOf("authorize", "stop"), effects.calls)
        assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
        assertEquals(RootError.ROOT_PROBE_CLEANUP_FAILED, states.last().error)
        assertTrue(effects.residual())
        assertFalse(states.last().blocksVpn)
        effects.failure = null
        c.stop(c.accept())
        assertEquals(RootPhase.STOPPED, states.last().phase)
        assertFalse(effects.residual())
        assertFalse("block" in effects.calls)
    }
    @Test fun probeSuccessCannotHideItsUncleanedTemporaryChains() = runTest {
        val effects = Effects().apply { probeResidual = true }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.probeOnly(c.accept())
        assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
        assertEquals(RootError.ROOT_PROBE_CLEANUP_FAILED, states.last().error)
        assertFalse(states.last().probePassed)
        assertEquals(listOf("probe"), effects.calls)
    }
    @Test fun unrelatedFaultWithOnlyProbeResidueDoesNotCreateNetworkOwnership() = runTest {
        val effects = Effects().apply { probeResidual = true }
        val states = mutableListOf<RootStatus>()
        val c = RootSessionController(effects, states::add)
        c.fault(c.accept(), RootError.ROOT_NOTIFICATION_DENIED)
        assertEquals(RootPhase.FAILED_UNOWNED, states.last().phase)
        assertEquals(RootError.ROOT_NOTIFICATION_DENIED, states.last().error)
        assertTrue(effects.calls.isEmpty())
        assertTrue(effects.residual())
    }
    @Test fun runtimeRestoresAndDestroysProbeResidueWithoutOverwritingItsFirstFailure() {
        withRuntimeDirectory { context, directory ->
            File(directory, "probe.owned").writeText("probe-v2\n")
            assertTrue(RootRuntime.hasResidual(context))
            assertFalse(RootRuntime.hasNetworkOwnership(context))
            assertTrue(RootRuntime.blocksVpn(context))
            RootRuntime.restore(context)
            assertEquals(RootPhase.FAILED_UNOWNED, RootRuntime.status.value.phase)
            assertEquals(RootError.ROOT_PROBE_CLEANUP_FAILED, RootRuntime.status.value.error)
            RootRuntime.status.value = RootStatus(RootPhase.FAILED_UNOWNED, RootError.ROOT_PROBE_CONNMARK_FAILED)
            RootRuntime.restore(context)
            RootRuntime.serviceDestroyed(context)
            assertEquals(RootPhase.FAILED_UNOWNED, RootRuntime.status.value.phase)
            assertEquals(RootError.ROOT_PROBE_CONNMARK_FAILED, RootRuntime.status.value.error)
            assertFalse(RootRuntime.status.value.blocksVpn)
            assertTrue(RootRuntime.blocksVpn(context))
            assertTrue(File(directory, "probe.owned").exists())
        }
    }
    @Test fun everyRealSessionMarkerStillRestoresBlockingResponsibility() {
        withRuntimeDirectory { context, directory ->
            File(directory, "probe.owned").writeText("probe-v2\n")
            for (name in listOf("claimed", "owned", "network.state", "network.state.next",
                "bpf.state", "core.pid", "bridge.pid", "supervisor.pid")) {
                val marker = File(directory, name).apply { writeText("owned") }
                RootRuntime.status.value = RootStatus()
                RootRuntime.restore(context)
                assertTrue(name, RootRuntime.hasResidual(context))
                assertTrue(name, RootRuntime.hasNetworkOwnership(context))
                assertEquals(name, RootPhase.FAILED_BLOCKED, RootRuntime.status.value.phase)
                RootRuntime.status.value = RootStatus(RootPhase.RUNNING)
                File(directory, "heartbeat").writeText("1")
                RootRuntime.serviceDestroyed(context)
                assertEquals(name, RootPhase.FAILED_BLOCKED, RootRuntime.status.value.phase)
                assertEquals(name, RootError.ROOT_PROCESS_DIED, RootRuntime.status.value.error)
                assertFalse(File(directory, "heartbeat").exists())
                assertTrue(marker.exists())
                marker.delete()
            }
        }
    }
    private fun withRuntimeDirectory(block: (ContextWrapper, File) -> Unit) {
        val files = Files.createTempDirectory("yuy-root-runtime-").toFile()
        val context = object : ContextWrapper(null) { override fun getFilesDir(): File = files }
        val previous = RootRuntime.status.value
        try {
            val directory = RootRuntime.directory(context).apply { mkdirs() }
            RootRuntime.status.value = RootStatus()
            block(context, directory)
        } finally {
            RootRuntime.status.value = previous
            files.deleteRecursively()
        }
    }
}
