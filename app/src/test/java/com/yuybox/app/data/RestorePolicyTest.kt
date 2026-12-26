package com.yuybox.app.data

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Subscription
import org.junit.Assert.assertEquals
import org.junit.Test

/** 审计第 7 项：恢复备份时安全字段默认不导入，显式勾选后才覆盖。 */
class RestorePolicyTest {
    private val current = AppSettings(
        appLockEnabled = true,
        appLockPinHash = "current-hash",
        appLockPinSalt = "current-salt",
        webDavUrl = "https://dav.current.example/",
        webDavUsername = "current-user",
        webDavPassword = "current-pass",
        lanShareEnabled = true,
        lanUsername = "current-lan",
        lanPassword = "current-lan-pass",
    )
    private val incoming = AppSettings(
        appLockEnabled = false,
        appLockPinHash = "incoming-hash",
        appLockPinSalt = "incoming-salt",
        webDavUrl = "https://dav.incoming.example/",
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
        assertEquals(current.appLockEnabled, merged.appLockEnabled)
        assertEquals(current.appLockPinHash, merged.appLockPinHash)
        assertEquals(current.appLockPinSalt, merged.appLockPinSalt)
        assertEquals(current.webDavUrl, merged.webDavUrl)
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
