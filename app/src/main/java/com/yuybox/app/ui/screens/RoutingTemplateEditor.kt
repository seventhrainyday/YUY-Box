package com.yuybox.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppLanguage
import com.yuybox.app.ui.theme.FrostedGlass
import com.yuybox.app.ui.theme.LocalAppLanguage
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.model.GeoDataMode
import kotlinx.coroutines.launch

@Composable
internal fun TemplateEditor(
    ui: UiState, draft: TemplateDraft, assets: RoutingAssets?,
    onUpdateGeo: () -> Unit, onToggleHealth: (Boolean) -> Unit,
    onSelectMode: (GeoDataMode) -> Unit, onSaveMirror: (String) -> Unit,
    onChooseTarget: (DestinationPicker) -> Unit, onSwitchMode: () -> Unit, onChange: (TemplateDraft) -> Unit,
) {
    val chosen = draft.template
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf(false) }
    val templates = RoutingTemplate.entries
    val defaults = templates.take(3)
    val cards = when {
        expanded -> templates
        chosen != null && chosen !in defaults -> listOf(chosen) + defaults.take(2)
        else -> defaults
    }
    LazyColumn(Modifier.testTag("routing-editor"), state = list, verticalArrangement = Arrangement.spacedBy(9.dp),
        contentPadding = PaddingValues(vertical = 3.dp)) {
        item("mode") {
            GlassCapsule(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large) {
                Row(Modifier.fillMaxWidth().selectableGroup().padding(4.dp)) {
                    NeonSegment(tr("模板 · ${templates.size}", "Templates · ${templates.size}"), chosen != null,
                        Modifier.weight(1f).testTag("routing-templates"), YuyIcons.Article) {
                        if (chosen == null) onSwitchMode()
                    }
                    val count = RoutingCategory.entries.size
                    NeonSegment(tr("分类 · $count", "Categories · $count"), chosen == null,
                        Modifier.weight(1f).testTag("routing-categories"), YuyIcons.Tune) {
                        if (chosen != null) onSwitchMode()
                    }
                }
            }
        }
        item("geo") {
            RoutingGeoStatus(ui, assets, draft.tags, chosen == RoutingTemplate.GFW, onUpdateGeo, onSelectMode, onSaveMirror)
        }
        if (chosen != null) {
            items(cards, key = { it.name }) { item ->
                TemplateCard(item, item == chosen, assets != null && !assets.geoTags.containsAll(item.tags)) {
                    if (chosen != item) onChange(TemplateDraft(item, placement = draft.placement))
                    if (expanded) {
                        expanded = false
                        scope.launch { list.scrollToItem(0) }
                    }
                }
            }
            item("more") {
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth().testTag("routing-more-templates")) {
                    Text(if (expanded) tr("收起模板", "Show fewer") else tr("查看全部 ${templates.size} 个模板", "Show all ${templates.size} templates"))
                    Icon(YuyIcons.ArrowDropDown, null, Modifier.rotate(if (expanded) 180f else 0f))
                }
            }
        } else item("categories") {
            CategoryChips(draft, assets, onChange)
        }
        item("choices") { TemplateOptions(ui, draft, onToggleHealth, onChooseTarget, onChange) }
    }
}

@Composable
private fun TemplateCard(item: RoutingTemplate, selected: Boolean, missing: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val shape = MaterialTheme.shapes.large
    val en = LocalAppLanguage.current == AppLanguage.EN
    FrostedGlass(Modifier.fillMaxWidth().testTag("routing-template-${item.name}")
        .selectable(selected, role = Role.RadioButton, onClick = onClick), shape, selected) {
        val highlight = if (selected) Modifier.background(Brush.horizontalGradient(listOf(
            glass.accent(scheme).copy(alpha = .12f), Color.Transparent, glass.accent2(scheme).copy(alpha = .07f),
        ))) else Modifier
        Row(Modifier.fillMaxWidth().then(highlight).padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(24.dp).background(if (selected) scheme.primary else Color.Transparent, CircleShape)
                .border(1.dp, if (selected) scheme.primary else scheme.onSurfaceVariant.copy(alpha = .55f), CircleShape),
                contentAlignment = Alignment.Center) {
                if (selected) Icon(YuyIcons.Check, null, Modifier.size(18.dp), tint = scheme.onPrimary)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(tr(item.label, item.english), style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold)
                Text(item.description(en), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // GFW uses a dedicated single list, outside the 24 selectable categories.
                val count = item.categories.size
                val badge = if (item == RoutingTemplate.GFW) tr("1 专项", "1 list") else tr("$count 分类", "$count groups")
                PillText(badge, container = if (selected) scheme.primaryContainer else scheme.surfaceContainerHigh.copy(alpha = .66f),
                    content = scheme.onSurface)
                if (missing) Text(tr("不可用", "Unavailable"), style = MaterialTheme.typography.labelSmall, color = scheme.error)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategoryChips(draft: TemplateDraft, assets: RoutingAssets?, onChange: (TemplateDraft) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val geo = assets?.geoTags.orEmpty()
    val count = draft.selection.size
    YuyCard(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("已选 $count 项", "$count selected"), Modifier.weight(1f).testTag("routing-selected-count"), style = MaterialTheme.typography.titleMedium)
            TextButton(enabled = geo.isNotEmpty(), onClick = { onChange(draft.selectAvailable(geo)) }) { Text(tr("全选", "Select all")) }
            TextButton(enabled = count > 0, onClick = { onChange(draft.clear()) }) { Text(tr("清空", "Clear")) }
        }
        val noData = assets != null && geo.isEmpty()
        Text(if (noData) tr("所有分类暂不可用，请先下载并校验分流数据。", "All categories require verified routing data. Download it above.")
            else tr("全选仅含可用的常规分类，敏感分类需手选。", "Select all includes available regular categories only."),
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (category in RoutingCategory.entries) {
                val selected = category in draft.selection
                val missing = assets != null && !geo.containsAll(category.tags)
                FilterChip(selected = selected, onClick = { onChange(draft.toggle(category)) },
                    modifier = Modifier.testTag("category-${category.name}"), enabled = selected || (assets != null && !missing),
                    shape = MaterialTheme.shapes.medium,
                    colors = FilterChipDefaults.filterChipColors(containerColor = scheme.surfaceContainerHigh.copy(alpha = .46f),
                        disabledLabelColor = scheme.onSurfaceVariant, disabledContainerColor = scheme.surfaceContainerHigh.copy(alpha = .24f),
                        selectedContainerColor = scheme.primary, selectedLabelColor = scheme.onPrimary),
                    leadingIcon = { Text(category.symbol, Modifier.clearAndSetSemantics {}) },
                    label = {
                        val label = tr(category.label, category.english)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(if (missing && !noData) label + tr(" · 不可用", " · Unavailable") else label)
                            if (selected) Icon(YuyIcons.Check, null, Modifier.padding(start = 4.dp).size(16.dp), tint = scheme.onPrimary)
                        }
                    })
            }
        }
    }
}
