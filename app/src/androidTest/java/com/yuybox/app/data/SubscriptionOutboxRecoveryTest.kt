package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.app.service.NodeTrafficStore
import com.yuybox.app.sub.SubscriptionPostCommitException
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Subscription
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SubscriptionOutboxRecoveryTest {
    @Test fun roomCommitSurvivesTrafficFailureAndRepositoryRecreationWithoutLosingSelectionOrTotals() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "subscription-outbox-${UUID.randomUUID()}").apply { mkdirs() }
        val dbName = "subscription-outbox-${UUID.randomUUID()}.db"
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        var db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        try {
            val cipher = SecretCipher(context)
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) {
                File(root, "settings.preferences_pb")
            }, SettingsCodec({ it }, { it }))
            val trafficFile = File(root, "traffic.json")
            val traffic = NodeTrafficStore(trafficFile)
            var repository = YuyRepository(db, cipher, settings, traffic)
            val subscription = Subscription("sub", "test", "https://example.com/sub")
            val old = ProxyProfile("legacy-id", "shadowsocks", "node", "example.com", 8388,
                subscriptionId = subscription.id, source = ProfileSource.SUBSCRIPTION)
            repository.saveSubscription(subscription)
            repository.saveProfile(old)
            settings.update { it.copy(selectedProfileId = old.id) }
            traffic.addDeltas(mapOf(old.id to (12L to 34L)))
            val backup = File(root, "old-traffic.json")
            assertTrue(trafficFile.renameTo(backup))
            assertTrue(trafficFile.mkdir()) // Force the atomic traffic write to fail after Room commit.
            val failure = runCatching {
                repository.commitRefresh(subscription, listOf(old.copy(id = "remote-id")), 100L) {
                    subscription.copy(lastUpdatedAt = 100L, lastAttemptAt = 100L)
                }
            }.exceptionOrNull()
            assertTrue(failure is SubscriptionPostCommitException)
            val committed = repository.snapshotSubscriptions().single()
            assertNotNull(committed.pendingLocalSync)
            val newId = repository.snapshotProfiles().single().id
            assertNotEquals(old.id, newId)
            assertEquals(newId, settings.current().selectedProfileId)
            // Deleting another node while this outbox is pending must not prune the old
            // traffic key before it can be moved to the newly committed profile ID.
            repository.saveProfile(ProxyProfile("unrelated", "shadowsocks", "other", "example.com", 8388))
            val unrelated = repository.snapshotProfiles().single { it.id == "unrelated" }
            assertTrue(repository.deleteProfiles(ConfirmedProfiles(listOf(unrelated))))
            repository.pruneNodeTraffic()
            assertEquals(12L, traffic.records.value.getValue(old.id).uploadTotal)
            assertTrue(trafficFile.delete())
            assertTrue(backup.renameTo(trafficFile))

            db.close()
            db = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
            repository = YuyRepository(db, cipher, settings, NodeTrafficStore(trafficFile))
            assertEquals(committed.pendingLocalSync, repository.snapshotSubscriptions().single().pendingLocalSync)
            settings.update { it.copy(selectedProfileId = "manual-node") }
            repository.replayPendingLocalSync(subscription.id)
            assertNull(repository.snapshotSubscriptions().single().pendingLocalSync)
            assertEquals("manual-node", settings.current().selectedProfileId)
            assertEquals(12L, NodeTrafficStore(trafficFile).records.value.getValue(newId).uploadTotal)
            assertEquals(34L, NodeTrafficStore(trafficFile).records.value.getValue(newId).downloadTotal)

            // Simulate a crash after traffic fsync but before Room acknowledged the outbox.
            db.subscriptionDao().upsert(SubscriptionEntity(committed.id,
                cipher.encrypt(com.yuybox.core.model.AppJson.encodeToString(Subscription.serializer(), committed)),
                committed.name, committed.lastUpdatedAt))
            repository.replayPendingLocalSync(subscription.id)
            assertEquals(12L, NodeTrafficStore(trafficFile).records.value.getValue(newId).uploadTotal)
            assertNull(repository.snapshotSubscriptions().single().pendingLocalSync)
        } finally {
            db.close()
            scope.cancel()
            context.deleteDatabase(dbName)
            root.deleteRecursively()
        }
    }
}
