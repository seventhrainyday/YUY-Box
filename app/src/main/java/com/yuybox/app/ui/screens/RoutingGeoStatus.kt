package com.yuybox.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.FrostedGlass
import com.yuybox.app.ui.theme.AppLanguage
import com.yuybox.app.ui.theme.LocalAppLanguage
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.RuleSets
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.LogRedactor

internal enum class GeoPhase { READING, UPDATING, NOT_INSTALLED, INVALID, INCOMPLETE, READY, FAILED }

// A draft has not replaced the saved rules yet. Show the same GFW dependency as updateGeoData.
internal fun geoRefreshTags(ui: UiState, draftTags: Set<String>): Set<String> =
    if (RuleSets.requiresGfw(ui.settings, ui.rules)) draftTags + "geosite-gfw" else draftTags

internal fun geoPhase(ui: UiState, assets: RoutingAssets?, requiredTags: Set<String>): GeoPhase = when {
    ui.geodataBusy -> GeoPhase.UPDATING
    assets == null -> GeoPhase.READING
    ui.geodataUpdateError != null -> GeoPhase.FAILED
    assets.geoTags.isEmpty() -> if ((assets.geoStatus ?: ui.geodataStatus).state == GeoDataState.MISSING) {
        GeoPhase.NOT_INSTALLED
    } else GeoPhase.INVALID
    !assets.geoTags.containsAll(requiredTags) -> GeoPhase.INCOMPLETE
    else -> GeoPhase.READY
}

@Composable
internal fun RoutingGeoStatus(
    ui: UiState,
    assets: RoutingAssets?,
    draftTags: Set<String>,
    onUpdate: () -> Unit,
    onSelectMode: (GeoDataMode) -> Unit,
    onSaveMirror: (String) -> Unit,
) {
    val requiredTags = remember(ui.settings, ui.rules, draftTags) { geoRefreshTags(ui, draftTags) }
    val includeGfw = "geosite-gfw" in requiredTags
    val phase = geoPhase(ui, assets, requiredTags)
    val pending = phase == GeoPhase.READING || phase == GeoPhase.UPDATING
    val busy = ui.ruleDataBusy
    val retry = phase == GeoPhase.FAILED || phase == GeoPhase.INVALID
    val status = assets?.geoStatus ?: ui.geodataStatus
    val missing = requiredTags - assets?.geoTags.orEmpty()
    val message = when (phase) {
        GeoPhase.READING -> if (ui.ruleSetsBusy) tr("正在更新 sing-box 规则集…", "Updating sing-box rule sets…")
            else tr("正在校验本地数据…", "Checking local data…")
        GeoPhase.UPDATING -> tr("正在下载并校验…", "Downloading and verifying…")
        GeoPhase.NOT_INSTALLED -> tr("尚未下载分流数据", "Routing data not downloaded")
        GeoPhase.INVALID -> tr("数据校验失败，请重新下载", "Verification failed. Download again.")
        GeoPhase.INCOMPLETE -> tr("缺少 ${missing.size} 个规则集", "Missing ${missing.size} rule sets")
        GeoPhase.READY -> if (status.updatedAtMs == null && status.dataDate == null) tr("数据已就绪", "Data ready") else null
        GeoPhase.FAILED -> geoFailureText(ui.geodataFailure, LocalAppLanguage.current == AppLanguage.EN)
    }
    val detail = when (phase) {
        GeoPhase.FAILED -> ui.geodataUpdateError
        GeoPhase.INVALID -> status.detail
        GeoPhase.INCOMPLETE -> missing.joinToString()
        else -> null
    }?.takeIf { it.isNotBlank() }
    val hint = when {
        pending -> null
        ui.ruleBatchSaving -> tr("正在保存分流规则，请稍后再更新。", "Saving routing rules. Please wait before updating.")
        ui.ruleSetsBusy -> tr("正在更新 sing-box 规则集，请稍后再更新 Geo 数据。", "Wait for the sing-box rule set update to finish before updating Geo data.")
        includeGfw && "geosite-gfw" !in draftTags -> tr("当前路由或 DNS 仍使用 GFW，更新时会保留。", "Saved routing or DNS rules still use GFW. Updates will include it.")
        includeGfw && "geosite-gfw" in missing -> tr("更新时将从 MetaCubeX 补充 GFW", "Update to add GFW from MetaCubeX")
        retry && assets?.geoTags?.isEmpty() == true -> tr("暂无可用数据", "No usable data")
        else -> null
    }
    val colors = MaterialTheme.colorScheme
    var showOptions by rememberSaveable { mutableStateOf(false) }
    var expanded by remember(detail, ui.geodataRevision) { mutableStateOf(false) }
    FrostedGlass(Modifier.fillMaxWidth().testTag("routing-geo-status"), shape = MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(36.dp).background(if (retry) colors.errorContainer else colors.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(if (retry) YuyIcons.Warning else YuyIcons.Globe, null, Modifier.size(21.dp),
                        tint = if (retry) colors.onErrorContainer else colors.onPrimaryContainer)
                }
                Column(Modifier.weight(1f)) {
                    Text(if (includeGfw) "GeoIP / GeoSite + GFW" else "GeoIP / GeoSite", style = MaterialTheme.typography.titleSmall)
                    if (message != null) Text(message, style = MaterialTheme.typography.bodySmall,
                        color = if (retry) colors.error else colors.onSurfaceVariant)
                    if (phase == GeoPhase.READY) GeoDataHistory(status)
                }
                if (pending) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                } else {
                    FilledTonalButton(onClick = onUpdate, enabled = !busy, modifier = Modifier.testTag("routing-geo-update"),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
                        Icon(YuyIcons.Refresh, null, Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(when {
                            retry -> tr("重试", "Retry")
                            phase == GeoPhase.NOT_INSTALLED -> tr("下载", "Download")
                            else -> tr("更新", "Update")
                        })
                    }
                }
            }
            if (!pending && phase != GeoPhase.READY) GeoDataHistory(status)
            if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showOptions = !showOptions }, modifier = Modifier.testTag("routing-geo-options"),
                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)) {
                    Icon(YuyIcons.Tune, null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    val mode = geoModeName(ui.settings.geoDataMode)
                    Text(if (showOptions) tr("收起通道", "Hide options") else tr("更新通道 · $mode", "Route · $mode"))
                }
                Spacer(Modifier.weight(1f))
                if (detail != null) {
                    TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("routing-geo-details")) {
                        Text(if (expanded) tr("收起", "Hide") else tr("详情", "Details"))
                    }
                }
            }
            if (showOptions) {
                GeoDataModePicker(ui.settings.geoDataMode, busy, onSelectMode)
                GeoDataMirrorEditor(ui.settings.geoDataMirror, busy, onSaveMirror)
            }
            if (expanded && detail != null) {
                Text(remember(detail) { LogRedactor.redact(detail) }, Modifier.testTag("routing-geo-detail-text"),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
    }
}
