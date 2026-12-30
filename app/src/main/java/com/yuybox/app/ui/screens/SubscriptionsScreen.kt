package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.EmptyState
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.formatBytes
import com.yuybox.app.ui.theme.formatDateTime
import com.yuybox.app.ui.theme.maskUrl
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionWarningUi
import com.yuybox.core.model.UpdatePath
import com.yuybox.app.sub.SubscriptionUpdatePolicy
import kotlinx.coroutines.delay

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubscriptionsScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    var addOpen by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Subscription?>(null) }
    var deleteTarget by remember { mutableStateOf<Subscription?>(null) }
    val subscriptionCounts = remember(ui.profiles) {
        ui.profiles.groupingBy { it.subscriptionId ?: "" }.eachCount()
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(key = "intro") {
            InfoBanner(
                tr(
                    "订阅节点单独存放，定时/手动更新只替换该订阅自己的节点，绝不影响手动添加的节点；更新失败（网络错误、404、解析失败）时旧节点原样保留。",
                    "Subscription profiles are isolated. Updates only replace that subscription's profiles and never touch manual profiles. Failures keep old profiles.",
                ),
                tone = BannerTone.INFO,
            )
        }
        item(key = "actions") {
            Column {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { addOpen = true }, modifier = Modifier.weight(1f)) {
                        Icon(YuyIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("添加订阅", "Add subscription"))
                    }
                    OutlinedButton(onClick = { viewModel.updateAllSubscriptions() }, modifier = Modifier.weight(1f), enabled = !ui.busy && !ui.refreshingSubscriptions && ui.subscriptions.any { it.enabled }) {
                        Icon(YuyIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr("全部更新", "Update all"))
                    }
                }
                Spacer(Modifier.height(6.dp))
                YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp)) {
                    SwitchRow(
                        title = tr("定时自动更新", "Schedule automatic updates"),
                        subtitle = tr(
                            "每 ${ui.settings.subscriptionIntervalHours} 小时检查一次（在设置中调整间隔）；仅更新启用了自动更新的订阅。",
                            "Every ${ui.settings.subscriptionIntervalHours} hours (change in Settings); only auto-update subscriptions are refreshed.",
                        ),
                        checked = ui.settings.subscriptionAutoUpdate,
                        onCheckedChange = { viewModel.updateSettings { s -> s.copy(subscriptionAutoUpdate = it) } },
                    )
                }
            }
        }
        if (ui.subscriptions.isEmpty()) {
            item(key = "empty") {
                EmptyState(
                    title = tr("还没有订阅", "No subscriptions yet"),
                    subtitle = tr("支持 base64、Clash YAML、sing-box JSON 与纯链接列表，格式自动识别。", "Base64, Clash YAML, sing-box JSON and plain link lists are auto-detected."),
                    icon = YuyIcons.Add,
                )
            }
        }
        items(ui.subscriptions, key = { it.id }) { sub ->
            SubscriptionCard(
                subscription = sub,
                nodeCount = subscriptionCounts[sub.id] ?: 0,
                configuredPath = SubscriptionUpdatePolicy.pathFor(sub, ui.settings),
                updateEnabled = !ui.busy && !ui.refreshingSubscriptions && sub.enabled,
                onUpdate = { viewModel.updateSubscription(sub.id) },
                onEdit = { editing = sub },
                onDelete = { deleteTarget = sub },
                onToggleEnabled = { checked -> viewModel.setSubscriptionEnabled(sub.id, checked) },
                onToggleAuto = { checked -> viewModel.setSubscriptionAutoUpdate(sub.id, checked) },
            )
        }
    }
    if (addOpen) {
        SubAddDialog(
            onDismiss = { addOpen = false },
            onAdd = { name, url ->
                addOpen = false
                viewModel.addSubscription(name, url)
            },
        )
    }
    editing?.let { sub ->
        SubEditDialog(
            subscription = sub,
            onDismiss = { editing = null },
            onSave = { updated ->
                editing = null
                viewModel.saveSubscription(updated)
            },
        )
    }
    deleteTarget?.let { sub ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text(tr("删除订阅", "Delete subscription")) },
            text = {
                Text(
                    tr(
                        "删除订阅「${sub.name}」会同时删除它名下的 ${subscriptionCounts[sub.id] ?: 0} 个订阅节点；手动节点不受影响。",
                        "Deleting \"${sub.name}\" also removes its ${subscriptionCounts[sub.id] ?: 0} profiles; manual profiles are untouched.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    viewModel.deleteSubscription(sub.id)
                }) { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text(tr("取消", "Cancel")) } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SubscriptionCard(
    subscription: Subscription,
    nodeCount: Int,
    configuredPath: UpdatePath,
    updateEnabled: Boolean,
    onUpdate: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggleEnabled: (Boolean) -> Unit,
    onToggleAuto: (Boolean) -> Unit,
) {
    YuyCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(subscription.name, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(maskUrl(subscription.url), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onEdit) { Icon(YuyIcons.Edit, contentDescription = tr("编辑订阅", "Edit subscription")) }
            IconButton(onClick = onDelete) { Icon(YuyIcons.Delete, contentDescription = tr("删除订阅", "Delete subscription"), tint = MaterialTheme.colorScheme.error) }
        }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("$nodeCount 个节点", "$nodeCount profiles"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            if (subscription.format != null) {
                Text("格式 ${subscription.format}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        val info = subscription.info
        if (info != null) {
            Spacer(Modifier.height(8.dp))
            if (info.hasQuota) {
                val fraction = (info.used.toFloat() / info.total.toFloat()).coerceIn(0f, 1f)
                LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(), color = if (fraction > 0.9f) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "已用 ${formatBytes(info.used)} / 总量 ${formatBytes(info.total)} · 剩余 ${formatBytes(info.remaining)}",
                        "Used ${formatBytes(info.used)} / ${formatBytes(info.total)} · ${formatBytes(info.remaining)} left",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (info.used > 0) {
                Text(tr("已用 ${formatBytes(info.used)}", "Used ${formatBytes(info.used)}"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            subscriptionExpiryMillis(info.expireEpochSeconds)?.let { expireMillis ->
                val now by produceState(System.currentTimeMillis(), expireMillis) {
                    while (value < expireMillis) {
                        delay(60_000)
                        value = System.currentTimeMillis()
                    }
                }
                val days = subscriptionRemainingDays(info.expireEpochSeconds, now)
                val remaining = when (val count = days) {
                    null -> ""
                    0L -> tr("（已过期）", " (expired)")
                    1L -> tr(" · 剩余 1 天", " · 1 day left")
                    else -> tr(" · 剩余 $count 天", " · $count days left")
                }
                Text(
                    tr("到期时间：${formatDateTime(expireMillis)}", "Expires: ${formatDateTime(expireMillis)}") + remaining,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (days == 0L) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            tr("上次更新：", "Last updated: ") + formatDateTime(subscription.lastUpdatedAt) +
                if (subscription.lastAttemptAt > 0) "  ·  " + tr("上次尝试：", "Last attempt: ") + formatDateTime(subscription.lastAttemptAt) else "",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            tr("更新方式：", "Update path: ") + updatePathLabel(configuredPath) +
                (subscription.lastPath?.let {
                    "  ·  " + tr("上次路径：", "Last path: ") + updatePathLabel(it)
                } ?: ""),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // 1.0.16 第八轮：订阅卡片 warning 走纯映射 [SubscriptionWarningUi.warningOf]（与行为测试共用），
        // 每张卡片只读自己订阅的 lastError——多订阅刷新互不覆盖。
        val lastError = SubscriptionWarningUi.warningOf(subscription)
        if (!lastError.isNullOrBlank()) {
            Spacer(Modifier.height(4.dp))
            Text(
                lastError,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        } else if (subscription.lastAttemptAt > 0) {
            Spacer(Modifier.height(4.dp))
            Text(
                if (subscription.lastUpdatedAt >= subscription.lastAttemptAt) {
                    tr("上次更新：成功", "Last update: succeeded")
                } else {
                    tr("上次检查：无变化（304）", "Last check: not modified (304)")
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                SwitchRow(tr("启用", "Enabled"), checked = subscription.enabled, onCheckedChange = onToggleEnabled)
                SwitchRow(tr("自动更新", "Auto update"), checked = subscription.autoUpdate, onCheckedChange = onToggleAuto)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Button(onClick = onUpdate, enabled = updateEnabled) {
                Icon(YuyIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr("立即更新", "Update now"))
            }
        }
    }
}

@Composable
private fun SubAddDialog(onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val invalidUrlMsg = tr("请输入 http:// 或 https:// 开头的订阅地址", "URL must start with http:// or https://")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("添加订阅", "Add subscription")) },
        text = {
            Column {
                LabeledField(name, { name = it }, tr("名称（可留空）", "Name (optional)"))
                Spacer(Modifier.height(8.dp))
                LabeledField(url, { url = it }, "URL", hint = "https://example.com/sub", keyboardType = KeyboardType.Uri)
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("添加后会立刻拉取一次；失败会保留订阅并显示错误原因。", "The subscription is fetched immediately; failures are shown on the card."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmed = url.trim()
                if (!(trimmed.startsWith("http://") || trimmed.startsWith("https://"))) {
                    error = invalidUrlMsg
                    return@TextButton
                }
                onAdd(name, trimmed)
            }) { Text(tr("添加并更新", "Add & update")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@Composable
private fun SubEditDialog(subscription: Subscription, onDismiss: () -> Unit, onSave: (Subscription) -> Unit) {
    var name by remember { mutableStateOf(subscription.name) }
    var url by remember { mutableStateOf(subscription.url) }
    var interval by remember { mutableStateOf(subscription.intervalHours.toString()) }
    var routeMode by remember {
        mutableStateOf(
            when (subscription.updateViaProxy) {
                true -> "proxy"
                false -> "direct"
                null -> "inherit"
            },
        )
    }
    var error by remember { mutableStateOf<String?>(null) }
    val invalidUrlMsg = tr("订阅地址必须以 http:// 或 https:// 开头", "URL must start with http:// or https://")
    val invalidIntervalMsg = tr("更新间隔必须是不小于 1 的整数小时", "Interval must be ≥ 1 hour")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("编辑订阅", "Edit subscription")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LabeledField(name, { name = it }, tr("名称", "Name"))
                Spacer(Modifier.height(8.dp))
                LabeledField(url, { url = it }, "URL", keyboardType = KeyboardType.Uri)
                Spacer(Modifier.height(8.dp))
                LabeledField(interval, { interval = it.filter { ch -> ch.isDigit() }.take(3) }, tr("更新间隔（小时，仅记录）", "Interval (hours)"), keyboardType = KeyboardType.Number)
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("更新方式", "Update path"),
                    value = routeMode,
                    options = listOf(
                        "inherit" to tr("跟随全局设置", "Follow global setting"),
                        "direct" to tr("直连 (direct)", "Direct (direct)"),
                        "proxy" to tr("经代理 (proxy)", "Via proxy (proxy)"),
                    ),
                    onSelect = { routeMode = it },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "经代理使用本地 SOCKS/HTTP 入站并固定走当前选中代理，需要已连接、本地入站开启且非直连模式；失败不会回退直连，旧节点保留。",
                        "Via proxy uses the active proxy's local SOCKS/HTTP inbound; a connection and the local inbound are required. Failures never fall back to direct and keep old profiles.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val trimmedUrl = url.trim()
                if (!(trimmedUrl.startsWith("http://") || trimmedUrl.startsWith("https://"))) {
                    error = invalidUrlMsg
                    return@TextButton
                }
                val hours = interval.toIntOrNull()
                if (hours == null || hours < 1) {
                    error = invalidIntervalMsg
                    return@TextButton
                }
                val updateViaProxy = when (routeMode) {
                    "proxy" -> true
                    "direct" -> false
                    else -> null
                }
                onSave(
                    subscription.copy(
                        name = name.trim().ifBlank { subscription.name },
                        url = trimmedUrl,
                        intervalHours = hours,
                        updateViaProxy = updateViaProxy,
                    ),
                )
            }) { Text(tr("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@Composable
private fun updatePathLabel(path: UpdatePath): String = when (path) {
    UpdatePath.DIRECT -> tr("直连 (direct)", "Direct (direct)")
    UpdatePath.PROXY -> tr("经代理 (proxy)", "Via proxy (proxy)")
}
