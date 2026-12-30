package com.yuybox.app.ui.screens

import com.yuybox.app.ui.state.AppScreen

/** A screen link leaves the directory. All other entries open one local settings editor. */
internal enum class SettingsEntry(val zh: String, val en: String, val screen: AppScreen? = null) {
    SERVICE("服务模式与内核", "Service & kernel"),
    TUN("TUN 与入站", "TUN & inbounds"),
    SPEED("测速与健康检查", "Speed & health checks"),
    NODES("节点管理", "Manage nodes", AppScreen.PROFILES),
    CHAIN("链式构建", "Chain builder", AppScreen.CHAIN),
    ROUTING("分流规则与分应用", "Rules & apps", AppScreen.ROUTING),
    DNS("DNS 设置", "DNS settings", AppScreen.DNS),
    APPEARANCE("外观", "Appearance"),
    LANGUAGE("界面语言", "Language"),
    GEO("Geo 数据与规则集", "Geo data & rule sets"),
    SUBSCRIPTIONS("订阅管理", "Manage subscriptions", AppScreen.SUBSCRIPTIONS),
    SUBSCRIPTION_UPDATES("订阅更新与通知", "Refresh & notifications"),
    UPDATE("检查更新", "Check for updates"),
    LOGS("日志", "Logs", AppScreen.LOGS),
    LOG_LEVEL("日志级别", "Log level"),
    CONNECTIONS("活动连接", "Active connections", AppScreen.CONNECTIONS),
    PREVIEW("配置预览", "Config preview", AppScreen.CONFIG_PREVIEW),
    BACKUP("备份、恢复与同步", "Backup, restore & sync", AppScreen.BACKUP),
    PRIVACY("安全与隐私", "Security & privacy"),
    ABOUT("关于 YUY-Box", "About YUY-Box", AppScreen.ABOUT),
}

internal val settingsShortcuts = listOf(SettingsEntry.APPEARANCE, SettingsEntry.LOGS, SettingsEntry.UPDATE)

// Appearance also opens Logs and About from its own toolbar. Keep that editor as the
// immediate parent, without carrying a stale return target into unrelated destinations.
internal fun SettingsEntry?.linksTo(screen: AppScreen): Boolean =
    this?.screen == screen || (this == SettingsEntry.APPEARANCE && (screen == AppScreen.LOGS || screen == AppScreen.ABOUT))

internal enum class SettingsGroup(val zh: String, val en: String, val links: List<SettingsEntry>) {
    CONNECTION("连接与节点", "Connection & nodes", listOf(
        SettingsEntry.SERVICE, SettingsEntry.TUN, SettingsEntry.SPEED, SettingsEntry.NODES, SettingsEntry.CHAIN,
    )),
    ROUTES("路由与规则", "Routing & rules", listOf(SettingsEntry.ROUTING, SettingsEntry.DNS)),
    LOOK("外观与主题", "Appearance & themes", listOf(SettingsEntry.APPEARANCE, SettingsEntry.LANGUAGE)),
    DATA("数据与更新", "Data & updates", listOf(
        SettingsEntry.GEO, SettingsEntry.SUBSCRIPTIONS, SettingsEntry.SUBSCRIPTION_UPDATES, SettingsEntry.UPDATE,
    )),
    DIAGNOSTICS("日志与诊断", "Logs & diagnostics", listOf(
        SettingsEntry.LOGS, SettingsEntry.LOG_LEVEL, SettingsEntry.CONNECTIONS, SettingsEntry.PREVIEW,
    )),
    BACKUP("备份与恢复", "Backup & restore", listOf(SettingsEntry.BACKUP, SettingsEntry.PRIVACY)),
    ABOUT("关于", "About", listOf(SettingsEntry.ABOUT)),
}
