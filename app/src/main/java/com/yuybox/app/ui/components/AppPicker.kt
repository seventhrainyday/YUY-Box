package com.yuybox.app.ui.components

import android.content.Context
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.AppRuleLogic
import com.yuybox.app.ui.state.InstalledApp
import com.yuybox.app.ui.theme.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 应用图标缓存：图标读取都在 IO 线程完成，Compose 只消费缓存结果。
 * 缓存的是已解码的小尺寸 bitmap，避免列表滚动时反复走 PackageManager。
 */
private object AppIconCache {
    private val cache = LruCache<String, ImageBitmap>(200)

    fun get(packageName: String): ImageBitmap? = cache.get(packageName)

    fun put(packageName: String, bitmap: ImageBitmap) {
        cache.put(packageName, bitmap)
    }

    suspend fun load(context: Context, packageName: String): ImageBitmap? = withContext(Dispatchers.IO) {
        get(packageName)?.let { return@withContext it }
        runCatching {
            val drawable = context.applicationContext.packageManager.getApplicationIcon(packageName)
            drawable.toBitmap(96, 96).asImageBitmap()
        }.getOrNull()?.also { put(packageName, it) }
    }
}

/**
 * 应用图标：异步加载 + 首字母占位。加载失败/尚未完成时显示占位，不阻塞 UI。
 */
@Composable
fun AppIcon(
    packageName: String,
    label: String,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
) {
    val context = LocalContext.current
    val bitmap by produceState<ImageBitmap?>(
        initialValue = AppIconCache.get(packageName),
        key1 = packageName,
    ) {
        if (value == null) value = AppIconCache.load(context, packageName)
    }
    val current = bitmap
    if (current != null) {
        Image(
            bitmap = current,
            contentDescription = null,
            modifier = modifier.size(size),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(
            modifier = modifier
                .size(size)
                .clip(MaterialTheme.shapes.small)
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label.trim().uppercase().take(1).ifBlank { "?" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

/**
 * 应用选择器（路由规则 PACKAGE/UID 与 VPN 分应用共用）：
 * 搜索（应用名/包名，UID 模式可搜 uid）+ 多选 + 图标/应用名/包名 + 保存/清除。
 *
 * apps == null 且 loadFailed 时展示失败与重试；调用方仍保留手动输入兜底。
 */
@Composable
fun AppPickerDialog(
    title: String,
    apps: List<InstalledApp>?,
    initialSelectedPackages: Set<String>,
    uidMode: Boolean,
    loadFailed: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onApply: (Set<String>) -> Unit,
    footerNote: String? = null,
) {
    var selected by remember(initialSelectedPackages) { mutableStateOf(initialSelectedPackages) }
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query, uidMode) {
        AppRuleLogic.filterApps(apps.orEmpty(), query, uidMode)
    }
    val checkedInstalled = remember(apps, selected) {
        apps.orEmpty().count { it.packageName in selected }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = {
                        Text(
                            if (uidMode) {
                                tr("搜索应用名、包名或 UID", "Search app, package or UID")
                            } else {
                                tr("搜索应用名或包名", "Search app or package")
                            },
                        )
                    },
                    leadingIcon = { Icon(YuyIcons.Search, contentDescription = null) },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(onClick = { query = "" }) {
                                Icon(YuyIcons.Close, contentDescription = tr("清空搜索", "Clear search"))
                            }
                        }
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.medium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        tr("已勾选 $checkedInstalled 个应用", "$checkedInstalled apps checked"),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { selected = emptySet() }, enabled = selected.isNotEmpty()) {
                        Text(tr("清空选择", "Clear selection"))
                    }
                }
                Spacer(Modifier.height(4.dp))
                when {
                    apps == null && loadFailed -> {
                        Text(
                            tr(
                                "已安装应用列表读取失败（权限或系统限制）。可以重试，或取消后在输入框手动填写。",
                                "Could not load installed apps (permission or system restriction). Retry, or cancel and type the value manually.",
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(6.dp))
                        OutlinedButton(onClick = onRetry) {
                            Icon(YuyIcons.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr("重试", "Retry"))
                        }
                    }
                    apps == null -> {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                            Text(tr("正在读取已安装应用…", "Loading installed apps…"))
                        }
                    }
                    filtered.isEmpty() -> {
                        Text(
                            if (apps.orEmpty().isEmpty()) {
                                tr("没有读取到可选择的已安装应用", "No installed apps available")
                            } else {
                                tr("没有匹配的应用", "No matching apps")
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    else -> {
                        LazyColumn(Modifier.heightIn(max = 360.dp)) {
                            items(filtered, key = { it.packageName }) { appItem ->
                                val checked = appItem.packageName in selected
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            selected = if (checked) {
                                                selected - appItem.packageName
                                            } else {
                                                selected + appItem.packageName
                                            }
                                        }
                                        .padding(vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(checked = checked, onCheckedChange = null)
                                    AppIcon(
                                        packageName = appItem.packageName,
                                        label = appItem.label,
                                        modifier = Modifier.padding(end = 8.dp),
                                        size = 36.dp,
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            appItem.label.ifBlank { appItem.packageName },
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            if (uidMode) {
                                                "${appItem.packageName} · UID ${appItem.uid}"
                                            } else {
                                                appItem.packageName
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                footerNote?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(selected) },
                enabled = apps != null,
            ) {
                Text(tr("保存（${selected.size}）", "Save (${selected.size})"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) }
        },
    )
}
