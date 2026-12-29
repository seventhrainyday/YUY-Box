package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.FileProvider
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.EmptyState
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.formatBytes
import com.yuybox.app.ui.theme.tr
import com.yuybox.app.service.ConnectionView
import com.yuybox.app.service.LogLine
import com.yuybox.app.service.ServiceState
import com.yuybox.core.model.LogLevel
import kotlinx.coroutines.flow.distinctUntilChanged
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.LogExports
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private fun writeShareFile(context: android.content.Context, text: String, mime: String, chooserTitle: String) {
    val app = context.applicationContext as YuyBoxApp
    val file = runCatching { LogExports.create(app.cacheDir) }.getOrNull() ?: return
    runCatching {
        file.writeText(text)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, chooserTitle))
        app.appScope.launch(Dispatchers.IO) {
            delay(LogExports.TTL_MS)
            file.delete()
        }
    }.onFailure { file.delete() }
}

@Composable
fun LogsScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val allLogs by viewModel.logsFlow.collectAsStateWithLifecycle()
    val activeEngine by ServiceState.engine.collectAsStateWithLifecycle()
    val activeEngineVersion by ServiceState.engineVersion.collectAsStateWithLifecycle()
    var paused by remember { mutableStateOf(false) }
    var frozenLogs by remember { mutableStateOf<List<LogLine>>(emptyList()) }
    LaunchedEffect(paused) {
        if (paused) frozenLogs = allLogs
    }
    val logs = if (paused) frozenLogs else allLogs
    val listState = rememberLazyListState()
    val exportTitle = tr("导出日志", "Export logs")
    var showExportConfirm by remember { mutableStateOf(false) }
    // 只有当前已贴底时才跟随滚动；用户向上翻看历史日志时不抢滚动位置。
    val atBottom by remember {
        androidx.compose.runtime.derivedStateOf {
            val info = listState.layoutInfo
            info.totalItemsCount == 0 || info.visibleItemsInfo.lastOrNull()?.index == info.totalItemsCount - 1
        }
    }
    LaunchedEffect(logs.size, paused) {
        if (!paused && logs.isNotEmpty() && atBottom) {
            runCatching { listState.scrollToItem(logs.lastIndex) }
        }
    }
    Column(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            DropdownField(
                label = tr("日志级别（重载后内核级别生效）", "Log level (applies after reload)"),
                value = ui.settings.logLevel.name,
                options = LogLevel.values().map { it.name to it.name.lowercase() },
                onSelect = { viewModel.updateSettings { s -> s.copy(logLevel = LogLevel.valueOf(it)) } },
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = {
                paused = !paused
            }) {
                Icon(if (paused) YuyIcons.PlayArrow else YuyIcons.Pause, contentDescription = if (paused) tr("继续显示", "Resume") else tr("暂停滚动", "Pause"))
            }
            IconButton(onClick = { viewModel.clearLogs() }) {
                Icon(YuyIcons.Delete, contentDescription = tr("清空日志", "Clear logs"))
            }
            IconButton(onClick = { showExportConfirm = true }) {
                Icon(YuyIcons.Share, contentDescription = tr("导出日志（自动脱敏，含域名/IP 需确认）", "Export logs (redacted; contains domains/IPs)"))
            }
        }
        if (showExportConfirm) {
            AlertDialog(
                onDismissRequest = { showExportConfirm = false },
                title = { Text(exportTitle) },
                text = {
                    Text(
                        tr(
                            "导出前请确认：日志虽自动脱敏账号/密钥，但可能包含你访问过的域名、IP 地址、连接目标与路由命中（Xray access 日志也会进入应用日志）。是否继续导出？",
                            "Before exporting: logs are redacted for credentials, but may still contain visited domains, IP addresses, connection targets and route hits (Xray access logs are also included). Continue?",
                        ),
                    )
                },
                confirmButton = {
                    TextButton(onClick = {
                        showExportConfirm = false
                        val text = viewModel.buildLogExportText()
                        writeShareFile(context, text, "text/plain", exportTitle)
                    }) { Text(tr("继续导出", "Export")) }
                },
                dismissButton = {
                    TextButton(onClick = { showExportConfirm = false }) { Text(tr("取消", "Cancel")) }
                },
            )
        }
        InfoBanner(
            tr(
                "日志自动脱敏并实时落盘到 files/logs/（按天/大小轮转保留最近 3 份，重启不清空）；导出包含历史进程日志、进程边界与可能含域名/IP 的连接日志（Xray access/error 源文件每类上限 1 MiB，轮转/清空同步）；界面仅保留最近 ${ui.settings.logMaxLines} 行。${if (paused) " 已暂停显示。" else ""}",
                "Logs are redacted and persisted to files/logs/ (recent 3 files, rotated by day/size; survives restart). Exports include previous-process logs, process boundaries and connection logs that may contain domains/IPs (Xray access/error source files capped at 1 MiB each and cleared/rotated with app logs); the screen keeps the latest ${ui.settings.logMaxLines} lines.${if (paused) " Display paused." else ""}",
            ),
            modifier = Modifier.padding(horizontal = 16.dp),
            tone = BannerTone.INFO,
        )
        Text(
            tr(
                "当前内核：${ServiceState.engineTag(activeEngine, activeEngineVersion)}",
                "Active core: ${ServiceState.engineTag(activeEngine, activeEngineVersion)}",
            ),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(6.dp))
        if (logs.isEmpty()) {
            EmptyState(
                title = tr("暂无日志", "No logs yet"),
                subtitle = tr("连接后内核日志会实时显示在这里；也可调整日志级别获取更多细节。", "Core logs appear here after connecting; raise the level for more detail."),
                icon = YuyIcons.Refresh,
            )
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                itemsIndexed(logs, key = { index, line -> if (line.id != 0L) line.id else "row-$index" }) { _, line ->
                    LogRow(line)
                }
            }
        }
    }
}

@Composable
private fun LogRow(line: LogLine) {
    val color = when (line.level) {
        ServiceState.LEVEL_ERROR, ServiceState.LEVEL_FATAL, ServiceState.LEVEL_PANIC -> MaterialTheme.colorScheme.error
        ServiceState.LEVEL_WARN -> MaterialTheme.colorScheme.tertiary
        ServiceState.LEVEL_DEBUG, ServiceState.LEVEL_TRACE -> MaterialTheme.colorScheme.outline
        else -> MaterialTheme.colorScheme.onSurface
    }
    val time = android.text.format.DateFormat.format("HH:mm:ss.SSS", line.time).toString()
    Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = time,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.outline,
            modifier = Modifier.width(84.dp),
        )
        Text(
            text = line.levelName.take(5).uppercase(),
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            color = color,
            modifier = Modifier.width(44.dp),
        )
        Text(
            text = line.message,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = color,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
fun ConnectionsScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val connections by viewModel.connectionsFlow.collectAsStateWithLifecycle()
    val traffic by viewModel.trafficFlow.collectAsStateWithLifecycle()
    val profileNameByTag = remember(ui.tagProfiles, ui.profiles) {
        ui.tagProfiles.mapValues { (_, id) -> ui.profiles.firstOrNull { it.id == id }?.name ?: id }
    }
    Column(modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(tr("活动连接 ${connections.size}", "${connections.size} active connections"), style = MaterialTheme.typography.titleMedium)
                Text(
                    tr("入站连接 ${traffic.connectionsIn} · 出站连接 ${traffic.connectionsOut}", "Inbound ${traffic.connectionsIn} · Outbound ${traffic.connectionsOut}"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = { viewModel.closeAllConnections() }, enabled = connections.isNotEmpty()) {
                Text(tr("全部关闭", "Close all"))
            }
        }
        if (ui.serviceStatus != com.yuybox.app.service.ConnectionStatus.STARTED) {
            InfoBanner(
                tr("连接列表来自正在运行的内核；当前未连接。", "The connection list comes from the running core; not connected."),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                tone = BannerTone.INFO,
            )
        }
        if (connections.isEmpty()) {
            EmptyState(
                title = tr("当前没有活动连接", "No active connections"),
                subtitle = tr("连接并产生流量后，这里会显示目标、命中的规则与出站。", "Targets, matched rules and outbounds will appear here."),
                icon = YuyIcons.Refresh,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                itemsIndexed(connections, key = { _, c -> c.id }) { _, connection ->
                    ConnectionCard(connection, profileNameByTag, onClose = { viewModel.closeConnection(connection.id) })
                }
            }
        }
    }
}

@Composable
private fun ConnectionCard(connection: ConnectionView, profileNameByTag: Map<String, String>, onClose: () -> Unit) {
    YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    connection.displayDestination.ifBlank { connection.destination.ifBlank { tr("未知目标", "Unknown") } },
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOf(connection.network, connection.protocol).filter { it.isNotBlank() }.joinToString(" · ").ifBlank { tr("未知协议", "unknown") } +
                        (if (connection.packageName.isNotBlank()) " · ${connection.packageName}" else if (connection.userId >= 0) " · uid ${connection.userId}" else ""),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onClose) { Icon(YuyIcons.Close, contentDescription = tr("关闭该连接", "Close connection")) }
        }
        Spacer(Modifier.size(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            PillText(tr("出站 ", "Out ") + (profileNameByTag[connection.outbound] ?: connection.outbound.ifBlank { "—" }), container = MaterialTheme.colorScheme.primaryContainer, content = MaterialTheme.colorScheme.onPrimaryContainer)
            if (connection.rule.isNotBlank()) {
                PillText(tr("规则 ", "Rule ") + connection.rule)
            }
        }
        if (connection.chain.isNotEmpty()) {
            Spacer(Modifier.size(4.dp))
            Text(
                tr("链路：", "Chain: ") + connection.chain.joinToString(" → ") { profileNameByTag[it] ?: it },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.size(4.dp))
        Text(
            "↑ ${formatBytes(connection.uploadTotal)}  ↓ ${formatBytes(connection.downloadTotal)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
