package com.yuybox.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.enabledProfiles
import com.yuybox.app.ui.state.routingSnapshot
import com.yuybox.app.ui.theme.FrostedGlass
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.TemplatePlacement
import com.yuybox.core.config.TemplatePolicy
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs

internal data class DestinationPicker(val category: RoutingCategory? = null, val automatic: Boolean = false)

@Composable
internal fun TemplateOptions(
    ui: UiState, draft: TemplateDraft, onToggleHealth: (Boolean) -> Unit,
    onChooseTarget: (DestinationPicker) -> Unit, onChange: (TemplateDraft) -> Unit,
) {
    val chosen = draft.template
    val policy = chosen?.policy
    val scheme = MaterialTheme.colorScheme
    if (draft.tags.isEmpty()) return
    YuyCard(contentPadding = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (policy == TemplatePolicy.NO_PROBES || policy == TemplatePolicy.FAILOVER) {
                val required = policy == TemplatePolicy.FAILOVER
                if (ui.settings.nodeHealthCheckEnabled != required) {
                    InfoBanner(tr("需单独修改全局健康检查，撤销模板只恢复规则。", "Change global health checks separately. Undo restores rules only."), tone = BannerTone.WARN)
                    OutlinedButton(onClick = { onToggleHealth(required) }) {
                        Text(if (required) tr("开启节点健康检查", "Enable health checks") else tr("关闭节点健康检查", "Disable health checks"))
                    }
                }
            }
            if (policy != TemplatePolicy.FAILOVER && chosen != RoutingTemplate.LIGHT) {
                Text(tr("代理出站", "Proxy destination"), style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth().selectableGroup().background(scheme.surfaceContainerHigh.copy(alpha = .50f),
                    MaterialTheme.shapes.medium).padding(3.dp)) {
                    if (policy != TemplatePolicy.MULTI_MODE) {
                        NeonSegment(tr("当前", "Active"), draft.proxy == OutboundRefs.PROXY, Modifier.weight(1f)) {
                            onChange(draft.copy(proxy = OutboundRefs.PROXY))
                        }
                    }
                    NeonSegment(tr("手动节点", "Node"), OutboundRefs.isProfile(draft.proxy), Modifier.weight(1f).testTag("routing-manual")) {
                        onChooseTarget(DestinationPicker())
                    }
                    if (!draft.manualOnly) {
                        NeonSegment(tr("自动测速", "Auto"), OutboundRefs.isGroup(draft.proxy), Modifier.weight(1f)) {
                            onChooseTarget(DestinationPicker(automatic = true))
                        }
                    }
                }
                if (!draft.needsTarget) {
                    val label = if (draft.proxy == OutboundRefs.PROXY) {
                        val id = ui.settings.selectedProfileId
                        ui.groups.find { it.id == id }?.name ?: ui.profiles.find { it.id == id }?.name ?: tr("未选择节点", "No active node")
                    } else outboundLabel(draft.proxy, ui)
                    Text(label, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                if (draft.supportsOverrides) {
                    var expanded by rememberSaveable(chosen) { mutableStateOf(false) }
                    Row(Modifier.fillMaxWidth().testTag("routing-overrides").clickable { expanded = !expanded }.heightIn(min = 44.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(YuyIcons.Tune, null, Modifier.size(18.dp), tint = scheme.primary)
                        Text(tr("单独设置各分类出站", "Customize destinations"), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
                        if (draft.overrides.isNotEmpty()) Text(draft.overrides.size.toString(), color = scheme.primary)
                        Icon(YuyIcons.ArrowDropDown, if (expanded) tr("收起", "Collapse") else tr("展开", "Expand"),
                            Modifier.rotate(if (expanded) 180f else 0f))
                    }
                    if (expanded) {
                        for (category in RoutingCategory.entries.filter { it in draft.categories }) {
                            val ref = draft.overrides[category] ?: if (category.destination == OutboundRefs.PROXY) draft.proxy else category.destination
                            Row(Modifier.fillMaxWidth().testTag("override-${category.name}").clickable {
                                onChooseTarget(DestinationPicker(category))
                            }.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(category.symbol)
                                Text(tr(category.label, category.english), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                Text(outboundLabel(ref, ui), Modifier.weight(1.25f), maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodySmall, color = if (category in draft.overrides) scheme.primary else scheme.onSurfaceVariant)
                                Icon(YuyIcons.ArrowDropDown, null, Modifier.rotate(-90f))
                            }
                        }
                    }
                }
            }
            if (ui.rules.isNotEmpty()) {
                if (policy != TemplatePolicy.FAILOVER && chosen != RoutingTemplate.LIGHT) HorizontalDivider()
                Text(tr("已有规则", "Existing rules"), style = MaterialTheme.typography.titleMedium)
                Row(Modifier.fillMaxWidth().selectableGroup().background(scheme.surfaceContainerHigh.copy(alpha = .50f),
                    MaterialTheme.shapes.medium).padding(3.dp)) {
                    for (placement in TemplatePlacement.entries) {
                        val text = when (placement) {
                            TemplatePlacement.APPEND -> tr("追加", "Append")
                            TemplatePlacement.AFTER_APPS -> tr("应用后插入", "After apps")
                            TemplatePlacement.REPLACE_NON_APP -> tr("替换", "Replace")
                        }
                        NeonSegment(text, draft.placement == placement, Modifier.weight(1f).testTag("placement-${placement.name}")) {
                            onChange(draft.copy(placement = placement))
                        }
                    }
                }
                Text(when (draft.placement) {
                    TemplatePlacement.APPEND -> tr("保留所有规则和原有顺序，新规则追加到末尾。", "Keep all rules in their current order and append new rules.")
                    TemplatePlacement.AFTER_APPS -> tr("应用规则移到最前，新规则插入其后，保留其他规则。", "Move app rules first, insert new rules, then keep the rest.")
                    TemplatePlacement.REPLACE_NON_APP -> tr("保留应用规则，确认后移除所有其他已有规则。", "Keep app rules and remove all other existing rules on confirmation.")
                }, style = MaterialTheme.typography.bodySmall, color = if (draft.placement == TemplatePlacement.REPLACE_NON_APP) scheme.error else scheme.onSurfaceVariant)
            }
            Text(tr("应用规则（PACKAGE / UID）优先于模板，可长按规则菜单拖动排序。", "PACKAGE and UID precede templates. Long-press a rule menu to reorder."),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun DestinationList(ui: UiState, draft: TemplateDraft, target: DestinationPicker, onSelect: (String) -> Unit) {
    val category = target.category
    val selected = if (category == null) draft.proxy else draft.overrides[category].orEmpty()
    val profiles = remember(ui.profiles, ui.subscriptions) { ui.routingSnapshot().enabledProfiles().filter { it.usable } }
    val options = remember(profiles, ui.groups, draft.manualOnly, target) {
        buildList<Pair<String, String>> {
            if (!draft.manualOnly && (category != null || target.automatic)) {
                val populated = profiles.mapTo(hashSetOf()) { it.groupId }
                for (group in ui.groups) {
                    if (group.type == GroupType.URL_TEST && group.id in populated) add(OutboundRefs.group(group.id) to group.name)
                }
            }
            if (!target.automatic) profiles.forEach { add(OutboundRefs.profile(it.id) to it.name.ifBlank { it.id }) }
        }
    }
    var query by rememberSaveable(options.size > 6) { mutableStateOf("") }
    if (options.size > 6) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true, shape = MaterialTheme.shapes.large,
            leadingIcon = { Icon(YuyIcons.Search, null) }, placeholder = { Text(tr("搜索出站", "Search destinations")) })
    }
    val fixed = if (category != null) listOf("" to tr("跟随分类默认值", "Category default"),
        OutboundRefs.DIRECT to tr("直连", "Direct"), OutboundRefs.BLOCK to tr("拒绝", "Block"),
        OutboundRefs.PROXY to tr("当前出站", "Active outbound")) else emptyList()
    val rows = remember(fixed, options, query) { (fixed + options).filter { it.second.contains(query.trim(), ignoreCase = true) } }
    LazyColumn(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (rows.isEmpty()) item {
            InfoBanner(when {
                query.isNotBlank() -> tr("没有匹配的出站", "No matching destinations")
                target.automatic -> tr("请先在节点页创建包含可用节点的自动测速组。", "Create an auto-test group with usable nodes in Nodes first.")
                else -> tr("请先在节点页添加可用节点。", "Add a usable node in Nodes first.")
            })
        }
        items(rows) { (ref, name) ->
            val active = ref == selected
            FrostedGlass(Modifier.fillMaxWidth().selectable(active, role = Role.RadioButton) { onSelect(ref) },
                MaterialTheme.shapes.medium, selected = active) {
                Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val group = OutboundRefs.isGroup(ref)
                    Icon(if (group) YuyIcons.Speed else YuyIcons.Globe, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(if (group) tr("自动 · $name", "Auto · $name") else name, Modifier.weight(1f))
                    if (active) Icon(YuyIcons.Check, null, tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
    }
}
