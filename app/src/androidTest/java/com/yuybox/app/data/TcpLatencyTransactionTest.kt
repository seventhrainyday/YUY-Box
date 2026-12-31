package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.app.service.NodeTrafficStore
import com.yuybox.app.test.TcpProbeOutcome
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TcpLatencyTransactionTest {
    private val node = ProxyProfile("test", Protocols.VLESS, "Test", "one.example", 443, createdAt = 1, updatedAt = 1)

    private fun withRepo(test: suspend (YuyRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = File(context.cacheDir, "${UUID.randomUUID()}.preferences_pb")
        val traffic = File(context.cacheDir, "${UUID.randomUUID()}.json")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, SettingsCodec({ it }, { it }))
            test(YuyRepository(db, SecretCipher(context), settings, NodeTrafficStore(traffic)))
        } finally {
            db.close()
            scope.cancel()
            file.delete()
            traffic.delete()
        }
    }

    @Test fun deletedRecreatedAndReplacedTargetsRejectOldWrites() = withRepo { repo ->
        repo.saveProfile(node, now = 1)
        val original = repo.snapshotProfiles().single()
        val old = checkNotNull(repo.tcpTarget(original))
        repo.restoreAll(RepoSnapshot())
        assertFalse(repo.recordTcpLatency(old, TcpProbeOutcome.Ok(10)) { true })
        assertTrue(repo.snapshotLatencies().isEmpty())
        repo.saveProfile(node, now = 1)
        assertFalse(repo.recordTcpLatency(old, TcpProbeOutcome.Ok(20)) { true })
        assertNull(repo.tcpTarget(original))
        val recreated = checkNotNull(repo.tcpTarget(repo.snapshotProfiles().single()))
        assertTrue(repo.recordTcpLatency(recreated, TcpProbeOutcome.Ok(30)) { true })
        val moved = node.copy(server = "two.example")
        repo.saveProfile(moved, now = 50_100)
        repo.recordUrlLatency(node.id, 16, now = 50_000) { true }
        val reset = repo.snapshotLatencies().getValue(node.id)
        assertNull(reset.tcpMs)
        assertNull(reset.urlMs)
        assertEquals(50_100L, reset.failedAt)
        assertTrue(reset.history.isEmpty())
        assertNull(repo.tcpTarget(node))
        val fresh = checkNotNull(repo.tcpTarget(repo.snapshotProfiles().single()))
        assertTrue(repo.recordTcpLatency(fresh, TcpProbeOutcome.Ok(40)) { true })
        assertFalse(repo.recordTcpLatency(recreated, TcpProbeOutcome.ProtectFailed) { true })
        assertEquals(40, repo.snapshotLatencies().getValue(node.id).tcpMs)
    }

    @Test fun subscriptionMustRemainAvailableAndUnchanged() = withRepo { repo ->
        val sub = Subscription("sub", "Test", "https://subscription.example")
        val remote = node.copy(source = ProfileSource.SUBSCRIPTION, subscriptionId = sub.id)
        repo.saveProfile(remote, now = 1)
        val stored = repo.snapshotProfiles().single()
        val initial = repo.snapshotLatencies()
        assertNull(repo.tcpTarget(stored))
        repo.saveSubscription(sub)
        val target = checkNotNull(repo.tcpTarget(stored))
        repo.saveSubscription(sub.copy(enabled = false))
        assertNull(repo.tcpTarget(stored))
        assertFalse(repo.recordUrlLatency(node.id, 44, now = 70_000) { true })
        assertFalse(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(10)) { true })
        repo.saveSubscription(sub.copy(url = "https://new.example"))
        assertFalse(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(10)) { true })
        assertEquals(initial, repo.snapshotLatencies())
    }

    @Test fun staleGenerationRollsBackAndProtectionFailureClearsBothCurrentReadings() = withRepo { repo ->
        repo.saveProfile(node, now = 1)
        val target = checkNotNull(repo.tcpTarget(repo.snapshotProfiles().single()))
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(21)) { true })
        val tcpSecond = repo.snapshotLatencies().getValue(node.id).testedAt / 1000L * 1000L
        assertTrue(repo.recordUrlLatency(node.id, 32, now = tcpSecond) { true })
        val measured = repo.snapshotLatencies()
        var checks = 0
        assertFalse(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(90)) { ++checks < 3 })
        assertEquals(3, checks)
        assertEquals(measured, repo.snapshotLatencies())
        // A TCP timeout cannot refresh, invalidate or age a still-valid URL result.
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.Timeout) { true })
        val urlOnly = measured.getValue(node.id).copy(tcpMs = null)
        assertEquals(urlOnly, repo.snapshotLatencies().getValue(node.id))
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(23)) { true })
        assertEquals(urlOnly.copy(tcpMs = 23, history = listOf(21, 32, 23)), repo.snapshotLatencies().getValue(node.id))
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.ProtectFailed) { true })
        val failed = repo.snapshotLatencies().getValue(node.id)
        assertNull(failed.tcpMs)
        assertNull(failed.urlMs)
        assertEquals(failed.testedAt, failed.failedAt)
        assertEquals(listOf(21, 32, 23), failed.history)
        assertFalse(repo.recordUrlLatency(node.id, 32, now = failed.testedAt - 1000L) { true })
        assertFalse(repo.recordUrlLatency(node.id, 32, now = failed.testedAt) { true })
        assertEquals(failed, repo.snapshotLatencies().getValue(node.id))
        repo.recordUrlLatency(node.id, 43, now = failed.testedAt + 1000L) { true }
        assertEquals(43, repo.snapshotLatencies().getValue(node.id).urlMs)
    }

    @Test fun urlFailureSurvivesAnInterveningTcpSuccessWithoutSuppressingTheNextSecond() = withRepo { repo ->
        repo.saveProfile(node, now = 1)
        val target = checkNotNull(repo.tcpTarget(repo.snapshotProfiles().single()))
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(21)) { true })
        // A fixed future sample second avoids a wall-clock boundary between the Room transactions.
        val second = (System.currentTimeMillis() / 1000L + 60) * 1000L
        assertTrue(repo.recordUrlLatency(node.id, 32, now = second) { true })
        assertTrue(repo.recordUrlLatency(node.id, null, now = second) { true })
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(26)) { true })
        val retry = repo.snapshotLatencies().getValue(node.id)
        assertEquals(second, retry.failedAt)
        assertEquals(26, retry.tcpMs)
        assertNull(retry.urlMs)
        assertFalse(repo.recordUrlLatency(node.id, 32, now = second + 999) { true })
        assertEquals(retry, repo.snapshotLatencies().getValue(node.id))
        assertTrue(repo.recordUrlLatency(node.id, 37, now = second + 1000) { true })
        val recovered = repo.snapshotLatencies().getValue(node.id)
        assertEquals(37, recovered.urlMs)
        assertEquals(second, recovered.failedAt)
        assertEquals(listOf(21, 32, 26, 37), recovered.history)
    }

    @Test fun replayAndInFlightWritesCannotCrossDeletionImportOrRestore() = withRepo { repo ->
        repo.saveProfile(node, now = 10_100L)
        suspend fun checkRecreation(recreate: suspend (ProxyProfile) -> Unit) {
            val before = repo.snapshotProfiles().single()
            val oldKey = before.latencyTargetKey()
            val oldTarget = checkNotNull(repo.tcpTarget(before))
            assertTrue(repo.recordUrlLatency(node.id, 23, now = 11_000L) { it.latencyTargetKey() == oldKey })
            recreate(before)
            val after = repo.snapshotProfiles().single()
            assertTrue(after.latencyGeneration > before.latencyGeneration)
            assertNull(repo.tcpTarget(before))
            assertFalse(repo.recordTcpLatency(oldTarget, TcpProbeOutcome.Ok(10)) { true })
            // An old callback can complete later even when timestamps and all input fields are reused.
            assertFalse(repo.recordUrlLatency(node.id, 24, now = 40_000L) { it.latencyTargetKey() == oldKey })
            // A history replay arriving from the new engine in the same second is ambiguous.
            assertFalse(repo.recordUrlLatency(node.id, 25, now = 10_999L) { it == after })
            val empty = repo.snapshotLatencies().getValue(node.id)
            assertNull(empty.tcpMs)
            assertNull(empty.urlMs)
            assertEquals(10_100L, empty.failedAt)
            assertTrue(empty.history.isEmpty())
        }
        checkRecreation {
            repo.deleteProfiles(setOf(node.id))
            assertFalse(repo.recordUrlLatency(node.id, 26, now = 40_000L) { true })
            assertTrue(repo.snapshotLatencies().isEmpty())
            repo.saveProfile(it, now = 10_100L)
        }
        checkRecreation { repo.insertProfiles(listOf(it), now = 10_100L) }
        checkRecreation { repo.restoreAll(RepoSnapshot(profiles = listOf(it)), now = 10_100L) }
        val live = repo.snapshotProfiles().single()
        var checks = 0
        assertFalse(repo.recordUrlLatency(node.id, 27, now = 12_000L) { ++checks < 2 })
        assertEquals(2, checks)
        assertNull(repo.snapshotLatencies().getValue(node.id).urlMs)
        assertTrue(repo.recordUrlLatency(node.id, 28, now = 13_000L) { it == live })
        assertEquals(listOf(28), repo.snapshotLatencies().getValue(node.id).history)
        repo.clearLatencies(setOf(node.id))
        val cleared = repo.snapshotLatencies().getValue(node.id)
        assertEquals(cleared.testedAt, cleared.failedAt)
        assertTrue(cleared.history.isEmpty())
        assertFalse(repo.recordUrlLatency(node.id, 28, now = cleared.testedAt) { true })
        assertTrue(repo.recordUrlLatency(node.id, 32, now = cleared.testedAt + 1000L) { true })
        assertEquals(listOf(32), repo.snapshotLatencies().getValue(node.id).history)
    }

    @Test fun subscriptionRefreshPreservesStableTargetsAndFencesReappearingIds() = withRepo { repo ->
        val sub = Subscription("sub", "Example", "https://subscription.example")
        repo.saveSubscription(sub)
        repo.replaceSubscriptionProfiles(sub.id, listOf(node), now = 1000L)
        val first = repo.snapshotProfiles().single()
        val key = first.latencyTargetKey()
        assertTrue(repo.recordUrlLatency(first.id, 20, now = 2000L) { it.latencyTargetKey() == key })
        repo.replaceSubscriptionProfiles(sub.id, listOf(node.copy(id = "remote")), now = 3000L)
        assertEquals(key, repo.snapshotProfiles().single().latencyTargetKey())
        assertEquals(20, repo.snapshotLatencies().getValue(first.id).urlMs)
        repo.replaceSubscriptionProfiles(sub.id, listOf(node.copy(name = "Renamed")), now = 3500L)
        val renamed = repo.snapshotProfiles().single()
        assertFalse(renamed.id == first.id)
        val remapped = repo.snapshotLatencies().getValue(renamed.id)
        assertNull(remapped.urlMs)
        assertEquals(listOf(20), remapped.history)
        assertEquals(3500L, remapped.failedAt)
        assertFalse(repo.recordUrlLatency(renamed.id, 20, now = 3999L) { it == renamed })
        repo.replaceSubscriptionProfiles(sub.id, emptyList(), now = 4000L)
        assertTrue(repo.snapshotLatencies().isEmpty())
        repo.replaceSubscriptionProfiles(sub.id, listOf(node), now = 5000L)
        val returned = repo.snapshotProfiles().single()
        assertEquals(first.id, returned.id)
        assertFalse(repo.recordUrlLatency(first.id, 21, now = 7000L) { it.latencyTargetKey() == key })
        assertNull(repo.snapshotLatencies().getValue(first.id).urlMs)
        assertTrue(repo.recordUrlLatency(first.id, 22, now = 7000L) { it == returned })
    }
}
