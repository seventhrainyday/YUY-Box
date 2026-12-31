package com.yuybox.app.ui.state

import com.yuybox.app.data.RestorePolicy
import com.yuybox.app.system.geoMirrorOrigin
import com.yuybox.core.backup.BackupCodec
import com.yuybox.core.backup.BackupPayload
import com.yuybox.core.backup.RestoreDiff
import com.yuybox.core.backup.maskSubscriptionUrl
import com.yuybox.core.model.GeoDataMode

data class RestorePreviewState(
    val diff: RestoreDiff,
    val incoming: BackupPayload,
    val sensitiveChanges: List<SensitiveFieldChange>,
    val importSensitive: Boolean = false,
    val hasTiedRules: Boolean = false,
) {
    // The user can still restore unrelated settings when a backup contains a malformed mirror.
    val invalidMirrorSelected: Boolean get() = importSensitive && geoMirrorOrigin(incoming.settings.geoDataMirror) == null
}

data class SensitiveFieldChange(
    val key: String,
    val label: String,
    val oldDisplay: String,
    val newDisplay: String,
)

/** Local and WebDAV restores must show the same fields and start with sensitive import off. */
internal fun restorePreview(current: BackupPayload, incoming: BackupPayload): RestorePreviewState {
    val old = current.settings
    val new = incoming.settings
    fun mask(value: String) = if (value.isBlank()) "（未设置）" else "••••••"
    fun urlDisplay(value: String) = if (value.isBlank()) "（未设置）" else maskSubscriptionUrl(value)
    fun routeDisplay(mode: GeoDataMode) = when (mode) {
        GeoDataMode.AUTO -> "自动"
        GeoDataMode.PROXY -> "强制代理"
        GeoDataMode.DIRECT -> "强制直连（绕过 VPN）"
    }
    // The approved origin contains only the scheme and domain. Never display unvalidated backup text.
    fun mirrorDisplay(value: String) = geoMirrorOrigin(value)?.ifEmpty { "（未设置）" } ?: "（地址无效）"
    val changes = listOf(
        SensitiveFieldChange("geoDataMode", "Geo 下载通道", routeDisplay(old.geoDataMode), routeDisplay(new.geoDataMode)),
        SensitiveFieldChange("geoDataMirror", "Geo 备用镜像", mirrorDisplay(old.geoDataMirror), mirrorDisplay(new.geoDataMirror)),
        SensitiveFieldChange("localMixedEnabled", "本地混合入站", old.localMixedEnabled.toString(), new.localMixedEnabled.toString()),
        SensitiveFieldChange("localSocksPort", "本地入站端口", old.localSocksPort.toString(), new.localSocksPort.toString()),
        SensitiveFieldChange("appLockEnabled", "应用锁", old.appLockEnabled.toString(), new.appLockEnabled.toString()),
        SensitiveFieldChange("appLockPin", "应用锁 PIN", mask(old.appLockPinHash), mask(new.appLockPinHash)),
        SensitiveFieldChange("webDavUrl", "WebDAV 地址", urlDisplay(old.webDavUrl), urlDisplay(new.webDavUrl)),
        SensitiveFieldChange("webDavPath", "WebDAV 路径", mask(old.webDavPath), mask(new.webDavPath)),
        SensitiveFieldChange("webDavUsername", "WebDAV 用户名", mask(old.webDavUsername), mask(new.webDavUsername)),
        SensitiveFieldChange("webDavPassword", "WebDAV 密码", mask(old.webDavPassword), mask(new.webDavPassword)),
        SensitiveFieldChange("lanShareEnabled", "局域网共享", old.lanShareEnabled.toString(), new.lanShareEnabled.toString()),
        SensitiveFieldChange("lanUsername", "局域网用户名", mask(old.lanUsername), mask(new.lanUsername)),
        SensitiveFieldChange("lanPassword", "局域网密码", mask(old.lanPassword), mask(new.lanPassword)),
    )
    val plan = RestorePolicy.prepareRules(incoming.rules)
    val diff = BackupCodec.preview(current, incoming.copy(rules = plan.rows))
    return RestorePreviewState(diff, incoming, changes, hasTiedRules = plan.hasTies)
}
