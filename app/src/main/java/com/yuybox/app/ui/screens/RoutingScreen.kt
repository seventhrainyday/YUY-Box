package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yuybox.app.ui.components.AppIcon
import com.yuybox.app.ui.components.AppPickerDialog
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.SectionTitle
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.AppRuleLogic
import com.yuybox.app.ui.state.InstalledApp
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleSets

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

@Composable
private fun outboundLabel(ref: String, ui: UiState): String = when {
    ref == OutboundRefs.PROXY -> tr("当前节点（proxy）", "Active profile (proxy)")
    ref == OutboundRefs.DIRECT -> tr("直连（direct）", "Direct")
    ref == OutboundRefs.BLOCK -> tr("阻断（block）", "Block")
    ref == OutboundRefs.DNS -> tr("DNS 劫持（hijack-dns）", "DNS hijack")
    OutboundRefs.isProfile(ref) -> {
        val id = OutboundRefs.profileId(ref)
        ui.profiles.firstOrNull { it.id == id }?.let { tr("节点：", "Profile: ") + it.name } ?: tr("节点：不存在（$id）", "Missing profile: $id")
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
fun RoutingScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    var addRuleOpen by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<RouteRule?>(null) }
    var appPickerOpen by remember { mutableStateOf(false) }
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
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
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
                    subtitle = tr("私有 IP 段直连（在用户规则之后匹配）", "Private IP ranges go direct (after user rules)"),
                    checked = ui.settings.bypassLan,
                    onCheckedChange = { checked -> viewModel.updateSettings { it.copy(bypassLan = checked) } },
                )
                SwitchRow(
                    title = tr("绕过大陆（geosite-cn / geoip-cn）", "Bypass mainland China"),
                    subtitle = tr("需要已缓存的 geosite-cn 与 geoip-cn 规则集", "Requires cached geosite-cn and geoip-cn rule-sets"),
                    checked = ui.settings.bypassCn,
                    onCheckedChange = { checked -> viewModel.updateSettings { it.copy(bypassCn = checked) } },
                )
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
        item(key = "app-routing-title") {
            SectionTitle(tr("按应用路由（连接层出站）", "Route by app (connection layer)"))
        }
        item(key = "app-routing-hint") {
            InfoBanner(
                tr(
                    "这里的 PACKAGE / UID 规则决定「已经进入隧道（或本地入站）的流量」走哪个出站。它们依赖 sing-box 的进程查找；只对 Android 的 TUN 入站和本机应用有效。",
                    "PACKAGE / UID rules choose the outbound for traffic that is already inside the tunnel. They rely on sing-box process lookup on Android.",
                ),
                tone = BannerTone.INFO,
            )
        }
        items(sortedRules, key = { "rule-${it.id}" }) { rule ->
            RuleCard(
                rule = rule,
                ui = ui,
                apps = installedApps.orEmpty(),
                onEdit = { editingRule = rule },
                onDelete = { viewModel.deleteRule(rule.id) },
                onToggle = { enabled -> viewModel.setRuleEnabled(rule, enabled) },
                onUp = { viewModel.moveRule(rule.id, true) },
                onDown = { viewModel.moveRule(rule.id, false) },
            )
        }
        item(key = "add-rule") {
            OutlinedButton(onClick = { addRuleOpen = true }, modifier = Modifier.fillMaxWidth()) {
                Icon(YuyIcons.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(tr("添加路由规则", "Add routing rule"))
            }
        }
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
                        Text(
                            vpnAppDisplays.take(4).joinToString(", ") { it.primary } + if (vpnAppDisplays.size > 4) " …" else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (ui.settings.perAppVpnPackages.isEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        InfoBanner(
                            tr("尚未选择应用：此时不会应用过滤（等同关闭）。", "No apps selected: no filtering is applied."),
                            tone = BannerTone.WARN,
                        )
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

    if (addRuleOpen || editingRule != null) {
        RuleEditorDialog(
            initial = editingRule,
            ui = ui,
            apps = installedApps,
            appsLoadFailed = appsLoadFailed,
            onRetryApps = { appsLoadAttempt += 1 },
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
private fun RuleCard(
    rule: RouteRule,
    ui: UiState,
    apps: List<InstalledApp>,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onUp: () -> Unit,
    onDown: () -> Unit,
) {
    YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp), selected = false) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(ruleTypeLabel(rule.type), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    if (rule.invert) {
                        Spacer(Modifier.width(6.dp))
                        Text("NOT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (!rule.enabled) {
                        Spacer(Modifier.width(6.dp))
                        Text(tr("已禁用", "Disabled"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                    }
                }
                val appRule = rule.type == RuleType.PACKAGE || rule.type == RuleType.UID
                val appDisplays: List<AppRuleLogic.AppDisplay> = remember(rule.value, rule.type, apps) {
                    if (appRule) AppRuleLogic.ruleDisplays(rule.value, rule.type, apps) else emptyList()
                }
                if (appRule && appDisplays.isNotEmpty()) {
                    appDisplays.take(5).forEach { display ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            display.app?.let { app ->
                                AppIcon(
                                    packageName = app.packageName,
                                    label = display.primary,
                                    modifier = Modifier.padding(end = 6.dp),
                                    size = 22.dp,
                                )
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    display.primary,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                val secondary = display.secondary
                                if (secondary != null && secondary != display.primary) {
                                    Text(
                                        if (rule.type == RuleType.UID) "$secondary · UID ${display.token}" else secondary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    if (appDisplays.size > 5) {
                        Text(
                            "… +${appDisplays.size - 5}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    Text(
                        rule.value.ifBlank { tr("（空值）", "(empty)") },
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    "→ " + outboundLabel(rule.outbound, ui),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Switch(checked = rule.enabled, onCheckedChange = onToggle)
        }
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onUp, modifier = Modifier.size(36.dp)) { Icon(YuyIcons.ArrowUpward, contentDescription = tr("上移", "Move up")) }
            IconButton(onClick = onDown, modifier = Modifier.size(36.dp)) { Icon(YuyIcons.ArrowDownward, contentDescription = tr("下移", "Move down")) }
            IconButton(onClick = onEdit, modifier = Modifier.size(36.dp)) { Icon(YuyIcons.Edit, contentDescription = tr("编辑规则", "Edit rule")) }
            IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) { Icon(YuyIcons.Delete, contentDescription = tr("删除规则", "Delete rule"), tint = MaterialTheme.colorScheme.error) }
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
    onDismiss: () -> Unit,
    onSave: (RouteRule) -> Unit,
) {
    var type by remember { mutableStateOf(initial?.type ?: RuleType.DOMAIN_SUFFIX) }
    var value by remember { mutableStateOf(initial?.value ?: "") }
    var outbound by remember { mutableStateOf(initial?.outbound ?: OutboundRefs.PROXY) }
    var invert by remember { mutableStateOf(initial?.invert ?: false) }
    var enabled by remember { mutableStateOf(initial?.enabled ?: true) }
    var error by remember { mutableStateOf<String?>(null) }
    var appPickerOpen by remember { mutableStateOf(false) }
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
        OutboundRefs.DNS to dnsLabel,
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
                    label = tr("匹配类型", "Match type"),
                    value = type.name,
                    options = RuleType.values().map { it.name to ruleTypeLabel(it) },
                    onSelect = { type = RuleType.valueOf(it) },
                )
                Spacer(Modifier.height(8.dp))
                LabeledField(
                    value = value,
                    onValueChange = { value = it },
                    label = tr("匹配值（多个用逗号或换行分隔）", "Value (comma or newline separated)"),
                    hint = ruleValueHint(type),
                    singleLine = false,
                )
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
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("命中后发往", "Then send to"),
                    value = outbound,
                    options = outboundOptions,
                    onSelect = { outbound = it },
                )
                Spacer(Modifier.height(8.dp))
                SwitchRow(tr("取反（匹配不满足时命中）", "Invert match"), checked = invert, onCheckedChange = { invert = it })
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
            TextButton(onClick = {
                if (value.isBlank()) {
                    error = valueRequiredMsg
                    return@TextButton
                }
                onSave(
                    (initial ?: RouteRule(id = "", type = type, value = value)).copy(
                        type = type,
                        value = value.trim(),
                        outbound = outbound,
                        invert = invert,
                        enabled = enabled,
                    ),
                )
            }) { Text(tr("保存", "Save")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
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
