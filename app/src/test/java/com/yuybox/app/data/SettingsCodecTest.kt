package com.yuybox.app.data

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsCodecTest {
    private val codec = SettingsCodec(
        decrypt = { if (it.startsWith("bad:")) error("test key mismatch") else it.removePrefix("ok:") },
        encrypt = { if (it.isEmpty()) "" else "ok:$it" },
    )

    private fun json(settings: AppSettings): String = AppJson.encodeToString(AppSettings.serializer(), settings)
    private fun stored(raw: String): AppSettings = AppJson.decodeFromString(AppSettings.serializer(), raw)
    private fun legacy(settings: AppSettings): String = JsonObject(
        AppJson.parseToJsonElement(json(settings)).jsonObject - setOf("localMixedConsentVersion", "localMixedMigrationNotice"),
    ).toString()

    @Test fun upgradeClosesPersistedLegacyMixedAndKeepsNoticeAcrossUnrelatedEdits() {
        val raw = legacy(AppSettings(
            localMixedEnabled = true, localSocksPort = 9876, lanShareEnabled = true,
            lanUsername = "lan-user", lanPassword = "ok:lan-secret",
            webDavPassword = "bad:webdav-original", selectedProfileId = "profile-1",
        ))
        val effective = codec.read(raw).requireConnectionSettings()
        assertFalse(effective.localMixedEnabled)
        assertTrue(effective.localMixedMigrationNotice)
        assertEquals(9876, effective.localSocksPort)
        assertEquals("lan-user", effective.lanUsername)
        assertEquals("lan-secret", effective.lanPassword)
        assertTrue(effective.lanShareEnabled)
        assertEquals("profile-1", effective.selectedProfileId)
        val editedRaw = checkNotNull(codec.edit(raw) { it.copy(routeMode = RouteMode.GLOBAL) }.replacement)
        assertEquals("bad:webdav-original", stored(editedRaw).webDavPassword)
        assertFalse(codec.read(editedRaw).requireConnectionSettings().localMixedEnabled)
        assertTrue(codec.read(editedRaw).requireConnectionSettings().localMixedMigrationNotice)
        // 重新开启才代表新版本下的明确选择；下一次读写不得再次关闭。
        val enabledRaw = checkNotNull(codec.edit(editedRaw) {
            it.copy(localMixedEnabled = true, localMixedMigrationNotice = false)
        }.replacement)
        assertTrue(codec.read(enabledRaw).requireConnectionSettings().localMixedEnabled)
        assertFalse(codec.read(enabledRaw).requireConnectionSettings().localMixedMigrationNotice)
    }

    @Test fun legacyDisabledAndFreshInstallStayOffWithoutUpgradeNotice() {
        listOf(null, legacy(AppSettings(localMixedEnabled = false)), "{}").forEach { raw ->
            val read = codec.read(raw).requireConnectionSettings()
            assertFalse(read.localMixedEnabled)
            assertFalse(read.localMixedMigrationNotice)
        }
    }

    @Test fun onlyMissingSettingsMayUseDefaults() {
        assertEquals(AppSettings(), codec.read(null).requireConnectionSettings())
        listOf("", " ", "{\"routeMode\":", "[1]").forEach { raw ->
            val read = codec.read(raw)
            assertEquals(setOf(SettingsIssue.MALFORMED_JSON), read.issues)
            assertNull(read.settings)
            assertThrows(SettingsUnavailableException::class.java) { read.requireConnectionSettings() }
            var transformed = false
            assertThrows(SettingsUnavailableException::class.java) {
                codec.edit(raw) { transformed = true; it }
            }
            assertFalse(transformed)
        }
    }

    @Test fun webDavFailurePreservesOtherSettingsAndOriginalCiphertext() {
        val raw = json(AppSettings(
            selectedProfileId = "profile-1", appLockEnabled = true, routeMode = RouteMode.GLOBAL,
            webDavPassword = "bad:webdav-original", lanPassword = "ok:lan-secret",
        ))
        val read = codec.read(raw)
        assertEquals(setOf(SettingsIssue.WEB_DAV_PASSWORD), read.issues)
        val effective = read.requireConnectionSettings()
        assertEquals("profile-1", effective.selectedProfileId)
        assertTrue(effective.appLockEnabled)
        assertEquals(RouteMode.GLOBAL, effective.routeMode)
        assertEquals("", effective.webDavPassword)
        assertEquals("lan-secret", effective.lanPassword)
        val edited = codec.edit(raw) { it.copy(routeMode = RouteMode.DIRECT) }
        assertEquals("bad:webdav-original", stored(checkNotNull(edited.replacement)).webDavPassword)
        assertEquals(RouteMode.DIRECT, edited.after.routeMode)
        assertNull(codec.edit(raw) { it.copy(webDavPassword = "") }.replacement)
    }

    @Test fun independentRecoveryDoesNotRewriteOtherBrokenSecretAndLanRequiresAuthentication() {
        val raw = json(AppSettings(
            lanShareEnabled = true, localMixedEnabled = true,
            webDavPassword = "bad:webdav-original", lanPassword = "bad:lan-original",
        ))
        assertEquals(setOf(SettingsIssue.WEB_DAV_PASSWORD, SettingsIssue.LAN_PASSWORD), codec.read(raw).issues)
        val rejected = assertThrows(SettingsUnavailableException::class.java) { codec.read(raw).requireConnectionSettings() }
        assertEquals(SettingsIssue.LAN_PASSWORD, rejected.issue)
        val turnedOff = checkNotNull(codec.edit(raw) { it.copy(lanShareEnabled = false) }.replacement)
        assertFalse(codec.read(turnedOff).requireConnectionSettings().lanShareEnabled)
        assertEquals("bad:lan-original", stored(turnedOff).lanPassword)
        val recovered = checkNotNull(codec.edit(raw) { it.copy(lanPassword = "replacement") }.replacement)
        val read = codec.read(recovered)
        assertEquals(setOf(SettingsIssue.WEB_DAV_PASSWORD), read.issues)
        assertEquals("replacement", read.requireConnectionSettings().lanPassword)
        assertEquals("bad:webdav-original", stored(recovered).webDavPassword)
    }
}
