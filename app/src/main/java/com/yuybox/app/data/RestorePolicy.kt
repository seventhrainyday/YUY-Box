package com.yuybox.app.data

import com.yuybox.app.system.geoMirrorOrigin
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.Subscription

/**
 * 恢复备份时的规则顺序与安全字段策略（纯 Kotlin，便于单元测试）。
 *
 * 默认不导入备份中的安全字段，防止外来备份改掉本机的锁屏 PIN、
 * 把代理共享给局域网，或让后台更新向未经确认的第三方镜像发送请求。
 * 只有在恢复预览里显式勾选后才应用 incoming 的完整设置。
 */
object RestorePolicy {
    internal data class RulePlan(val rows: List<RouteRule>, val hasTies: Boolean, val duplicates: Int)

    /** Room breaks ties by ID. Persist the backup's actual match order in both the index and payload. */
    internal fun prepareRules(incoming: List<RouteRule>): RulePlan {
        val unique = incoming.distinctBy { it.id }
        val priorities = HashSet<Int>()
        val hasTies = unique.any { !priorities.add(it.sortOrder) }
        val rows = if (hasTies) {
            unique.sortedBy { it.sortOrder }.mapIndexed { index, rule -> rule.copy(sortOrder = index) }
        } else unique
        return RulePlan(rows, hasTies, incoming.size - unique.size)
    }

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
        if (importSensitive) {
            val origin = requireNotNull(geoMirrorOrigin(incoming.geoDataMirror)) { "备份中的 Geo 备用镜像地址无效" }
            return incoming.copy(geoDataMirror = origin).withGeoDataMode(incoming.geoDataMode)
        }
        return incoming.copy(
            // A restored direct route would bypass the user's VPN even with the local mirror retained.
            geoDataUpdateViaProxy = current.geoDataUpdateViaProxy,
            geoDataForceDirect = current.geoDataForceDirect,
            geoDataMirror = current.geoDataMirror,
            // The forced proxy channel depends on this local listener and its credentials.
            localMixedEnabled = current.localMixedEnabled,
            localMixedConsentVersion = current.localMixedConsentVersion,
            localMixedMigrationNotice = current.localMixedMigrationNotice,
            localSocksPort = current.localSocksPort,
            appLockEnabled = current.appLockEnabled,
            appLockPinHash = current.appLockPinHash,
            appLockPinSalt = current.appLockPinSalt,
            webDavUrl = current.webDavUrl,
            webDavPath = current.webDavPath,
            webDavUsername = current.webDavUsername,
            webDavPassword = current.webDavPassword,
            lanShareEnabled = current.lanShareEnabled,
            lanUsername = current.lanUsername,
            lanPassword = current.lanPassword,
        )
    }
}
