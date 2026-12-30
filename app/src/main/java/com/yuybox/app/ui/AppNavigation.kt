package com.yuybox.app.ui

import com.yuybox.app.ui.state.AppScreen

/** A detail screen keeps its parent highlighted. Tapping the tab always opens its root. */
internal val AppScreen.navigationTab: AppScreen
    get() = when (this) {
        AppScreen.DASHBOARD -> AppScreen.DASHBOARD
        AppScreen.PROFILES, AppScreen.CHAIN, AppScreen.SUBSCRIPTIONS -> AppScreen.PROFILES
        AppScreen.ROUTING, AppScreen.DNS -> AppScreen.ROUTING
        AppScreen.SETTINGS, AppScreen.CONNECTIONS, AppScreen.LOGS,
        AppScreen.BACKUP, AppScreen.ABOUT, AppScreen.CONFIG_PREVIEW -> AppScreen.SETTINGS
    }
