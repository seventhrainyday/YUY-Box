package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.ui.components.EmptyState
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.GlassCardTone
import com.yuybox.app.ui.components.LatencyBadge
import com.yuybox.app.ui.components.PillText
import com.yuybox.app.ui.components.SectionTitle
import com.yuybox.app.ui.components.Sparkline
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.TrafficChart
import com.yuybox.app.ui.components.TrafficPoint
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.components.appendTrafficPoint
import com.yuybox.app.ui.components.trafficPeak
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.state.ChainView
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.formatBytes
import com.yuybox.app.ui.theme.formatDuration
import com.yuybox.app.ui.theme.formatSpeed
import com.yuybox.app.ui.theme.latencyColor
import com.yuybox.app.ui.theme.tr
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun DashboardScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val profilesById = remember(ui.profiles) { ui.profiles.associateBy { it.id } }
    val selected = ui.settings.selectedProfileId?.let { profilesById[it] }
    val selectedChain = remember(ui.groups, ui.settings.selectedProfileId) {
        ui.groups.firstOrNull { it.id == ui.settings.selectedProfileId && it.type == GroupType.CHAIN }
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (ui.serviceStatus == ConnectionStatus.FAILED && !ui.serviceError.isNullOrBlank()) {
            item(key = "failed") { InfoBanner(ui.serviceError!!, tone = BannerTone.ERROR) }
        }
        if (ui.configErrors.isNotEmpty()) {
            item(key = "config-errors") {
                InfoBanner(
                    tr("配置校验失败：", "Config validation failed: ") +
                        ui.configErrors.joinToString("\n") { "${it.message}（${it.path}）" },
                    tone = BannerTone.ERROR,
                )
            }
        }
        if (ui.configWarnings.isNotEmpty()) {
            item(key = "config-warnings") {
                InfoBanner(
                    ui.configWarnings.joinToString("\n") { it.message },
                    tone = BannerTone.WARN,
                )
            }
        }
        // 25：界面设置与运行中会话分叉时明确提示「待重连生效」，不能假装新设置已经生效。
        if (!ui.pendingRestartNotice.isNullOrBlank()) {
            item(key = "pending-restart") {
                InfoBanner(ui.pendingRestartNotice!!, tone = BannerTone.WARN)
            }
        }
        if (ui.serviceWarnings.isNotEmpty()) {
            item(key = "service-warnings") {
                InfoBanner(ui.serviceWarnings.joinToString("\n"), tone = BannerTone.WARN)
            }
        }
        // 1.0.16 第三轮：lanShare 通配监听未校验（/proc 不可读回退回环连接）必须明示在主页横幅，不只写日志。
        ui.lanShareWildcardBanner?.takeIf { it.isNotBlank() }?.let { banner ->
            item(key = "lanshare-wildcard-banner") {
                InfoBanner(banner, tone = BannerTone.WARN)
            }
        }
        // 1.0.16 #34：通知权限关闭/通知渠道禁用时健康告警的替代提示（不静默丢失）。
        ui.healthAlertBanner?.takeIf { it.isNotBlank() }?.let { banner ->
            item(key = "health-alert") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    InfoBanner(banner, tone = BannerTone.WARN)
                    TextButton(onClick = { viewModel.dismissHealthAlertBanner() }) {
                        Text(tr("知道了", "Dismiss"), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
        item(key = "hero") { StatusHeroCard(ui, viewModel, selected, selectedChain, profilesById) }
        item(key = "traffic") { TrafficCards(ui.serviceStatus, ui.startedAt, viewModel) }
        item(key = "quick") { QuickToggles(ui, viewModel) }
        item(key = "chain") { ChainCard(ui, selected, selectedChain, viewModel) }
        item(key = "latency") { LatencyCard(ui, viewModel, selected, selectedChain) }
        item(key = "exit") { ExitIpCard(ui, viewModel) }
        item(key = "session") { SessionTrafficCard(ui) }
    }
}

@Composable
private fun StatusHeroCard(
    ui: UiState,
    viewModel: MainViewModel,
    selected: ProxyProfile?,
    selectedChain: ProxyGroup?,
    profilesById: Map<String, ProxyProfile>,
) {
    val status = ui.serviceStatus
    val connected = status == ConnectionStatus.STARTED
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(status, ui.startedAt) {
        while (status == ConnectionStatus.STARTED && ui.startedAt > 0) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val scheme = MaterialTheme.colorScheme
    val (badge, badgeContent) = when (status) {
        ConnectionStatus.STARTED -> scheme.primaryContainer to scheme.onPrimaryContainer
        ConnectionStatus.STARTING, ConnectionStatus.STOPPING -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        ConnectionStatus.FAILED -> scheme.errorContainer to scheme.onErrorContainer
        ConnectionStatus.STOPPED -> scheme.secondaryContainer to scheme.onSecondaryContainer
    }
    YuyCard(modifier = Modifier.fillMaxWidth(), contentPadding = PaddingValues(18.dp), tone = GlassCardTone.FEATURE) {
        PillText(tr("连接状态", "Connection status"), container = badge, content = badgeContent)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = when {
                        connected -> tr("隧道已建立", "Tunnel active")
                        status == ConnectionStatus.STARTING -> tr("正在建立隧道", "Starting tunnel")
                        status == ConnectionStatus.STOPPING -> tr("正在停止…", "Stopping…")
                        status == ConnectionStatus.FAILED -> tr("连接失败", "Connection failed")
                        else -> tr("未连接", "Not connected")
                    },
                    style = MaterialTheme.typography.headlineSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = when {
                        selected == null && selectedChain == null && ui.settings.routeMode != RouteMode.DIRECT ->
                            tr("还没有选择节点，请到「节点」页导入并选中一个", "No profile selected. Import one in Profiles")
                        ui.settings.routeMode == RouteMode.DIRECT ->
                            tr("直连模式：不经过任何代理节点", "Direct mode: bypass all proxies")
                        selectedChain != null ->
                            "${selectedChain.name} · " + tr("链式链路 ${selectedChain.members.size} 跳", "chain ${selectedChain.members.size} hops")
                        selected != null -> "${selected.name} · ${Protocols.displayName(selected.type)}"
                        else -> ""
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                PillText(
                    when (ui.settings.serviceMode) {
                        ServiceMode.VPN -> tr("VPN 模式", "VPN mode")
                        ServiceMode.PROXY_ONLY -> tr("仅代理", "Proxy only")
                    },
                )
                if (connected && ui.startedAt > 0) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        formatDuration(now - ui.startedAt),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(tr("路由模式", "Route mode"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    leadingIcon = if (ui.settings.routeMode == mode) {
                        { androidx.compose.material3.Icon(YuyIcons.Check, contentDescription = null) }
                    } else {
                        null
                    },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        when (ui.settings.routeMode) {
            RouteMode.GLOBAL -> InfoBanner(
                tr(
                    "全局模式下自定义路由规则不生效：全部流量都走所选节点。需要分流请切到「规则」模式。",
                    "Global mode ignores your custom routing rules: all traffic goes through the selected profile. Switch to Rule mode for split routing.",
                ),
                tone = BannerTone.WARN,
            )
            RouteMode.DIRECT -> InfoBanner(
                tr(
                    "直连模式：全部流量直接出网，路由规则与代理节点都不生效。",
                    "Direct mode: all traffic goes out directly; routing rules and proxies are inactive.",
                ),
                tone = BannerTone.WARN,
            )
            RouteMode.RULE -> InfoBanner(
                tr(
                    "规则模式：按规则顺序匹配，未匹配的流量走所选节点。",
                    "Rule mode: traffic is matched in rule order; unmatched traffic uses the selected profile.",
                ),
                tone = BannerTone.INFO,
            )
        }
        if (selected != null && selected.detourProfileId != null) {
            Spacer(Modifier.height(8.dp))
            val chainNames = buildChainNames(selected, profilesById)
            Text(
                tr("链式代理：", "Chain: ") + chainNames.joinToString(" → "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun buildChainNames(selected: ProxyProfile, profilesById: Map<String, ProxyProfile>): List<String> {
    val names = ArrayList<String>()
    var current: ProxyProfile? = selected
    val visited = HashSet<String>()
    while (current != null && visited.add(current.id)) {
        names.add(current.name)
        current = current.detourProfileId?.let { profilesById[it] }
    }
    return names.reversed()
}

@Composable
private fun TrafficCards(status: ConnectionStatus, startedAt: Long, viewModel: MainViewModel) {
    // UI only: read the existing stream, no new engine polling or persisted history.
    val traffic by viewModel.trafficFlow.collectAsStateWithLifecycle()
    val latestTraffic by rememberUpdatedState(traffic)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var points by remember(status, startedAt) { mutableStateOf<List<TrafficPoint>>(emptyList()) }
    LaunchedEffect(status, startedAt, lifecycle) {
        if (status == ConnectionStatus.STARTED) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                // A foreground resume starts a new visible time window; never bridge a sampling gap.
                points = emptyList()
                while (isActive) {
                    val current = latestTraffic
                    points = if (current.available) appendTrafficPoint(points, current.uplinkBps, current.downlinkBps) else emptyList()
                    delay(1_000)
                }
            }
        }
    }
    val scheme = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            MetricCard(tr("上行", "Upload"), formatSpeed(traffic.uplinkBps), YuyIcons.ArrowUpward, Modifier.weight(1f))
            MetricCard(tr("下行", "Download"), formatSpeed(traffic.downlinkBps), YuyIcons.ArrowDownward, Modifier.weight(1f))
            MetricCard(tr("会话流量", "Session"), formatBytes(traffic.uploadTotal + traffic.downloadTotal), null, Modifier.weight(1f))
        }
        YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp), tone = GlassCardTone.FEATURE) {
            Text(tr("实时流量曲线", "Live traffic"), style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            if (points.isEmpty()) {
                Text(
                    if (status == ConnectionStatus.STARTED) tr("等待流量采样…", "Waiting for traffic samples…")
                    else tr("连接后显示最近 30 个采样点。", "Shows up to 30 samples after connecting."),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            } else {
                TrafficChart(
                    points = points,
                    guide = scheme.outline.copy(alpha = 0.20f),
                    upload = scheme.tertiary,
                    download = scheme.primary,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("虚线：上行 · 实线：下行", "Dashed: upload · Solid: download"),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
                val peak = formatSpeed(trafficPeak(points))
                Text(
                    tr("共用刻度：0–$peak", "Shared scale: 0–$peak"),
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun MetricCard(title: String, value: String, icon: androidx.compose.ui.graphics.vector.ImageVector?, modifier: Modifier = Modifier) {
    YuyCard(modifier = modifier, contentPadding = PaddingValues(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) {
                androidx.compose.material3.Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.width(16.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.height(4.dp))
        Text(value, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun QuickToggles(ui: UiState, viewModel: MainViewModel) {
    YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
        Text(tr("快捷开关", "Quick toggles"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 10.dp))
        SwitchRow(
            title = tr("绕过局域网", "Bypass LAN"),
            subtitle = tr("私有地址段直连，不经过代理", "Private address ranges go direct"),
            checked = ui.settings.bypassLan,
            onCheckedChange = { checked -> viewModel.updateSettings { it.copy(bypassLan = checked) } },
        )
        SwitchRow(
            title = "FakeIP",
            subtitle = tr("用假 IP 加速域名分流（DNS 设置里可调整策略）", "Use synthetic IPs for faster domain routing"),
            checked = ui.settings.dns.fakeIp,
            onCheckedChange = { checked -> viewModel.updateDns { it.copy(fakeIp = checked) } },
        )
        SwitchRow(
            title = tr("协议嗅探 sniff", "Protocol sniffing"),
            subtitle = tr("识别域名与协议，让规则更准确", "Detect domains and protocols for accurate rules"),
            checked = ui.settings.sniffEnabled,
            onCheckedChange = { checked -> viewModel.updateSettings { it.copy(sniffEnabled = checked) } },
        )
        SwitchRow(
            title = tr("VPN 分应用", "Per-app VPN"),
            subtitle = tr("决定哪些 App 进入隧道；在「路由与分应用」里选择 App", "Choose which apps enter the tunnel in Routing & Apps"),
            checked = ui.settings.perAppVpnEnabled,
            onCheckedChange = { checked -> viewModel.updateSettings { it.copy(perAppVpnEnabled = checked) } },
            modifier = Modifier.padding(bottom = 6.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChainCard(ui: UiState, selected: ProxyProfile?, selectedChain: ProxyGroup?, viewModel: MainViewModel) {
    val profilesById = remember(ui.profiles) { ui.profiles.associateBy { it.id } }
    YuyCard(Modifier.fillMaxWidth(), tone = GlassCardTone.PROFILE) {
        Text(tr("当前出站链路", "Active outbound chain"), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        if (selectedChain != null) {
            val hops = ChainView.hops(selectedChain, ui.profiles, ui.groups, ui.chainHopTags)
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillText(tr("链式组", "Chain"))
                Spacer(Modifier.width(6.dp))
                Text(selectedChain.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                hops.forEachIndexed { index, hop ->
                    PillText(
                        "${index + 1}. ${hop.name}",
                        container = if (hop.missing) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer,
                        content = if (hop.missing) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    if (index < hops.lastIndex) {
                        Text("→", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            hops.forEachIndexed { index, hop ->
                val delay = hop.tag?.let { ui.outboundDelays[it]?.delayMs }?.takeIf { it > 0 }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                    Text(
                        tr("第 ${index + 1} 跳", "Hop ${index + 1}") + " · " + hop.name,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (hop.missing) {
                        Text(tr("已失效", "Missing"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    } else if (delay != null) {
                        Text("$delay ms", style = MaterialTheme.typography.labelSmall, color = latencyColor(delay))
                    } else {
                        Text(tr("未测", "—"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            val lastHop = hops.lastOrNull()
            val lastTag = lastHop?.tag
            val wholeDelay = lastTag?.let { ui.outboundDelays[it]?.delayMs }?.takeIf { it > 0 }
            val statusText = when {
                ui.serviceStatus != ConnectionStatus.STARTED -> tr("未连接", "Disconnected")
                wholeDelay != null -> tr("整链已连接 · 末跳 ${wholeDelay} ms", "Connected · exit ${wholeDelay} ms")
                else -> tr("已连接 · 整链未测速", "Connected · chain untested")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = { viewModel.selectScreen(AppScreen.CHAIN) }) {
                    Text(tr("编辑链路", "Edit chain"))
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                tr(
                    "最终出站：${lastHop?.name ?: "?"}（规则出站引用「当前节点」时指向这里）",
                    "Final outbound: ${lastHop?.name ?: "?"}",
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@YuyCard
        }
        if (selected == null) {
            Text(
                tr("尚未选择节点。导入后点击节点卡片即可设为当前节点。", "No profile selected yet."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@YuyCard
        }
        val group = ui.groups.firstOrNull { it.id == selected.groupId }
        if (group != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PillText(tr("分组", "Group"))
                Spacer(Modifier.width(6.dp))
                Text(
                    group.name + when (group.type) {
                        GroupType.FOLDER -> tr("（文件夹）", " (folder)")
                        GroupType.SELECTOR -> tr("（选择组）", " (selector)")
                        GroupType.URL_TEST -> tr("（自动测速组）", " (auto test)")
                        GroupType.CHAIN -> tr("（链式组）", " (chain)")
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.height(8.dp))
        }
        val chain = buildChainNames(selected, profilesById)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            chain.forEachIndexed { index, name ->
                PillText(name, container = MaterialTheme.colorScheme.primaryContainer, content = MaterialTheme.colorScheme.onPrimaryContainer)
                if (index < chain.lastIndex) {
                    Text("→", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            tr(
                "最终出站：${selected.name}（规则出站引用「当前节点」时指向这里）",
                "Final outbound: ${selected.name}",
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LatencyCard(ui: UiState, viewModel: MainViewModel, selected: ProxyProfile?, selectedChain: ProxyGroup?) {
    val currentEngine by com.yuybox.app.service.ServiceState.engine.collectAsStateWithLifecycle()
    YuyCard(Modifier.fillMaxWidth()) {
        if (selectedChain != null && selected == null) {
            val hops = ChainView.hops(selectedChain, ui.profiles, ui.groups, ui.chainHopTags)
            val lastTag = hops.lastOrNull()?.tag
            val wholeDelay = lastTag?.let { ui.outboundDelays[it]?.delayMs }?.takeIf { it > 0 }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("链路延迟", "Chain latency"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                LatencyBadge(wholeDelay)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                if (ui.serviceStatus == ConnectionStatus.STARTED) {
                    tr(
                        "整链测速测末跳出站，逐跳测速测每一跳；Xray 整链为应用层 HEAD 经整条链路端到端测量；结果会显示在上方链路全貌。",
                        "Chain test probes the exit hop; per-hop test probes every hop. On Xray the chain test is an app-layer HEAD request across the whole chain. Results show in the chain overview.",
                    )
                } else {
                    tr("URL 测速需要先连接代理。", "URL tests require an active connection.")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { viewModel.testChain(selectedChain.id) },
                    enabled = ui.serviceStatus == ConnectionStatus.STARTED,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("逐跳测速", "Per-hop test"))
                }
                Button(
                    onClick = { viewModel.testChainUrl(selectedChain.id) },
                    enabled = ui.serviceStatus == ConnectionStatus.STARTED,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(tr("整链测速", "Chain test"))
                }
            }
            return@YuyCard
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("延迟与历史", "Latency & history"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            if (selected != null) LatencyBadge(ui.latencies[selected.id]?.let { it.urlMs ?: it.tcpMs })
        }
        Spacer(Modifier.height(8.dp))
        if (selected == null) {
            Text(tr("选择节点后显示延迟历史", "Select a profile to see latency history"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            return@YuyCard
        }
        val record = ui.latencies[selected.id]
        val urlDelayInfo = ui.profileTags[selected.id]?.let { ui.outboundDelays[it] }
        val urlDelay = urlDelayInfo?.delayMs
        val latest = record?.urlMs ?: record?.tcpMs
        val history = record?.history.orEmpty()
        Sparkline(
            values = history,
            modifier = Modifier.fillMaxWidth().height(64.dp).padding(vertical = 4.dp),
            color = latencyColor(latest),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = when {
                    record == null -> tr("还没有测速记录", "No tests yet")
                    latest == null -> tr("最近一次测速失败（超时或不可达）", "Last test failed (timeout/unreachable)")
                    else -> tr("最近 $latest ms", "Latest $latest ms") +
                        (record.tcpMs?.let { " · TCP ${it}ms" } ?: "") +
                        (record.urlMs?.let { " · URL ${it}ms" } ?: "")
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            if (urlDelay != null) {
                Text(
                    if (urlDelayInfo?.type == "app") {
                        tr("应用层 URL $urlDelay ms", "App-layer URL $urlDelay ms")
                    } else {
                        "URL $urlDelay ms"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (currentEngine == KernelEngine.XRAY) {
            Spacer(Modifier.height(4.dp))
            Text(
                tr(
                    "Xray URL 测速为应用层 HEAD 请求（经当前链路/整链端到端），结果进入同一延迟历史与曲线。",
                    "Xray URL tests use an app-layer HEAD request through the active chain (end-to-end) and feed the same latency history and chart.",
                ),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { viewModel.testTcp(selected.id) }, modifier = Modifier.weight(1f)) {
                Text(tr("TCP 测速", "TCP test"))
            }
            Button(
                onClick = { viewModel.testUrl(selected.id) },
                enabled = ui.serviceStatus == ConnectionStatus.STARTED,
                modifier = Modifier.weight(1f),
            ) {
                Text(tr("URL 测速", "URL test"))
            }
        }
        if (ui.serviceStatus != ConnectionStatus.STARTED) {
            Spacer(Modifier.height(4.dp))
            Text(
                tr("URL 测速通过正在运行的内核出站进行，需要先连接。", "URL tests use the running core and require an active connection."),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ExitIpCard(ui: UiState, viewModel: MainViewModel) {
    val scheme = MaterialTheme.colorScheme
    YuyCard(Modifier.fillMaxWidth(), tone = GlassCardTone.FEATURE) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = CircleShape, color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer) {
                Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    Icon(YuyIcons.Dns, contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(tr("出口 IP 与地区", "Exit IP & region"), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Button(onClick = { viewModel.checkExitIp() }, enabled = !ui.exitIpChecking) {
                if (ui.exitIpChecking) {
                    androidx.compose.material3.CircularProgressIndicator(Modifier.height(16.dp).width(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                }
                Text(tr("检测", "Check"))
            }
        }
        Spacer(Modifier.height(8.dp))
        val info = ui.exitIp
        if (info != null) {
            Text(info.ip, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val region = listOf(info.country, info.region, info.city).filter { it.isNotBlank() }.joinToString(" · ")
            if (region.isNotBlank()) Text(region, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (info.isp.isNotBlank()) Text(info.isp, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else if (ui.exitIpChecking) {
            Text(tr("正在检测出口…", "Checking exit IP…"), style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                tr("点击「检测」通过当前网络查询出口 IP 与地区。", "Tap Check to query your current exit IP and region."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!ui.exitIpError.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(ui.exitIpError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (ui.serviceStatus == ConnectionStatus.STARTED) {
                tr(
                    "检测请求由 YUY-Box 自身发出（VPN 模式下位于隧道内），可用来确认代理是否生效。",
                    "The request is made by YUY-Box itself (inside the tunnel in VPN mode) to verify the proxy.",
                )
            } else {
                tr("当前未连接：检测结果可能仍是本地出口。", "Not connected: the result may be your local exit.")
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SessionTrafficCard(ui: UiState) {
    YuyCard(Modifier.fillMaxWidth()) {
        Text(tr("本次会话节点流量", "Session traffic by outbound"), style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(4.dp))
        val profileByTag = remember(ui.tagProfiles, ui.profiles) {
            ui.tagProfiles.mapValues { (_, id) -> ui.profiles.firstOrNull { it.id == id } }
        }
        val rows = ui.outboundTraffic.values
            .filter { it.outboundTag in ui.tagProfiles || it.uplinkTotal + it.downlinkTotal > 0 }
            .sortedByDescending { it.uplinkTotal + it.downlinkTotal }
        if (rows.isEmpty()) {
            Text(
                tr("还没有流量记录。连接并产生流量后会按节点累计显示。", "No traffic yet. Totals will appear here after connecting."),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@YuyCard
        }
        val groupTotals = LinkedHashMap<String, Long>()
        for (row in rows) {
            val profile = profileByTag[row.outboundTag]
            val group = profile?.groupId?.let { gid -> ui.groups.firstOrNull { it.id == gid } }
            if (group != null) {
                groupTotals[group.name] = (groupTotals[group.name] ?: 0L) + row.uplinkTotal + row.downlinkTotal
            }
        }
        if (groupTotals.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                groupTotals.forEach { (name, total) -> PillText("$name · ${formatBytes(total)}") }
            }
            Spacer(Modifier.height(8.dp))
        }
        rows.take(8).forEach { row ->
            val profile = profileByTag[row.outboundTag]
            val name = profile?.name ?: row.outboundTag
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Text(name, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(
                    "↑${formatBytes(row.uplinkTotal)}  ↓${formatBytes(row.downlinkTotal)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            tr("统计来自内核连接事件，按出站累计；断开后清零。", "Aggregated per outbound from core connection events; reset on disconnect."),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
