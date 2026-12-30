package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import android.Manifest
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.formatBytes
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.EmptyState
import com.yuybox.app.ui.components.GlassCardTone
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.rememberReorderState
import com.yuybox.app.ui.components.reorderHandle
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.ui.state.ImportReport
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.batchTestProfiles
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LegacyDetourAction
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.SubscriptionRefreshPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.UUID

internal fun sensitiveProfileClip(link: String): android.content.ClipData =
    android.content.ClipData.newPlainText("profile", link).apply {
        description.extras = android.os.PersistableBundle().apply {
            // ClipDescription.EXTRA_IS_SENSITIVE 的兼容键，Android 13 之前也可写入。
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
    }

private enum class ProfileSort { MANUAL, NAME, LATENCY, PROTOCOL }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ProfilesScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val linkUnavailableMsg = tr("该节点无法生成分享链接", "This profile cannot be exported as a link")
    val linkCopiedMsg = tr("链接已复制到剪贴板（含凭据，请勿公开分享）", "Link copied (contains credentials)")
    val clipboardEmptyMsg = tr("剪贴板为空", "Clipboard is empty")
    val scanPromptMsg = tr("请对准二维码", "Align the QR code")
    var query by remember { mutableStateOf("") }
    var filterGroup by remember { mutableStateOf<String?>(null) }
    var sortMode by remember { mutableStateOf(ProfileSort.MANUAL) }
    var selectionMode by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf(setOf<String>()) }
    var importSheet by remember { mutableStateOf(false) }
    var editorOpen by remember { mutableStateOf(false) }
    var editingProfile by remember { mutableStateOf<ProxyProfile?>(null) }
    var qrProfile by remember { mutableStateOf<ProxyProfile?>(null) }
    var groupManagerOpen by remember { mutableStateOf(false) }
    var batchRenameOpen by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf<Set<String>?>(null) }
    var manageMenu by remember { mutableStateOf(false) }
    var addSubOpen by remember { mutableStateOf(false) }
    var filtersOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.takeIf { it.isNotBlank() }?.let { viewModel.importText(it) }
    }
    val scanOptions = remember(scanPromptMsg) {
        ScanOptions()
            .setPrompt(scanPromptMsg)
            .setBeepEnabled(false)
            .setOrientationLocked(false)
    }
    val cameraDeniedMsg = tr("需要相机权限才能扫码；可在系统设置中授予后重试", "Camera permission is required for QR scanning")
    val cameraPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            scanLauncher.launch(scanOptions)
        } else {
            Toast.makeText(context, cameraDeniedMsg, Toast.LENGTH_LONG).show()
        }
    }
    val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.importFromUri(it) }
    }

    LaunchedEffect(ui.profiles) {
        val ids = ui.profiles.map { it.id }.toSet()
        if (selection.any { it !in ids }) selection = selection.intersect(ids)
        if (selectionMode && ids.isEmpty()) selectionMode = false
    }

    val filter = NodeFilter(ui.profiles, query.trim(), filterGroup)
    val result by produceState(
        initialValue = NodeRows(filter, ui.profiles),
        filter, sortMode, ui.latencies, ui.outboundDelays, ui.profileTags,
    ) {
        if (filter.query.isNotEmpty()) delay(220)
        val sorted = withContext(Dispatchers.Default) {
            val base = filter.matching()
            when (sortMode) {
                ProfileSort.MANUAL -> base
                ProfileSort.NAME -> base.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
                ProfileSort.PROTOCOL -> base.sortedWith(compareBy({ it.type }, { it.name.lowercase() }))
                ProfileSort.LATENCY -> base.sortedWith(
                    compareBy(
                        {
                            nodeMeasuredLatency(ui, it.id) ?: Int.MAX_VALUE
                        },
                        { it.name.lowercase() },
                    ),
                )
            }
        }
        value = NodeRows(filter, sorted)
    }
    val filtered = result.rows

    // 拖拽排序：只允许手动顺序模式；把手动顺序里的可见拖拽合并回全量顺序，
    // 过滤/搜索时未显示的节点保持在原槽位，不会改写跨组/跨订阅顺序。
    val reorderState = rememberReorderState { from, to ->
        if (sortMode == ProfileSort.MANUAL) {
            val allIds = ui.profiles.map { it.id }
            val visibleIds = filtered.map { it.id }
            val next = reorderVisibleNodes(allIds, visibleIds, from, to)
            if (next != allIds) viewModel.reorderProfiles(next)
        }
    }
    LaunchedEffect(filtered.map { it.id }) {
        reorderState.cancel()
    }

    fun toggleSelection(id: String) {
        selection = if (id in selection) selection - id else selection + id
    }

    val density = LocalGlass.current.nodeDensity
    // A saved measurement must not put a disabled subscription back into the preferred list.
    val eligible = remember(ui.profiles, ui.subscriptions) {
        batchTestProfiles(ui.profiles, ui.subscriptions).mapTo(hashSetOf()) { it.id }
    }
    val batch = remember(result, filter, eligible) { result.batchProfiles(filter, eligible) }
    val online = eligible.filterTo(hashSetOf()) { nodeMeasuredLatency(ui, it) != null }
    val preferredIds = if (sortMode == ProfileSort.LATENCY) {
        filtered.asSequence().map { it.id }.filter { it in online }.take(3).toSet()
    } else emptySet()
    val (preferred, otherProfiles) = filtered.partition { it.id in preferredIds }
    Column(modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.fillMaxWidth().weight(1f)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr("节点", "Nodes"), fontSize = 30.sp, fontWeight = FontWeight.Bold)
                NodePill(tr("${online.size} 在线", "${online.size} online"), accented = true)
                Spacer(Modifier.weight(1f))
                NodeRoundButton(YuyIcons.Refresh, tr("更新全部订阅", "Refresh all subscriptions"), enabled = !ui.busy && !ui.refreshingSubscriptions && ui.subscriptions.any { it.enabled }) {
                    viewModel.updateAllSubscriptions()
                }
                Box {
                    NodeRoundButton(YuyIcons.MoreVert, tr("更多节点操作", "More node actions")) { manageMenu = true }
                    DropdownMenu(expanded = manageMenu, onDismissRequest = { manageMenu = false }) {
                        DropdownMenuItem(text = { Text(tr("导入 / 添加节点", "Import / Add nodes")) }, onClick = { manageMenu = false; importSheet = true })
                        DropdownMenuItem(text = { Text(tr("订阅管理", "Manage subscriptions")) }, onClick = { manageMenu = false; viewModel.selectScreen(AppScreen.SUBSCRIPTIONS) })
                        DropdownMenuItem(text = { Text(tr("筛选和排序", "Filter and sort")) }, onClick = { manageMenu = false; filtersOpen = !filtersOpen })
                        DropdownMenuItem(
                            text = { Text(tr("多选", "Multi-select")) },
                            onClick = {
                                manageMenu = false
                                selectionMode = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(tr("分组管理", "Groups")) },
                            onClick = {
                                manageMenu = false
                                groupManagerOpen = true
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(tr("链式构建器", "Chain builder")) },
                            onClick = {
                                manageMenu = false
                                viewModel.selectScreen(AppScreen.CHAIN)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(tr("节点去重", "Remove duplicates")) },
                            onClick = {
                                manageMenu = false
                                viewModel.dedupeProfiles()
                            },
                        )
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassCapsule(Modifier.weight(1f)) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = query, onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp), singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = Brush.verticalGradient(listOf(MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.primary)),
                        decorationBox = { inner ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(YuyIcons.Search, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Box(Modifier.weight(1f)) {
                                    if (query.isEmpty()) Text(tr("搜索节点、国家或协议", "Search nodes, country or protocol"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    inner()
                                }
                                if (query.isNotEmpty()) Icon(YuyIcons.Close, contentDescription = tr("清空搜索", "Clear search"), modifier = Modifier.size(20.dp).clickable { query = "" })
                            }
                        },
                    )
                }
                NodeRoundButton(YuyIcons.Tune, tr("筛选和排序", "Filter and sort")) { filtersOpen = !filtersOpen }
            }
            if (filtersOpen) {
                LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item { FilterChip(selected = filterGroup == null, onClick = { filterGroup = null }, label = { Text(tr("全部", "All")) }) }
                    item { FilterChip(selected = filterGroup == UNGROUPED, onClick = { filterGroup = UNGROUPED }, label = { Text(tr("未分组", "Ungrouped")) }) }
                    items(ui.groups, key = { it.id }) { group ->
                        FilterChip(selected = filterGroup == group.id, onClick = { filterGroup = group.id }, label = { Text(group.name) })
                    }
                }
                DropdownField(
                    label = tr("排序", "Sort"), value = sortMode.name,
                    options = listOf(ProfileSort.MANUAL.name to tr("手动顺序（长按手柄拖拽）", "Manual (hold handle to reorder)"), ProfileSort.LATENCY.name to tr("延迟从低到高", "Latency"), ProfileSort.NAME.name to tr("名称", "Name"), ProfileSort.PROTOCOL.name to tr("协议", "Protocol")),
                    onSelect = { sortMode = ProfileSort.valueOf(it) }, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                )
            }
            if (selectionMode) {
                val selected = remember(result, filter, eligible, selection) { result.batchProfiles(filter, eligible, selection) }
                val session = viewModel.batchUrlSession.collectAsStateWithLifecycle().value
                val urlTargets = remember(selected, session, ui.settings) { session?.targets(selected, ui.settings).orEmpty() }
                YuyCard(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    selected = selection.isNotEmpty(),
                ) {
                    Text(
                        tr("已选 ${selection.size} · 当前可测 TCP ${selected.size} / URL ${urlTargets.size}",
                            "${selection.size} selected · TCP ${selected.size} / URL ${urlTargets.size} testable here"),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (session?.engine == KernelEngine.XRAY && selected.size > urlTargets.size) {
                        Text(tr("Xray 仅能通过本地混合入站测试当前链路。", "Xray can only test the active route via the local mixed inbound."),
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        val allVisibleSelected = filtered.isNotEmpty() && filtered.all { it.id in selection }
                        OutlinedButton(onClick = { selection = if (allVisibleSelected) emptySet() else filtered.map { it.id }.toSet() },
                            enabled = result.filter == filter && filtered.isNotEmpty()) {
                            Text(if (allVisibleSelected) tr("取消全选", "Clear") else tr("全选", "Select all"))
                        }
                        OutlinedButton(onClick = { viewModel.testBatchTcp(selected) }, enabled = selected.isNotEmpty() && ui.testProgress == null) {
                            Text(tr("TCP 测速", "TCP test"))
                        }
                        OutlinedButton(onClick = { if (session != null) viewModel.testUrlAll(urlTargets, session) }, enabled = urlTargets.isNotEmpty()) {
                            Text(tr("URL 测速", "URL test"))
                        }
                        OutlinedButton(onClick = { batchRenameOpen = true }, enabled = selection.isNotEmpty()) {
                            Text(tr("重命名", "Rename"))
                        }
                        OutlinedButton(onClick = { deleteConfirm = selection }, enabled = selection.isNotEmpty()) {
                            Text(tr("删除", "Delete"))
                        }
                        OutlinedButton(onClick = {
                            selectionMode = false
                            selection = emptySet()
                        }) {
                            Text(tr("完成", "Done"))
                        }
                    }
                }
            }

            if (ui.refreshingSubscriptions) {
                androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            }
            ui.testProgress?.let { progress ->
                InfoBanner(progress.label + " " + progress.done + "/" + progress.total, modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp), tone = BannerTone.INFO)
            }
            LazyColumn(
                state = listState, modifier = Modifier.weight(1f).testTag("node-list"),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(density.listGap),
            ) {
                item(key = "subscriptions") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (ui.subscriptions.isEmpty()) {
                            YuyCard(onClick = { addSubOpen = true }, modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    NodeOrb(null, 46)
                                    Column(Modifier.weight(1f)) {
                                        Text(tr("我的订阅", "My subscriptions"), style = MaterialTheme.typography.titleMedium)
                                        Text(tr("添加订阅以同步节点", "Add a subscription to sync nodes"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Icon(YuyIcons.Add, contentDescription = null)
                                }
                            }
                        } else ui.subscriptions.forEach { subscription ->
                            NodeSubscriptionCard(subscription, ui.busy || ui.refreshingSubscriptions || !subscription.enabled, onManage = { viewModel.selectScreen(AppScreen.SUBSCRIPTIONS) }, onUpdate = { viewModel.updateSubscription(subscription.id) })
                        }
                    }
                }
                item(key = "preferred") {
                    Column(verticalArrangement = Arrangement.spacedBy(density.preferredGap)) {
                        if (preferred.isNotEmpty()) {
                            NodeSectionHeading(tr("优选节点", "Preferred nodes"),
                                tr("手动拖拽 ↕", "Manual order ↕"), onAction = { sortMode = ProfileSort.MANUAL },
                                count = preferred.size)
                            preferred.forEach { profile ->
                                ProfileCard(
                                    profile = profile,
                                    ui = ui,
                                    isActive = ui.settings.selectedProfileId == profile.id,
                                    inSelection = profile.id in selection,
                                    selectionMode = selectionMode,
                                    dragHighlighted = false,
                                    onClick = {
                                        if (selectionMode) toggleSelection(profile.id) else viewModel.selectProfile(profile.id)
                                    },
                                    onLongClick = {
                                        selectionMode = true
                                        toggleSelection(profile.id)
                                    },
                                    onEdit = {
                                        editingProfile = profile
                                        editorOpen = true
                                    },
                                    onClone = { viewModel.cloneProfile(profile.id) },
                                    onQr = { qrProfile = profile },
                                    onCopyLink = {
                                        val link = viewModel.linkFor(profile)
                                        if (link == null) {
                                            Toast.makeText(context, linkUnavailableMsg, Toast.LENGTH_SHORT).show()
                                        } else {
                                            context.getSystemService(ClipboardManager::class.java)
                                                ?.setPrimaryClip(sensitiveProfileClip(link))
                                            Toast.makeText(context, linkCopiedMsg, Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onDelete = { deleteConfirm = setOf(profile.id) },
                                    onToggleEnabled = { viewModel.setProfileEnabled(profile.id, !profile.enabled) },
                                    onTcpTest = { viewModel.testTcp(profile.id) },
                                    onUrlTest = { viewModel.testUrl(profile.id) },
                                    onResetTraffic = { viewModel.resetProfileTraffic(profile.id) },
                                )
                            }
                        }
                        if (preferred.isEmpty()) {
                            val manual = sortMode == ProfileSort.MANUAL
                            NodeSectionHeading(
                                tr("全部节点", "All nodes"),
                                if (manual) tr("按延迟排序 ↕", "By latency ↕") else tr("手动拖拽 ↕", "Manual order ↕"),
                                onAction = { sortMode = if (manual) ProfileSort.LATENCY else ProfileSort.MANUAL },
                                count = filtered.size,
                            )
                        } else if (otherProfiles.isNotEmpty()) {
                            NodeSectionHeading(tr("其他节点", "Other nodes"), tr("筛选和排序", "Filter and sort"),
                                onAction = { filtersOpen = !filtersOpen }, count = otherProfiles.size)
                        }
                        if (filtered.isEmpty()) EmptyState(
                            title = if (ui.profiles.isEmpty()) tr("还没有节点", "No profiles yet") else tr("没有匹配的节点", "No matching profiles"),
                            subtitle = if (ui.profiles.isEmpty()) tr("点右上角更多菜单导入节点或添加订阅", "Open the top-right menu to import nodes or add subscriptions") else tr("试试清空搜索或切换分组筛选", "Clear search or switch group filters"), icon = YuyIcons.Search,
                        )
                    }
                }
                itemsIndexed(otherProfiles, key = { _, profile -> profile.id }) { index, profile ->
                    val manualSort = sortMode == ProfileSort.MANUAL
                    val lazyIndex = index + NODE_LIST_HEADER_COUNT
                    val dragEnabled = manualSort && !selectionMode
                    val isDragging = reorderState.isDraggingIndex(lazyIndex)
                    val isTarget = reorderState.isTargetIndex(lazyIndex)
                    Row(Modifier.fillMaxWidth().graphicsLayer { translationY = if (isDragging) reorderState.offsetY else 0f }.zIndex(if (isDragging) 1f else 0f), verticalAlignment = Alignment.CenterVertically) {
                        if (dragEnabled) {
                            Box(Modifier.size(32.dp).reorderHandle(reorderState, lazyIndex, listState, enabled = dragEnabled), contentAlignment = Alignment.Center) {
                                Icon(YuyIcons.SwapVert, contentDescription = tr("长按拖动排序", "Long-press to reorder"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        Box(Modifier.weight(1f)) {
                            ProfileCard(
                                    profile = profile,
                                    ui = ui,
                                    isActive = ui.settings.selectedProfileId == profile.id,
                                    inSelection = profile.id in selection,
                                    selectionMode = selectionMode,
                                    dragHighlighted = isTarget || isDragging,
                                    onClick = {
                                        if (selectionMode) toggleSelection(profile.id) else viewModel.selectProfile(profile.id)
                                    },
                                    onLongClick = {
                                        selectionMode = true
                                        toggleSelection(profile.id)
                                    },
                                    onEdit = {
                                        editingProfile = profile
                                        editorOpen = true
                                    },
                                    onClone = { viewModel.cloneProfile(profile.id) },
                                    onQr = { qrProfile = profile },
                                    onCopyLink = {
                                        val link = viewModel.linkFor(profile)
                                        if (link == null) {
                                            Toast.makeText(context, linkUnavailableMsg, Toast.LENGTH_SHORT).show()
                                        } else {
                                            context.getSystemService(ClipboardManager::class.java)
                                                ?.setPrimaryClip(sensitiveProfileClip(link))
                                            Toast.makeText(context, linkCopiedMsg, Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onDelete = { deleteConfirm = setOf(profile.id) },
                                    onToggleEnabled = { viewModel.setProfileEnabled(profile.id, !profile.enabled) },
                                    onTcpTest = { viewModel.testTcp(profile.id) },
                                    onUrlTest = { viewModel.testUrl(profile.id) },
                                    onResetTraffic = { viewModel.resetProfileTraffic(profile.id) },
                            )
                        }
                    }
                }
            }
        }
        // Measure the floating action outside the scroll viewport so it cannot cover a row.
        GlassCapsule(Modifier.padding(vertical = 7.dp).testTag("node-latency-action")) {
            Row(Modifier.clickable(enabled = batch.isNotEmpty() && ui.testProgress == null) {
                viewModel.testBatchTcp(batch)
            }.padding(horizontal = 18.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(YuyIcons.Speed, contentDescription = null, modifier = Modifier.size(20.dp))
                Text(if (query.isBlank() && filterGroup == null) tr("测速 · 全部延迟", "Test · All latencies") else tr("测速 · 筛选结果", "Test · Filtered"), style = MaterialTheme.typography.labelLarge)
            }
        }
    }

    if (importSheet) {
        ModalBottomSheet(
            onDismissRequest = { importSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        ) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
                Text(tr("导入 / 添加", "Import / Add"), style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.height(10.dp))
                InfoBanner(
                    tr(
                        "链接、Clash YAML、sing-box JSON、base64 订阅都能识别；解析失败会逐行提示，不会静默丢节点。",
                        "Links, Clash YAML, sing-box JSON and base64 subscriptions are supported; parse failures are reported per line.",
                    ),
                    tone = BannerTone.INFO,
                )
                Spacer(Modifier.height(12.dp))
                ImportAction(tr("从剪贴板导入", "From clipboard"), tr("节点链接、订阅内容或订阅地址", "Links, subscription content or URL")) {
                    importSheet = false
                    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                    val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(context)?.toString().orEmpty() else ""
                    if (text.isBlank()) {
                        Toast.makeText(context, clipboardEmptyMsg, Toast.LENGTH_SHORT).show()
                    } else {
                        viewModel.importText(text)
                    }
                }
                ImportAction(tr("手动添加节点", "Add manually"), tr("逐项填写协议、地址与传输参数", "Fill protocol, server and transport fields")) {
                    importSheet = false
                    editingProfile = ProxyProfile(id = "", type = Protocols.VLESS, name = "", fields = mapOf(FieldKeys.NETWORK to "tcp"))
                    editorOpen = true
                }
                ImportAction(tr("扫描二维码", "Scan QR code"), tr("支持节点链接与订阅链接二维码", "Node links and subscription QR codes")) {
                    importSheet = false
                    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                        scanLauncher.launch(scanOptions)
                    } else {
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
                ImportAction(tr("从文件导入", "Import from file"), tr("文本/JSON/YAML 配置文件（≤5MB）", "Text/JSON/YAML config (≤5MB)")) {
                    importSheet = false
                    fileLauncher.launch(arrayOf("*/*"))
                }
                ImportAction(tr("添加订阅", "Add subscription"), tr("HTTP(S) 订阅地址，稍后在「订阅」页管理", "HTTP(S) subscription URL, managed in Subscriptions")) {
                    importSheet = false
                    addSubOpen = true
                }
            }
        }
    }

    if (editorOpen) {
        ProfileEditorSheet(
            initial = editingProfile ?: ProxyProfile(id = "", type = Protocols.VLESS, name = ""),
            ui = ui,
            onDismiss = { editorOpen = false },
            onSave = { updated ->
                viewModel.saveProfile(updated)
                editorOpen = false
            },
        )
    }

    qrProfile?.let { profile ->
        QrDialog(profile = profile, link = viewModel.linkFor(profile), onDismiss = { qrProfile = null })
    }

    if (groupManagerOpen) {
        GroupManagerSheet(
            groups = ui.groups.sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() })),
            onDismiss = { groupManagerOpen = false },
            onSave = { viewModel.saveGroup(it) },
            onDelete = { viewModel.deleteGroup(it) },
        )
    }

    if (batchRenameOpen) {
        BatchRenameDialog(
            count = selection.size,
            onDismiss = { batchRenameOpen = false },
            onApply = { find, replace, prefix, suffix ->
                viewModel.renameProfiles(selection, find, replace, prefix, suffix)
                batchRenameOpen = false
                selectionMode = false
                selection = emptySet()
            },
        )
    }

    deleteConfirm?.let { ids ->
        AlertDialog(
            onDismissRequest = { deleteConfirm = null },
            title = { Text(tr("删除节点", "Delete profiles")) },
            text = {
                Text(
                    tr(
                        "确定删除选中的 ${ids.size} 个节点吗？此操作不可撤销（可通过备份恢复）。",
                        "Delete ${ids.size} selected profile(s)? This cannot be undone (restore from backup if needed).",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteConfirm = null
                    viewModel.deleteProfiles(ids)
                    selection = selection - ids
                    selectionMode = false
                }) { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleteConfirm = null }) { Text(tr("取消", "Cancel")) } },
        )
    }

    if (addSubOpen) {
        SubscriptionAddDialog(
            onDismiss = { addSubOpen = false },
            onAdd = { name, url ->
                addSubOpen = false
                viewModel.addSubscription(name, url)
            },
        )
    }

    ui.importReport?.let { report ->
        ImportReportDialog(report = report, onDismiss = { viewModel.clearImportReport() })
    }
}

@Composable
private fun ImportAction(title: String, subtitle: String, onClick: () -> Unit) {
    YuyCard(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        onClick = onClick,
        contentPadding = PaddingValues(14.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun ProfileCard(
    profile: ProxyProfile,
    ui: UiState,
    isActive: Boolean,
    inSelection: Boolean,
    selectionMode: Boolean,
    dragHighlighted: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    onEdit: () -> Unit,
    onClone: () -> Unit,
    onQr: () -> Unit,
    onCopyLink: () -> Unit,
    onDelete: () -> Unit,
    onToggleEnabled: () -> Unit,
    onTcpTest: () -> Unit,
    onUrlTest: () -> Unit,
    onResetTraffic: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val record = ui.latencies[profile.id]
    val liveDelayInfo = ui.profileTags[profile.id]?.let { ui.outboundDelays[it] }
    val liveDelay = liveDelayInfo?.delayMs?.takeIf { it > 0 }
    val delay = measuredNodeLatency(liveDelay, record?.urlMs, record?.tcpMs)
    val initial = remember(profile.name) { explicitNodeFlag(profile.name) }
    val density = LocalGlass.current.nodeDensity
    Box {
    YuyCard(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onClick, onLongClick = onLongClick),
        selected = isActive || inSelection || dragHighlighted,
        contentPadding = PaddingValues(horizontal = density.horizontalPadding, vertical = density.verticalPadding),
        tone = GlassCardTone.PROFILE,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selectionMode) {
                Checkbox(checked = inSelection, onCheckedChange = null, modifier = Modifier.size(36.dp))
                Spacer(Modifier.width(2.dp))
            }
            NodeOrb(initial, density.flagSize(selectionMode))
            Spacer(Modifier.width(density.contentGap))
            Column(Modifier.weight(1f)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(
                        nodeDisplayName(profile.name, initial).ifBlank { profile.server.ifBlank { tr("未命名节点", "Unnamed") } },
                        style = if (density == NodeCardDensity.COMPACT) MaterialTheme.typography.titleSmall
                            else MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (isActive) {
                        val inUse = ui.serviceStatus == com.yuybox.app.service.ConnectionStatus.STARTED &&
                            ui.settings.routeMode != com.yuybox.core.model.RouteMode.DIRECT &&
                            ui.connectedProfileName.isNotBlank() && ui.connectedProfileName == profile.name &&
                            ui.pendingRestartNotice == null
                        Text(if (inUse) tr("● 当前使用", "● Active") else tr("● 已选择", "● Selected"),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.align(Alignment.CenterVertically), maxLines = 1)
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    NodeProtocolPill(profile)
                    if (profile.source == ProfileSource.SUBSCRIPTION) {
                        val disabled = ui.subscriptions.any { it.id == profile.subscriptionId && !it.enabled }
                        NodePill(if (disabled) tr("订阅已禁用", "Subscription disabled") else tr("订阅", "Subscription"))
                    }
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    profile.server.ifBlank { "—" } + if (profile.port in 1..65535) " · " + profile.port + tr(" 端口", " port") else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (profile.unsupportedReason != null || !profile.enabled || profile.detourProfileId != null || profile.tags.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (!profile.enabled) PillText(tr("已禁用", "Disabled"))
                        if (profile.detourProfileId != null) PillText(tr("链式", "Chain"))
                        if (profile.unsupportedReason != null) {
                            PillText(tr("不支持", "Unsupported"), container = MaterialTheme.colorScheme.errorContainer, content = MaterialTheme.colorScheme.onErrorContainer)
                        }
                        profile.tags.take(5).forEach { tag -> PillText("#$tag") }
                    }
                }
                val unsupported = profile.unsupportedReason
                if (unsupported != null) {
                    Spacer(Modifier.height(2.dp))
                    Text(unsupported, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.width(6.dp))
            Column(horizontalAlignment = Alignment.End) {
                Box(Modifier.padding(end = if (isActive && !selectionMode) 14.dp else 0.dp)) { NodeLatencyPill(delay) }
                Spacer(Modifier.height(4.dp))
                if (liveDelay != null && liveDelayInfo?.type == "app") {
                    Text(
                        tr("应用层", "App-layer"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NodeSignalBars(delay)
                    Box {
                        IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(24.dp)) {
                            Icon(YuyIcons.MoreVert, contentDescription = tr("更多操作", "More actions"), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(text = { Text(tr("设为当前节点", "Set active")) }, onClick = {
                                menuOpen = false
                                onClick()
                            })
                            DropdownMenuItem(text = { Text(tr("编辑", "Edit")) }, onClick = {
                                menuOpen = false
                                onEdit()
                            })
                            DropdownMenuItem(text = { Text(tr("克隆", "Clone")) }, onClick = {
                                menuOpen = false
                                onClone()
                            })
                            DropdownMenuItem(text = { Text(tr("二维码 / 分享", "QR code / Share")) }, onClick = {
                                menuOpen = false
                                onQr()
                            })
                            DropdownMenuItem(text = { Text(tr("复制链接", "Copy link")) }, onClick = {
                                menuOpen = false
                                onCopyLink()
                            })
                            DropdownMenuItem(text = { Text(tr("URL 测速", "URL test")) }, onClick = {
                                menuOpen = false
                                onUrlTest()
                            })
                            DropdownMenuItem(text = { Text(tr("TCP 测速", "TCP test")) }, onClick = {
                                menuOpen = false
                                onTcpTest()
                            })
                            DropdownMenuItem(text = { Text(if (profile.enabled) tr("禁用", "Disable") else tr("启用", "Enable")) }, onClick = {
                                menuOpen = false
                                onToggleEnabled()
                            })
                            DropdownMenuItem(text = { Text(tr("重置流量统计", "Reset traffic stats")) }, onClick = {
                                menuOpen = false
                                onResetTraffic()
                            })
                            DropdownMenuItem(text = { Text(tr("删除", "Delete"), color = MaterialTheme.colorScheme.error) }, onClick = {
                                menuOpen = false
                                onDelete()
                            })
                        }
                    }
                }
                val quota = ui.subscriptions.firstOrNull { it.id == profile.subscriptionId }?.info
                val nodeTraffic = ui.nodeTraffic[profile.id]
                Text(
                    if (quota?.hasQuota == true) tr("订阅剩余 ", "Sub left ") + formatBytes(quota.remaining)
                    else nodeTraffic?.let { tr("已用 ", "Used ") + formatBytes(it.uploadTotal + it.downloadTotal) }
                        ?: if (profile.subscriptionId != null) tr("订阅剩余 —", "Sub left —") else "—",
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
        if (isActive && !selectionMode) {
            val scheme = MaterialTheme.colorScheme
            Box(
                Modifier.align(Alignment.TopEnd).size(23.dp)
                    .background(Brush.linearGradient(nodeAccentFill(scheme)), CircleShape)
                    .border(1.dp, Color.White.copy(alpha = .9f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(YuyIcons.Check, contentDescription = tr("已选择", "Selected"),
                    tint = scheme.onPrimary, modifier = Modifier.size(16.dp))
            }
        }
    }

}

@Composable
private fun ImportReportDialog(report: ImportReport, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(report.title) },
        text = {
            Column {
                if (report.added > 0) {
                    Text(tr("成功导入 ${report.added} 个节点", "${report.added} profile(s) imported"), style = MaterialTheme.typography.bodyMedium)
                }
                if (report.format.isNotBlank()) {
                    Text("格式：${report.format}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (report.detail.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(report.detail, style = MaterialTheme.typography.bodySmall)
                }
                if (report.errors.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(tr("解析错误（${report.errors.size}）", "Parse errors (${report.errors.size})"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                    Column(
                        modifier = Modifier.heightIn(max = 260.dp).horizontalScroll(rememberScrollState()).verticalScroll(rememberScrollState()),
                    ) {
                        report.errors.forEach { issue ->
                            Text(
                                buildString {
                                    append(tr("第 ", "Line "))
                                    append(issue.line)
                                    append(tr(" 行", ""))
                                    if (!issue.field.isNullOrBlank()) append(" [${issue.field}]")
                                    append("：")
                                    append(issue.message)
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.padding(vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(tr("知道了", "OK")) } },
    )
}

@Composable
private fun QrDialog(profile: ProxyProfile, link: String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val copiedMsg = tr("链接已复制", "Link copied")
    val shareTitle = tr("分享节点", "Share profile")
    Dialog(onDismissRequest = onDismiss) {
        YuyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(20.dp)) {
            Text(profile.name.ifBlank { tr("节点二维码", "Profile QR") }, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(12.dp))
            if (link == null) {
                InfoBanner(tr("该协议暂时无法生成分享链接。", "This protocol cannot be exported as a share link yet."), tone = BannerTone.WARN)
            } else {
                val bitmap = remember(link) { generateQrBitmap(link) }
                if (bitmap != null) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        androidx.compose.foundation.Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = tr("节点二维码", "Profile QR code"),
                            modifier = Modifier.size(260.dp),
                        )
                    }
                } else {
                    InfoBanner(tr("二维码生成失败", "Failed to generate QR code"), tone = BannerTone.ERROR)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    tr("二维码包含节点凭据，请只分享给可信的人。", "The QR code contains credentials; share only with people you trust."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(sensitiveProfileClip(link))
                            Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(tr("复制链接", "Copy")) }
                    Button(
                        onClick = {
                            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(android.content.Intent.EXTRA_TEXT, link)
                            }
                            runCatching { context.startActivity(android.content.Intent.createChooser(intent, shareTitle)) }
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text(tr("分享", "Share")) }
                }
            }
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text(tr("关闭", "Close")) }
        }
    }
}

private fun generateQrBitmap(content: String): Bitmap? {
    return runCatching {
        val size = 512
        val hints = mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8")
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size, hints)
        val pixels = IntArray(size * size)
        val black = android.graphics.Color.BLACK
        val white = android.graphics.Color.WHITE
        for (y in 0 until size) {
            val offset = y * size
            for (x in 0 until size) {
                pixels[offset + x] = if (matrix[x, y]) black else white
            }
        }
        Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { setPixels(pixels, 0, size, 0, 0, size, size) }
    }.getOrNull()
}

@Composable
private fun BatchRenameDialog(count: Int, onDismiss: () -> Unit, onApply: (String, String, String, String) -> Unit) {
    var find by remember { mutableStateOf("") }
    var replace by remember { mutableStateOf("") }
    var prefix by remember { mutableStateOf("") }
    var suffix by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("批量重命名 $count 个节点", "Rename $count profiles")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LabeledField(find, { find = it }, tr("查找（可留空）", "Find (optional)"))
                Spacer(Modifier.height(8.dp))
                LabeledField(replace, { replace = it }, tr("替换为", "Replace with"))
                Spacer(Modifier.height(8.dp))
                LabeledField(prefix, { prefix = it }, tr("添加前缀", "Add prefix"))
                Spacer(Modifier.height(8.dp))
                LabeledField(suffix, { suffix = it }, tr("添加后缀", "Add suffix"))
            }
        },
        confirmButton = { TextButton(onClick = { onApply(find, replace, prefix, suffix) }) { Text(tr("应用", "Apply")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@Composable
private fun SubscriptionAddDialog(onDismiss: () -> Unit, onAdd: (String, String) -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("添加订阅", "Add subscription")) },
        text = {
            Column {
                LabeledField(name, { name = it }, tr("名称（可留空自动取域名）", "Name (optional)"))
                Spacer(Modifier.height(8.dp))
                LabeledField(url, { url = it }, "URL", hint = "https://example.com/sub", keyboardType = KeyboardType.Uri)
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("订阅节点会单独保存，更新不会覆盖手动节点。", "Subscription profiles are stored separately; updates never touch manual profiles."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onAdd(name, url) }, enabled = url.isNotBlank()) { Text(tr("添加并更新", "Add & update")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun GroupManagerSheet(
    groups: List<ProxyGroup>,
    onDismiss: () -> Unit,
    onSave: (ProxyGroup) -> Unit,
    onDelete: (String) -> Unit,
) {
    var editing by remember { mutableStateOf<ProxyGroup?>(null) }
    var creating by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("分组管理", "Groups"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                Button(onClick = {
                    editing = ProxyGroup(id = "", name = "")
                    creating = true
                }) {
                    Icon(YuyIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("新建", "New"))
                }
            }
            Spacer(Modifier.height(8.dp))
            InfoBanner(
                tr(
                    "文件夹仅用于整理；「选择组」和「自动测速组」会生成 sing-box 分组出站，可被规则引用或作为最终出站。",
                    "Folder groups only organize profiles; Selector and URLTest groups become sing-box outbounds usable in rules and as the final outbound.",
                ),
                tone = BannerTone.INFO,
            )
            Spacer(Modifier.height(8.dp))
            if (groups.isEmpty()) {
                EmptyState(tr("还没有分组", "No groups yet"), icon = YuyIcons.Add)
            } else {
                LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(groups, key = { it.id }) { group ->
                        YuyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(group.name, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        when (group.type) {
                                            GroupType.FOLDER -> tr("文件夹", "Folder")
                                            GroupType.SELECTOR -> tr("选择组", "Selector")
                                            GroupType.URL_TEST -> tr("自动测速组", "URLTest")
                                            GroupType.CHAIN -> tr("链式组", "Chain")
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = {
                                    editing = group
                                    creating = false
                                }) { Icon(YuyIcons.Edit, contentDescription = tr("编辑分组", "Edit group")) }
                                IconButton(onClick = { onDelete(group.id) }) {
                                    Icon(YuyIcons.Delete, contentDescription = tr("删除分组", "Delete group"), tint = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }
            Text(
                tr("删除分组不会删除节点：组内节点移到未分组；指向该分组的规则改为「当前节点」。", "Deleting a group keeps its profiles and re-points affected rules to the active profile."),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
    editing?.let { group ->
        GroupEditorDialog(
            initial = group,
            isNew = creating,
            onDismiss = { editing = null },
            onSave = {
                editing = null
                onSave(it)
            },
        )
    }
}

@Composable
private fun GroupEditorDialog(initial: ProxyGroup, isNew: Boolean, onDismiss: () -> Unit, onSave: (ProxyGroup) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var type by remember { mutableStateOf(initial.type) }
    var testUrl by remember { mutableStateOf(initial.testUrl) }
    var intervalText by remember { mutableStateOf(initial.testIntervalSeconds.toString()) }
    var toleranceText by remember { mutableStateOf(initial.toleranceMs.toString()) }
    var error by remember { mutableStateOf<String?>(null) }
    val nameRequiredMsg = tr("请填写分组名称", "Group name is required")
    val intervalMsg = tr("测速间隔必须是不小于 10 的整数（秒）", "Interval must be an integer ≥ 10 seconds")
    val toleranceMsg = tr("容差必须是非负整数", "Tolerance must be a non-negative integer")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) tr("新建分组", "New group") else tr("编辑分组", "Edit group")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                LabeledField(name, { name = it }, tr("分组名称", "Group name"))
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("类型", "Type"),
                    value = type.name,
                    options = listOf(
                        GroupType.FOLDER.name to tr("文件夹（仅整理，不作为出站）", "Folder (organize only)"),
                        GroupType.SELECTOR.name to tr("选择组（手动选择成员）", "Selector"),
                        GroupType.URL_TEST.name to tr("自动测速组（选延迟最低）", "URLTest (lowest latency)"),
                        GroupType.CHAIN.name to tr("链式组（按顺序逐跳转发）", "Chain (ordered hops)"),
                    ),
                    onSelect = { type = GroupType.valueOf(it) },
                )
                if (type == GroupType.URL_TEST) {
                    Spacer(Modifier.height(8.dp))
                    LabeledField(testUrl, { testUrl = it }, tr("测速 URL（留空用全局设置）", "Test URL (optional)"), keyboardType = KeyboardType.Uri)
                    Spacer(Modifier.height(8.dp))
                    LabeledField(intervalText, { intervalText = it }, tr("测速间隔（秒）", "Interval (seconds)"), keyboardType = KeyboardType.Number)
                    Spacer(Modifier.height(8.dp))
                    LabeledField(toleranceText, { toleranceText = it }, tr("容差（毫秒）", "Tolerance (ms)"), keyboardType = KeyboardType.Number)
                }
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (name.isBlank()) {
                    error = nameRequiredMsg
                    return@TextButton
                }
                val interval = intervalText.trim().toIntOrNull()
                val tolerance = toleranceText.trim().toIntOrNull()
                if (interval == null || interval < 10) {
                    error = intervalMsg
                    return@TextButton
                }
                if (tolerance == null || tolerance < 0) {
                    error = toleranceMsg
                    return@TextButton
                }
                onSave(initial.copy(name = name.trim(), type = type, testUrl = testUrl.trim(), testIntervalSeconds = interval, toleranceMs = tolerance))
            }) { Text(tr("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileEditorSheet(
    initial: ProxyProfile,
    ui: UiState,
    onDismiss: () -> Unit,
    onSave: (ProxyProfile) -> Unit,
) {
    var draft by remember(initial) { mutableStateOf(initial) }
    var portText by remember(initial) { mutableStateOf(if (initial.port > 0) initial.port.toString() else "") }
    var tagsText by remember(initial) { mutableStateOf(initial.tags.joinToString(", ")) }
    var error by remember { mutableStateOf<String?>(null) }
    val isNew = initial.id.isBlank()
    val serverRequiredMsg = tr("请填写服务器地址", "Server is required")
    val portInvalidMsg = tr("端口必须是 1 到 65535 的整数", "Port must be 1..65535")
    fun setField(key: String, value: String) {
        draft = draft.copy(fields = draft.fields + (key to value))
    }
    fun boolField(key: String, defaultValue: Boolean = false): Boolean = draft.fieldBool(key, defaultValue)
    fun setBool(key: String, value: Boolean, removeWhenFalse: Boolean = false) {
        draft = draft.copy(
            fields = if (!value && removeWhenFalse) draft.fields - key else draft.fields + (key to value.toString()),
        )
    }
    val protocolOptions = remember(initial.type) {
        (Protocols.profileTypes + listOfNotNull(initial.type.takeIf { it.isNotBlank() && it !in Protocols.profileTypes }))
            .map { it to Protocols.displayName(it) }
    }
    val ungroupedLabel = tr("未分组", "Ungrouped")
    val noDetourLabel = tr("无（不链式）", "None")
    val groupOptions = remember(ui.groups, ungroupedLabel) {
        listOf("" to ungroupedLabel) + ui.groups.sortedBy { it.sortOrder }.map { it.id to it.name }
    }
    val detourOptions = remember(ui.profiles, initial.id, noDetourLabel) {
        listOf("" to noDetourLabel) + ui.profiles.filter { it.id != initial.id }.map { it.id to it.name }
    }

    @Composable
    fun EditorField(label: String, key: String, hint: String? = null, keyboardType: KeyboardType = KeyboardType.Text, supporting: String? = null, singleLine: Boolean = true) {
        LabeledField(
            value = draft.field(key),
            onValueChange = { setField(key, it) },
            label = label,
            hint = hint,
            keyboardType = keyboardType,
            supportingText = supporting,
            singleLine = singleLine,
        )
        Spacer(Modifier.height(8.dp))
    }

    @Composable
    fun EditorNetworkAndTls(showReality: Boolean, tlsDefault: Boolean) {
        DropdownField(
            label = tr("传输方式", "Transport"),
            value = draft.field(FieldKeys.NETWORK).ifBlank { "tcp" }.let { if (it == "") "tcp" else it },
            options = listOf(
                "tcp" to tr("TCP（原始）", "TCP (raw)"),
                "ws" to "WebSocket",
                "grpc" to "gRPC",
                "httpupgrade" to "HTTPUpgrade",
                "http" to "HTTP/2",
                "quic" to "QUIC",
            ),
            onSelect = { setField(FieldKeys.NETWORK, it) },
        )
        Spacer(Modifier.height(8.dp))
        EditorField(tr("Host / SNI 覆盖（传输用）", "Host (transport)"), FieldKeys.HOST, hint = "example.com")
        EditorField(tr("路径 path", "Path"), FieldKeys.PATH, hint = "/")
        EditorField(tr("gRPC serviceName", "gRPC serviceName"), FieldKeys.SERVICE_NAME, hint = "service")
        SwitchRow(
            title = tr("启用 TLS", "Enable TLS"),
            checked = draft.fieldBool(FieldKeys.TLS, tlsDefault),
            onCheckedChange = { setBool(FieldKeys.TLS, it) },
        )
        LabeledField(
            value = draft.field(FieldKeys.SNI),
            onValueChange = { setField(FieldKeys.SNI, it) },
            label = tr("TLS SNI", "TLS SNI"),
            hint = "example.com",
        )
        Spacer(Modifier.height(8.dp))
        DropdownField(
            label = tr("uTLS 指纹", "uTLS fingerprint"),
            value = draft.field(FieldKeys.FINGERPRINT),
            options = listOf(
                "" to tr("不使用", "None"),
                "chrome" to "Chrome",
                "firefox" to "Firefox",
                "safari" to "Safari",
                "edge" to "Edge",
                "ios" to "iOS",
                "android" to "Android",
                "random" to "Random",
            ),
            onSelect = { setField(FieldKeys.FINGERPRINT, it) },
        )
        Spacer(Modifier.height(8.dp))
        SwitchRow(
            title = tr("跳过证书验证（不安全）", "Allow insecure TLS"),
            subtitle = tr("仅在你信任该服务器证书时开启", "Only when you trust the server certificate"),
            checked = draft.fieldBool(FieldKeys.INSECURE) || draft.fieldBool(FieldKeys.ALLOW_INSECURE),
            onCheckedChange = { setBool(FieldKeys.INSECURE, it) },
        )
        if (showReality) {
            SwitchRow(
                title = "Reality",
                subtitle = tr("需要公钥与 shortId，通常搭配 uTLS 指纹", "Needs public key and short ID, usually with uTLS"),
                checked = draft.fieldBool(FieldKeys.REALITY) || draft.field(FieldKeys.SECURITY).equals("reality", ignoreCase = true),
                onCheckedChange = { enabled ->
                    draft = draft.copy(
                        fields = draft.fields + mapOf(
                            FieldKeys.REALITY to enabled.toString(),
                            FieldKeys.TLS to (enabled || draft.fieldBool(FieldKeys.TLS)).toString(),
                            FieldKeys.SECURITY to if (enabled) "reality" else if (draft.fieldBool(FieldKeys.TLS)) "tls" else "",
                        ),
                    )
                    if (enabled && draft.field(FieldKeys.FINGERPRINT).isBlank()) setField(FieldKeys.FINGERPRINT, "chrome")
                },
            )
            EditorField(tr("Reality 公钥 publicKey", "Reality public key"), FieldKeys.PUBLIC_KEY)
            EditorField(tr("Reality shortId", "Reality short ID"), FieldKeys.SHORT_ID)
        }
        EditorField(tr("ECH 配置（PEM 或 base64，可留空）", "ECH config (PEM or base64, optional)"), FieldKeys.ECH_CONFIG, supporting = tr("裸 base64 会自动包装成 ECH CONFIGS PEM", "Raw base64 is wrapped into ECH CONFIGS PEM"))
        EditorField(tr("ALPN（逗号分隔，可留空）", "ALPN (comma separated)"), FieldKeys.ALPN, hint = "h2,http/1.1")
        DropdownField(
            label = tr("多路复用 mux", "Multiplex"),
            value = draft.field(FieldKeys.MUX),
            options = listOf(
                "" to tr("关闭", "Off"),
                "smux" to "smux",
                "yamux" to "yamux",
                "h2mux" to "h2mux",
            ),
            onSelect = { setField(FieldKeys.MUX, it) },
        )
        Spacer(Modifier.height(8.dp))
        EditorField(tr("mux 最大流数（可留空）", "mux max streams"), FieldKeys.MUX_MAX_STREAMS, keyboardType = KeyboardType.Number)
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth().imePadding().navigationBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (isNew) tr("添加节点", "Add profile") else tr("编辑节点", "Edit profile"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) }
                Spacer(Modifier.width(4.dp))
                Button(onClick = {
                    val port = portText.trim().toIntOrNull()
                    if (draft.server.isBlank()) {
                        error = serverRequiredMsg
                        return@Button
                    }
                    if (port == null || port !in 1..65535) {
                        error = portInvalidMsg
                        return@Button
                    }
                    val tags = tagsText.split(',', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    onSave(
                        draft.copy(
                            port = port,
                            server = draft.server.trim(),
                            name = draft.name.trim(),
                            tags = tags,
                            groupId = draft.groupId?.takeIf { it.isNotBlank() },
                            detourProfileId = draft.detourProfileId?.takeIf { it.isNotBlank() },
                        ),
                    )
                }) { Text(tr("保存", "Save")) }
            }
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            ) {
                if (!draft.unsupportedReason.isNullOrBlank()) {
                    InfoBanner(draft.unsupportedReason!!, tone = BannerTone.WARN)
                    Spacer(Modifier.height(8.dp))
                }
                DropdownField(
                    label = tr("协议", "Protocol"),
                    value = draft.type,
                    options = protocolOptions,
                    onSelect = { selected ->
                        draft = draft.copy(type = selected)
                    },
                )
                Spacer(Modifier.height(8.dp))
                // 节点级内核覆盖：跟随全局（defaultEngine）或指定 sing-box/Mihomo/Xray。
                // 指定内核不可用/未注册时保存仍允许（模型保留），连接/预览会明确报错而不静默回退。
                val engineUnavailableLabel = tr("（不可用）", " (unavailable)")
                DropdownField(
                    label = tr("内核覆盖", "Kernel override"),
                    value = draft.engineOverride?.name ?: "",
                    options = listOf("" to tr("跟随全局（默认内核）", "Follow global (default kernel)")) +
                        KernelEngine.entries.map { engine ->
                            val available = EngineRegistry.isAvailable(engine)
                            engine.name to (
                                EngineRegistry.displayName(engine) +
                                    if (available) "" else engineUnavailableLabel
                                )
                        },
                    onSelect = { selected ->
                        draft = draft.copy(
                            engineOverride = selected.takeIf { it.isNotBlank() }?.let { KernelEngine.valueOf(it) },
                        )
                    },
                )
                draft.engineOverride?.let { engine ->
                    val initError = EngineRegistry.initError(engine)
                    if (!initError.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        InfoBanner(
                            tr("该内核当前不可用：$initError", "Kernel unavailable: $initError"),
                            tone = BannerTone.WARN,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = draft.name,
                    onValueChange = { draft = draft.copy(name = it, fields = draft.fields - "name") },
                    label = tr("节点名称", "Profile name"),
                    hint = tr("留空自动使用域名", "Defaults to server"),
                )
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = draft.server,
                    onValueChange = { draft = draft.copy(server = it, fields = draft.fields - "name") },
                    label = tr("服务器地址", "Server"),
                    hint = "example.com 或 198.51.100.10",
                    keyboardType = KeyboardType.Uri,
                )
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = portText,
                    onValueChange = { portText = it.filter { ch -> ch.isDigit() }.take(5) },
                    label = tr("端口", "Port"),
                    keyboardType = KeyboardType.Number,
                )
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("分组", "Group"),
                    value = draft.groupId.orEmpty(),
                    options = groupOptions,
                    onSelect = { draft = draft.copy(groupId = it.ifBlank { null }) },
                )
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("链式代理（先经由）", "Chain via (dialer proxy)"),
                    value = draft.detourProfileId.orEmpty(),
                    options = detourOptions,
                    onSelect = { selected ->
                        // 1.0.16 第八轮：下拉选择走纯逻辑 [SubscriptionRefreshPolicy.applyDetourSelection]：
                        // - 重选同一目标不改来源；
                        // - 选了/换了目标 → LOCAL（刷新保留）；
                        // - 手动选空 → LOCAL + null（本地手动选「无」；即使同一编辑会话先点过「采用上游」
                        //   也落 LOCAL + null，下次刷新不被远端值复活）。
                        draft = SubscriptionRefreshPolicy.applyDetourSelection(draft, selected)
                    },
                )
                if (SubscriptionRefreshPolicy.legacyDetourNeedsMigration(draft)) {
                    Spacer(Modifier.height(6.dp))
                    // 1.0.16 第八轮：只认 lastRemoteDetourKnown——残留的旧 lastRemoteDetourId（known=false）
                    // 不得当远端值（过期记录不是上游当前值，不许「采用上游」假生效）。
                    val remoteKnown = draft.lastRemoteDetourKnown
                    val remoteCleared = remoteKnown && draft.lastRemoteDetourId.isNullOrBlank()
                    // 1.0.16 第七轮：从未刷新过订阅（远端 detour 未知）时「采用上游」无法即时生效——
                    // 不许只翻来源标记不改 detour（假生效），禁用按钮并提示先刷新订阅。
                    val followBlocked = SubscriptionRefreshPolicy.followUpstreamBlockedReason(draft)
                    InfoBanner(
                        if (!remoteKnown) {
                            tr(
                                "尚未刷新过该订阅，未知上游的链式代理设置，当前按旧版设置固定。请先刷新订阅，再点「采用上游」；也可标记为本地 / 清除。",
                                "This subscription has not been refreshed yet, so the upstream chain is unknown; legacy settings stay fixed. Refresh the subscription first, then use Follow upstream (or mark local / clear).",
                            )
                        } else if (remoteCleared) {
                            tr(
                                "上游已清除链式代理，当前按旧版设置仍保留。可点「采用上游（清除）」跟随上游，或标记为本地 / 清除。",
                                "Upstream has cleared the chain; legacy settings still keep it. Follow upstream (clear it), mark local, or clear it.",
                            )
                        } else {
                            tr(
                                "远端链可能已更新，当前按旧版设置固定。点此采用上游，或标记为本地 / 清除。",
                                "Remote chain may have changed; it is currently frozen by legacy settings. Follow upstream, mark local, or clear it.",
                            )
                        },
                        tone = BannerTone.INFO,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                // 1.0.16 第六轮：立即采用已观察到的远端 detour（含上游已清除的空值），不用等下一次刷新。
                                // 1.0.16 第七轮：远端未知时 migrateLegacyDetour 原样返回（不翻来源），此处按钮也禁用。
                                draft = SubscriptionRefreshPolicy.migrateLegacyDetour(
                                    draft,
                                    LegacyDetourAction.FOLLOW_UPSTREAM,
                                    remoteDetourId = draft.lastRemoteDetourId,
                                    remoteDetourKnown = draft.lastRemoteDetourKnown,
                                )
                            },
                            enabled = followBlocked == null,
                        ) {
                            Text(
                                if (remoteCleared) tr("采用上游（清除）", "Follow upstream (clear)")
                                else tr("采用上游", "Follow upstream"),
                            )
                        }
                        TextButton(onClick = {
                            draft = SubscriptionRefreshPolicy.migrateLegacyDetour(draft, LegacyDetourAction.MARK_LOCAL)
                        }) { Text(tr("标记为本地", "Mark local")) }
                        TextButton(onClick = {
                            draft = SubscriptionRefreshPolicy.migrateLegacyDetour(draft, LegacyDetourAction.CLEAR)
                        }) { Text(tr("清除", "Clear")) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                LabeledField(tagsText, { tagsText = it }, tr("标签（逗号分隔）", "Tags (comma separated)"))
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = tr("启用该节点", "Enable this profile"),
                    checked = draft.enabled,
                    onCheckedChange = { draft = draft.copy(enabled = it) },
                )
                Spacer(Modifier.height(4.dp))
                val protocol = draft.type.lowercase()
                when (protocol) {
                    Protocols.SHADOWSOCKS -> {
                        EditorField(tr("加密方式 method", "Method"), FieldKeys.METHOD, hint = "aes-256-gcm / 2022-blake3-aes-128-gcm")
                        EditorField(tr("密码 password", "Password"), FieldKeys.PASSWORD)
                        EditorField(tr("插件 plugin（可留空）", "Plugin (optional)"), FieldKeys.PLUGIN, hint = "obfs-local")
                        EditorField(tr("插件参数 plugin_opts", "Plugin options"), FieldKeys.PLUGIN_OPTS)
                        SwitchRow(tr("UDP over TCP", "UDP over TCP"), checked = boolField(FieldKeys.UDP_OVER_TCP), onCheckedChange = { setBool(FieldKeys.UDP_OVER_TCP, it) })
                        DropdownField(tr("mux", "Multiplex"), draft.field(FieldKeys.MUX), listOf("" to tr("关闭", "Off"), "smux" to "smux", "yamux" to "yamux", "h2mux" to "h2mux"), { setField(FieldKeys.MUX, it) })
                        Spacer(Modifier.height(8.dp))
                    }
                    Protocols.VMESS -> {
                        EditorField("UUID", FieldKeys.UUID)
                        EditorField("alterId", FieldKeys.ALTER_ID, keyboardType = KeyboardType.Number)
                        DropdownField(tr("VMess 加密", "VMess security"), draft.field(FieldKeys.SECURITY).ifBlank { "auto" }, listOf("auto" to "auto", "none" to "none", "zero" to "zero", "aes-128-gcm" to "aes-128-gcm", "chacha20-poly1305" to "chacha20-poly1305", "aes-128-cfb" to "aes-128-cfb"), { setField(FieldKeys.SECURITY, it) })
                        Spacer(Modifier.height(8.dp))
                        EditorNetworkAndTls(showReality = false, tlsDefault = false)
                        EditorField(tr("packetEncoding（可留空）", "packetEncoding"), FieldKeys.PACKET_ENCODING, hint = "xudp")
                    }
                    Protocols.VLESS -> {
                        EditorField("UUID", FieldKeys.UUID)
                        EditorField(tr("flow（仅 Vision：xtls-rprx-vision）", "flow"), FieldKeys.FLOW, hint = "xtls-rprx-vision")
                        EditorNetworkAndTls(showReality = true, tlsDefault = false)
                        EditorField(tr("packetEncoding（可留空）", "packetEncoding"), FieldKeys.PACKET_ENCODING)
                    }
                    Protocols.TROJAN -> {
                        EditorField(tr("密码 password", "Password"), FieldKeys.PASSWORD)
                        EditorNetworkAndTls(showReality = true, tlsDefault = true)
                    }
                    Protocols.HYSTERIA -> {
                        EditorField(tr("认证密码 auth", "Auth"), FieldKeys.PASSWORD)
                        EditorField(tr("上行 Mbps", "Up Mbps"), FieldKeys.UP_MBPS, keyboardType = KeyboardType.Number)
                        EditorField(tr("下行 Mbps", "Down Mbps"), FieldKeys.DOWN_MBPS, keyboardType = KeyboardType.Number)
                        EditorField("obfs", FieldKeys.OBFS)
                        EditorField("SNI", FieldKeys.SNI)
                        EditorField(tr("端口跳跃（如 20000-30000）", "Server ports"), FieldKeys.SERVER_PORTS)
                        EditorField("hopInterval", FieldKeys.HOP_INTERVAL, hint = "30s")
                        EditorField("ALPN", FieldKeys.ALPN)
                        SwitchRow(tr("跳过证书验证", "Allow insecure"), checked = boolField(FieldKeys.INSECURE), onCheckedChange = { setBool(FieldKeys.INSECURE, it) })
                    }
                    Protocols.HYSTERIA2 -> {
                        EditorField(tr("密码 password", "Password"), FieldKeys.PASSWORD)
                        EditorField("obfs", FieldKeys.OBFS, hint = "salamander")
                        EditorField(tr("obfs 密码", "obfs password"), FieldKeys.OBFS_PASSWORD)
                        EditorField(tr("上行 Mbps", "Up Mbps"), FieldKeys.UP_MBPS, keyboardType = KeyboardType.Number)
                        EditorField(tr("下行 Mbps", "Down Mbps"), FieldKeys.DOWN_MBPS, keyboardType = KeyboardType.Number)
                        EditorField("SNI", FieldKeys.SNI)
                        EditorField(tr("端口跳跃（如 20000-30000）", "Server ports"), FieldKeys.SERVER_PORTS)
                        EditorField("hopInterval", FieldKeys.HOP_INTERVAL, hint = "30s")
                        EditorField("ALPN", FieldKeys.ALPN)
                        SwitchRow(tr("跳过证书验证", "Allow insecure"), checked = boolField(FieldKeys.INSECURE), onCheckedChange = { setBool(FieldKeys.INSECURE, it) })
                    }
                    Protocols.TUIC -> {
                        EditorField("UUID", FieldKeys.UUID)
                        EditorField(tr("密码 password", "Password"), FieldKeys.PASSWORD)
                        DropdownField(tr("拥塞控制", "Congestion control"), draft.field(FieldKeys.CONGESTION_CONTROL).ifBlank { "bbr" }, listOf("bbr" to "bbr", "cubic" to "cubic", "new_reno" to "new_reno"), { setField(FieldKeys.CONGESTION_CONTROL, it) })
                        Spacer(Modifier.height(8.dp))
                        DropdownField(tr("UDP 转发模式", "UDP relay mode"), draft.field(FieldKeys.UDP_RELAY_MODE).ifBlank { "native" }, listOf("native" to "native", "quic" to "quic"), { setField(FieldKeys.UDP_RELAY_MODE, it) })
                        Spacer(Modifier.height(8.dp))
                        SwitchRow("0-RTT", checked = boolField(FieldKeys.ZERO_RTT), onCheckedChange = { setBool(FieldKeys.ZERO_RTT, it) })
                        EditorField("SNI", FieldKeys.SNI)
                        EditorField("ALPN", FieldKeys.ALPN)
                        SwitchRow(tr("跳过证书验证", "Allow insecure"), checked = boolField(FieldKeys.INSECURE), onCheckedChange = { setBool(FieldKeys.INSECURE, it) })
                    }
                    Protocols.ANYTLS -> {
                        EditorField(tr("密码 password", "Password"), FieldKeys.PASSWORD)
                        EditorField("SNI", FieldKeys.SNI)
                        EditorField("ALPN", FieldKeys.ALPN)
                        SwitchRow(tr("跳过证书验证", "Allow insecure"), checked = boolField(FieldKeys.INSECURE), onCheckedChange = { setBool(FieldKeys.INSECURE, it) })
                    }
                    Protocols.NAIVE -> {
                        EditorField(tr("用户名 username", "Username"), FieldKeys.USERNAME)
                        EditorField(tr("密码 password", "Password"), FieldKeys.PASSWORD)
                        SwitchRow("QUIC", checked = boolField(FieldKeys.QUIC), onCheckedChange = { setBool(FieldKeys.QUIC, it) })
                        EditorField("SNI", FieldKeys.SNI)
                        SwitchRow(tr("跳过证书验证", "Allow insecure"), checked = boolField(FieldKeys.INSECURE), onCheckedChange = { setBool(FieldKeys.INSECURE, it) })
                    }
                    Protocols.WIREGUARD -> {
                        EditorField(tr("私钥 privateKey", "Private key"), FieldKeys.PRIVATE_KEY)
                        EditorField(tr("对端公钥 peerPublicKey", "Peer public key"), FieldKeys.PEER_PUBLIC_KEY)
                        EditorField("preSharedKey", FieldKeys.PRE_SHARED_KEY)
                        EditorField(tr("本地地址（CIDR，逗号分隔）", "Local address (CIDR)"), FieldKeys.LOCAL_ADDRESS, hint = "10.0.0.2/32")
                        EditorField("MTU（默认 1420）", FieldKeys.MTU, keyboardType = KeyboardType.Number)
                        EditorField("reserved（0-255，逗号分隔）", FieldKeys.RESERVED)
                        EditorField(tr("保活秒数（可留空）", "Persistent keepalive"), FieldKeys.PERSISTENT_KEEPALIVE, keyboardType = KeyboardType.Number)
                        Text(
                            tr("WireGuard 以 endpoint 形式生成；端口使用上方「端口」字段作为对端端口。", "WireGuard is generated as an endpoint; the port above is the peer port."),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    Protocols.SSH -> {
                        EditorField(tr("用户名 user", "User"), FieldKeys.USERNAME)
                        EditorField(tr("密码（与私钥二选一）", "Password (or private key)"), FieldKeys.PASSWORD)
                        EditorField(tr("私钥 PEM", "Private key PEM"), FieldKeys.SSH_PRIVATE_KEY, singleLine = false)
                        EditorField(tr("私钥口令（可留空）", "Private key passphrase"), FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE)
                        EditorField(tr("hostKey（可留空）", "hostKey"), FieldKeys.HOST_KEY)
                    }
                    Protocols.SOCKS -> {
                        DropdownField(tr("SOCKS 版本", "Version"), draft.field(FieldKeys.SOCKS_VERSION).ifBlank { "5" }, listOf("5" to "5", "4a" to "4a", "4" to "4"), { setField(FieldKeys.SOCKS_VERSION, it) })
                        Spacer(Modifier.height(8.dp))
                        EditorField(tr("用户名（可留空）", "Username"), FieldKeys.USERNAME)
                        EditorField(tr("密码（可留空）", "Password"), FieldKeys.PASSWORD)
                        SwitchRow("UDP over TCP", checked = boolField(FieldKeys.UDP_OVER_TCP), onCheckedChange = { setBool(FieldKeys.UDP_OVER_TCP, it) })
                    }
                    Protocols.HTTP -> {
                        EditorField(tr("用户名（可留空）", "Username"), FieldKeys.USERNAME)
                        EditorField(tr("密码（可留空）", "Password"), FieldKeys.PASSWORD)
                        SwitchRow(tr("启用 TLS", "Enable TLS"), checked = boolField(FieldKeys.TLS), onCheckedChange = { setBool(FieldKeys.TLS, it) })
                        EditorField("SNI", FieldKeys.SNI)
                        SwitchRow(tr("跳过证书验证", "Allow insecure"), checked = boolField(FieldKeys.INSECURE), onCheckedChange = { setBool(FieldKeys.INSECURE, it) })
                        EditorField(tr("HTTP 路径（可留空）", "Path"), FieldKeys.PATH)
                        EditorField(tr("额外请求头（每行 Key: Value）", "Extra headers (Key: Value per line)"), FieldKeys.EXTRA_HEADERS, singleLine = false)
                    }
                    else -> {
                        InfoBanner(tr("该协议暂无专用编辑表单，可在下方以 JSON 片段或通过链接重新导入。", "No dedicated form for this protocol yet."), tone = BannerTone.WARN)
                        Spacer(Modifier.height(8.dp))
                    }
                }
                error?.let {
                    InfoBanner(it, tone = BannerTone.ERROR)
                    Spacer(Modifier.height(8.dp))
                }
                Text(
                    tr("保存后会按当前设置重新生成配置；若正在连接且新配置校验失败，旧连接会保持不动并提示原因。", "Saving regenerates the config; if validation fails while connected, the old connection stays active and an error is shown."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
