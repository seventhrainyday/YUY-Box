package com.yuybox.app.ui.screens

import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RoutingPresentationTest {
    @Test
    fun filtersPreservePriorityAndNeverDropNonstandardOutbounds() {
        val rules = listOf(
            RouteRule("direct", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.DIRECT),
            RouteRule("profile", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.profile("node")),
            RouteRule("block", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.BLOCK),
            RouteRule("proxy", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.PROXY),
            RouteRule("group", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.group("group")),
            RouteRule("dns", RuleType.DOMAIN, "example.test", outbound = OutboundRefs.DNS),
        )
        assertEquals(listOf("profile", "proxy", "group"), filterRoutingRules(rules, "proxy").map { it.id })
        assertEquals(listOf("direct"), filterRoutingRules(rules, "direct").map { it.id })
        assertEquals(listOf("block", "dns"), filterRoutingRules(rules, "other").map { it.id })
        assertEquals(rules, filterRoutingRules(rules, "all"))
        assertEquals(rules, filterRoutingRules(rules, "unknown"))
        assertEquals(6, rules.size)
    }

    @Test
    fun reorderRequiresAnUnfilteredListWithNeighbours() {
        assertTrue(canReorderRules("all", 2))
        assertFalse(canReorderRules("all", 1))
        for (filter in listOf("proxy", "direct", "other", "disabled", "unknown")) {
            assertFalse(canReorderRules(filter, 3))
        }
    }

    @Test
    fun disabledFilterExcludesUnreadablePlaceholdersAndCanBeClearedAfterNoMatches() {
        val enabled = RouteRule("enabled", RuleType.DOMAIN, "example.test")
        val disabled = enabled.copy(id = "disabled", enabled = false)
        val unreadable = disabled.copy(id = "unreadable", unreadable = true)
        val rules = listOf(enabled, unreadable, disabled)
        assertEquals(listOf(disabled), filterRoutingRules(rules, "disabled"))
        assertTrue(filterRoutingRules(rules, "direct").isEmpty())
        assertEquals(rules, filterRoutingRules(rules, "all"))
    }

    @Test
    fun preflightValidatesOnIoAndCannotSaveACancelledCheck() {
        val path = "src/main/java/com/yuybox/app/ui/screens/RoutingScreen.kt"
        val source = listOf(File(path), File("app/$path"), File("YUY-Box/app/$path")).first { it.isFile }.readText()
        val check = source.substringAfter("checking?.let { candidate ->").substringBefore("preflight?.let { result ->")
        assertTrue(check.contains("withContext(Dispatchers.IO) { onPreflight(candidate) }"))
        assertTrue(check.contains("onDismissRequest = { checking = null }"))
        val guard = check.indexOf("if (checking !== candidate) return@LaunchedEffect")
        assertTrue(guard >= 0 && check.indexOf("onSave(candidate)") > guard)
        assertTrue(check.contains("current.locked || current.settingsUnreadable || result == null -> error"))
    }

    @Test
    fun ipv6RowNavigatesToTheSingleEditorAndDragHandleIsOutsideEditRegion() {
        val path = "src/main/java/com/yuybox/app/ui/screens/RoutingScreen.kt"
        val source = listOf(File(path), File("app/$path"), File("YUY-Box/app/$path")).first { it.isFile }.readText()
        val globals = source.substringAfter("global-settings-title").substringBefore("分应用代理")
        assertTrue(globals.contains("viewModel.selectScreen(AppScreen.SETTINGS, openTunSettings = true)"))
        assertFalse(source.contains("copy(ipv6Mode"))
        assertFalse(source.contains("ipv6Mode.name"))
        val card = source.substringAfter("private fun RuleCard(").substringBefore("private fun RuleEditorDialog(")
        assertFalse(card.substringAfter("YuyCard(").substringBefore("contentPadding").contains("onClick"))
        assertTrue(card.contains("Modifier.clickable(onClick = onEdit)"))
        assertTrue(card.substringAfter("Switch(checked = rule.enabled").contains("modifier = dragModifier"))
    }
}
