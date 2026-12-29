package com.yuybox.app.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.CorruptionException
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.IOException

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "yuybox_settings")

/** 设置仓库：整份 [AppSettings] 以 JSON 存在 DataStore；口令类字段落盘前用 [SecretCipher] 加密。 */
class SettingsRepository internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val codec: SettingsCodec,
) {
    constructor(context: Context, cipher: SecretCipher) :
        this(context.settingsDataStore, SettingsCodec(cipher::decrypt, cipher::encrypt))

    private val key = stringPreferencesKey(KEY_SETTINGS)
    private val readAttempt = MutableStateFlow(0L)

    private fun report(state: SettingsReadState): SettingsReadState {
        if (state.issues.isNotEmpty()) {
            Log.w(TAG, LogRedactor.redact("settings unreadable: ${state.issues.joinToString { it.name }}"))
        }
        return state
    }

    private fun storedSettings(prefs: Preferences): String? = try {
        prefs[key]
    } catch (e: ClassCastException) {
        throw SettingsUnavailableException(SettingsIssue.MALFORMED_JSON)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val readState: Flow<SettingsReadState> = readAttempt.flatMapLatest {
        dataStore.data.map { prefs ->
            try {
                codec.read(storedSettings(prefs))
            } catch (e: SettingsUnavailableException) {
                SettingsReadState(null, setOf(e.issue))
            }
        }.catch { e ->
            if (e is IOException || e is CorruptionException) emit(SettingsReadState(null, setOf(SettingsIssue.STORAGE)))
            else throw e
        }
    }.distinctUntilChanged().map(::report)

    val settings: Flow<AppSettings> = readState.mapNotNull { it.settings }.distinctUntilChanged()

    fun retryRead() { readAttempt.update { it + 1 } }

    suspend fun currentState(): SettingsReadState = withContext(Dispatchers.IO) { readState.first() }

    suspend fun current(): AppSettings {
        val state = currentState()
        return state.settings ?: throw SettingsUnavailableException(state.issues.first())
    }

    /**
     * 24：原子读改写；transform 在 DataStore.edit 内对「最新值」执行，禁止调用方先 current()
     * 再整对象写回（会被并发的通知切模式/健康检查选节点覆盖）。返回 (before, after)，
     * 调用方只能按返回的 before/after 做差异判断与条件回滚。
     */
    suspend fun update(transform: (AppSettings) -> AppSettings): Pair<AppSettings, AppSettings> =
        withContext(Dispatchers.IO) {
            var edit: SettingsCodec.Edit? = null
            try {
                dataStore.edit { prefs ->
                    val result = codec.edit(storedSettings(prefs), transform)
                    edit = result
                    result.replacement?.let { prefs[key] = it }
                }
            } catch (e: SettingsUnavailableException) {
                retryRead()
                throw e
            } catch (e: CorruptionException) {
                retryRead()
                throw SettingsUnavailableException(SettingsIssue.STORAGE)
            } catch (e: IOException) {
                retryRead()
                throw SettingsUnavailableException(SettingsIssue.STORAGE)
            }
            checkNotNull(edit).let { it.before to it.after }
        }

    companion object {
        private const val TAG = "SettingsRepository"
        private const val KEY_SETTINGS = "app_settings_json"
    }
}
