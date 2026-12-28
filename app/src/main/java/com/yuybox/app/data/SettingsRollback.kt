package com.yuybox.app.data

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.RouteMode

/**
 * 24/25：设置条件回滚。
 * 并发场景（用户快速连改、通知栏切模式、健康检查自动切换选中节点）下，失败回滚只能把
 * 「本次写入且仍是本次写入的值」的字段改回去，绝不能把别的写入者刚改好的值整体覆盖掉。
 */
object SettingsRollback {
    fun routeMode(current: AppSettings, written: RouteMode, previous: RouteMode): AppSettings =
        if (current.routeMode == written) current.copy(routeMode = previous) else current

    fun bypassCn(current: AppSettings, written: Boolean, previous: Boolean): AppSettings =
        if (current.bypassCn == written) current.copy(bypassCn = previous) else current

    /** 通知栏切模式回滚：routeMode 与 bypassCn 各自按「仍等于写入值」条件回滚。 */
    fun notificationMode(
        current: AppSettings,
        writtenRouteMode: RouteMode,
        previousRouteMode: RouteMode,
        writtenBypassCn: Boolean,
        previousBypassCn: Boolean,
    ): AppSettings = bypassCn(
        routeMode(current, writtenRouteMode, previousRouteMode),
        writtenBypassCn,
        previousBypassCn,
    )

    fun selectedProfileId(current: AppSettings, written: String?, previous: String?): AppSettings =
        if (current.selectedProfileId == written) current.copy(selectedProfileId = previous) else current

    /** 仅当当前值仍是本次尝试写入的新值时回滚整个被写入字段集合（按字段判断，不整对象覆盖）。 */
    fun writtenFields(current: AppSettings, written: AppSettings, previous: AppSettings): AppSettings = current.copy(
        routeMode = if (current.routeMode == written.routeMode) previous.routeMode else current.routeMode,
        bypassCn = if (current.bypassCn == written.bypassCn) previous.bypassCn else current.bypassCn,
        selectedProfileId = if (current.selectedProfileId == written.selectedProfileId) {
            previous.selectedProfileId
        } else {
            current.selectedProfileId
        },
    )

    /**
     * 25：reload/切内核失败时按快照回滚「本次尝试改了的内核/TUN 设置字段」：
     * 只有当前值仍等于本次尝试写入的值时才改回 previous（用户并发改过的字段保持最新）。
     */
    fun kernelFields(current: AppSettings, attempted: AppSettings, previous: AppSettings): AppSettings = current.copy(
        serviceMode = if (current.serviceMode == attempted.serviceMode) previous.serviceMode else current.serviceMode,
        defaultEngine = if (current.defaultEngine == attempted.defaultEngine) previous.defaultEngine else current.defaultEngine,
        routeMode = if (current.routeMode == attempted.routeMode) previous.routeMode else current.routeMode,
        bypassLan = if (current.bypassLan == attempted.bypassLan) previous.bypassLan else current.bypassLan,
        bypassCn = if (current.bypassCn == attempted.bypassCn) previous.bypassCn else current.bypassCn,
        selectedProfileId = if (current.selectedProfileId == attempted.selectedProfileId) {
            previous.selectedProfileId
        } else {
            current.selectedProfileId
        },
        tunStack = if (current.tunStack == attempted.tunStack) previous.tunStack else current.tunStack,
        tunMtu = if (current.tunMtu == attempted.tunMtu) previous.tunMtu else current.tunMtu,
        ipv6Mode = if (current.ipv6Mode == attempted.ipv6Mode) previous.ipv6Mode else current.ipv6Mode,
        sniffEnabled = if (current.sniffEnabled == attempted.sniffEnabled) previous.sniffEnabled else current.sniffEnabled,
        localMixedEnabled = if (current.localMixedEnabled == attempted.localMixedEnabled) {
            previous.localMixedEnabled
        } else {
            current.localMixedEnabled
        },
        localSocksPort = if (current.localSocksPort == attempted.localSocksPort) {
            previous.localSocksPort
        } else {
            current.localSocksPort
        },
        lanShareEnabled = if (current.lanShareEnabled == attempted.lanShareEnabled) {
            previous.lanShareEnabled
        } else {
            current.lanShareEnabled
        },
        lanUsername = if (current.lanUsername == attempted.lanUsername) previous.lanUsername else current.lanUsername,
        lanPassword = if (current.lanPassword == attempted.lanPassword) previous.lanPassword else current.lanPassword,
        perAppVpnEnabled = if (current.perAppVpnEnabled == attempted.perAppVpnEnabled) {
            previous.perAppVpnEnabled
        } else {
            current.perAppVpnEnabled
        },
        perAppVpnMode = if (current.perAppVpnMode == attempted.perAppVpnMode) {
            previous.perAppVpnMode
        } else {
            current.perAppVpnMode
        },
        perAppVpnPackages = if (current.perAppVpnPackages == attempted.perAppVpnPackages) {
            previous.perAppVpnPackages
        } else {
            current.perAppVpnPackages
        },
        allowBypass = if (current.allowBypass == attempted.allowBypass) previous.allowBypass else current.allowBypass,
        dns = if (current.dns == attempted.dns) previous.dns else current.dns,
    )
}
