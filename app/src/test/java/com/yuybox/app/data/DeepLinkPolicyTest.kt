package com.yuybox.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 审计残留修复第 1 项：深链接必须确认并检查应用锁，未解锁/未确认不执行。 */
class DeepLinkPolicyTest {
    @Test
    fun sideEffectDeepLinksRequireConfirmation() {
        val toggle = DeepLinkPolicy.parse("yuybox://toggle")
        assertNotNull(toggle)
        assertEquals(DeepLinkAction.Kind.TOGGLE, toggle!!.kind)
        assertTrue(toggle.requiresConfirmation)
        assertTrue(DeepLinkPolicy.parse("yuybox://on")!!.requiresConfirmation)
        assertTrue(DeepLinkPolicy.parse("yuybox://off")!!.requiresConfirmation)
        assertTrue(DeepLinkPolicy.parse("yuybox://import?url=https%3A%2F%2Fexample.com%2Fsub")!!.requiresConfirmation)
        assertTrue(DeepLinkPolicy.parse("yuybox://subscription?url=https%3A%2F%2Fexample.com%2Fsub")!!.requiresConfirmation)
        assertTrue(DeepLinkPolicy.parse("yuybox://profile?id=p1")!!.requiresConfirmation)
        // 兼容 yuy-box scheme
        assertTrue(DeepLinkPolicy.parse("yuy-box://toggle")!!.requiresConfirmation)
    }

    @Test
    fun navigationLinksDoNotRequireConfirmation() {
        val logs = DeepLinkPolicy.parse("yuybox://logs")
        assertNotNull(logs)
        assertEquals(DeepLinkAction.Kind.NAVIGATE, logs!!.kind)
        assertFalse(logs.requiresConfirmation)
        assertFalse(DeepLinkPolicy.parse("yuybox://settings")!!.requiresConfirmation)
        assertFalse(DeepLinkPolicy.parse("yuybox://config")!!.requiresConfirmation)
        assertFalse(DeepLinkPolicy.parse("yuybox://screen?name=dns")!!.requiresConfirmation)
    }

    @Test
    fun importAndSubscriptionPayloadsAreDecoded() {
        val import = DeepLinkPolicy.parse("yuybox://import?url=https%3A%2F%2Fexample.com%2Fsub%3Fa%3D1&text=hello%20world")!!
        assertEquals("https://example.com/sub?a=1", import.url)
        assertEquals("hello world", import.text)
        val sub = DeepLinkPolicy.parse("yuybox://subscription?url=https%3A%2F%2Fexample.com%2Fsub")!!
        assertEquals("https://example.com/sub", sub.url)
        assertTrue(sub.hasPayload)
        // 缺少 payload 的 import/subscription 不允许执行
        val emptyImport = DeepLinkPolicy.parse("yuybox://import")!!
        assertFalse(emptyImport.hasPayload)
        assertFalse(DeepLinkPolicy.canExecute(emptyImport, locked = false, appLockEnabled = false, unlockedInSession = true, confirmed = true))
    }

    @Test
    fun appLockBlocksExecutionUntilUnlockedAndConfirmed() {
        val action = DeepLinkPolicy.parse("yuybox://toggle")!!
        // 未确认：即使解锁也不执行
        assertFalse(DeepLinkPolicy.canExecute(action, locked = false, appLockEnabled = false, unlockedInSession = true, confirmed = false))
        // 应用锁开启但未解锁：即使确认也不执行
        assertFalse(DeepLinkPolicy.canExecute(action, locked = true, appLockEnabled = true, unlockedInSession = false, confirmed = true))
        assertFalse(DeepLinkPolicy.canExecute(action, locked = false, appLockEnabled = true, unlockedInSession = false, confirmed = true))
        // 已解锁 + 已确认：允许
        assertTrue(DeepLinkPolicy.canExecute(action, locked = false, appLockEnabled = true, unlockedInSession = true, confirmed = true))
        // 无应用锁 + 已确认：允许
        assertTrue(DeepLinkPolicy.canExecute(action, locked = false, appLockEnabled = false, unlockedInSession = true, confirmed = true))
        // 无 payload 的 profile 不允许
        val badProfile = DeepLinkPolicy.parse("yuybox://profile")!!
        assertFalse(DeepLinkPolicy.canExecute(badProfile, locked = false, appLockEnabled = false, unlockedInSession = true, confirmed = true))
        // 设置尚未加载时不允许执行（避免默认设置绕过应用锁）
        assertFalse(
            DeepLinkPolicy.canExecute(
                action,
                locked = false,
                appLockEnabled = false,
                unlockedInSession = true,
                confirmed = true,
                settingsLoaded = false,
            ),
        )
    }

    @Test
    fun invalidOrForeignLinksReturnNull() {
        assertNull(DeepLinkPolicy.parse(null))
        assertNull(DeepLinkPolicy.parse(""))
        assertNull(DeepLinkPolicy.parse("https://example.com/toggle"))
        assertNull(DeepLinkPolicy.parse("not a uri"))
    }
}
