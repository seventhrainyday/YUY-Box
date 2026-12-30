package com.yuybox.app.ui

import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.icons.YuyIcons
import org.junit.Assert.assertEquals
import org.junit.Test

class AppNavigationTest {
    @Test fun thumbnailsAndNavigationShareFourOrderedDestinations() {
        assertEquals(listOf(AppScreen.DASHBOARD, AppScreen.PROFILES, AppScreen.ROUTING, AppScreen.SETTINGS),
            navigationTabs.map { it.screen })
        assertEquals(listOf(YuyIcons.Home, YuyIcons.Globe, YuyIcons.Tune, YuyIcons.Person), navigationTabs.map { it.icon })
    }

    @Test fun eachScreenSelectsOneOfFourRootTabs() {
        val sections = mapOf(
            AppScreen.DASHBOARD to setOf(AppScreen.DASHBOARD),
            AppScreen.PROFILES to setOf(AppScreen.PROFILES, AppScreen.SUBSCRIPTIONS, AppScreen.CHAIN),
            AppScreen.ROUTING to setOf(AppScreen.ROUTING, AppScreen.DNS),
            AppScreen.SETTINGS to setOf(AppScreen.SETTINGS, AppScreen.LOGS, AppScreen.CONNECTIONS,
                AppScreen.BACKUP, AppScreen.ABOUT, AppScreen.CONFIG_PREVIEW),
        )
        assertEquals(sections, AppScreen.entries.groupBy { it.navigationTab }.mapValues { it.value.toSet() })
        sections.keys.forEach { tab -> assertEquals(tab, tab.navigationTab) }
    }
}
