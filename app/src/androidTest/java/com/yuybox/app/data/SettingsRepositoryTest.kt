package com.yuybox.app.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SettingsRepositoryTest {
    @Test fun updateDoesNotOverwriteBrokenSettingsAndRetryReadsRestoredSettings() = runBlocking {
        val dir = ApplicationProvider.getApplicationContext<Context>().cacheDir
        val file = File(dir, "settings-test-${UUID.randomUUID()}.preferences_pb")
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val repo = SettingsRepository(store, SettingsCodec({ it }, { it }))
            val key = stringPreferencesKey("app_settings_json")
            val bad = "{\"routeMode\":"
            store.edit { it[key] = bad }

            assertEquals(setOf(SettingsIssue.MALFORMED_JSON), repo.currentState().issues)
            assertNull(repo.currentState().settings)
            var transformed = false
            try {
                repo.update { transformed = true; it.copy(routeMode = RouteMode.DIRECT) }
                fail("update must reject a malformed existing document")
            } catch (e: SettingsUnavailableException) {
                assertEquals(SettingsIssue.MALFORMED_JSON, e.issue)
            }
            assertFalse(transformed)
            assertEquals(bad, store.data.first()[key])

            val restored = AppSettings(selectedProfileId = "restored", appLockEnabled = true)
            store.edit { it[key] = AppJson.encodeToString(AppSettings.serializer(), restored) }
            repo.retryRead()
            assertEquals(restored, repo.current())
            assertEquals(emptySet<SettingsIssue>(), repo.currentState().issues)
        } finally {
            scope.cancel()
            file.delete()
        }
    }

    @Test fun corruptedDataStoreFileNeverBecomesDefaultOrGetsOverwritten() = runBlocking {
        val dir = ApplicationProvider.getApplicationContext<Context>().cacheDir
        val file = File(dir, "settings-corrupt-${UUID.randomUUID()}.preferences_pb")
        // Protobuf length-delimited field claims three bytes, but the payload is truncated.
        val bad = byteArrayOf(0x0a, 0x03, 0x41)
        file.writeBytes(bad)
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = PreferenceDataStoreFactory.create(scope = scope) { file }
            val repo = SettingsRepository(store, SettingsCodec({ it }, { it }))
            val read = repo.currentState()
            assertNull(read.settings)
            assertEquals(setOf(SettingsIssue.STORAGE), read.issues)
            try {
                repo.update { error("transform must not run on a corrupt DataStore") }
                fail("update must reject an unreadable file")
            } catch (e: SettingsUnavailableException) {
                assertEquals(SettingsIssue.STORAGE, e.issue)
            }
            assertEquals(bad.toList(), file.readBytes().toList())
        } finally {
            scope.cancel()
            file.delete()
        }
    }
}
