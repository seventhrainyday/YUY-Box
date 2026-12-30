package com.yuybox.app.ui.screens

import com.yuybox.app.ui.state.AppScreen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsDirectoryTest {
    @Test fun everyEntryHasExactlyOneHomeAndLocalisedLabels() {
        assertEquals(listOf("连接与节点", "路由与规则", "外观与主题", "数据与更新", "日志与诊断", "备份与恢复", "关于"),
            SettingsGroup.entries.map { it.zh })
        assertTrue(SettingsGroup.entries.all { it.en.isNotBlank() && it.links.isNotEmpty() })
        val links = SettingsGroup.entries.flatMap { it.links }
        assertEquals(SettingsEntry.entries.toSet(), links.toSet())
        assertEquals(links.size, links.distinct().size)
        assertTrue(links.all { it.zh.isNotBlank() && it.en.isNotBlank() })
    }

    @Test fun quickActionsAreAlsoInTheirGroupsAndDataHasBothSubscriptionEntries() {
        assertEquals(listOf(SettingsEntry.APPEARANCE, SettingsEntry.LOGS, SettingsEntry.UPDATE), settingsShortcuts)
        assertTrue(SettingsEntry.APPEARANCE in SettingsGroup.LOOK.links)
        assertTrue(SettingsEntry.LOGS in SettingsGroup.DIAGNOSTICS.links)
        assertEquals(listOf(SettingsEntry.GEO, SettingsEntry.SUBSCRIPTIONS, SettingsEntry.SUBSCRIPTION_UPDATES,
            SettingsEntry.UPDATE), SettingsGroup.DATA.links)
    }

    @Test fun everyDestinationOutsideTheTwoRootTabsKeepsItsLink() {
        val screens = SettingsEntry.entries.mapNotNull { it.screen }
        assertEquals(AppScreen.entries.toSet() - setOf(AppScreen.DASHBOARD, AppScreen.SETTINGS), screens.toSet())
        assertEquals(AppScreen.LOGS, SettingsEntry.LOGS.screen)
        assertEquals(AppScreen.ROUTING, SettingsEntry.ROUTING.screen)
        assertEquals(AppScreen.BACKUP, SettingsEntry.BACKUP.screen)
        assertEquals(screens.size, screens.distinct().size)
    }

    @Test fun backTargetsAreSpecificToTheSelectedEntryIncludingTheAppearanceToolbar() {
        for (entry in SettingsEntry.entries + null) {
            val expected = when (entry) {
                SettingsEntry.APPEARANCE -> setOf(AppScreen.LOGS, AppScreen.ABOUT)
                else -> setOfNotNull(entry?.screen)
            }
            assertEquals(entry?.name, expected, AppScreen.entries.filter { entry.linksTo(it) }.toSet())
        }
    }
}
