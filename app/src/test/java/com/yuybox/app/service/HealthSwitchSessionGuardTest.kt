package com.yuybox.app.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test

class HealthSwitchSessionGuardTest {
    private class Live {
        var engine: Any = Any()
        var generation = 7L
        var routing: Any = Any()
        val commands = SessionControlQueue()
        var connected = true
        var selected = "a"
        var config = "rule-a"
        val writes = mutableListOf<String>()
        val lock = Mutex()

        fun guard() = HealthSwitchSessionGuard {
            if (!connected || commands.hasPending()) null else HealthSwitchSessionGuard.Snapshot(
                engine, generation, routing, commands.submittedSequence(),
            )
        }

        fun queueReload() {
            check(commands.submit(SessionControlCommand.Reload("user", 1)))
        }

        fun reload(content: String) {
            generation += 1
            routing = Any()
            config = content
        }

        suspend fun commit(
            guard: HealthSwitchSessionGuard,
            candidate: String = "b",
            afterPreflight: suspend () -> Unit = {},
            afterWrite: () -> Unit = {},
        ): Boolean = lock.withLock {
            guard.commit(changed = { false }, applied = { it }) action@ { stillCurrent ->
                // The service reads Settings and Room under the lock before its final check.
                afterPreflight()
                if (!stillCurrent()) return@action false
                selected = candidate
                writes += candidate
                reload("rule-$candidate")
                afterWrite()
                true
            }
        }
    }

    @Test fun delayedCandidateCannotOverwriteAUserModeReloadOfTheSameNode() = runBlocking {
        val live = Live()
        val guard = live.guard()
        val building = CompletableDeferred<Unit>()
        val finishBuild = CompletableDeferred<Unit>()
        val pending = async {
            building.complete(Unit)
            finishBuild.await()
            live.commit(guard)
        }
        building.await()
        live.lock.withLock { live.reload("global-a") }
        finishBuild.complete(Unit)
        assertFalse(pending.await())
        assertEquals("a", live.selected)
        assertEquals("global-a", live.config)
        assertTrue(live.writes.isEmpty())
    }

    @Test fun queuedUserCommandDuringSuspendingPreflightPreventsAllWrites() = runBlocking {
        val live = Live()
        val guard = live.guard()
        assertFalse(live.commit(guard, afterPreflight = { live.queueReload() }))
        assertEquals("a", live.selected)
        assertEquals("rule-a", live.config)
        assertTrue(live.writes.isEmpty())
    }

    @Test fun stoppingDuringCandidateBuildDoesNotResurrectTheConnection() = runBlocking {
        val live = Live()
        val guard = live.guard()
        live.connected = false
        assertFalse(live.commit(guard))
        assertTrue(live.writes.isEmpty())
        assertFalse(live.connected)
    }

    @Test fun anotherEngineWithTheSameGenerationCannotUseTheOldPlan() = runBlocking {
        val live = Live()
        val guard = live.guard()
        live.engine = Any()
        assertFalse(live.commit(guard))
        assertTrue(live.writes.isEmpty())
    }

    @Test fun metadataPublicationInvalidatesAPlanEvenWithoutANativeGenerationChange() = runBlocking {
        val live = Live()
        val guard = live.guard()
        live.routing = Any()
        assertFalse(live.commit(guard))
        assertTrue(live.writes.isEmpty())
    }

    @Test fun nativeReloadInvalidatesAPlanBeforeRoutingMetadataIsPublished() = runBlocking {
        val live = Live()
        val guard = live.guard()
        live.generation += 1
        assertFalse(live.commit(guard))
        assertTrue(live.writes.isEmpty())
    }

    @Test fun onlyThisRoundsOwnSuccessfulSwitchAllowsTryingTheNextCandidate() = runBlocking {
        val live = Live()
        val guard = live.guard()
        assertTrue(live.commit(guard, "b"))
        // Candidate b has failed its immediate verification, so this round tries c.
        assertTrue(live.commit(guard, "c"))
        assertEquals(listOf("b", "c"), live.writes)
        assertEquals("c", live.selected)
        assertEquals("rule-c", live.config)
    }

    @Test fun aUserCommandAcceptedDuringASuccessfulSwitchIsNeverAdopted() = runBlocking {
        val live = Live()
        val guard = live.guard()
        assertTrue(live.commit(guard, afterWrite = { live.queueReload() }))
        assertFalse(live.commit(guard, "c"))
        assertEquals(listOf("b"), live.writes)
        assertEquals("b", live.selected)
    }

    @Test fun failedSwitchCannotAdoptAReplacementSession() = runBlocking {
        val live = Live()
        val guard = live.guard()
        assertFalse(guard.commit(changed = { false }, applied = { it }) {
            live.reload("restored-a")
            false
        })
        assertFalse(live.commit(guard, "c"))
        assertEquals("a", live.selected)
        assertEquals("restored-a", live.config)
        assertTrue(live.writes.isEmpty())
    }

    @Test fun dequeuingANewCommandCannotMakeAnOldPlanCurrentAgain() = runBlocking {
        val live = Live()
        val guard = live.guard()
        live.queueReload()
        live.commands.drainPending()
        assertFalse(live.commit(guard))
        assertTrue(live.writes.isEmpty())
    }

    @Test fun alreadyQueuedCommandsPreventStartingAHealthPlan() = runBlocking {
        val live = Live()
        live.queueReload()
        val guard = live.guard()
        live.commands.drainPending()
        assertFalse(live.commit(guard))
        assertTrue(live.writes.isEmpty())
    }

    @Test fun allAcceptedControlCommandsAdvanceTheSequenceAndRejectedOnesDoNot() {
        val queue = SessionControlQueue(maxPending = 1)
        val commands = listOf(
            SessionControlCommand.Start("user", 1),
            SessionControlCommand.Reload("user", 1),
            SessionControlCommand.CycleMode("user", 1),
            SessionControlCommand.Stop("user", 1),
        )
        assertEquals(0L, queue.submittedSequence())
        for ((index, command) in commands.withIndex()) {
            assertTrue(queue.submit(command))
            assertEquals(index + 1L, queue.submittedSequence())
            assertFalse(queue.submit(command))
            assertEquals(index + 1L, queue.submittedSequence())
            queue.drainPending()
        }
    }
}
