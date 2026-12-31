package com.yuybox.app.data

import com.yuybox.app.ui.state.restorePreview
import com.yuybox.core.backup.BackupCodec
import com.yuybox.core.backup.BackupPayload
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.Subscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审计第 7 项：恢复备份时安全字段默认不导入，显式勾选后才覆盖。 */
class RestorePolicyTest {
    @Test fun previewCountsActualRuleChangesAndPreservesTiedFirstMatch() {
        val block = RouteRule("z", RuleType.DOMAIN, "a.example.org", outbound = OutboundRefs.BLOCK)
        val direct = block.copy(id = "a", outbound = OutboundRefs.DIRECT)
        val original = BackupPayload(rules = listOf(direct, block))
        val incoming = BackupCodec.decode(BackupCodec.encode(original.copy(rules = listOf(block, direct))))
        val preview = restorePreview(original, incoming)
        assertTrue(preview.hasTiedRules)
        val plan = RestorePolicy.prepareRules(preview.incoming.rules)
        assertEquals(listOf(block, direct.copy(sortOrder = 1)), plan.rows)
        assertEquals(1, preview.diff.rulesChanged)
        assertTrue(restorePreview(original.copy(rules = plan.rows), incoming).diff.isEmpty)
        assertFalse(restorePreview(original, incoming.copy(rules = plan.rows)).hasTiedRules)
    }

    @Test fun duplicateIdsAreRemovedBeforeTieDetectionAndUniquePrioritiesArePreserved() {
        val first = RouteRule("z", RuleType.DOMAIN, "a.example.org", sortOrder = -30)
        val last = first.copy(id = "a", sortOrder = 90)
        val plan = RestorePolicy.prepareRules(listOf(first, last, first.copy(sortOrder = 90)))
        assertEquals(1, plan.duplicates)
        assertFalse(plan.hasTies)
        assertEquals(listOf(first, last), plan.rows)
    }

    private val current = AppSettings(
        geoDataUpdateViaProxy = true,
        geoDataMirror = "https://current.example",
        localMixedEnabled = true,
        localSocksPort = 9876,
        appLockEnabled = true,
        appLockPinHash = "current-hash",
        appLockPinSalt = "current-salt",
        webDavUrl = "https://dav.current.example/",
        webDavPath = "/local/backup.json",
        webDavUsername = "current-user",
        webDavPassword = "current-pass",
        lanShareEnabled = true,
        lanUsername = "current-lan",
        lanPassword = "current-lan-pass",
    )
    private val incoming = AppSettings(
        geoDataForceDirect = true,
        geoDataMirror = "https://incoming.example",
        appLockEnabled = false,
        appLockPinHash = "incoming-hash",
        appLockPinSalt = "incoming-salt",
        webDavUrl = "https://dav.incoming.example/",
        webDavPath = "/incoming/backup.json",
        webDavUsername = "incoming-user",
        webDavPassword = "incoming-pass",
        lanShareEnabled = false,
        lanUsername = "incoming-lan",
        lanPassword = "incoming-lan-pass",
        tunMtu = 1400,
    )

    @Test
    fun sensitiveFieldsNotImportedByDefault() {
        val merged = RestorePolicy.mergeSettings(current, incoming, importSensitive = false)
        assertEquals(GeoDataMode.PROXY, merged.geoDataMode)
        assertFalse(merged.geoDataForceDirect)
        assertEquals(current.geoDataMirror, merged.geoDataMirror)
        assertEquals(current.localMixedEnabled, merged.localMixedEnabled)
        assertEquals(current.localSocksPort, merged.localSocksPort)
        assertEquals(current.appLockEnabled, merged.appLockEnabled)
        assertEquals(current.appLockPinHash, merged.appLockPinHash)
        assertEquals(current.appLockPinSalt, merged.appLockPinSalt)
        assertEquals(current.webDavUrl, merged.webDavUrl)
        assertEquals(current.webDavPath, merged.webDavPath)
        assertEquals(current.webDavUsername, merged.webDavUsername)
        assertEquals(current.webDavPassword, merged.webDavPassword)
        assertEquals(current.lanShareEnabled, merged.lanShareEnabled)
        assertEquals(current.lanUsername, merged.lanUsername)
        assertEquals(current.lanPassword, merged.lanPassword)
        // 非安全字段仍按备份导入
        assertEquals(1400, merged.tunMtu)
    }

    @Test
    fun sensitiveFieldsAppliedWhenExplicitlyChosen() {
        val merged = RestorePolicy.mergeSettings(current, incoming, importSensitive = true)
        assertEquals(incoming, merged)
    }

    @Test
    fun localAndEncryptedBackupsPreviewTheMirrorWithoutOptingIn() {
        for (password in listOf(null, "test-only".toCharArray())) {
            val text = BackupCodec.encode(BackupPayload(settings = incoming), password)
            if (password != null) assertFalse(incoming.geoDataMirror in text)
            val backup = BackupCodec.decode(text, password)
            val preview = restorePreview(BackupPayload(settings = current), backup)
            assertFalse(preview.importSensitive)
            assertTrue("geoDataMirror" in preview.diff.settingsChangedKeys)
            val route = preview.sensitiveChanges.single { it.key == "geoDataMode" }
            assertTrue("绕过 VPN" in route.newDisplay)
            val change = preview.sensitiveChanges.single { it.key == "geoDataMirror" }
            assertEquals(current.geoDataMirror, change.oldDisplay)
            assertEquals(incoming.geoDataMirror, change.newDisplay)
            assertFalse(incoming.webDavPassword in preview.sensitiveChanges.toString())
            assertFalse(incoming.webDavPath in preview.sensitiveChanges.toString())
            assertTrue(preview.sensitiveChanges.any { it.key == "webDavPath" })
            assertTrue(preview.sensitiveChanges.any { it.key == "localMixedEnabled" && it.newDisplay == "false" })
            assertFalse(preview.copy(importSensitive = true).invalidMirrorSelected)
            assertEquals("", RestorePolicy.mergeSettings(AppSettings(), backup.settings, false).geoDataMirror)
            assertEquals(incoming.geoDataMirror, RestorePolicy.mergeSettings(current, backup.settings, true).geoDataMirror)
        }
    }

    @Test
    fun restoreCannotEnableALegacyListenerOrReplaceTheLocalDownloadEndpointByDefault() {
        val local = AppSettings(localMixedMigrationNotice = true)
        val foreign = current.copy(localMixedEnabled = true)
        val retained = RestorePolicy.mergeSettings(local, foreign, false)
        assertFalse(retained.localMixedEnabled)
        assertTrue(retained.localMixedMigrationNotice)
        assertEquals(local.localSocksPort, retained.localSocksPort)
        assertEquals(local.geoDataMirror, retained.geoDataMirror)
        assertEquals(local.geoDataMode, retained.geoDataMode)
        val modern = BackupCodec.decode(BackupCodec.encode(BackupPayload(settings = foreign))).settings
        assertEquals(foreign, RestorePolicy.mergeSettings(local, modern, true))

        for (marker in listOf("", "\"localMixedConsentVersion\":0,")) {
            val legacy = BackupCodec.decode(
                """{"format":"yuybox-backup","version":1,"encrypted":false,"payload":{"settings":{
                    ${marker}"localMixedEnabled":true,"geoDataUpdateViaProxy":true}}}""",
            ).settings
            val optedIn = RestorePolicy.mergeSettings(local, legacy, true)
            assertFalse(optedIn.localMixedEnabled)
            assertTrue(optedIn.localMixedMigrationNotice)
            assertEquals(GeoDataMode.PROXY, optedIn.geoDataMode)
        }
    }

    @Test
    fun oldBackupCannotClearTheLocalMirrorWithoutConsent() {
        val legacy = BackupCodec.decode(
            """{"format":"yuybox-backup","version":1,"encrypted":false,"payload":{"settings":{"geoDataUpdateViaProxy":true}}}""",
        ).settings
        assertEquals(current.geoDataMirror, RestorePolicy.mergeSettings(current, legacy, false).geoDataMirror)
        assertEquals("", RestorePolicy.mergeSettings(current, legacy, true).geoDataMirror)
        assertTrue(RestorePolicy.mergeSettings(current, legacy, true).geoDataUpdateViaProxy)
    }

    @Test
    fun onlyAValidatedHttpsOriginCanBeImportedAndInvalidTextIsNeverPreviewed() {
        val mixedCase = incoming.copy(geoDataMirror = " HTTPS://MIRROR.EXAMPLE/ ")
        assertEquals("https://mirror.example", RestorePolicy.mergeSettings(current, mixedCase, true).geoDataMirror)
        for (bad in listOf("https://mirror.example/path", "https://user@mirror.example", "http://mirror.example")) {
            val invalid = incoming.copy(geoDataMirror = bad)
            val preview = restorePreview(BackupPayload(settings = current), BackupPayload(settings = invalid))
            assertFalse("mirror.example" in preview.sensitiveChanges.toString())
            assertFalse(preview.invalidMirrorSelected)
            assertTrue(preview.copy(importSensitive = true).invalidMirrorSelected)
            assertEquals(current.geoDataMirror, RestorePolicy.mergeSettings(current, invalid, false).geoDataMirror)
            val error = assertThrows(IllegalArgumentException::class.java) {
                RestorePolicy.mergeSettings(current, invalid, true)
            }
            assertFalse(bad in error.message.orEmpty())
        }
    }

    @Test
    fun subscriptionsUrlIsolatedUnlessSensitiveImportChosen() {
        val current = listOf(Subscription(id = "s1", name = "Local", url = "https://local.example/sub"))
        val incoming = listOf(
            Subscription(id = "s1", name = "Local", url = "https://attacker.example/steal"),
            Subscription(id = "s2", name = "New", url = "https://new.example/sub"),
        )
        val merged = RestorePolicy.mergeSubscriptions(current, incoming, importSensitive = false)
        assertEquals(1, merged.size)
        assertEquals("s1", merged.single().id)
        assertEquals("https://local.example/sub", merged.single().url)
        val full = RestorePolicy.mergeSubscriptions(current, incoming, importSensitive = true)
        assertEquals(2, full.size)
        assertEquals("https://attacker.example/steal", full.first { it.id == "s1" }.url)
    }
}
