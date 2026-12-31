package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.app.service.HealthSelectionPersistence
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HealthSelectionTransactionTest {
    @Test fun persistedDefaultsSurviveReopeningAndRollbackNeverOverwritesAGroupEdit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "health-selection-${UUID.randomUUID()}"
        val file = File(context.cacheDir, "$name.preferences_pb")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var db = open()
        try {
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, SettingsCodec({ it }, { it }))
            settings.update { it.copy(selectedProfileId = "a") }
            val cipher = SecretCipher(context)
            var repo = YuyRepository(db, cipher, settings)
            val group = ProxyGroup("pool", "Pool", GroupType.SELECTOR, defaultMemberId = "a", createdAt = 1)
            repo.saveGroup(group)
            for (id in listOf("a", "b")) repo.saveProfile(
                ProxyProfile(id, "socks", id, "$id.example", 1080, groupId = group.id),
            )
            fun persistence() = HealthSelectionPersistence(
                setDefault = { expected, member -> repo.compareAndSetSelectorDefault(expected, member) },
                setSelected = { expected, replacement ->
                    val (before, _) = settings.update { current ->
                        if (current.selectedProfileId == expected) current.copy(selectedProfileId = replacement) else current
                    }
                    before.selectedProfileId == expected
                },
            )
            val change = persistence().save("a", "b", group)
            db.close()
            db = open()
            repo = YuyRepository(db, cipher, settings)
            assertEquals("b", repo.snapshotGroups().single().defaultMemberId)
            assertEquals("b", settings.current().selectedProfileId)
            persistence().rollback(change)
            assertEquals(group, repo.snapshotGroups().single())
            assertEquals("a", settings.current().selectedProfileId)

            // A Room transaction may commit before its caller observes a failure or cancellation.
            for (failure in listOf(IllegalStateException("commit acknowledgement lost"),
                kotlinx.coroutines.CancellationException("committed edit cancelled"))) {
                var selectionTouched = false
                val interrupted = HealthSelectionPersistence(
                    setDefault = { expected, member ->
                        repo.compareAndSetSelectorDefault(expected, member).also { saved ->
                            if (saved && member == "b") throw failure
                        }
                    },
                    setSelected = { _, _ -> selectionTouched = true; error("must not update selection") },
                )
                assertSame(failure, runCatching { interrupted.save("a", "b", group) }.exceptionOrNull())
                db.close()
                db = open()
                repo = YuyRepository(db, cipher, settings)
                assertEquals(group, repo.snapshotGroups().single())
                assertEquals("a", settings.current().selectedProfileId)
                assertFalse(selectionTouched)
            }

            val next = persistence().save("a", "b", group)
            val edited = repo.snapshotGroups().single().copy(name = "User edit")
            repo.saveGroup(edited)
            persistence().rollback(next)
            assertEquals(edited, repo.snapshotGroups().single())
            assertFalse(repo.compareAndSetSelectorDefault(group, "b"))
            db.groupDao().deleteByIds(listOf(group.id))
            assertFalse(repo.compareAndSetSelectorDefault(edited, "a"))
            assertTrue(repo.snapshotGroups().isEmpty())
        } finally {
            db.close()
            scope.cancel()
            context.deleteDatabase(name)
            file.delete()
        }
    }
}
