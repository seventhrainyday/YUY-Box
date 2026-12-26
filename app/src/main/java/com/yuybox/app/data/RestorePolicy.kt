package com.yuybox.app.data

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Subscription

/**
 * 恢复备份时的安全字段策略（纯 Kotlin，便于单元测试）。
 *
 * 默认不导入备份中的安全字段（应用锁、WebDAV 凭据、局域网共享凭据），
 * 防止一个旧/外来备份悄悄改掉本机的锁屏 PIN 或把代理共享给局域网。
 * 只有在恢复预览里显式勾选后才应用 incoming 的完整设置。
 */
object RestorePolicy {
    /**
     * 订阅 URL 同样属于安全字段：默认不导入备份中的 URL。
     * 仅保留本机已有订阅（按 id 匹配，URL 始终取本机），备份中未知 id 的订阅不导入。
     * 显式选择导入安全字段后才使用 incoming 的完整订阅列表。
     */
    fun mergeSubscriptions(current: List<Subscription>, incoming: List<Subscription>, importSensitive: Boolean): List<Subscription> {
        if (importSensitive) return incoming
        val currentById = current.associateBy { it.id }
        return incoming.mapNotNull { inc ->
            val existing = currentById[inc.id] ?: return@mapNotNull null
            inc.copy(url = existing.url)
        }
    }

    fun mergeSettings(current: AppSettings, incoming: AppSettings, importSensitive: Boolean): AppSettings {
        if (importSensitive) return incoming
        return incoming.copy(
            appLockEnabled = current.appLockEnabled,
            appLockPinHash = current.appLockPinHash,
            appLockPinSalt = current.appLockPinSalt,
            webDavUrl = current.webDavUrl,
            webDavUsername = current.webDavUsername,
            webDavPassword = current.webDavPassword,
            lanShareEnabled = current.lanShareEnabled,
            lanUsername = current.lanUsername,
            lanPassword = current.lanPassword,
        )
    }
}
