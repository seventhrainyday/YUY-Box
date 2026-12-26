package com.yuybox.app.data

import java.net.URLDecoder

/**
 * 深链接解析与安全策略（纯 Kotlin，便于 JVM 单测）。
 *
 * 规则（审计残留修复第 1 项）：
 * - `yuybox://toggle|on|off|import|subscription|profile` 属于有副作用的操作，
 *   **必须**由用户在应用内确认；未确认不执行。
 * - 应用锁开启时，未解锁（`unlockedInSession=false`）一律不执行。
 * - 网页 BROWSABLE 入口（外部 Intent）同样只能触发确认流程，不能直接启停 VPN 或导入订阅。
 * - 纯页面跳转（logs/settings/profiles/routing/dns/backup/about/config/screen）无副作用，不需要确认。
 */
data class DeepLinkAction(
    val kind: Kind,
    val url: String? = null,
    val text: String? = null,
    val profileId: String? = null,
    val screen: String? = null,
) {
    enum class Kind {
        TOGGLE, ON, OFF, IMPORT, SUBSCRIPTION, PROFILE,
        NAVIGATE, CONFIG, UNKNOWN,
    }

    /** 有副作用、必须确认的操作。 */
    val requiresConfirmation: Boolean
        get() = kind in setOf(Kind.TOGGLE, Kind.ON, Kind.OFF, Kind.IMPORT, Kind.SUBSCRIPTION, Kind.PROFILE)

    val hasPayload: Boolean
        get() = when (kind) {
            Kind.IMPORT -> !url.isNullOrBlank() || !text.isNullOrBlank()
            Kind.SUBSCRIPTION -> !url.isNullOrBlank()
            Kind.PROFILE -> !profileId.isNullOrBlank()
            else -> true
        }
}

object DeepLinkPolicy {
    private val schemes = setOf("yuybox", "yuy-box")

    fun parse(uriString: String?): DeepLinkAction? {
        val raw = uriString?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme !in schemes) return null
        val host = uri.host?.lowercase().orEmpty()
        val query = parseQuery(uri.rawQuery)
        return when (host) {
            "toggle" -> DeepLinkAction(DeepLinkAction.Kind.TOGGLE)
            "on", "connect", "start" -> DeepLinkAction(DeepLinkAction.Kind.ON)
            "off", "disconnect", "stop" -> DeepLinkAction(DeepLinkAction.Kind.OFF)
            "import", "add" -> DeepLinkAction(
                DeepLinkAction.Kind.IMPORT,
                url = query["url"],
                text = query["text"],
            )
            "subscription", "subscribe" -> DeepLinkAction(
                DeepLinkAction.Kind.SUBSCRIPTION,
                url = query["url"],
            )
            "profile" -> DeepLinkAction(
                DeepLinkAction.Kind.PROFILE,
                profileId = query["id"],
            )
            "logs" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "logs")
            "settings" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "settings")
            "profiles" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "profiles")
            "routing" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "routing")
            "dns" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "dns")
            "backup" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "backup")
            "about" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "about")
            "config" -> DeepLinkAction(DeepLinkAction.Kind.CONFIG)
            "screen" -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = query["name"])
            else -> DeepLinkAction(DeepLinkAction.Kind.NAVIGATE, screen = "profiles")
        }
    }

    /**
     * 当前是否允许执行深链接动作：应用锁开启时必须已解锁，且必须已确认。
     * [confirmed] 只能由用户点击确认按钮后传 true。
     */
    fun canExecute(
        action: DeepLinkAction?,
        locked: Boolean,
        appLockEnabled: Boolean,
        unlockedInSession: Boolean,
        confirmed: Boolean,
        settingsLoaded: Boolean = true,
    ): Boolean {
        if (action == null) return false
        if (!settingsLoaded) return false
        if (locked) return false
        if (appLockEnabled && !unlockedInSession) return false
        if (action.requiresConfirmation && !confirmed) return false
        return action.hasPayload
    }

    /** 解析 query（百分号解码，处理 `+`）。 */
    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val idx = part.indexOf('=')
            val key = if (idx >= 0) part.substring(0, idx) else part
            val value = if (idx >= 0) part.substring(idx + 1) else ""
            val decodedKey = runCatching { URLDecoder.decode(key, "UTF-8") }.getOrDefault(key)
            val decodedValue = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            result.putIfAbsent(decodedKey, decodedValue)
        }
        return result
    }
}
