package com.yuybox.app.data

import com.yuybox.core.model.AppSettings

/**
 * 恢复备份时的安全字段策略（纯 Kotlin，便于单元测试）。
 *
 * 默认不导入备份中的安全字段（应用锁、WebDAV 凭据、局域网共享凭据），
 * 防止一个旧/外来备份悄悄改掉本机的锁屏 PIN 或把代理共享给局域网。
 * 只有在恢复预览里显式勾选后才应用 incoming 的完整设置。
 */
object RestorePolicy {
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
