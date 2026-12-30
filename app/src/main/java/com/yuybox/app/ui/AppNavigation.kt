package com.yuybox.app.ui

import androidx.compose.ui.graphics.vector.ImageVector
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.AppScreen

/** The real capsule and every theme thumbnail use the same ordered destinations. */
internal data class NavigationTab(val screen: AppScreen, val zh: String, val en: String, val icon: ImageVector)

internal val navigationTabs = listOf(
    NavigationTab(AppScreen.DASHBOARD, "首页", "Home", YuyIcons.Home),
    NavigationTab(AppScreen.PROFILES, "节点", "Nodes", YuyIcons.Globe),
    NavigationTab(AppScreen.ROUTING, "规则", "Rules", YuyIcons.Tune),
    NavigationTab(AppScreen.SETTINGS, "我的", "Mine", YuyIcons.Person),
)

/** A detail screen keeps its parent highlighted. Tapping the tab always opens its root. */
internal val AppScreen.navigationTab: AppScreen
    get() = when (this) {
        AppScreen.DASHBOARD -> AppScreen.DASHBOARD
        AppScreen.PROFILES, AppScreen.CHAIN, AppScreen.SUBSCRIPTIONS -> AppScreen.PROFILES
        AppScreen.ROUTING, AppScreen.DNS -> AppScreen.ROUTING
        AppScreen.SETTINGS, AppScreen.CONNECTIONS, AppScreen.LOGS,
        AppScreen.BACKUP, AppScreen.ABOUT, AppScreen.CONFIG_PREVIEW -> AppScreen.SETTINGS
    }
