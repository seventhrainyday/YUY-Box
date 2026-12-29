package com.yuybox.app.data

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import kotlinx.coroutines.CancellationException

enum class SettingsIssue { STORAGE, MALFORMED_JSON, WEB_DAV_PASSWORD, LAN_PASSWORD }

data class SettingsReadState(
    val settings: AppSettings?,
    val issues: Set<SettingsIssue> = emptySet(),
)

class SettingsUnavailableException(val issue: SettingsIssue) :
    IllegalStateException("本地设置不可读，未使用默认设置或改写原数据（${issue.name}）")

/** 生产读写共用；不可读字段的存储值只留在本地编辑事务内部，不进入 UI 或日志。 */
internal class SettingsCodec(
    private val decrypt: (String) -> String,
    private val encrypt: (String) -> String,
) {
    private data class Decoded(val state: SettingsReadState, val stored: AppSettings? = null)

    internal data class Edit(val before: AppSettings, val after: AppSettings, val replacement: String?)

    fun read(raw: String?): SettingsReadState = decode(raw).state

    private fun decode(raw: String?): Decoded {
        if (raw == null) return Decoded(SettingsReadState(AppSettings()))
        val stored = try {
            AppJson.decodeFromString(AppSettings.serializer(), raw)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return Decoded(SettingsReadState(null, setOf(SettingsIssue.MALFORMED_JSON)))
        }
        val issues = mutableSetOf<SettingsIssue>()
        fun readPassword(value: String, issue: SettingsIssue): String = try {
            decrypt(value)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            issues += issue
            ""
        }
        val webDav = readPassword(stored.webDavPassword, SettingsIssue.WEB_DAV_PASSWORD)
        val lan = readPassword(stored.lanPassword, SettingsIssue.LAN_PASSWORD)
        return Decoded(SettingsReadState(stored.copy(webDavPassword = webDav, lanPassword = lan), issues.toSet()), stored)
    }

    /** 空占位永不覆盖坏密文；只有实际输入的新口令才可替换相应字段。 */
    fun edit(raw: String?, transform: (AppSettings) -> AppSettings): Edit {
        val (state, stored) = decode(raw)
        val before = state.settings ?: throw SettingsUnavailableException(state.issues.first())
        val after = transform(before)
        if (before == after) return Edit(before, after, null)
        val result = after.copy(
            webDavPassword = if (SettingsIssue.WEB_DAV_PASSWORD in state.issues && after.webDavPassword.isEmpty()) {
                checkNotNull(stored).webDavPassword
            } else {
                encrypt(after.webDavPassword)
            },
            lanPassword = if (SettingsIssue.LAN_PASSWORD in state.issues && after.lanPassword.isEmpty()) {
                checkNotNull(stored).lanPassword
            } else {
                encrypt(after.lanPassword)
            },
        )
        return Edit(before, after, AppJson.encodeToString(AppSettings.serializer(), result))
    }
}
