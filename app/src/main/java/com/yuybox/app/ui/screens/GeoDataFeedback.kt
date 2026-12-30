package com.yuybox.app.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.yuybox.app.system.GeoDataFailure
import com.yuybox.app.system.GeoDataIssue
import com.yuybox.app.system.GeoDataPath
import com.yuybox.app.system.GeoDataStatus
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppLanguage
import com.yuybox.app.ui.theme.LocalAppLanguage
import com.yuybox.app.ui.theme.formatDateTime
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.LogRedactor

internal fun geoFailureText(failure: GeoDataFailure?, english: Boolean): String {
    fun text(zh: String, en: String) = if (english) en else zh
    fun network(code: Int?) = if (code == null) text("无法下载", "download failed") else "HTTP $code"
    val generic = text("更新失败，请检查详情后重试", "Update failed. Check details and retry.")
    if (failure == null) return generic
    val cause = when (failure.issue) {
        GeoDataIssue.NETWORK -> network(failure.httpCode)
        GeoDataIssue.DISCONNECTED -> text("请先连接 YUY-Box", "connect YUY-Box first")
        GeoDataIssue.INBOUND -> text("请检查本地 SOCKS/HTTP 入站", "check the local SOCKS/HTTP inbound")
        GeoDataIssue.DIRECT_MODE -> text("请切换到规则或全局模式", "switch to Rule or Global mode")
        GeoDataIssue.SESSION_CHANGED -> text("连接已变化，请重试", "connection changed, retry")
        GeoDataIssue.OTHER -> generic
    }
    val system = text("系统网络", "System network")
    val proxy = text("代理", "Proxy")
    return when (failure.path) {
        GeoDataPath.SYSTEM -> "$system · $cause"
        GeoDataPath.DIRECT -> text("强制直连 · $cause", "Direct · $cause")
        GeoDataPath.PROXY -> "$proxy · $cause"
        GeoDataPath.SYSTEM_THEN_PROXY -> "$system · ${network(failure.previousHttpCode)}\n$proxy · $cause"
    }
}

@Composable
internal fun GeoDataHistory(status: GeoDataStatus) {
    val check = status.lastSuccess
    val time = (check?.timeMs ?: status.updatedAtMs)?.takeIf { it > 0 }?.let(::formatDateTime)
    val route = when (check?.path) {
        null -> null
        GeoDataPath.SYSTEM -> tr("系统网络", "System network")
        GeoDataPath.DIRECT -> tr("强制直连", "Direct")
        GeoDataPath.PROXY -> tr("YUY-Box 代理", "YUY-Box proxy")
        GeoDataPath.SYSTEM_THEN_PROXY -> tr("系统网络失败 → 代理成功", "System failed → proxy succeeded")
    }
    val via = if (check?.usedMirror == true) tr("备用镜像", "Mirror") else null
    val api = if (check?.usedApi == true) "GitHub API" else null
    val history = listOfNotNull(route, api, via).joinToString(" · ")
    val date = status.dataDate
    if (time == null && date == null && history.isEmpty()) return
    val style = MaterialTheme.typography.bodySmall
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().testTag("geo-history")) {
        if (time != null) {
            Text(if (check == null) tr("上次更新 $time", "Updated $time") else tr("上次成功 $time", "Last success $time"),
                style = style, color = color)
        }
        if (date != null) Text(tr("数据日期 $date", "Data date $date"), style = style, color = color)
        if (history.isNotEmpty()) Text(history, style = style, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
internal fun GeoDataErrorDetails(ui: UiState) {
    val detail = ui.geodataUpdateError ?: return
    var expanded by remember(detail, ui.geodataRevision) { mutableStateOf(false) }
    val style = MaterialTheme.typography.bodySmall
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(geoFailureText(ui.geodataFailure, LocalAppLanguage.current == AppLanguage.EN),
            modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.error, style = style)
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.testTag("geo-error-toggle")) {
            Text(if (expanded) tr("收起", "Hide") else tr("详情", "Details"))
        }
    }
    if (expanded) Text(remember(detail) { LogRedactor.redact(detail) }, style = style, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
