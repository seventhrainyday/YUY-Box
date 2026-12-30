package com.yuybox.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataStatus
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.icons.YuyIcons
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.RoutingBatch
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.routingSnapshot
import com.yuybox.app.ui.theme.AppLanguage
import com.yuybox.app.ui.theme.FrostedGlass
import com.yuybox.app.ui.theme.LocalAppLanguage
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive

@Composable
internal fun RoutingTemplateDialog(ui: UiState, viewModel: MainViewModel, undo: Boolean, modifier: Modifier, onDismiss: () -> Unit) {
    val english = LocalAppLanguage.current == AppLanguage.EN
    var draft by remember { mutableStateOf(TemplateDraft()) }
    var alternate by remember { mutableStateOf(TemplateDraft(template = null)) }
    val updatingAssets = ui.geodataBusy || ui.ruleSetsBusy
    var assets by remember(updatingAssets, ui.geodataRevision) { mutableStateOf<RoutingAssets?>(null) }
    var preview by remember { mutableStateOf<RoutingBatch?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    val batch = preview
    val busy = ui.ruleBatchSaving
    LaunchedEffect(undo, updatingAssets, ui.geodataRevision) {
        if (!undo && updatingAssets) return@LaunchedEffect
        try {
            if (undo) preview = viewModel.undoRoutingPreview() else assets = viewModel.routingAssets()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (undo) {
                problem = if (english) "Cannot read the saved rules. No changes made." else "无法解密或读取恢复点，未更改规则"
            } else {
                val invalid = GeoDataStatus(GeoDataState.INVALID, detail = LogRedactor.redactThrowable(e))
                assets = RoutingAssets(emptySet(), emptySet(), invalid)
            }
        }
    }
    val data = assets
    val missing = if (batch != null && data != null) batch.requiredGeo - data.geoTags else emptySet()
    val policyError = remember(batch) { batch?.policyError() }
    val stale = batch != null && (batch.settings != ui.settings || batch.expected != ui.routingSnapshot())
    val canApply = !ui.ruleDataBusy && !stale && (undo || data != null) && policyError == null && missing.isEmpty()
    val scope = rememberCoroutineScope()
    var picker by remember { mutableStateOf<DestinationPicker?>(null) }
    val target = picker
    fun back() {
        when {
            busy -> return
            target != null -> picker = null
            batch != null && !undo -> { preview = null; problem = null }
            else -> onDismiss()
        }
    }
    BackHandler { back() }
    val editState = rememberSaveableStateHolder()
    val result = remember(draft, ui.rules, english, undo) {
        runCatching { if (undo) null else draft.plan(ui.rules, english) }
    }
    val plan = result.getOrNull()
    val error = when {
        busy -> null
        stale -> tr("数据已变化，请重新预览", "Data changed. Review again before applying.")
        missing.isNotEmpty() -> tr("请更新 Geo 数据或调整保留的路由和 DNS 规则", "Update geo data or review retained routing and DNS rules.")
        else -> policyError ?: problem ?: result.exceptionOrNull()?.message
    }
    Box(modifier, contentAlignment = Alignment.TopCenter) {
        Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    undo -> tr("恢复应用前的规则", "Restore previous rules")
                    batch != null -> tr("预览匹配顺序", "Review match order")
                    target?.category != null -> tr(target.category.label, target.category.english)
                    target != null -> if (target.automatic) tr("自动测速组", "Auto-test group") else tr("手动节点", "Manual node")
                    else -> tr("内置分流", "Built-in routing")
                }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                GlassCapsule {
                    IconButton(enabled = !busy, onClick = { if (target != null) back() else onDismiss() }) {
                        Icon(YuyIcons.Close, if (target != null) tr("取消选择", "Cancel selection") else tr("关闭", "Close"))
                    }
                }
            }
            if (target != null) {
                DestinationList(ui, draft, target) { ref ->
                    draft = draft.withTarget(target.category, ref)
                    problem = null
                    picker = null
                }
                return@Column
            }
            when {
                batch != null -> RulePreviewList(ui, batch, data, Modifier.weight(1f))
                undo -> Spacer(Modifier.weight(1f))
                else -> Box(Modifier.weight(1f)) {
                    editState.SaveableStateProvider("template-editor") {
                        TemplateEditor(ui, draft, data,
                            onUpdateGeo = { viewModel.updateGeoData(includeGfw = draft.template == RoutingTemplate.GFW, showFeedback = false) },
                            onSelectMode = { mode -> viewModel.updateSettings { it.withGeoDataMode(mode) } },
                            onSaveMirror = { origin -> viewModel.updateSettings { it.copy(geoDataMirror = origin) } },
                            onToggleHealth = { checked -> viewModel.updateSettings { it.copy(nodeHealthCheckEnabled = checked) } },
                            onChooseTarget = { picker = it },
                            onSwitchMode = {
                                val previous = draft
                                draft = alternate.copy(placement = previous.placement)
                                alternate = previous
                                problem = null
                            },
                            onChange = { draft = it; problem = null },
                        )
                    }
                }
            }
            FrostedGlass(Modifier.fillMaxWidth(), MaterialTheme.shapes.large) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error, maxLines = 4) }
                    if (busy) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Text(tr("正在准备规则集并验证出站…", "Preparing rule sets and checking outbounds…"), style = MaterialTheme.typography.bodySmall)
                    }
                    if (batch == null && !undo) {
                        if (error == null) {
                            val added = plan?.added?.size ?: 0
                            val total = plan?.after?.size ?: ui.rules.size
                            val removed = plan?.removedCount ?: 0
                            Text(when {
                                draft.needsTarget -> tr("请先选择节点或自动测速组", "Choose a node or auto-test group first")
                                plan == null -> tr("请选择分流分类", "Select categories to begin")
                                removed > 0 -> tr("将生成 $added 条规则 · 移除 $removed 条 · 共 $total 条", "$added new · $removed removed · $total total")
                                else -> tr("将生成 $added 条规则 · 应用后共 $total 条", "$added new rules · $total total after applying")
                            }, Modifier.testTag("routing-plan-count"), style = MaterialTheme.typography.labelLarge)
                        }
                        Button(modifier = Modifier.fillMaxWidth().testTag("routing-preview"),
                            enabled = !ui.ruleDataBusy && data != null && plan != null,
                            onClick = {
                                problem = null
                                if (plan != null) preview = runCatching { RoutingBatch.preview(ui, plan) }
                                    .getOrElse { problem = it.message; null }
                            }) {
                            Icon(YuyIcons.List, null, Modifier.size(20.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(tr("预览规则", "Preview rules"))
                        }
                    } else {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = !busy, onClick = { back() }) {
                                Text(if (undo) tr("取消", "Cancel") else tr("返回修改", "Edit"))
                            }
                            if (batch != null) Button(enabled = canApply, modifier = Modifier.testTag("routing-apply"), onClick = {
                                problem = null
                                viewModel.confirmRoutingBatch(batch) { message ->
                                    // The user can switch tabs while the ViewModel is verifying a batch.
                                    if (message == null) onDismiss()
                                    else if (scope.isActive) problem = message else viewModel.reportUiError(message)
                                }
                            }) { Text(if (undo) tr("确认恢复", "Restore") else tr("确认应用", "Apply")) }
                        }
                    }
                }
            }
        }
    }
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
            FrostedGlass(shape = MaterialTheme.shapes.medium, selected = added) {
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
