package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.SwitchDefaults
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.core.model.Ipv6Mode

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.yuybox.app.ui.components.AppIcon
import com.yuybox.app.ui.components.AppPickerDialog
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.GlassCardTone
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.SectionTitle
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.components.rememberReorderState
import com.yuybox.app.ui.components.reorderHandle
import com.yuybox.app.ui.state.AppRuleLogic
import com.yuybox.app.ui.state.DraftSrsResult
import com.yuybox.app.ui.state.InstalledApp
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.RouteFix
import com.yuybox.app.ui.state.RulePreflightResult
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.testRoutes
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.config.CapabilityStatus
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineCapabilities
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.RoutingCategory
import com.yuybox.core.config.RoutingTemplate
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleValues
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
private fun ruleTypeLabel(type: RuleType): String = when (type) {
    RuleType.DOMAIN -> tr("域名（完全匹配）", "Domain")
    RuleType.DOMAIN_SUFFIX -> tr("域名后缀", "Domain suffix")
    RuleType.DOMAIN_KEYWORD -> tr("域名关键词", "Domain keyword")
    RuleType.DOMAIN_REGEX -> tr("域名正则", "Domain regex")
    RuleType.IP_CIDR -> tr("IP / CIDR", "IP / CIDR")
    RuleType.PORT -> tr("端口 / 端口范围", "Port / range")
    RuleType.PROTOCOL -> tr("协议（嗅探）", "Protocol (sniffed)")
    RuleType.INBOUND -> tr("入站标签", "Inbound tag")
    RuleType.GEOSITE -> tr("Geosite 规则集", "Geosite rule-set")
    RuleType.GEOIP -> tr("GeoIP 规则集", "GeoIP rule-set")
    RuleType.PACKAGE -> tr("应用包名（按应用路由）", "App package name")
    RuleType.UID -> tr("应用 UID（按应用路由）", "App UID")
}

@Composable
private fun ruleValueHint(type: RuleType): String = when (type) {
    RuleType.DOMAIN -> "example.com"
    RuleType.DOMAIN_SUFFIX -> "example.com（匹配 example.com 与其子域）"
    RuleType.DOMAIN_KEYWORD -> "google"
    RuleType.DOMAIN_REGEX -> "\\.example\\.com$"
    RuleType.IP_CIDR -> "192.168.1.0/24, 2001:db8::/32"
    RuleType.PORT -> tr("80, 443, 8000-9000", "80, 443, 8000-9000")
    RuleType.PROTOCOL -> tr("tls, http, quic, dns, ssh 等", "tls, http, quic, dns, ssh…")
    RuleType.INBOUND -> "tun-in / mixed-in"
    RuleType.GEOSITE -> tr("常用：" + RuleSets.popularGeosite.take(6).joinToString(", "), "e.g. " + RuleSets.popularGeosite.take(6).joinToString(", "))
    RuleType.GEOIP -> "cn, us, jp…"
    RuleType.PACKAGE -> tr("com.example.app（多个用逗号或换行分隔）", "com.example.app (comma or newline separated)")
    RuleType.UID -> tr("例如 10123（多个用逗号分隔）", "e.g. 10123")
}

private fun compatMark(type: RuleType, engine: KernelEngine): String = when (EngineCapabilities.ruleType(engine, type).status) {
    CapabilityStatus.SUPPORTED -> "✅"
    CapabilityStatus.PARTIAL -> "🟡"
    CapabilityStatus.UNSUPPORTED -> "❌"
}

/** 三核兼容徽标：S=sing-box / M=Mihomo / X=Xray。 */
private fun ruleCompatBadge(type: RuleType): String =
    "S${compatMark(type, KernelEngine.SING_BOX)} M${compatMark(type, KernelEngine.MIHOMO)} X${compatMark(type, KernelEngine.XRAY)}"

@Composable
internal fun outboundLabel(ref: String, ui: UiState): String = when {
    ref == OutboundRefs.PROXY -> tr("PROXY · 当前节点", "PROXY · Active")
    ref == OutboundRefs.DIRECT -> tr("DIRECT · 直连", "DIRECT")
    ref == OutboundRefs.BLOCK -> tr("BLOCK · 拒绝", "BLOCK")
    ref == OutboundRefs.DNS -> tr("DNS 劫持（hijack-dns）", "DNS hijack")
    OutboundRefs.isProfile(ref) -> {
        val id = OutboundRefs.profileId(ref)
        ui.profiles.firstOrNull { it.id == id }?.let { "PROXY · " + it.name.ifBlank { id } }
            ?: tr("节点不存在 · $id", "Missing profile · $id")
    }
    OutboundRefs.isGroup(ref) -> {
        val id = OutboundRefs.groupId(ref)
        ui.groups.firstOrNull { it.id == id }?.let { tr("分组：", "Group: ") + it.name + when (it.type) {
            GroupType.SELECTOR -> tr("（选择组）", " (selector)")
            GroupType.URL_TEST -> tr("（自动测速组）", " (auto test)")
            GroupType.FOLDER -> tr("（文件夹，不能作为出站）", " (folder, invalid)")
            GroupType.CHAIN -> tr("（链式组）", " (chain)")
        } } ?: tr("分组：不存在（$id）", "Missing group: $id")
    }
    else -> ref.ifBlank { tr("（未指定出站）", "(no outbound)") }
}

@Composable
private fun RuleDestination(ref: String, ui: UiState) {
    val scheme = MaterialTheme.colorScheme
    val direct = ref == OutboundRefs.DIRECT
    val failed = when {
        OutboundRefs.isProfile(ref) -> ui.profiles.none { it.id == OutboundRefs.profileId(ref) && it.usable }
        OutboundRefs.isGroup(ref) -> ui.groups.none { it.id == OutboundRefs.groupId(ref) && it.type != GroupType.FOLDER }
        else -> ref !in OutboundRefs.validFixedRefs()
    }
    val (icon, background, ink) = when {
        failed -> Triple(YuyIcons.Warning, scheme.errorContainer, scheme.onErrorContainer)
        direct -> Triple(YuyIcons.Direct, Color(0xFF20C7A2).copy(alpha = .25f), scheme.onSurface)
        ref == OutboundRefs.BLOCK -> Triple(YuyIcons.Close, scheme.errorContainer, scheme.onErrorContainer)
        ref == OutboundRefs.DNS -> Triple(YuyIcons.Dns, scheme.secondaryContainer, scheme.onSecondaryContainer)
        else -> Triple(YuyIcons.Globe, scheme.primary, scheme.onPrimary)
    }
    Row(Modifier.background(background, RoundedCornerShape(LocalGlass.current.radius(7.dp))).padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Icon(icon, if (failed) tr("出站不可用", "Unavailable outbound") else null, Modifier.size(13.dp), tint = ink)
        Text(outboundLabel(ref, ui), color = ink, style = MaterialTheme.typography.labelSmall,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun RoutingScreen(
    ui: UiState,
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
    onOpenGeo: () -> Unit,
    onOpenInbound: () -> Unit,
) {
    var templateDialog by remember { mutableStateOf<Boolean?>(null) }
    var testing by remember { mutableStateOf(false) }
    var revealRule by remember { mutableStateOf<String?>(null) }
    var addRuleOpen by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<RouteRule?>(null) }
    var pendingDeleteRule by remember { mutableStateOf<RouteRule?>(null) }
    var appPickerOpen by remember { mutableStateOf(false) }
    var ruleFilter by remember { mutableStateOf("all") }
    var filterOpen by remember { mutableStateOf(false) }
    var moreOpen by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var showVpnSettings by remember { mutableStateOf(false) }
    var vpnMenuRequest by remember { mutableStateOf(0) }
    // 已安装应用列表：规则列表显示、规则选择器、VPN 分应用选择器共用一次读取结果。
    var installedApps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var appsLoadFailed by remember { mutableStateOf(false) }
    var appsLoadAttempt by remember { mutableStateOf(0) }
    LaunchedEffect(appsLoadAttempt) {
        appsLoadFailed = false
        val loaded = viewModel.installedAppsOrNull()
        installedApps = loaded
        appsLoadFailed = loaded == null
    }
    val sortedRules = remember(ui.rules) { ui.rules.sortedWith(compareBy({ it.sortOrder }, { it.id })) }
    val visibleRules = remember(sortedRules, ruleFilter) { filterRoutingRules(sortedRules, ruleFilter) }
    val canReorder = canReorderRules(ruleFilter, sortedRules.size)
    val listState = rememberLazyListState()
    val ignoredRulesBanner = ui.settings.routeMode != RouteMode.RULE && ui.rules.isNotEmpty()
    // 规则卡片在 LazyColumn 中的起始 item 下标（复用 Reorderable 需要绝对 LazyList 下标）。
    val ruleStartIndex = 2 + (if (ignoredRulesBanner) 1 else 0)
    val ruleReorderState = rememberReorderState { from, to ->
        val f = from - ruleStartIndex
        val t = to - ruleStartIndex
        if (canReorder && f in sortedRules.indices && t in sortedRules.indices && f != t) {
            val ids = sortedRules.map { it.id }.toMutableList()
            val moved = ids.removeAt(f)
            ids.add(t, moved)
            viewModel.reorderRules(ids)
        }
    }
    LaunchedEffect(sortedRules.map { it.id }, ruleFilter, ignoredRulesBanner) { ruleReorderState.cancel() }
    LaunchedEffect(showVpnSettings, vpnMenuRequest) {
        if (showVpnSettings) {
            // Empty lists still have one placeholder, followed by the global heading, settings and mode.
            listState.scrollToItem(ruleStartIndex + visibleRules.size.coerceAtLeast(1) + 3)
        }
    }
    // Keep the shared wallpaper, connection bar and four navigation tabs in the same window.
    templateDialog?.let { undo ->
        RoutingTemplateDialog(ui, viewModel, undo, modifier, onDismiss = { templateDialog = null })
        return
    }
    if (testing) {
        RoutingDiagnosticsScreen(
            ui, installedApps, appsLoadFailed, modifier,
            onRetryApps = { appsLoadAttempt++ },
            onTest = { targets, app, selfCheck -> viewModel.testRoutes(ui, targets, app, selfCheck) },
            onDismiss = { testing = false },
            onFix = { fix, number ->
                testing = false
                when (fix) {
                    RouteFix.GEO, RouteFix.SRS -> onOpenGeo()
                    RouteFix.INBOUND -> onOpenInbound()
                    RouteFix.NODES -> viewModel.selectScreen(AppScreen.PROFILES)
                    RouteFix.CONNECT -> viewModel.selectScreen(AppScreen.DASHBOARD)
                    RouteFix.LOGS -> viewModel.selectScreen(AppScreen.LOGS)
                    RouteFix.APP, RouteFix.RULES -> {
                        ruleFilter = "all"
                        val rule = number?.let { sortedRules.getOrNull(it - 1) }
                        revealRule = rule?.id
                        if (fix == RouteFix.APP) {
                            if (rule != null && !rule.unreadable) editingRule = rule
                            else { showVpnSettings = true; vpnMenuRequest++ }
                        }
                    }
                }
            },
        )
        return
    }
    LaunchedEffect(revealRule) {
        val id = revealRule ?: return@LaunchedEffect
        val index = visibleRules.indexOfFirst { it.id == id }
        if (index >= 0) listState.scrollToItem(ruleStartIndex + index)
        revealRule = null
    }
    LazyColumn(
        state = listState,
        modifier = modifier.testTag("routing-rules"),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "routing-header") {
            Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr("路由规则", "Routing rules"), fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(tr("共 ${ui.rules.size} 条规则 · 按顺序匹配", "${ui.rules.size} rules · matched in order"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                GlassCapsule { IconButton(onClick = { addRuleOpen = true }, modifier = Modifier.size(48.dp)) { Icon(YuyIcons.Add, tr("添加路由规则", "Add routing rule"), Modifier.size(28.dp)) } }
                Spacer(Modifier.width(10.dp))
                Box {
                    GlassCapsule { IconButton(onClick = { moreOpen = true }) { Icon(YuyIcons.MoreVert, tr("更多路由选项", "More routing options"), Modifier.rotate(90f)) } }
                    DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                        DropdownMenuItem(text = { Text(tr("规则兼容性说明", "Rule compatibility")) }, onClick = { showHelp = true; moreOpen = false })
                        DropdownMenuItem(text = { Text(tr("VPN 分应用设置", "Per-app VPN settings")) }, onClick = { showVpnSettings = true; vpnMenuRequest++; moreOpen = false })
                        DropdownMenuItem(text = { Text(tr("DNS 设置", "DNS settings")) }, onClick = { viewModel.selectScreen(AppScreen.DNS); moreOpen = false })
                    }
                }
            }
        }
        item(key = "rule-filters") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Keep the tools and filters in one lazy item so drag indices still map to rule rows.
                YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(0.dp), tone = GlassCardTone.RULE) {
                    val templates = RoutingTemplate.entries.size
                    val categories = RoutingCategory.entries.size
                    RoutingToolRow(
                        "routing-templates", YuyIcons.Article, tr("分流分类与模板", "Categories & templates"),
                        tr("$templates 模板 · $categories 分类", "$templates templates · $categories categories"),
                        enabled = !ui.ruleBatchSaving,
                    ) { templateDialog = false }
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp), color = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f))
                    RoutingToolRow(
                        "routing-diagnostics", YuyIcons.Speed, tr("分流规则测试", "Test routing rules"),
                        tr("三核模拟 · 一键自检", "Compare engines · Self-check"),
                        enabled = !ui.ruleBatchSaving,
                    ) { testing = true }
                }
                val filters = listOf(
                    "all" to tr("全部", "All"), "proxy" to tr("代理", "Proxy"),
                    "direct" to tr("直连", "Direct"), "other" to tr("其他出站", "Other outbounds"),
                    "disabled" to tr("已禁用", "Disabled"),
                )
                val counts = remember(sortedRules) { filters.associate { (key, _) -> key to filterRoutingRules(sortedRules, key).size } }
                val scheme = MaterialTheme.colorScheme
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    GlassCapsule(Modifier.weight(1f), shape = RoundedCornerShape(LocalGlass.current.radius(16.dp))) {
                        Row(Modifier.padding(3.dp)) {
                            filters.take(3).forEach { (key, label) ->
                                val selected = ruleFilter == key
                                Surface(
                                    modifier = Modifier.weight(1f).selectable(selected) { ruleFilter = key },
                                    shape = RoundedCornerShape(LocalGlass.current.radius(13.dp)),
                                    color = if (selected) scheme.surfaceContainerHighest.copy(alpha = .90f) else Color.Transparent,
                                ) {
                                    Text(
                                        "$label ${counts[key]}", Modifier.padding(vertical = 8.dp),
                                        textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (selected) scheme.primary else scheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Box {
                        GlassCapsule {
                            IconButton(onClick = { filterOpen = true }) {
                                Icon(YuyIcons.Tune, tr("筛选规则", "Filter rules"), tint = if (ruleFilter == "all") scheme.onSurface else scheme.primary)
                            }
                        }
                        DropdownMenu(expanded = filterOpen, onDismissRequest = { filterOpen = false }) {
                            filters.forEach { (key, label) ->
                                DropdownMenuItem(
                                    text = { Text("$label ${counts[key]}") },
                                    trailingIcon = { if (ruleFilter == key) Icon(YuyIcons.Check, null) },
                                    onClick = { ruleFilter = key; filterOpen = false },
                                )
                            }
                        }
                    }
                }
                if (ui.ruleBatchSaving) {
                    Text(tr("正在保存…", "Saving…"), style = MaterialTheme.typography.labelSmall)
                } else if (ui.hasRuleUndo) {
                    TextButton(onClick = { templateDialog = true }, modifier = Modifier.align(Alignment.End)) {
                        Text(tr("撤销模板", "Undo template"))
                    }
                }
                filters.drop(3).firstOrNull { it.first == ruleFilter }?.let { (_, label) ->
                    TextButton(onClick = { ruleFilter = "all" }) {
                        Text("$label · ${visibleRules.size}")
                        Icon(YuyIcons.Close, tr("清除筛选", "Clear filter"), Modifier.size(18.dp))
                    }
                }
            }
        }
        if (ui.settings.routeMode != RouteMode.RULE && ui.rules.isNotEmpty()) {
            item(key = "ignored-rules") {
                InfoBanner(
                    tr(
                        "当前是${if (ui.settings.routeMode == RouteMode.GLOBAL) "全局" else "直连"}模式：下面保存的 ${ui.rules.size} 条自定义规则本次不会生效，切换到「规则」模式后才会参与匹配。",
                        "Rules are inactive in this mode; switch to Rule mode to use the ${ui.rules.size} saved rules.",
                    ),
                    tone = BannerTone.WARN,
                )
            }
        }
        itemsIndexed(visibleRules, key = { _, rule -> "rule-${rule.id}" }) { index, rule ->
            val dragIndex = ruleStartIndex + index
            val isDragging = ruleReorderState.isDraggingIndex(dragIndex)
            val isTarget = ruleReorderState.isTargetIndex(dragIndex)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { translationY = if (isDragging) ruleReorderState.offsetY else 0f }
                    .zIndex(if (isDragging) 1f else 0f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f)) {
                    RuleCard(
                        rule = rule,
                        ui = ui,
                        apps = installedApps.orEmpty(),
                        dragHighlighted = isTarget || isDragging,
                        onEdit = { editingRule = rule },
                        onDelete = { pendingDeleteRule = rule },
                        onToggle = { enabled -> viewModel.setRuleEnabled(rule, enabled) },
                        canReorder = canReorder,
                        onUp = { viewModel.moveRule(rule.id, true) },
                        onDown = { viewModel.moveRule(rule.id, false) },
                        dragModifier = if (canReorder) Modifier.reorderHandle(ruleReorderState, dragIndex, listState) else Modifier,
                    )
                }
            }
        }
        if (visibleRules.isEmpty()) {
            item(key = "empty-rules") {
                YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(24.dp)) {
                    if (sortedRules.isEmpty() && ruleFilter == "all") {
                        Text(tr("暂无规则", "No rules"), style = MaterialTheme.typography.titleMedium)
                        Text(tr("点击右上角 + 添加路由规则", "Tap + above to add a routing rule"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(tr("没有符合筛选条件的规则", "No matching rules"), style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { ruleFilter = "all" }) { Text(tr("显示全部规则", "Show all rules")) }
                    }
                }
            }
        }
        item(key = "global-settings-title") { SectionTitle(tr("全局设置", "Global settings"), Modifier.padding(top = 6.dp)) }
        item(key = "global-settings") {
            YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)) {
                RoutingSettingRow(YuyIcons.Globe, tr("绕过大陆", "Bypass mainland China"), tr("中国大陆 IP / 域名直连", "Mainland China IPs / domains go direct"), Color(0xFF278AF1)) {
                    Switch(checked = ui.settings.bypassCn, onCheckedChange = { checked -> viewModel.updateSettings { it.copy(bypassCn = checked) } }, colors = routingSwitchColors())
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f))
                RoutingSettingRow(
                    YuyIcons.Tune, tr("IPv6 模式", "IPv6 mode"),
                    tr("在「我的 → TUN 与入站」修改", "Edit in Settings → TUN & inbounds"),
                    Color(0xFF9863E9), onClick = { viewModel.selectScreen(AppScreen.SETTINGS, openTunSettings = true) },
                ) {
                    val mode = when (ui.settings.ipv6Mode) {
                        Ipv6Mode.AUTO -> tr("自动", "Auto")
                        Ipv6Mode.ENABLED -> tr("开启", "On")
                        Ipv6Mode.DISABLED -> tr("关闭", "Off")
                        Ipv6Mode.PROXY_ONLY -> tr("仅代理（旧版）", "Proxy only (legacy)")
                    }
                    PillText(mode)
                    Text("  ›", fontSize = 25.sp)
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f))
                RoutingSettingRow(YuyIcons.List, tr("分应用代理", "Per-app VPN"), when {
                    !ui.settings.perAppVpnEnabled -> tr("未启用 · 选择应用", "Off · Choose apps")
                    ui.settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST -> tr("仅允许 ${ui.settings.perAppVpnPackages.size} 个应用", "Allow ${ui.settings.perAppVpnPackages.size} apps")
                    else -> tr("排除 ${ui.settings.perAppVpnPackages.size} 个应用", "Exclude ${ui.settings.perAppVpnPackages.size} apps")
                }, Color(0xFF1BB9C6), onClick = { showVpnSettings = !showVpnSettings }) {
                    IconButton(onClick = { showVpnSettings = !showVpnSettings }) { Text(if (showVpnSettings) "⌄" else "›", fontSize = 25.sp) }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .10f))
                RoutingSettingRow(YuyIcons.Dns, tr("DNS 设置", "DNS settings"), ui.settings.dns.remote.let { "${it.protocol.name} · ${it.host}" }, Color(0xFFEF8BA7), onClick = { viewModel.selectScreen(AppScreen.DNS) }) {
                    IconButton(onClick = { viewModel.selectScreen(AppScreen.DNS) }) { Text("›", fontSize = 25.sp) }
                }
            }
        }
        item(key = "mode") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("路由模式", "Route mode"), style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    RouteMode.values().forEach { mode ->
                        FilterChip(
                            selected = ui.settings.routeMode == mode,
                            onClick = { viewModel.updateSettings { it.copy(routeMode = mode) } },
                            label = {
                                Text(
                                    when (mode) {
                                        RouteMode.GLOBAL -> tr("全局", "Global")
                                        RouteMode.RULE -> tr("规则", "Rule")
                                        RouteMode.DIRECT -> tr("直连", "Direct")
                                    },
                                )
                            },
                        )
                    }
                }
                when (ui.settings.routeMode) {
                    RouteMode.GLOBAL -> InfoBanner(
                        tr(
                            "全局模式：自定义路由规则不生效，所有流量一律走当前节点。需要规则分流请切回「规则」模式。",
                            "Global mode ignores all custom routing rules; everything goes to the active profile.",
                        ),
                        tone = BannerTone.WARN,
                    )
                    RouteMode.DIRECT -> InfoBanner(
                        tr(
                            "直连模式：全部流量直接出网，路由规则不生效。",
                            "Direct mode: all traffic goes direct; routing rules are ignored.",
                        ),
                        tone = BannerTone.WARN,
                    )
                    RouteMode.RULE -> InfoBanner(
                        tr(
                            "规则模式：从上到下匹配，命中后按指定出站转发；都不命中时走当前节点。",
                            "Rule mode: rules are matched top-down; unmatched traffic uses the active profile.",
                        ),
                        tone = BannerTone.INFO,
                    )
                }
                Spacer(Modifier.height(6.dp))
                SwitchRow(
                    title = tr("绕过局域网", "Bypass LAN"),
                    subtitle = tr(
                        "私有 IP 段直连（仅在「规则」模式生效，排在用户规则之后；全局/直连模式不生成）",
                        "Private IP ranges go direct (rule mode only, after user rules)",
                    ),
                    checked = ui.settings.bypassLan,
                    onCheckedChange = { checked -> viewModel.updateSettings { it.copy(bypassLan = checked) } },
                )
            }
        }
        if (showVpnSettings) {
        item(key = "vpn-per-app-title") {
            SectionTitle(tr("VPN 分应用（隧道入口层）", "Per-app VPN (tunnel entry)"))
        }
        item(key = "vpn-per-app") {
            YuyCard(Modifier.fillMaxWidth()) {
                InfoBanner(
                    tr(
                        "这里是 VPN 隧道入口的 App 过滤（VpnService 的允许/排除列表），只决定哪些 App 的流量进入 VPN。进入之后走哪个出站，由上面的路由规则决定——两套机制互不替代，也不混为一谈。",
                        "This is the VPN entry filter (VpnService allow/disallow list): it only decides which apps enter the tunnel. Which outbound that traffic uses is controlled by the routing rules above.",
                    ),
                    tone = BannerTone.INFO,
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = tr("启用 VPN 分应用", "Enable per-app VPN"),
                    subtitle = tr("关闭时所有应用都进入 VPN（受系统限制的应用除外）", "When off, all apps enter the VPN"),
                    checked = ui.settings.perAppVpnEnabled,
                    onCheckedChange = { checked ->
                        viewModel.updateSettings { settings -> settings.copy(perAppVpnEnabled = checked) }
                    },
                )
                if (ui.settings.perAppVpnEnabled) {
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = ui.settings.perAppVpnMode == PerAppVpnMode.DENYLIST,
                            onClick = { viewModel.updateSettings { it.copy(perAppVpnMode = PerAppVpnMode.DENYLIST) } },
                            label = { Text(tr("排除所选 App", "Exclude selected")) },
                        )
                        FilterChip(
                            selected = ui.settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST,
                            onClick = { viewModel.updateSettings { it.copy(perAppVpnMode = PerAppVpnMode.ALLOWLIST) } },
                            label = { Text(tr("仅所选 App 进入", "Only selected")) },
                        )
                    }
                    Text(
                        if (ui.settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST) {
                            tr("白名单：只有勾选的应用进入 VPN（addAllowedApplication）。YUY-Box 自身在 sing-box 下进入隧道（用于出口检测/订阅更新）；在 Mihomo/Xray 下不加入白名单即被排除，自身流量直连，应用内出口检测显示直连出口。", "Allowlist: only checked apps enter the VPN (addAllowedApplication). Under sing-box, YUY-Box itself enters the tunnel (exit check/subscription updates); under Mihomo/Xray it is excluded, its own traffic is direct, and the in-app exit check shows the direct exit.")
                        } else {
                            tr("黑名单：勾选的应用绕过 VPN（addDisallowedApplication），其余应用进入 VPN。YUY-Box 自身在 sing-box 下留在 VPN 内；在 Mihomo/Xray 下显式排除，自身流量直连，应用内出口检测显示直连出口。", "Denylist: checked apps bypass the VPN (addDisallowedApplication). Under sing-box YUY-Box itself stays in the VPN; under Mihomo/Xray it is explicitly excluded, its own traffic is direct, and the in-app exit check shows the direct exit.")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    val vpnAppDisplays = remember(ui.settings.perAppVpnPackages, installedApps) {
                        AppRuleLogic.packageDisplays(ui.settings.perAppVpnPackages, installedApps.orEmpty())
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            tr("已选择 ${ui.settings.perAppVpnPackages.size} 个应用", "${ui.settings.perAppVpnPackages.size} apps selected"),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = { appPickerOpen = true }) {
                            Text(tr("选择应用", "Choose apps"))
                        }
                        if (ui.settings.perAppVpnPackages.isNotEmpty()) {
                            Spacer(Modifier.width(6.dp))
                            OutlinedButton(
                                onClick = {
                                    // 只清空分应用包名列表；enabled / mode 保持不变。
                                    viewModel.updateSettings { it.copy(perAppVpnPackages = emptyList()) }
                                },
                            ) {
                                Text(tr("清除", "Clear"))
                            }
                        }
                    }
                    if (vpnAppDisplays.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        val notInstalledSuffix = tr("（未安装/已卸载）", " (not installed)")
                        val vpnAppSummary = vpnAppDisplays.take(4).joinToString(", ") { display ->
                            if (display.app == null && installedApps != null) {
                                display.primary + notInstalledSuffix
                            } else {
                                display.primary
                            }
                        } + if (vpnAppDisplays.size > 4) " …" else ""
                        Text(
                            vpnAppSummary,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (ui.settings.perAppVpnPackages.isEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        InfoBanner(
                            if (ui.settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST) {
                                tr(
                                    "白名单为空 ≠ 全部应用：空列表会阻断所有 App 进入 VPN，连接前会明确报错中止。请至少选择一个应用。",
                                    "An empty allowlist is NOT all apps: it blocks every app and connecting is refused with an explicit error. Select at least one app.",
                                )
                            } else {
                                tr("尚未选择应用：黑名单为空时不会排除任何应用（所有应用进入 VPN）。", "No apps selected: nothing is excluded (all apps enter the VPN).")
                            },
                            tone = BannerTone.WARN,
                        )
                    }
                }
            }
        }
        }
        if (ui.settings.serviceMode == com.yuybox.core.model.ServiceMode.PROXY_ONLY) {
            item(key = "proxy-only-note") {
                InfoBanner(
                    tr(
                        "当前为「仅代理」模式：没有 VPN 隧道，VPN 分应用设置不会生效；本地 SOCKS/HTTP 入站仍可用。",
                        "Proxy-only mode has no VPN tunnel, so per-app VPN has no effect; the local SOCKS/HTTP inbound still works.",
                    ),
                    tone = BannerTone.WARN,
                )
            }
        }
    }

    if (showHelp) {
        AlertDialog(onDismissRequest = { showHelp = false }, title = { Text(tr("规则兼容性说明", "Rule compatibility")) }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
            InfoBanner(
                tr(
                    "在规则模式下，三个内核都按顺序为进入 VPN 的应用流量选择节点、直连或阻断。无法确认连接归属时会阻断该连接。",
                    "In Rule mode all engines route VPN traffic in order to a node, direct connection or block action. Connections with an unknown owner are blocked.",
                ),
                tone = BannerTone.INFO,
            )
            }
        }, confirmButton = { TextButton(onClick = { showHelp = false }) { Text(tr("知道了", "OK")) } })
    }

    if (addRuleOpen || editingRule != null) {
        RuleEditorDialog(
            initial = editingRule,
            ui = ui,
            apps = installedApps,
            appsLoadFailed = appsLoadFailed,
            onRetryApps = { appsLoadAttempt += 1 },
            onPreflight = { rule -> viewModel.preflightRule(rule) },
            onDownloadGeoData = { includeGfw -> viewModel.updateGeoData(includeGfw = includeGfw) },
            onDownloadSrs = viewModel::downloadDraftSrs,
            geodataBusy = ui.geodataBusy,
            onDismiss = {
                addRuleOpen = false
                editingRule = null
            },
            onSave = { rule ->
                viewModel.saveRule(rule)
                addRuleOpen = false
                editingRule = null
            },
        )
    }
    pendingDeleteRule?.let { rule ->
        AlertDialog(
            onDismissRequest = { pendingDeleteRule = null },
            title = { Text(tr("删除路由规则", "Delete routing rule")) },
            text = {
                Text(
                    tr(
                        "确认删除这条规则（${ruleTypeLabel(rule.type)}：${rule.value.take(80)}）？删除后若有连接会自动重载。",
                        "Delete this rule (${ruleTypeLabel(rule.type)}: ${rule.value.take(80)})? Connected sessions reload automatically.",
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteRule(rule.id)
                    pendingDeleteRule = null
                }) { Text(tr("删除", "Delete")) }
            },
            dismissButton = { TextButton(onClick = { pendingDeleteRule = null }) { Text(tr("取消", "Cancel")) } },
        )
    }
    if (appPickerOpen) {
        AppPickerDialog(
            title = tr("选择应用（VPN 分应用）", "Choose apps (per-app VPN)"),
            apps = installedApps,
            initialSelectedPackages = ui.settings.perAppVpnPackages.toSet(),
            uidMode = false,
            loadFailed = appsLoadFailed,
            onRetry = { appsLoadAttempt += 1 },
            onDismiss = { appPickerOpen = false },
            onApply = { packages ->
                appPickerOpen = false
                viewModel.updateSettings { it.copy(perAppVpnPackages = packages.sorted()) }
            },
            footerNote = tr(
                "YUY-Box 自身不在列表中：sing-box 下留在 VPN 内；Mihomo/Xray 下自身流量直连，出口检测测到的是直连出口。",
                "YUY-Box itself is not listed: it stays inside the VPN under sing-box; under Mihomo/Xray its own traffic is direct and the exit check shows the direct exit.",
            ),
        )
    }
}

@Composable
private fun RoutingToolRow(
    tag: String, icon: ImageVector, title: String, subtitle: String, enabled: Boolean, onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 68.dp).testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(42.dp).background(scheme.primaryContainer, RoundedCornerShape(LocalGlass.current.radius(14.dp))),
            contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = scheme.onPrimaryContainer, modifier = Modifier.size(25.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        Text("›", color = scheme.primary, fontSize = 26.sp)
    }
}

internal fun canReorderRules(filter: String, total: Int): Boolean = filter == "all" && total > 1

/** Filtering changes presentation only; persisted match priority remains unchanged. */
internal fun filterRoutingRules(rules: List<RouteRule>, filter: String): List<RouteRule> = when (filter) {
    "proxy" -> rules.filter { it.outbound == OutboundRefs.PROXY || OutboundRefs.isProfile(it.outbound) || OutboundRefs.isGroup(it.outbound) }
    "direct" -> rules.filter { it.outbound == OutboundRefs.DIRECT }
    "disabled" -> rules.filter { !it.enabled && !it.unreadable }
    "other" -> rules.filter { it.outbound != OutboundRefs.PROXY && it.outbound != OutboundRefs.DIRECT && !OutboundRefs.isProfile(it.outbound) && !OutboundRefs.isGroup(it.outbound) }
    else -> rules
}

@Composable
private fun routingSwitchColors() = SwitchDefaults.colors(
    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
    checkedTrackColor = MaterialTheme.colorScheme.primary,
    checkedBorderColor = LocalGlass.current.outline(MaterialTheme.colorScheme, selected = true),
    uncheckedThumbColor = Color.White,
    uncheckedTrackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = .18f),
    uncheckedBorderColor = Color.Transparent,
)

@Composable
private fun RoutingSettingRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    tint: Color,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit,
) {
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(Brush.linearGradient(listOf(tint.copy(alpha = .40f), tint)), RoundedCornerShape(LocalGlass.current.radius(13.dp))), contentAlignment = Alignment.Center) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        trailing()
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RuleCard(
    rule: RouteRule,
    ui: UiState,
    apps: List<InstalledApp>,
    dragHighlighted: Boolean = false,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggle: (Boolean) -> Unit,
    canReorder: Boolean,
    onUp: () -> Unit,
    onDown: () -> Unit,
    dragModifier: Modifier = Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val appRule = rule.type == RuleType.PACKAGE || rule.type == RuleType.UID
    val appDisplays = remember(rule.value, rule.type, apps) { if (appRule) AppRuleLogic.ruleDisplays(rule.value, rule.type, apps) else emptyList() }
    val firstApp = appDisplays.firstOrNull()
    val scheme = MaterialTheme.colorScheme
    YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 8.dp, bottom = 10.dp), selected = dragHighlighted, tone = GlassCardTone.RULE) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Editing, toggling and dragging occupy sibling hit regions. A drag never reaches onEdit.
            val edit = if (rule.unreadable) Modifier else Modifier.clickable(onClick = onEdit)
            Row(Modifier.weight(1f).then(edit), verticalAlignment = Alignment.CenterVertically) {
                val app = firstApp?.app
                if (app != null) {
                    AppIcon(app.packageName, firstApp?.primary ?: app.packageName, size = 40.dp)
                } else {
                    Box(Modifier.size(40.dp).background(Brush.linearGradient(listOf(scheme.primary.copy(alpha = .65f), scheme.primary)), RoundedCornerShape(LocalGlass.current.radius(13.dp))), contentAlignment = Alignment.Center) { Icon(if (appRule) YuyIcons.List else YuyIcons.Tune, null, tint = scheme.onPrimary, modifier = Modifier.size(28.dp)) }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(rule.name.ifBlank { firstApp?.primary ?: rule.value.ifBlank { rule.type.name } }, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        PillText(rule.type.name, container = scheme.primary.copy(alpha = .10f), content = scheme.primary)
                        if (!rule.unreadable) RuleDestination(rule.outbound, ui)
                    }
                    val shared = appDisplays.filter { it.sharedUid }.joinToString(", ") { it.token }
                    if (shared.isNotEmpty()) Text(tr("共享 UID · ", "Shared UID · ") + shared,
                        color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)

                    if (rule.invert || rule.unreadable || !rule.enabled) {
                        Text(when { rule.unreadable -> tr("数据无法解密 · 已保留", "Unreadable data · preserved"); rule.invert -> "NOT · ${rule.value}"; else -> tr("已禁用", "Disabled") }, color = if (rule.unreadable) scheme.error else scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    if (appDisplays.size > 1) {
                        val more = appDisplays.size - 1
                        val message = if (rule.type == RuleType.UID) tr("另 $more 个 UID", "+$more UIDs")
                            else tr("另 $more 个应用", "+$more apps")
                        Text(message, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.width(4.dp))
            Switch(checked = rule.enabled && !rule.unreadable, onCheckedChange = onToggle, enabled = !rule.unreadable, colors = routingSwitchColors())
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = dragModifier.width(40.dp)) { Icon(YuyIcons.MoreVert, if (canReorder) tr("规则操作；长按拖动排序", "Rule actions; long-press to reorder") else tr("规则操作", "Rule actions"), tint = scheme.onSurfaceVariant) }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(text = { Text(tr("编辑规则", "Edit rule")) }, enabled = !rule.unreadable, onClick = { menuOpen = false; onEdit() })
                    if (!canReorder && ui.rules.size > 1) DropdownMenuItem(text = { Text(tr("显示全部规则后可排序", "Show all rules to reorder")) }, enabled = false, onClick = {})
                    if (canReorder) {
                        DropdownMenuItem(text = { Text(tr("上移", "Move up")) }, onClick = { menuOpen = false; onUp() })
                        DropdownMenuItem(text = { Text(tr("下移", "Move down")) }, onClick = { menuOpen = false; onDown() })
                    }
                    DropdownMenuItem(text = { Text(tr("删除规则", "Delete rule"), color = scheme.error) }, onClick = { menuOpen = false; onDelete() })
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RuleEditorDialog(
    initial: RouteRule?,
    ui: UiState,
    apps: List<InstalledApp>?,
    appsLoadFailed: Boolean,
    onRetryApps: () -> Unit,
    onPreflight: (RouteRule) -> RulePreflightResult,
    onDownloadGeoData: (Boolean) -> Unit,
    onDownloadSrs: suspend (RouteRule) -> DraftSrsResult,
    geodataBusy: Boolean,
    onDismiss: () -> Unit,
    onSave: (RouteRule) -> Unit,
) {
    val editorKey = initial?.id ?: ""
    var type by remember(editorKey) { mutableStateOf(initial?.type ?: RuleType.DOMAIN_SUFFIX) }
    var value by remember(editorKey) { mutableStateOf(initial?.value ?: "") }
    var name by remember(editorKey) { mutableStateOf(initial?.name ?: "") }
    var outbound by remember(editorKey) { mutableStateOf(initial?.outbound ?: OutboundRefs.PROXY) }
    var invert by remember(editorKey) { mutableStateOf(initial?.invert ?: false) }
    var enabled by remember(editorKey) { mutableStateOf(initial?.enabled ?: true) }
    var error by remember(editorKey) { mutableStateOf<String?>(null) }
    var appPickerOpen by remember(editorKey) { mutableStateOf(false) }
    var preflight by remember(editorKey) { mutableStateOf<RulePreflightResult?>(null) }
    var pendingSave by remember(editorKey) { mutableStateOf<RouteRule?>(null) }
    var checking by remember(editorKey) { mutableStateOf<RouteRule?>(null) }
    val latestUi by rememberUpdatedState(ui)
    // 当前内核（与连接时同一 EngineSelection 口径），用于标注/置灰不支持项与三核兼容徽标。
    val currentEngine = EngineSelection.resolve(
        ConfigRequest(
            profiles = ui.profiles,
            groups = ui.groups,
            rules = emptyList(),
            selectedProfileId = ui.settings.selectedProfileId,
            settings = ui.settings,
        ),
    )
    val typeCap = EngineCapabilities.ruleType(currentEngine, type)
    val invertCap = EngineCapabilities.ruleInvert(currentEngine)
    val dnsOutboundDisabled = EngineCapabilities.ruleOutboundDns(currentEngine).status == CapabilityStatus.UNSUPPORTED
    val unsupportedTypes = RuleType.values()
        .filter { EngineCapabilities.ruleType(currentEngine, it).status == CapabilityStatus.UNSUPPORTED }
        .map { it.name }
        .toSet()
    val proxyLabel = tr("当前节点（proxy）", "Active profile (proxy)")
    val directLabel = tr("直连（direct）", "Direct")
    val blockLabel = tr("阻断（block）", "Block")
    val dnsLabel = tr("DNS 劫持（dns）", "DNS hijack")
    val profilePrefix = tr("节点：", "Profile: ")
    val groupPrefix = tr("分组：", "Group: ")
    val missingPrefix = tr("⚠ 当前引用已失效：", "⚠ Missing reference: ")
    val outboundOptions = mutableListOf(
        OutboundRefs.PROXY to proxyLabel,
        OutboundRefs.DIRECT to directLabel,
        OutboundRefs.BLOCK to blockLabel,
        OutboundRefs.DNS to if (dnsOutboundDisabled) dnsLabel + tr("（当前内核不支持）", " (unsupported on current engine)") else dnsLabel,
    )
    ui.profiles.filter { it.usable }.forEach { profile ->
        outboundOptions += OutboundRefs.profile(profile.id) to (profilePrefix + profile.name)
    }
    ui.groups.filter { it.type != GroupType.FOLDER }.forEach { group ->
        outboundOptions += OutboundRefs.group(group.id) to (groupPrefix + group.name)
    }
    if (outbound.isNotBlank() && outboundOptions.none { it.first == outbound }) {
        outboundOptions += outbound to (missingPrefix + outbound)
    }
    val valueRequiredMsg = tr("请填写匹配值", "Value is required")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) tr("添加路由规则", "Add routing rule") else tr("编辑路由规则", "Edit routing rule")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                DropdownField(
                    label = tr("匹配类型（S=sing-box M=Mihomo X=Xray）", "Match type (S=sing-box M=Mihomo X=Xray)"),
                    value = type.name,
                    options = RuleType.values().map { it.name to (ruleTypeLabel(it) + " · " + ruleCompatBadge(it)) },
                    onSelect = { type = RuleType.valueOf(it) },
                    disabledValues = unsupportedTypes,
                )
                Spacer(Modifier.height(4.dp))
                when (typeCap.status) {
                    CapabilityStatus.UNSUPPORTED -> InfoBanner(
                        tr(
                            "当前内核 ${currentEngine.wire} 不支持该规则类型：${typeCap.detail}。保存前预检会拦截。",
                            "Current engine ${currentEngine.wire} does not support this rule type: ${typeCap.detail}. Preflight blocks saving.",
                        ),
                        tone = BannerTone.WARN,
                    )
                    CapabilityStatus.PARTIAL -> InfoBanner(
                        tr(
                            "当前内核 ${currentEngine.wire} 对该规则类型部分支持：${typeCap.detail}",
                            "Current engine ${currentEngine.wire} partially supports this rule type: ${typeCap.detail}",
                        ),
                        tone = BannerTone.INFO,
                    )
                    CapabilityStatus.SUPPORTED -> Unit
                }
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = name,
                    onValueChange = { name = it },
                    label = tr("规则名称（可选）", "Rule name (optional)"),
                    singleLine = true,
                )
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = value,
                    onValueChange = { value = it },
                    label = if (type == RuleType.DOMAIN_REGEX) {
                        tr("匹配值（每条正则写一行，逗号不拆分）", "Value (one regex per line; commas are not separators)")
                    } else {
                        tr("匹配值（多个用逗号或换行分隔）", "Value (comma or newline separated)")
                    },
                    hint = ruleValueHint(type),
                    singleLine = false,
                )
                if (type == RuleType.DOMAIN_REGEX) {
                    Spacer(Modifier.height(4.dp))
                    InfoBanner(
                        tr(
                            "正则按 RE2 子集校验：不支持环视（lookahead/lookbehind）、反向引用与占有量词。正则内的逗号（如 a{1,3}）不会被拆成多条。",
                            "Regex uses the RE2 subset: no lookahead/lookbehind, backreferences or possessive quantifiers. Commas inside a regex (e.g. a{1,3}) are not split.",
                        ),
                        tone = BannerTone.INFO,
                    )
                }
                if (type == RuleType.PACKAGE || type == RuleType.UID) {
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(
                        onClick = { appPickerOpen = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(YuyIcons.List, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(tr("从应用列表选择", "Choose from installed apps"))
                    }
                    Spacer(Modifier.height(4.dp))
                    when {
                        appsLoadFailed -> InfoBanner(
                            tr(
                                "已安装应用读取失败，仍可直接在上方手动输入包名/UID。",
                                "Could not load installed apps; you can still type packages/UIDs above.",
                            ),
                            tone = BannerTone.WARN,
                        )
                        apps == null -> Text(
                            tr("正在读取已安装应用…仍可手动输入。", "Loading installed apps… manual input still works."),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        else -> Text(
                            tr(
                                "勾选后自动填入；只替换已安装应用对应的值，手动输入的其他内容会保留。",
                                "Selections are filled in automatically; only installed-app values are replaced, manual entries are kept.",
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                if (type == RuleType.PACKAGE) {
                    Spacer(Modifier.height(4.dp))
                    InfoBanner(
                        tr(
                            "包名必须对应当前用户已安装的唯一应用。若多个应用共享 UID，请确认是否要用 UID 规则同时匹配它们。",
                            "The package must have a unique UID for the current user. A UID rule matches every app sharing that UID.",
                        ),
                        tone = BannerTone.INFO,
                    )
                }
                if (type == RuleType.UID) {
                    Spacer(Modifier.height(4.dp))
                    InfoBanner(
                        tr(
                            "UID 规则会同时匹配共享该 UID 的所有应用。应用重装后请核对 UID。",
                            "A UID rule matches all apps sharing that UID. Check the UID again after reinstalling an app.",
                        ),
                        tone = BannerTone.WARN,
                    )
                }
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("命中后发往", "Then send to"),
                    value = outbound,
                    options = outboundOptions,
                    onSelect = { outbound = it },
                    disabledValues = if (dnsOutboundDisabled) setOf(OutboundRefs.DNS) else emptySet(),
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    tr("取反（匹配不满足时命中）", "Invert match"),
                    checked = invert,
                    onCheckedChange = { invert = it },
                    enabled = invertCap.status != CapabilityStatus.UNSUPPORTED,
                    subtitle = if (invertCap.status == CapabilityStatus.UNSUPPORTED) {
                        tr("当前内核 ${currentEngine.wire} 不支持取反：${invertCap.detail}", "Current engine ${currentEngine.wire} does not support invert: ${invertCap.detail}")
                    } else null,
                )
                if (invert) {
                    InfoBanner(
                        tr(
                            "风险提示：取反规则会命中所有「不满足条件」的流量（范围可能远大于预期），请确认出站目标正确；部分内核不支持取反，保存前预检会拦截。",
                            "Risk: an inverted rule matches ALL traffic that does not match the condition (often far broader than expected). Confirm the outbound; some engines do not support invert and preflight will block it.",
                        ),
                        tone = BannerTone.WARN,
                    )
                }
                SwitchRow(tr("启用该规则", "Enable"), checked = enabled, onCheckedChange = { enabled = it })
                InfoBanner(
                    tr(
                        "文件夹分组不能作为出站；规则引用不存在的节点/分组时，连接前会直接报错拦截。",
                        "Folder groups cannot be outbounds; references to missing profiles/groups are rejected before connecting.",
                    ),
                    tone = BannerTone.INFO,
                )
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = checking == null, onClick = {
                // 保存前规范化（去重、域名小写、去首尾点；DOMAIN_REGEX 按行保留逗号），并跑 EngineValidator 单规则预检。
                if (checking != null) return@TextButton
                val normalized = RuleValues.normalize(type, value)
                if (normalized.isBlank()) {
                    error = valueRequiredMsg
                    return@TextButton
                }
                error = null
                checking = (initial ?: RouteRule(id = "", type = type, value = normalized)).copy(
                    type = type,
                    value = normalized,
                    name = name.trim(),
                    outbound = outbound,
                    invert = invert,
                    enabled = enabled,
                )
            }) { Text(tr("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
    // Reading installed rule sets can hash and validate files. Keep the editor modal until it finishes.
    checking?.let { candidate ->
        val failed = tr("预检失败，未保存，请重试", "Preflight failed. Nothing was saved. Please retry.")
        val stale = tr("配置已变化，请重新预检", "Configuration changed. Run preflight again.")
        LaunchedEffect(candidate) {
            val result = try {
                withContext(Dispatchers.IO) { onPreflight(candidate) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (checking !== candidate) return@LaunchedEffect
            checking = null
            val current = latestUi
            when {
                current.locked || current.settingsUnreadable || result == null -> error = failed
                ui.settings != current.settings || ui.rules != current.rules || ui.groups != current.groups ||
                    ui.profiles != current.profiles || ui.geodataRevision != current.geodataRevision -> error = stale
                result.messages.isEmpty() -> onSave(candidate)
                else -> {
                    pendingSave = candidate
                    preflight = result
                }
            }
        }
        AlertDialog(
            onDismissRequest = { checking = null },
            title = { Text(tr("正在预检规则…", "Checking rule…")) },
            confirmButton = { TextButton(onClick = { checking = null }) { Text(tr("取消", "Cancel")) } },
        )
    }
    // 保存前预检弹窗：error 阻断保存（不再「保存成功 reload 才爆」），warning 允许确认后保存。
    preflight?.let { result ->
        val preflightErrors = EngineCapabilities.errorsOf(result.messages)
        val geodataMissing = result.messages.any { it.code == "ERROR_GEODATA_MISSING" || it.code == "GEODATA_MISSING" }
        val srsMissing = result.engine == KernelEngine.SING_BOX && preflightErrors.any { it.code == "ERROR_RULESET_MISSING" }
        var downloading by remember(result) { mutableStateOf(false) }
        var srsResult by remember(result) { mutableStateOf<DraftSrsResult?>(null) }
        if (downloading) {
            LaunchedEffect(result, ui.locked) {
                val rule = pendingSave
                srsResult = if (ui.locked || rule == null) DraftSrsResult.STALE else onDownloadSrs(rule)
                downloading = false
            }
        }
        val ready = srsResult == DraftSrsResult.READY
        AlertDialog(
            onDismissRequest = { preflight = null },
            title = {
                Text(
                    if (ready) {
                        tr("规则集已就绪", "Rule sets ready")
                    } else if (preflightErrors.isNotEmpty()) {
                        tr("预检未通过，不能保存", "Preflight failed — cannot save")
                    } else {
                        tr("兼容性提示", "Compatibility warning")
                    },
                )
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(
                        tr("当前内核：${result.engine.wire}", "Current engine: ${result.engine.wire}"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(6.dp))
                    result.messages.forEach { message ->
                        if (ready && message.code == "ERROR_RULESET_MISSING") return@forEach
                        val isError = EngineCapabilities.isError(message)
                        Text(
                            text = (if (isError) "❌ " else "⚠ ") + message.message +
                                if (message.hint.isNotBlank()) "\n    " + message.hint else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    if (srsMissing && !ready) {
                        OutlinedButton(
                            onClick = {
                                srsResult = null
                                downloading = true
                            },
                            enabled = !downloading && !ui.ruleSetsBusy && !geodataBusy && !ui.ruleBatchSaving &&
                                ui.settingsLoaded && !ui.locked && !ui.settingsUnreadable,
                            modifier = Modifier.fillMaxWidth().testTag("rule-draft-download-srs"),
                        ) {
                            val mode = geoModeName(ui.settings.geoDataMode)
                            Text(if (downloading) tr("正在下载并校验…", "Downloading and verifying…") else
                                tr("下载本条规则所需 SRS · $mode", "Download SRS for this rule · $mode"))
                        }
                    }
                    srsResult?.let { status ->
                        Text(when (status) {
                            DraftSrsResult.READY -> tr("校验通过，尚未保存。请返回再点保存。", "Verified. Return to the editor and tap Save to apply.")
                            DraftSrsResult.BUSY -> tr("正在更新其他规则数据，请稍后重试。", "Another update is running. Retry later.")
                            DraftSrsResult.STALE -> tr("设置或连接状态已变化，请重新预检。", "Settings or connection changed. Check the rule again.")
                            DraftSrsResult.FAILED -> tr("下载或校验失败，请检查规则集名称和更新通道后重试。", "Download or verification failed. Check the name and update route, then retry.")
                        }, color = if (ready) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                    }
                    if (geodataMissing) {
                        Spacer(Modifier.height(4.dp))
                        OutlinedButton(
                            onClick = {
                                preflight = null
                                onDownloadGeoData(result.includeGfw)
                            },
                            enabled = !geodataBusy && !ui.ruleSetsBusy && ui.settingsLoaded && !ui.locked && !ui.settingsUnreadable,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                if (geodataBusy) {
                                    tr("正在下载 GeoIP/GeoSite 数据…", "Downloading GeoIP/GeoSite data…")
                                } else if (result.includeGfw) {
                                    tr("更新 GeoIP/GeoSite + GFW", "Update GeoIP/GeoSite + GFW")
                                } else {
                                    tr("一键下载 GeoIP/GeoSite 数据", "One-tap download GeoIP/GeoSite data")
                                },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                if (preflightErrors.isEmpty()) {
                    TextButton(onClick = {
                        preflight = null
                        pendingSave?.let { onSave(it) }
                    }) { Text(tr("仍要保存", "Save anyway")) }
                } else {
                    TextButton(onClick = { preflight = null }) { Text(tr("返回修改", "Back")) }
                }
            },
            dismissButton = { TextButton(onClick = { preflight = null }) { Text(tr("取消", "Cancel")) } },
        )
    }
    if (appPickerOpen) {
        AppPickerDialog(
            title = if (type == RuleType.UID) {
                tr("选择应用（写入 UID）", "Choose apps (write UID)")
            } else {
                tr("选择应用（写入包名）", "Choose apps (write package name)")
            },
            apps = apps,
            initialSelectedPackages = AppRuleLogic.selectedPackages(value, type, apps.orEmpty()),
            uidMode = type == RuleType.UID,
            loadFailed = appsLoadFailed,
            onRetry = onRetryApps,
            onDismiss = { appPickerOpen = false },
            onApply = { packages ->
                value = AppRuleLogic.mergeSelection(value, type, packages, apps.orEmpty())
                appPickerOpen = false
            },
            footerNote = tr(
                "只替换已安装应用对应的值，手动输入的其他内容会保留。",
                "Only installed-app values are replaced; other manual entries are kept.",
            ),
        )
    }
}
