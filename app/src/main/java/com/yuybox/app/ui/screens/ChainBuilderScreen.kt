package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.EmptyState
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.LatencyBadge
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.ChainDraft
import com.yuybox.app.ui.state.ChainTagsResolver
import com.yuybox.app.ui.state.ChainView
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import kotlin.math.roundToInt

private enum class ChainPicker { NODE, GROUP }

/**
 * 链式构建器：选择/新建 CHAIN 组、有序跳列表（节点或分组）、长按拖拽重排、删除、
 * 设为当前链路、整链测速与逐跳测速。链组节点 detour 冲突由生成期报 CHAIN_HOP_DETOUR_CONFLICT。
 */
@Composable
fun ChainBuilderScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val chains = remember(ui.groups) {
        ui.groups.filter { it.type == GroupType.CHAIN }
            .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
    }
    val selectedActiveId = ui.settings.selectedProfileId
    var editingId by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf(ChainDraft()) }
    var initialized by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf<ChainPicker?>(null) }
    var dragFrom by remember { mutableStateOf<Int?>(null) }
    var dragTarget by remember { mutableStateOf<Int?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(chains.map { it.id }) {
        if (!initialized && chains.isNotEmpty()) {
            val initial = chains.firstOrNull { it.id == selectedActiveId } ?: chains.first()
            editingId = initial.id
            draft = ChainDraft.fromGroup(initial)
            initialized = true
        }
    }

    val density = LocalDensity.current
    val rowHeightPx = with(density) { 84.dp.toPx() }
    val draftPreviews = remember(draft.members, ui.groups, ui.profiles) {
        val preview = ProxyGroup(id = draft.groupId.ifBlank { "draft" }, name = draft.name, type = GroupType.CHAIN, members = draft.members)
        val tags = ChainTagsResolver.hopTags(preview, ui.groups, ui.profiles)
        ChainView.hops(preview, ui.profiles, ui.groups, tags.associate { preview.id to it })
    }
    val displayedHops = draftPreviews
    val savedGroup = editingId?.let { id -> ui.groups.firstOrNull { it.id == id && it.type == GroupType.CHAIN } }
    val wholeDelay = savedGroup?.let { group ->
        ChainView.hops(group, ui.profiles, ui.groups, ui.chainHopTags).lastOrNull()?.tag
            ?.let { ui.outboundDelays[it]?.delayMs }?.takeIf { it > 0 }
    }
    val isActive = savedGroup != null && savedGroup.id == selectedActiveId
    val started = ui.serviceStatus == ConnectionStatus.STARTED

    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        InfoBanner(
            tr(
                "链按「首跳 → … → 末跳」顺序逐跳转发，末跳是出口。节点跳会生成独立合成出站，不会改节点自身的「先经由」；分组跳（选择组/自动测速组/嵌套链式组）只能作为首跳，作为后续跳的 detour 目标。",
                "Hops are forwarded in order first → … → last; the last hop is the exit. Profile hops get synthetic outbounds without touching the profile's own detour. Group hops (selector/urltest/nested chain) may only be the first hop as the detour target of later hops.",
            ),
            tone = BannerTone.INFO,
        )

        YuyCard(Modifier.fillMaxWidth()) {
            Text(tr("选择或新建链路", "Choose or create a chain"), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = editingId == null,
                    onClick = {
                        editingId = null
                        draft = ChainDraft()
                        initialized = true
                    },
                    label = { Text(tr("新建链路", "New chain")) },
                    leadingIcon = if (editingId == null) {
                        { Icon(YuyIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp)) }
                    } else {
                        null
                    },
                )
                chains.forEach { group ->
                    FilterChip(
                        selected = editingId == group.id,
                        onClick = {
                            editingId = group.id
                            draft = ChainDraft.fromGroup(group)
                            initialized = true
                        },
                        label = { Text(group.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = when {
                            group.id == selectedActiveId -> {
                                { Icon(YuyIcons.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                            }
                            else -> null
                        },
                    )
                }
            }
            if (isActive) {
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PillText(tr("当前链路", "Active chain"), container = MaterialTheme.colorScheme.primary, content = MaterialTheme.colorScheme.onPrimary)
                    Spacer(Modifier.width(6.dp))
                    Text(
                        tr("当前默认出站就是这条链路", "This chain is the current default outbound"),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else if (savedGroup != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { viewModel.selectProfile(savedGroup.id) }) {
                    Text(tr("设为当前链路", "Set as active chain"))
                }
            }
        }

        YuyCard(Modifier.fillMaxWidth()) {
            LabeledField(
                value = draft.name,
                onValueChange = { draft = draft.copy(name = it) },
                label = tr("链路名称", "Chain name"),
                hint = tr("例如：入口→中转→出口", "e.g. Entry → Relay → Exit"),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                tr("有序跳（共 ${draft.members.size} 跳，至少 2 跳）", "Ordered hops (${draft.members.size}, at least 2)"),
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                tr("长按左侧图标拖动即可重排；点删除移除该跳。", "Long-press the handle to drag and reorder; tap delete to remove."),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            if (draft.members.isEmpty()) {
                EmptyState(
                    title = tr("还没有跳", "No hops yet"),
                    subtitle = tr("先添加首跳，再添加中转/末跳。", "Add the first hop, then relay/exit hops."),
                    icon = YuyIcons.Add,
                )
            } else {
                Column(Modifier.fillMaxWidth()) {
                    draft.members.forEachIndexed { index, ref ->
                        val hop = displayedHops.getOrNull(index) ?: ChainView.Hop(
                            reference = ref,
                            name = ref,
                            type = "",
                            isGroup = ref.startsWith("group:"),
                            missing = false,
                            tag = null,
                        )
                        val delay = hop.tag?.let { ui.outboundDelays[it]?.delayMs }?.takeIf { it > 0 }
                        val isDragging = dragFrom == index
                        val isTarget = dragTarget == index && dragFrom != null && dragTarget != dragFrom
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .graphicsLayer { translationY = if (isDragging) dragOffset else 0f }
                                .zIndex(if (isDragging) 1f else 0f)
                                .padding(vertical = 3.dp),
                        ) {
                            YuyCard(
                                modifier = Modifier.fillMaxWidth(),
                                selected = isTarget || isDragging,
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "${index + 1}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.width(20.dp),
                                    )
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                hop.name,
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (hop.missing) {
                                                Spacer(Modifier.width(6.dp))
                                                PillText(
                                                    tr("已失效", "Missing"),
                                                    container = MaterialTheme.colorScheme.errorContainer,
                                                    content = MaterialTheme.colorScheme.onErrorContainer,
                                                )
                                            }
                                        }
                                        Text(
                                            if (hop.isGroup) {
                                                tr("分组", "Group") + " · " + groupTypeLabel(hop.type)
                                            } else {
                                                tr("节点", "Profile") + " · " + Protocols.displayName(hop.type)
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    Spacer(Modifier.width(6.dp))
                                    LatencyBadge(delay)
                                    val dragModifier = Modifier
                                        .size(40.dp)
                                        .pointerInput(draft.members.size, index) {
                                            detectDragGesturesAfterLongPress(
                                                onDragStart = {
                                                    dragFrom = index
                                                    dragTarget = index
                                                    dragOffset = 0f
                                                },
                                                onDrag = { change, amount ->
                                                    change.consume()
                                                    val from = dragFrom
                                                    if (from != null) {
                                                        dragOffset += amount.y
                                                        val target = (from + (dragOffset / rowHeightPx).roundToInt())
                                                            .coerceIn(0, draft.members.lastIndex)
                                                        if (target != from) dragTarget = target
                                                    }
                                                },
                                                onDragEnd = {
                                                    val from = dragFrom
                                                    val to = dragTarget
                                                    if (from != null && to != null && from != to) {
                                                        draft = draft.move(from, to)
                                                    }
                                                    dragFrom = null
                                                    dragTarget = null
                                                    dragOffset = 0f
                                                },
                                                onDragCancel = {
                                                    dragFrom = null
                                                    dragTarget = null
                                                    dragOffset = 0f
                                                },
                                            )
                                        },
                                    Box(dragModifier, contentAlignment = Alignment.Center) {
                                        Icon(
                                            YuyIcons.SwapVert,
                                            contentDescription = tr("长按拖动排序", "Long-press to reorder"),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(
                                        onClick = { draft = draft.removeAt(index) },
                                        modifier = Modifier.size(40.dp),
                                    ) {
                                        Icon(
                                            YuyIcons.Delete,
                                            contentDescription = tr("删除该跳", "Remove hop"),
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { picker = ChainPicker.NODE }, modifier = Modifier.weight(1f)) {
                    Icon(YuyIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("添加节点", "Add profile"))
                }
                OutlinedButton(onClick = { picker = ChainPicker.GROUP }, modifier = Modifier.weight(1f)) {
                    Icon(YuyIcons.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("添加分组", "Add group"))
                }
            }
            if (draft.members.size < 2) {
                Spacer(Modifier.height(6.dp))
                InfoBanner(
                    tr("至少需要 2 跳（首跳和末跳）才能保存并生成链路。", "At least two hops (first and last) are required."),
                    tone = BannerTone.WARN,
                )
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = {
                        viewModel.saveChainGroup(draft.toGroup(), setActive = false) { saved ->
                            editingId = saved.id
                            draft = ChainDraft.fromGroup(saved)
                            initialized = true
                        }
                    },
                    enabled = draft.members.size >= 2,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("保存", "Save"))
                }
                Button(
                    onClick = {
                        viewModel.saveChainGroup(draft.toGroup(), setActive = true) { saved ->
                            editingId = saved.id
                            draft = ChainDraft.fromGroup(saved)
                            initialized = true
                        }
                    },
                    enabled = draft.members.size >= 2,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("保存并设为当前链路", "Save & activate"))
                }
            }
        }

        if (savedGroup != null) {
            YuyCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("整链与逐跳测速", "Chain & per-hop tests"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    PillText(
                        when {
                            !started -> tr("未连接", "Disconnected")
                            wholeDelay != null -> tr("整链 $wholeDelay ms", "Chain $wholeDelay ms")
                            else -> tr("整链未测", "Chain untested")
                        },
                        container = when {
                            !started -> MaterialTheme.colorScheme.surfaceVariant
                            wholeDelay != null -> MaterialTheme.colorScheme.primaryContainer
                            else -> MaterialTheme.colorScheme.secondaryContainer
                        },
                        content = when {
                            !started -> MaterialTheme.colorScheme.onSurfaceVariant
                            wholeDelay != null -> MaterialTheme.colorScheme.onPrimaryContainer
                            else -> MaterialTheme.colorScheme.onSecondaryContainer
                        },
                    )
                }
                Spacer(Modifier.height(8.dp))
                val groupHops = ChainView.hops(savedGroup, ui.profiles, ui.groups, ui.chainHopTags)
                Text(
                    tr("首跳 → … → 末跳", "First → … → last"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    groupHops.forEachIndexed { index, hop ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${index + 1}. ${hop.name}",
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            val hopDelay = hop.tag?.let { ui.outboundDelays[it]?.delayMs }?.takeIf { it > 0 }
                            if (hopDelay != null) {
                                Text("${hopDelay} ms", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                            } else {
                                Text(tr("未测", "—"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    Button(
                        onClick = { viewModel.testChainUrl(savedGroup.id) },
                        enabled = started,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr("整链测速", "Chain test")) }
                    OutlinedButton(
                        onClick = { viewModel.testChainHops(savedGroup.id) },
                        enabled = started,
                        modifier = Modifier.weight(1f),
                    ) { Text(tr("逐跳测速", "Per-hop test")) }
                }
                if (!started) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        tr("测速由运行中的内核执行，请先连接；整链测速测末跳，逐跳测速测每一跳。", "Tests use the running core; connect first. Chain test uses the exit hop, per-hop test uses every hop."),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    val currentPicker = picker
    if (currentPicker != null) {
        AlertDialog(
            onDismissRequest = { picker = null },
            title = {
                Text(
                    when (currentPicker) {
                        ChainPicker.NODE -> tr("添加节点跳", "Add profile hop")
                        ChainPicker.GROUP -> tr("添加分组跳", "Add group hop")
                    },
                )
            },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    when (currentPicker) {
                        ChainPicker.NODE -> {
                            val candidates = ui.profiles.filter { it.enabled }
                                .sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
                            if (candidates.isEmpty()) {
                                Text(tr("没有可用节点", "No enabled profiles"), style = MaterialTheme.typography.bodySmall)
                            }
                            candidates.forEach { profile ->
                                val already = profile.id in draft.members
                                val detourConflict = !profile.detourProfileId.isNullOrBlank()
                                TextButton(
                                    onClick = {
                                        draft = draft.addNode(profile.id)
                                        picker = null
                                    },
                                    enabled = !already,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        profile.name.ifBlank { profile.id } +
                                            " · " + Protocols.displayName(profile.type) +
                                            if (already) tr("（已添加）", " (added)")
                                            else if (detourConflict) tr("（带先经由，会报冲突）", " (has detour; will conflict)")
                                            else "",
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                        ChainPicker.GROUP -> {
                            val candidates = ui.groups.filter {
                                it.type != GroupType.FOLDER && it.id != draft.groupId
                            }.sortedWith(compareBy({ it.sortOrder }, { it.name.lowercase() }, { it.id }))
                            if (candidates.isEmpty()) {
                                Text(tr("没有可用分组", "No groups available"), style = MaterialTheme.typography.bodySmall)
                            }
                            candidates.forEach { group ->
                                val already = "group:${group.id}" in draft.members
                                TextButton(
                                    onClick = {
                                        draft = draft.addGroup(group.id)
                                        picker = null
                                    },
                                    enabled = !already,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        group.name + " · " + groupTypeLabel(group.type.name) +
                                            if (already) tr("（已添加）", " (added)")
                                            else tr("（分组跳只能作为首跳，将插入到最前）", " (group hops are first; added at front)"),
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { picker = null }) { Text(tr("关闭", "Close")) } },
        )
    }
}

@Composable
private fun groupTypeLabel(type: String): String = when (type) {
    GroupType.FOLDER.name -> tr("文件夹", "Folder")
    GroupType.SELECTOR.name -> tr("选择组", "Selector")
    GroupType.URL_TEST.name -> tr("自动测速组", "URLTest")
    GroupType.CHAIN.name -> tr("链式组", "Chain")
    else -> type
}
