package com.yuybox.app.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "yuybox_settings")

/** 设置仓库：整份 [AppSettings] 以 JSON 存在 DataStore；口令类字段落盘前用 [SecretCipher] 加密。 */
class SettingsRepository(
    private val context: Context,
    private val cipher: SecretCipher,
) {
    private val key = stringPreferencesKey(KEY_SETTINGS)

    private fun decode(raw: String?): AppSettings {
        if (raw.isNullOrBlank()) return AppSettings()
        val parsed = try {
            AppJson.decodeFromString(AppSettings.serializer(), raw)
        } catch (t: Throwable) {
            Log.w(TAG, "settings JSON corrupted, using defaults: ${t.javaClass.simpleName}")
            return AppSettings()
        }
        return try {
            parsed.copy(
                webDavPassword = cipher.decrypt(parsed.webDavPassword),
                lanPassword = cipher.decrypt(parsed.lanPassword),
            )
        } catch (t: Throwable) {
            Log.w(TAG, "settings secrets undecryptable, using defaults")
            AppSettings()
        }
    }

    private fun encode(settings: AppSettings): String {
        val stored = settings.copy(
            webDavPassword = cipher.encrypt(settings.webDavPassword),
            lanPassword = cipher.encrypt(settings.lanPassword),
        )
        return AppJson.encodeToString(AppSettings.serializer(), stored)
    }

    val settings: Flow<AppSettings> = context.settingsDataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs -> decode(prefs[key]) }
        .distinctUntilChanged()

    suspend fun current(): AppSettings =
        withContext(Dispatchers.IO) { decode(context.settingsDataStore.data.first()[key]) }

    /** 原子读改写；传入的函数应保持纯函数。 */
    suspend fun update(transform: (AppSettings) -> AppSettings) {
        withContext(Dispatchers.IO) {
            context.settingsDataStore.edit { prefs ->
                val current = decode(prefs[key])
                prefs[key] = encode(transform(current))
            }
        }
    }

    companion object {
        private const val TAG = "SettingsRepository"
        private const val KEY_SETTINGS = "app_settings_json"
    }
}
