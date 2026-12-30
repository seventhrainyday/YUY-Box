package com.yuybox.app.data

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.jsonObject

enum class SettingsIssue { STORAGE, MALFORMED_JSON, WEB_DAV_PASSWORD, LAN_PASSWORD }

data class SettingsReadState(
    val settings: AppSettings?,
    val issues: Set<SettingsIssue> = emptySet(),
) {
    /** 启动/重载不得把不可读的配置当成默认配置，也不能用空密码启动 LAN 共享。 */
    fun requireConnectionSettings(): AppSettings {
        val value = settings ?: throw SettingsUnavailableException(issues.first())
        if (value.lanShareEnabled && SettingsIssue.LAN_PASSWORD in issues) {
            throw SettingsUnavailableException(SettingsIssue.LAN_PASSWORD)
        }
        return value
    }
}

class SettingsUnavailableException(val issue: SettingsIssue) :
    IllegalStateException(
        when (issue) {
            SettingsIssue.STORAGE -> "无法读取本地设置文件，请解锁设备后重试；未使用默认设置或改写原数据。"
            SettingsIssue.MALFORMED_JSON -> "本地设置格式损坏，请保留原数据并按界面指引恢复；未使用默认设置或改写原数据。"
            SettingsIssue.WEB_DAV_PASSWORD -> "WebDAV 密码无法解密，请在「备份与同步」重新输入并保存。"
            SettingsIssue.LAN_PASSWORD -> "局域网共享密码无法解密，请重新输入密码或关闭共享。"
        },
    )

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
            val element = AppJson.parseToJsonElement(raw)
            val decoded = AppJson.decodeFromJsonElement(AppSettings.serializer(), element)
            // 旧版本 encodeDefaults=true，把默认开启和用户主动开启都写成 true，
            // 无法可靠区分；首次升级关闭监听并保留可见提示，要求重新明确开启。
            if ("localMixedConsentVersion" !in element.jsonObject || decoded.localMixedConsentVersion < 1) {
                decoded.copy(
                    localMixedEnabled = false,
                    localMixedConsentVersion = 1,
                    localMixedMigrationNotice = decoded.localMixedEnabled || decoded.localMixedMigrationNotice,
                )
            } else decoded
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
