package com.yuybox.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.RoutingBatch
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.enabledProfiles
import com.yuybox.app.ui.state.routingSnapshot
import com.yuybox.app.ui.theme.AppLanguage
import com.yuybox.app.ui.theme.LocalAppLanguage
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.config.TemplatePlacement
import com.yuybox.core.config.TemplatePolicy
import com.yuybox.core.config.planRoutingRules
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.CancellationException

private data class TemplateDraft(
    val template: RoutingTemplate? = RoutingTemplate.STANDARD,
    val selection: Set<RoutingCategory> = emptySet(),
    val placement: TemplatePlacement = TemplatePlacement.APPEND,
    val proxy: String = OutboundRefs.PROXY,
    val overrides: Map<RoutingCategory, String> = emptyMap(),
) {
    val categories get() = template?.categories ?: selection
    val tags get() = template?.tags ?: categories.flatMap { it.tags }.toSet()
    fun preview(ui: UiState, english: Boolean) = RoutingBatch.preview(ui, planRoutingRules(
        existing = ui.rules, template = template, categories = categories, placement = placement,
        proxy = proxy, overrides = overrides, english = english,
    ))
}

@Composable
internal fun RoutingTemplateDialog(ui: UiState, viewModel: MainViewModel, undo: Boolean, onDismiss: () -> Unit) {
    val english = LocalAppLanguage.current == AppLanguage.EN
    var draft by remember { mutableStateOf(TemplateDraft()) }
    var assets by remember { mutableStateOf<RoutingAssets?>(null) }
    var preview by remember { mutableStateOf<RoutingBatch?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val batch = preview
    val busy = ui.ruleBatchSaving
    LaunchedEffect(undo, ui.geodataBusy) {
        if (!undo) {
            assets = null
            if (ui.geodataBusy) return@LaunchedEffect
        }
        try {
            if (undo) preview = viewModel.undoRoutingPreview() else assets = viewModel.routingAssets()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            problem = if (undo) "无法解密或读取恢复点，未更改规则" else "规则集读取失败，请检查本地存储"
        }
    }
    val data = assets
    val missing = if (batch != null && data != null) batch.requiredGeo - data.geoTags else emptySet()
    val policyError = remember(batch) { batch?.policyError() }
    val stale = batch != null && (batch.settings != ui.settings || batch.expected != ui.routingSnapshot())
    val canApply = !busy && !stale && !ui.geodataBusy && (undo || data != null) && policyError == null && missing.isEmpty()
    Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.widthIn(max = 580.dp).fillMaxWidth(.94f).fillMaxHeight(.90f),
            shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surface,
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(when {
                        undo -> tr("恢复应用前的规则", "Restore previous rules")
                        batch == null -> tr("内置分流", "Built-in routing")
                        else -> tr("预览匹配顺序", "Review match order")
                    }, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    IconButton(enabled = !busy, onClick = onDismiss) { Icon(YuyIcons.Close, tr("关闭", "Close")) }
                }
                when {
                    batch != null -> RulePreviewList(ui, batch, data, Modifier.weight(1f))
                    undo -> Spacer(Modifier.weight(1f))
                    else -> TemplateEditor(ui, draft, data, Modifier.weight(1f),
                        onUpdateGeo = { viewModel.updateGeoData(includeGfw = draft.template == RoutingTemplate.GFW) },
                        onToggleHealth = { checked -> viewModel.updateSettings { it.copy(nodeHealthCheckEnabled = checked) } },
                        onChange = { draft = it; problem = null })
                }
                val error = when {
                    busy -> null
                    stale -> tr("数据已变化，请重新预览", "Data changed. Review again before applying.")
                    missing.isNotEmpty() -> tr("请更新 Geo 数据或调整保留的路由和 DNS 规则", "Update geo data or review the retained routing and DNS rules.")
                    else -> policyError ?: problem
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 4) }
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(tr("正在准备规则集并验证出站…", "Preparing rule sets and checking outbounds…"), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(enabled = !busy, onClick = {
                        if (batch != null && !undo) { preview = null; problem = null } else onDismiss()
                    }) { Text(if (batch != null && !undo) tr("返回修改", "Edit") else tr("取消", "Cancel")) }
                    if (batch == null && !undo) {
                        Button(enabled = data != null && draft.tags.isNotEmpty() && !ui.geodataBusy, onClick = {
                            problem = null
                            preview = runCatching { draft.preview(ui, english) }.getOrElse { problem = it.message; null }
                        }) { Text(tr("预览规则", "Preview")) }
                    } else if (batch != null) {
                        Button(enabled = canApply, onClick = {
                            problem = null
                            viewModel.confirmRoutingBatch(batch) { message ->
                                if (message == null) onDismiss() else problem = message
                            }
                        }) { Text(if (undo) tr("确认恢复", "Restore") else tr("确认应用", "Apply")) }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TemplateEditor(
    ui: UiState, draft: TemplateDraft, assets: RoutingAssets?, modifier: Modifier,
    onUpdateGeo: () -> Unit, onToggleHealth: (Boolean) -> Unit, onChange: (TemplateDraft) -> Unit,
) {
    val en = LocalAppLanguage.current == AppLanguage.EN
    val chosen = draft.template
    val geo = assets?.geoTags.orEmpty()
    val missing = draft.tags - geo
    val policy = chosen?.policy
    val profiles = remember(ui.profiles, ui.subscriptions) { ui.routingSnapshot().enabledProfiles().filter { it.usable } }
    val active = profiles.find { it.id == ui.settings.selectedProfileId }
    val autoGroups = ui.groups.filter { group -> group.type == GroupType.URL_TEST && profiles.any { it.groupId == group.id } }
    val manual = policy == TemplatePolicy.MANUAL_ONLY || policy == TemplatePolicy.NO_PROBES
    val options = buildList {
        add(OutboundRefs.PROXY to tr("当前出站", "Active outbound"))
        if (!manual) autoGroups.forEach { add(OutboundRefs.group(it.id) to (tr("自动 · ", "Auto · ") + it.name)) }
        profiles.forEach { add(OutboundRefs.profile(it.id) to (tr("手动 · ", "Manual · ") + it.name.ifBlank { it.id })) }
    }
    Column(modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(chosen != null, onClick = { onChange(TemplateDraft(placement = draft.placement)) },
                label = { Text(tr("模板 · ${RoutingTemplate.entries.size}", "Templates · ${RoutingTemplate.entries.size}")) })
            FilterChip(chosen == null, onClick = { onChange(TemplateDraft(null, placement = draft.placement)) },
                label = { Text(tr("分类 · ${RoutingCategory.entries.size}", "Categories · ${RoutingCategory.entries.size}")) })
        }
        if (chosen != null) {
            DropdownField(tr("选择模板", "Template"), chosen.name, RoutingTemplate.entries.map { item ->
                val label = if (en) item.english else item.label
                item.name to if (assets != null && !geo.containsAll(item.tags)) label + tr(" · 不可用", " · Unavailable") else label
            }, { name -> onChange(TemplateDraft(RoutingTemplate.valueOf(name), placement = draft.placement)) })
            val summary = when (chosen) {
                RoutingTemplate.GFW -> tr(
                    "GFW 域名走代理，未命中的 TCP/UDP 直连。更新时从 MetaCubeX 补充 GFW，后续 GeoSite 更新会同步刷新。确认时另检查 sing-box 规则集。",
                    "Proxy GFW domains and send unmatched TCP/UDP direct. GeoSite updates add and refresh GFW from MetaCubeX. Applying also checks the sing-box rule set.",
                )
                RoutingTemplate.HOME -> tr("哔哩哔哩与国内域名、IP 走你选择的回国代理，其余 TCP/UDP 直连。", "Use your China proxy for Bilibili and mainland domains/IPs. Other TCP/UDP goes direct.")
                RoutingTemplate.LIGHT -> tr("私有网络、国内域名和 IP 直连，其他流量走当前出站。", "Private networks and mainland domains/IPs go direct. Others use the active outbound.")
                RoutingTemplate.FAILOVER -> tr("单节点连续探活失败后，在同组或同订阅中尝试有近期延迟记录的同内核节点。", "After consecutive failures, try same-engine peers with recent latency data in the same group or subscription.")
                RoutingTemplate.MULTI -> tr("选自动测速组或手动节点。未命中的 TCP/UDP 也跟随此选择。", "Pick an auto-test group or manual node. Other TCP/UDP follows this choice.")
                RoutingTemplate.NO_AUTO -> tr("不使用自动测速组，保留独立的节点健康检查设置。", "No auto-test groups. Node health checks keep their own setting.")
                else -> draft.categories.joinToString(" · ") { if (en) it.english else it.label }
            }
            Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text(tr("多选分类，具体服务先于综合分类。", "Select categories. Specific services match first."), style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                RoutingCategory.entries.forEach { category ->
                    val selected = category in draft.selection
                    val unavailable = assets != null && !geo.containsAll(category.tags)
                    FilterChip(selected, enabled = selected || !unavailable, onClick = {
                        onChange(draft.copy(selection = if (selected) draft.selection - category else draft.selection + category,
                            overrides = draft.overrides - category))
                    }, label = {
                        val name = if (en) category.english else category.label
                        Text(if (unavailable) name + tr(" · 不可用", " · Unavailable") else name)
                    })
                }
            }
        }
        if (assets == null || ui.geodataBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            if (geo.isEmpty() || missing.isNotEmpty()) {
                val detail = if (geo.isEmpty()) tr("Geo 数据未安装或校验失败。", "Geo data is missing or invalid.") else
                    tr("当前数据不含以下规则集，无法跨内核使用。", "These rule sets are unavailable across engines. ") + missing.joinToString()
                InfoBanner(detail, tone = BannerTone.WARN)
            }
            TextButton(onClick = onUpdateGeo) {
                val label = tr("下载或更新 GeoIP / GeoSite", "Download or update GeoIP / GeoSite")
                Text(if (chosen == RoutingTemplate.GFW) "$label + GFW" else label)
            }
            ui.actionError?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
        }
        if (policy == TemplatePolicy.NO_PROBES || policy == TemplatePolicy.FAILOVER) {
            val required = policy == TemplatePolicy.FAILOVER
            if (ui.settings.nodeHealthCheckEnabled != required) {
                InfoBanner(tr("需单独修改全局健康检查，撤销模板只恢复规则。", "Change global health checks separately. Undo restores rules only."), tone = BannerTone.WARN)
                OutlinedButton(onClick = { onToggleHealth(required) }) {
                    Text(if (required) tr("开启节点健康检查", "Enable health checks") else tr("关闭节点健康检查", "Disable health checks"))
                }
            }
        }
        if (policy == TemplatePolicy.MULTI_MODE) {
            val automatic = OutboundRefs.isGroup(draft.proxy)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!automatic, onClick = { onChange(draft.copy(proxy = active?.let { OutboundRefs.profile(it.id) } ?: OutboundRefs.PROXY)) },
                    label = { Text(tr("手动", "Manual")) })
                FilterChip(automatic, enabled = autoGroups.isNotEmpty(), onClick = { onChange(draft.copy(proxy = OutboundRefs.group(autoGroups.first().id))) },
                    label = { Text(tr("自动", "Auto")) })
            }
            if (autoGroups.isEmpty()) Text(tr("自动模式需要在节点页建立有可用节点的自动测速组。", "Create a populated auto-test group in Nodes for automatic mode."), style = MaterialTheme.typography.bodySmall)
            val targets = options.filter { if (automatic) OutboundRefs.isGroup(it.first) else OutboundRefs.isProfile(it.first) }
            DropdownField(tr("代理出站", "Proxy target"), draft.proxy, targets, { onChange(draft.copy(proxy = it)) },
                enabled = targets.isNotEmpty(), displayValue = targets.find { it.first == draft.proxy }?.second ?: tr("请选择节点", "Choose a node"))
        } else if (policy != TemplatePolicy.FAILOVER && chosen != RoutingTemplate.LIGHT && draft.tags.isNotEmpty()) {
            DropdownField(tr("代理分类的出站", "Proxy destination"), draft.proxy, options, { onChange(draft.copy(proxy = it)) })
            if (chosen != RoutingTemplate.GFW && chosen != RoutingTemplate.HOME) {
                CategoryTargets(draft, options, onChange)
            }
        }
        if (ui.rules.isNotEmpty()) {
            DropdownField(tr("已有规则的处理方式", "Existing rules"), draft.placement.name, listOf(
                TemplatePlacement.APPEND.name to tr("全部保留，追加到末尾", "Keep all and append"),
                TemplatePlacement.AFTER_APPS.name to tr("保留全部，插入应用规则之后", "Keep all, insert after app rules"),
                TemplatePlacement.REPLACE_NON_APP.name to tr("保留应用规则，替换其余规则", "Keep apps and replace all other rules"),
            ), { onChange(draft.copy(placement = TemplatePlacement.valueOf(it))) })
        }
        Text(tr("PACKAGE 和 UID 默认先于模板，应用后可长按规则菜单拖动排序。", "PACKAGE and UID precede templates. Long-press a rule menu to reorder after applying."),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun CategoryTargets(draft: TemplateDraft, options: List<Pair<String, String>>, onChange: (TemplateDraft) -> Unit) {
    val en = LocalAppLanguage.current == AppLanguage.EN
    var editing by remember(draft.categories) { mutableStateOf<RoutingCategory?>(null) }
    val category = editing
    if (category == null) {
        TextButton(onClick = { editing = draft.categories.firstOrNull() }) { Text(tr("单独设置各分类出站", "Customize destinations")) }
        return
    }
    DropdownField(tr("调整分类", "Category"), category.name, draft.categories.map { it.name to if (en) it.english else it.label },
        { editing = RoutingCategory.valueOf(it) })
    val choices = listOf("" to tr("跟随分类默认值", "Category default"), OutboundRefs.DIRECT to tr("直连", "Direct"),
        OutboundRefs.BLOCK to tr("拒绝", "Block")) + options
    DropdownField(tr("该分类出站", "Destination"), draft.overrides[category].orEmpty(), choices, { ref ->
        onChange(draft.copy(overrides = if (ref.isBlank()) draft.overrides - category else draft.overrides + (category to ref)))
    })
}

@Composable
private fun RulePreviewList(ui: UiState, batch: RoutingBatch, assets: RoutingAssets?, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val plan = batch.plan
    val count = batch.after.size
    val current = batch.expected.rules.size
    val title = plan?.template?.let { tr(it.label, it.english) } ?: if (batch.restore) tr("恢复点", "Saved snapshot") else tr("自选分类", "Custom selection")
    val extras = batch.requiredSrs - assets?.cachedSrs.orEmpty()
    val unavailable = batch.requiredGeo - assets?.geoTags.orEmpty()
    val target = batch.activeGroup?.takeIf { it.type != GroupType.FOLDER }?.name ?: batch.active?.name
    LazyColumn(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Text("$title · ${batch.engine.wire}", style = MaterialTheme.typography.titleMedium)
            if (plan == null) {
                InfoBanner(tr("将用恢复点的 $count 条规则替换当前 $current 条，包括之后的编辑。仅恢复规则，连接时会重新校验出站。",
                    "Replace all $current current rules, including later edits, with $count saved rules. Outbounds will be revalidated on connection."), tone = BannerTone.WARN)
            } else {
                Text(tr("共 $count 条 · 新增 ${plan.added.size} · 移除 ${plan.removedCount}",
                    "$count rules · ${plan.added.size} new · ${plan.removedCount} removed"), style = MaterialTheme.typography.bodyMedium)
                Text(tr("按顺序首次命中。当前出站为 ${target ?: "—"}。", "First match wins. Active outbound is ${target ?: "—"}."),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                if (plan.removedCount > 0) InfoBanner(tr("确认后会移除已有的非应用规则。", "Confirmation removes existing non-app rules."), tone = BannerTone.WARN)
                if (ui.hasRuleUndo) Text(tr("确认后更新唯一的规则恢复点。", "Applying replaces the previous undo point."), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (batch.settings.routeMode != RouteMode.RULE) item {
            InfoBanner(tr("当前为全局或直连模式。保存后需切回规则模式才会生效。", "Rules are inactive until you switch back to Rule mode."), tone = BannerTone.WARN)
        }
        if (batch.overlaps.isNotEmpty()) item {
            InfoBanner(tr("已有规则集重叠，排在前面的出站优先。", "Overlapping rule sets use the first matching outbound. ") + batch.overlaps.joinToString(), tone = BannerTone.WARN)
        }
        if (!batch.restore && assets == null) item {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else if (unavailable.isNotEmpty()) item {
            InfoBanner(tr("GeoIP / GeoSite 不可用 · ", "Unavailable GeoIP / GeoSite · ") + unavailable.joinToString(), tone = BannerTone.ERROR)
        } else if (extras.isNotEmpty()) item {
            val source = when {
                "geosite-gfw" !in extras -> "SagerNet"
                extras.size == 1 -> "MetaCubeX"
                else -> "MetaCubeX + SagerNet"
            }
            Text(tr("确认时从 $source 下载 ${extras.size} 个 sing-box 规则集。缺少任何一项都不会写入规则。",
                "Confirmation downloads ${extras.size} sing-box rule sets from $source. Missing files block the entire batch."),
                color = scheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        if (batch.settings.dns.fakeIp && batch.after.any { it.type == RuleType.GEOIP && it.enabled }) item {
            InfoBanner(tr("启用 FakeIP 时，Mihomo 与 Xray 不保证域名流量能命中 IP 规则。",
                "With FakeIP, domain traffic may miss IP rules on Mihomo and Xray."), tone = BannerTone.WARN)
        }
        itemsIndexed(batch.after) { index, rule ->
            val added = rule.id in batch.addedIds
            Surface(shape = MaterialTheme.shapes.medium, color = if (added) scheme.primaryContainer else scheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val status = when {
                        !rule.enabled -> tr(" · 已禁用", " · Disabled")
                        added -> tr(" · 新增", " · New")
                        else -> ""
                    }
                    val name = rule.name.ifBlank { rule.type.name }
                    Text("${index + 1}. $name$status", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.bodyMedium)
                    val prefix = if (rule.invert) "NOT " else ""
                    Text("$prefix${rule.type.name} · ${rule.value}", style = MaterialTheme.typography.bodySmall)
                    Text("→ " + outboundLabel(rule.outbound, ui), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
