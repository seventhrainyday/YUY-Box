package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.planRoutingRules
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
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
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RuleTemplateTransactionTest {
    @Test fun migrationAtomicSaveStalePreviewRecreationAndEncryptedUndo() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID().toString()
        val file = File(context.cacheDir, "$id.preferences_pb")
        val name = "$id.db"
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        var db = open()
        try {
            val cipher = SecretCipher(context)
            val settings = SettingsRepository(PreferenceDataStoreFactory.create(scope = scope) { file }, SettingsCodec({ it }, { it }))
            var repo = YuyRepository(db, cipher, settings)
            val original = RouteRule("old", RuleType.PACKAGE, "com.example.app", sortOrder = -4)
            repo.saveRule(original)
            db.close()
            // Version 1 has the same tables and columns as 2 except for rule_undo.
            context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
                old.execSQL("DROP TABLE rule_undo")
                old.version = 1
            }
            db = open()
            repo = YuyRepository(db, cipher, settings)
            val snapshot = repo.snapshot()
            assertEquals(listOf(original), snapshot.rules)
            val preview = planRoutingRules(snapshot.rules, RoutingTemplate.STANDARD)
            // Locking after the writes must roll back both tables.
            assertTrue(runCatching { repo.commitRuleBatch(snapshot, preview.after) { false } }.isFailure)
            assertNull(repo.ruleUndoSnapshot())
            assertEquals(snapshot.rules, repo.snapshotRules())
            repo.commitRuleBatch(snapshot, preview.after)
            assertTrue(runCatching { repo.commitRuleBatch(snapshot, preview.after) }.isFailure)
            assertEquals(preview.after, repo.snapshotRules())
            val ciphertext = db.ruleDao().undoChunks().joinToString("") { it.ciphertext }
            assertTrue(cipher.isEncrypted(ciphertext))
            assertFalse(ciphertext.contains(original.value))
            db.close()
            db = open()
            repo = YuyRepository(db, cipher, settings)
            assertEquals(snapshot.rules, repo.ruleUndoSnapshot())
            repo.commitRuleBatch(repo.snapshot(), snapshot.rules, restore = true)
            assertEquals(snapshot.rules, repo.snapshotRules())
            assertNull(repo.ruleUndoSnapshot())
            repo.deleteRules(setOf(original.id))
            repo.commitRuleBatch(repo.snapshot(), preview.added)
            assertEquals(emptyList<RouteRule>(), repo.ruleUndoSnapshot())
            repo.commitRuleBatch(repo.snapshot(), emptyList(), restore = true)
            assertTrue(repo.snapshotRules().isEmpty())
            assertNull(repo.ruleUndoSnapshot())
        } finally {
            db.close()
            scope.cancel()
            context.deleteDatabase(name)
            file.delete()
        }
    }
}
