package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, SettingsCodec({ it }, { it }))
            test(YuyRepository(db, SecretCipher(context), settings))
        } finally {
            db.close()
            scope.cancel()
            file.delete()
        }
    }

    @Test fun deletedRecreatedAndReplacedTargetsRejectOldWrites() = withRepo { repo ->
        repo.saveProfile(node, now = 1)
        val old = checkNotNull(repo.tcpTarget(node))
        repo.restoreAll(RepoSnapshot())
        assertFalse(repo.recordTcpLatency(old, TcpProbeOutcome.Ok(10)) { true })
        assertTrue(repo.snapshotLatencies().isEmpty())
        repo.saveProfile(node, now = 1)
        assertFalse(repo.recordTcpLatency(old, TcpProbeOutcome.Ok(20)) { true })
        val recreated = checkNotNull(repo.tcpTarget(node))
        assertTrue(repo.recordTcpLatency(recreated, TcpProbeOutcome.Ok(30)) { true })
        val moved = node.copy(server = "two.example")
        repo.saveProfile(moved, now = 50_100)
        repo.recordUrlLatency(node.id, 16, now = 50_000)
        val reset = repo.snapshotLatencies().getValue(node.id)
        assertNull(reset.tcpMs)
        assertNull(reset.urlMs)
        assertTrue(reset.history.isEmpty())
        assertNull(repo.tcpTarget(node))
        val fresh = checkNotNull(repo.tcpTarget(moved.copy(updatedAt = 50_100)))
        assertTrue(repo.recordTcpLatency(fresh, TcpProbeOutcome.Ok(40)) { true })
        assertFalse(repo.recordTcpLatency(recreated, TcpProbeOutcome.ProtectFailed) { true })
        assertEquals(40, repo.snapshotLatencies().getValue(node.id).tcpMs)
    }

    @Test fun subscriptionMustRemainAvailableAndUnchanged() = withRepo { repo ->
        val sub = Subscription("sub", "Test", "https://subscription.example")
        val remote = node.copy(source = ProfileSource.SUBSCRIPTION, subscriptionId = sub.id)
        repo.saveProfile(remote, now = 1)
        assertNull(repo.tcpTarget(remote))
        repo.saveSubscription(sub)
        val target = checkNotNull(repo.tcpTarget(remote))
        repo.saveSubscription(sub.copy(enabled = false))
        assertNull(repo.tcpTarget(remote))
        assertFalse(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(10)) { true })
        repo.saveSubscription(sub.copy(url = "https://new.example"))
        assertFalse(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(10)) { true })
        assertTrue(repo.snapshotLatencies().isEmpty())
    }

    @Test fun staleGenerationRollsBackAndProtectionFailureClearsBothCurrentReadings() = withRepo { repo ->
        repo.saveProfile(node, now = 1)
        val target = checkNotNull(repo.tcpTarget(node))
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(21)) { true })
        repo.recordUrlLatency(node.id, 32, now = repo.snapshotLatencies().getValue(node.id).testedAt + 1000L)
        val measured = repo.snapshotLatencies()
        var checks = 0
        assertFalse(repo.recordTcpLatency(target, TcpProbeOutcome.Ok(90)) { ++checks < 3 })
        assertEquals(3, checks)
        assertEquals(measured, repo.snapshotLatencies())
        assertTrue(repo.recordTcpLatency(target, TcpProbeOutcome.ProtectFailed) { true })
        val failed = repo.snapshotLatencies().getValue(node.id)
        assertNull(failed.tcpMs)
        assertNull(failed.urlMs)
        assertEquals(listOf(21, 32), failed.history)
        repo.recordUrlLatency(node.id, 32, now = failed.testedAt - 1000L)
        assertEquals(failed, repo.snapshotLatencies().getValue(node.id))
        repo.recordUrlLatency(node.id, 43, now = failed.testedAt + 1000L)
        assertEquals(43, repo.snapshotLatencies().getValue(node.id).urlMs)
    }
}
