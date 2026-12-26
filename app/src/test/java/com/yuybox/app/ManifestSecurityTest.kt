package com.yuybox.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 清单安全回归（对应 2026-12 全仓审计第 1 项）：
 * 第三方 App 不得通过广播/小部件入口启停 VPN。
 */
class ManifestSecurityTest {
    private val manifest: String by lazy {
        val candidates = listOf(
            File("src/main/AndroidManifest.xml"),
            File("app/src/main/AndroidManifest.xml"),
        )
        candidates.firstOrNull { it.isFile }?.readText()
            ?: error("AndroidManifest.xml not found from ${File(".").absolutePath}")
    }

    private fun receiverBlock(simpleName: String): String {
        val regex = Regex(
            """<receiver\b[^>]*android:name="[^"]*\.$simpleName"[^>]*>""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        )
        return regex.find(manifest)?.value ?: error("receiver $simpleName not declared in manifest")
    }

    @Test
    fun widgetAndBootReceiversAreNotExported() {
        assertTrue(receiverBlock("YuyWidgetProvider").contains("android:exported=\"false\""))
        assertTrue(receiverBlock("BootReceiver").contains("android:exported=\"false\""))
    }

    @Test
    fun toggleIsHandledByDedicatedNonExportedReceiver() {
        val block = receiverBlock("WidgetToggleReceiver")
        assertTrue(block.contains("android:exported=\"false\""))
    }

    @Test
    fun widgetProviderNoLongerDeclaresToggleAction() {
        assertFalse(manifest.contains("com.yuybox.app.action.WIDGET_TOGGLE\""))
    }
}
