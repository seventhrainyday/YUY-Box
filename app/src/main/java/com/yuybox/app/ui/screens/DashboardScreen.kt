package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.components.GlassCapsule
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import com.yuybox.app.ui.ConnectionAction
import com.yuybox.app.ui.connectionAction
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
import com.yuybox.app.ui.components.trafficChange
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
    val motion = dashboardMotionEnabled(ui.serviceStatus)
    val profilesById = remember(ui.profiles) { ui.profiles.associateBy { it.id } }
    val selected = ui.settings.selectedProfileId?.let { profilesById[it] }
    val selectedChain = remember(ui.groups, ui.settings.selectedProfileId) {
        ui.groups.firstOrNull { it.id == ui.settings.selectedProfileId && it.type == GroupType.CHAIN }
    }
    var availableDp by remember { androidx.compose.runtime.mutableIntStateOf(660) }
    var headerDp by remember { androidx.compose.runtime.mutableIntStateOf(50) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    LazyColumn(
        modifier = modifier.onSizeChanged { availableDp = with(density) { it.height.toDp().value.toInt() } },
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 20.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        item(key = "brand") {
            DashboardHeader(viewModel, Modifier.onSizeChanged {
                headerDp = with(density) { it.height.toDp().value.toInt() }
            })
        }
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
        item(key = "traffic") { TrafficCards(ui.serviceStatus, ui.startedAt, viewModel, dashboardChartHeight(availableDp, headerDp), motion, ui.rootStatus.blocksVpn) }
        item(key = "kernel-route") { KernelAndRoutes(ui, viewModel) }
        item(key = "power") { PowerOrb(ui, viewModel, motion) }
        item(key = "quick") { QuickToggles(ui, viewModel) }
        item(key = "chain") { ChainCard(ui, selected, selectedChain, viewModel) }
        item(key = "latency") { LatencyCard(ui, viewModel, selected, selectedChain) }
        item(key = "exit") { ExitIpCard(ui, viewModel) }
        item(key = "session") { SessionTrafficCard(ui) }
    }
}

@Composable
private fun StatusHeroCard(
    ui: UiState, viewModel: MainViewModel, selected: ProxyProfile?,
    selectedChain: ProxyGroup?, profilesById: Map<String, ProxyProfile>,
) {
    val connected = ui.serviceStatus == ConnectionStatus.STARTED
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(ui.serviceStatus, ui.startedAt) {
        while (ui.serviceStatus == ConnectionStatus.STARTED && ui.startedAt > 0) {
            now = System.currentTimeMillis(); delay(1000)
        }
    }
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val duration = dashboardUptime(connected, ui.startedAt, now)
    val running by com.yuybox.app.service.ServiceState.engine.collectAsStateWithLifecycle()
    val engine = remember(connected, running, ui.rootStatus, ui.settings, ui.groups, ui.profiles) {
        dashboardEngine(ui, running.takeIf { connected })
    }
    val viaVpn = dashboardProbeUsesVpn(ui, running)
    val currentName = when {
        ui.rootStatus.blocksVpn -> when (ui.settings.routeMode) {
            RouteMode.DIRECT -> tr("直连", "Direct")
            else -> selectedChain?.name ?: selected?.name ?: tr("配置节点", "Configured node")
        }
        connected -> dashboardNodeLabel(ui.connectedProfileName, tr("直连", "Direct"), tr("阻断", "Block"))
        ui.settings.routeMode == RouteMode.DIRECT -> tr("直连", "Direct")
        else -> selectedChain?.name ?: selected?.name ?: tr("选择节点", "Select a node")
    }
    val node = selected?.takeIf {
        dashboardShowsNode(ui.settings.routeMode == RouteMode.DIRECT, selectedChain != null,
            connected, ui.pendingRestartNotice != null, it.name, ui.connectedProfileName)
    }
    YuyCard(Modifier.fillMaxWidth(), contentPadding=PaddingValues(horizontal=14.dp, vertical=9.dp), tone=GlassCardTone.HERO) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Box(Modifier.size(28.dp), contentAlignment=Alignment.Center) {
                val dot = if (connected) scheme.primary else scheme.outline
                Canvas(Modifier.size(28.dp)) {
                    drawCircle(Brush.radialGradient(listOf(dot.copy(alpha=.65f),Color.Transparent)))
                    drawCircle(dot, radius=4.dp.toPx())
                    drawCircle(Color.White.copy(alpha=.9f), radius=2.dp.toPx())
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(connectionTitle(ui.serviceStatus), fontSize=23.sp, lineHeight=26.sp, fontWeight=FontWeight.Bold, color=if(connected) scheme.primary else scheme.onSurface)
                Text(when (ui.serviceStatus) {
                    ConnectionStatus.STARTED -> tr("已保持连接 ", "Connected for ") + duration
                    ConnectionStatus.STOPPING -> tr("请等待服务停止", "Waiting for shutdown")
                    ConnectionStatus.STARTING -> tr("轻触电源取消", "Tap power to cancel")
                    ConnectionStatus.FAILED -> tr("轻触电源重试", "Tap power to retry")
                    ConnectionStatus.STOPPED -> tr("轻触下方电源连接", "Tap power to connect")
                }, style=MaterialTheme.typography.bodySmall, color=scheme.onSurfaceVariant)
            }
            val mode = (if (connected) ui.connectedServiceMode else ui.settings.serviceMode.name).let { name ->
                ServiceMode.entries.firstOrNull { it.name == name } ?: ui.settings.serviceMode
            }
            val vpn = mode == ServiceMode.VPN
            GlassCapsule(shape = RoundedCornerShape(glass.radius(11.dp))) {
                Row(Modifier.padding(horizontal = 9.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(if (vpn) YuyIcons.Lock else YuyIcons.Globe, null, Modifier.size(14.dp), tint = scheme.primary)
                    Text(if (mode.isRoot) com.yuybox.app.service.RuntimeModeUi.label(mode)
                        else if (vpn) tr("TUN 模式", "TUN / VPN") else tr("仅代理", "Proxy"), style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        HorizontalDivider(color=scheme.outline.copy(alpha=.18f))
        Row(Modifier.fillMaxWidth().clickable { viewModel.selectScreen(AppScreen.PROFILES) }.padding(vertical=5.dp), verticalAlignment=Alignment.CenterVertically) {
            GlassCapsule(shape=RoundedCornerShape(glass.radius(14.dp))) {
                Icon(YuyIcons.Share, null, Modifier.padding(10.dp).size(24.dp), tint=scheme.primary)
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(if (ui.rootStatus.blocksVpn) tr("配置节点", "Configured node") else tr("当前节点", "Current node"), color=scheme.onSurfaceVariant, style=MaterialTheme.typography.labelSmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val flag = remember(currentName) { explicitNodeFlag(currentName) }
                    val name = nodeDisplayName(currentName, flag)
                    if (flag != "◎" && name != currentName) {
                        Text(flag, fontSize = 16.sp)
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(name, Modifier.weight(1f, fill = false), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    if (node != null) {
                        Spacer(Modifier.width(5.dp))
                        PillText(Protocols.displayName(node.type))
                    }
                }
            }
            Column(horizontalAlignment=Alignment.End) {
                val ms = node?.let { nodeMeasuredLatency(ui, it.id) }
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text(ms?.let { "$it ms" } ?: "—", color = if (ms == null) scheme.onSurfaceVariant else scheme.primary,
                        fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    NodeSignalBars(ms)
                }
                val quality = when (nodeLatencyBars(ms)) {
                    3 -> tr("延迟优选", "Low latency")
                    2 -> tr("延迟适中", "Moderate")
                    1 -> tr("延迟较高", "High latency")
                    else -> "›"
                }
                Text(quality, color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
        }
        HorizontalDivider(color=scheme.outline.copy(alpha=.18f))
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f).clickable(enabled = !ui.exitIpChecking) { viewModel.checkExitIp() }) {
                Text(if (viaVpn) tr("出口 IP", "Exit IP") else tr("本机出口 IP", "Device IP"),
                    color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelMedium)
                val info = ui.exitIp
                Text(info?.ip ?: "—", fontSize = 14.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val detail = when {
                    ui.exitIpChecking -> tr("正在检测…", "Checking…")
                    ui.exitIpError != null -> tr("检测失败 · 轻触重试", "Failed · Tap to retry")
                    info == null -> tr("轻触检测", "Tap to check")
                    else -> listOf(if (':' in info.ip) "IPv6" else "IPv4", info.country).filter { it.isNotBlank() }.joinToString(" · ")
                }
                Text(detail, color = if (ui.exitIpError != null) scheme.error else scheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Column(Modifier.weight(1f)) {
                Text(tr("运行时长", "Uptime"), color=scheme.onSurfaceVariant, style=MaterialTheme.typography.labelMedium)
                Text(duration, fontSize=14.sp, lineHeight=18.sp)
                val core = com.yuybox.app.engine.EngineRegistry.displayName(engine)
                Text(if (connected) tr("$core 已启动", "$core running") else core,
                    color = scheme.onSurfaceVariant, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun connectionTitle(status: ConnectionStatus): String = when(status) {
    ConnectionStatus.STARTED -> tr("已连接", "Connected")
    ConnectionStatus.STARTING -> tr("连接中", "Connecting")
    ConnectionStatus.STOPPING -> tr("正在停止", "Stopping")
    ConnectionStatus.FAILED -> tr("连接失败", "Failed")
    else -> tr("未连接", "Disconnected")
}

@Composable
private fun DashboardHeader(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val scheme=MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            GlassCapsule(Modifier.size(50.dp)) {
                Image(painterResource(com.yuybox.app.R.drawable.ic_launcher_foreground),null,Modifier.fillMaxSize().graphicsLayer { scaleX = 1.48f; scaleY = 1.48f })
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("YUY-Box", fontSize=22.sp,fontWeight=FontWeight.Bold, style=TextStyle(brush=Brush.linearGradient(listOf(scheme.onSurface,scheme.primary,scheme.tertiary))))
                Text(tr("轻量·高速·稳定", "Light · Fast · Stable"),fontSize=11.sp,color=scheme.onSurfaceVariant)
            }
            GlassCapsule { IconButton(onClick={viewModel.selectScreen(AppScreen.SETTINGS)}) { Icon(YuyIcons.Settings,tr("设置","Settings")) } }
            Spacer(Modifier.width(8.dp))
            val context=LocalContext.current
            GlassCapsule { IconButton(onClick={context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,context.packageName))}) { Icon(YuyIcons.Notifications,tr("通知设置","Notification settings")) } }
        }
        // Measure the complete identity against the page width, independent of the header actions.
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraSmall,
            color = scheme.secondaryContainer,
        ) {
            Text(
                "v" + com.yuybox.app.BuildConfig.VERSION_NAME,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp).testTag("dashboard-version"),
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSecondaryContainer,
            )
        }
    }
}

@Composable
private fun KernelAndRoutes(ui: UiState,viewModel: MainViewModel) {
    val scheme=MaterialTheme.colorScheme
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Text(tr("内核 Kernel","Kernel"),color=scheme.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
        GlassCapsule(Modifier.fillMaxWidth(),shape=RoundedCornerShape(LocalGlass.current.radius(20.dp))) {
            Row(Modifier.padding(4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                KernelEngine.entries.forEach { engine ->
                    NeonSegment(com.yuybox.app.engine.EngineRegistry.displayName(engine),ui.settings.defaultEngine==engine,Modifier.weight(1f)) {
                        viewModel.updateSettings { it.copy(defaultEngine=engine) }
                    }
                }
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text(tr("路由模式","Route mode"),Modifier.weight(1f),color=scheme.onSurfaceVariant)
            Text(tr("更多规则 ›", "More rules ›"), Modifier.clickable { viewModel.selectScreen(AppScreen.ROUTING) }.padding(horizontal=6.dp, vertical=3.dp), color=scheme.primary, style=MaterialTheme.typography.labelMedium)
        }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            listOf(RouteMode.RULE,RouteMode.GLOBAL,RouteMode.DIRECT).forEach { mode ->
                val (label, icon) = when (mode) {
                    RouteMode.RULE -> tr("规则", "Rule") to YuyIcons.Tune
                    RouteMode.GLOBAL -> tr("全局", "Global") to YuyIcons.Globe
                    RouteMode.DIRECT -> tr("直连", "Direct") to YuyIcons.Direct
                }
                NeonSegment(label, ui.settings.routeMode == mode, Modifier.weight(1f), icon) {
                    viewModel.updateSettings { it.copy(routeMode = mode) }
                }
            }
        }
        if(ui.settings.routeMode!=RouteMode.RULE) InfoBanner(
            if(ui.settings.routeMode==RouteMode.GLOBAL) tr("全局模式：自定义路由规则不生效。","Global mode: custom routing rules are inactive.") else tr("直连模式：代理节点与路由规则均不生效。","Direct mode: proxy nodes and routing rules are inactive."), tone=BannerTone.WARN)
    }
}

@Composable
internal fun NeonSegment(
    label: String, selected: Boolean, modifier: Modifier = Modifier, icon: ImageVector? = null,
    enabled: Boolean = true, onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val accent = glass.accent(scheme)
    val secondary = glass.accent2(scheme)
    val shape = RoundedCornerShape(glass.radius(15.dp))
    val foreground = if (selected) Color.White else scheme.onSurfaceVariant
    val decoration = when {
        selected -> Modifier
            .shadow(8.dp, shape, ambientColor = accent, spotColor = secondary)
            .background(Brush.horizontalGradient(dashboardSegmentFill(scheme, glass.dark)), shape)
            .clip(shape).drawBehind {
                // Concentrate the neon on the rim, outside the text area.
                val radius = minOf(size.height * .64f, size.width * .18f)
                for ((x, color) in listOf(0f to accent, size.width to secondary)) {
                    val origin = Offset(x, size.height * .5f)
                    drawCircle(Brush.radialGradient(listOf(color.copy(alpha = .60f), color.copy(alpha = 0f)),
                        origin, radius), radius, origin)
                }
                drawRect(Brush.verticalGradient(0f to Color.White.copy(alpha = .32f), .19f to Color.Transparent,
                    .81f to Color.Transparent, 1f to Color.White.copy(alpha = .18f)))
            }
            .border(1.3.dp, Brush.linearGradient(listOf(accent, Color.White, secondary)), shape)
        icon != null -> Modifier.background(scheme.surface.copy(alpha = .24f), shape)
            .border(.8.dp, scheme.outline.copy(alpha = .45f), shape)
        else -> Modifier
    }
    Row(
        modifier.then(decoration).clip(shape).selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(17.dp), tint = foreground)
        Text(label, fontSize = 14.sp, lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal, color = foreground)
    }
}

@Composable
private fun PowerOrb(ui: UiState, viewModel: MainViewModel, motion: Boolean) {
    val connected = ui.serviceStatus == ConnectionStatus.STARTED
    val starting = ui.serviceStatus == ConnectionStatus.STARTING
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val action = connectionAction(ui.serviceStatus, ui.busy)
    val hint = when (action) {
        ConnectionAction.WAIT -> tr("请稍候", "Please wait")
        ConnectionAction.CONNECT -> tr("点击连接", "Tap to connect")
        ConnectionAction.DISCONNECT -> tr("点击断开", "Tap to disconnect")
    }
    val lit = connected || starting
    val ring = if (lit) {
        listOf(glass.accent(scheme), glass.accent2(scheme), glass.accent(scheme))
    } else {
        listOf(scheme.outlineVariant, scheme.secondaryContainer, scheme.outlineVariant)
    }
    val breath = if (motion) {
        rememberInfiniteTransition(label = "connection").animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1800), RepeatMode.Reverse), label = "halo",
        )
    } else null
    Box(Modifier.fillMaxWidth().height(142.dp).testTag("dashboard-power"), contentAlignment = Alignment.Center) {
        // Cache the shaders and animate only the outer glow. The button and its hit box stay still.
        Spacer(Modifier.matchParentSize().drawWithCache {
            val orbit = Brush.horizontalGradient(ring)
            val rim = Brush.sweepGradient(listOf(ring[1], ring.first(), ring[1]))
            val halo = listOf(-1 to ring.first(), 1 to ring[1]).map { (side, color) ->
                val origin = Offset(size.width / 2f + side * size.height * .36f, size.height / 2f)
                val brush = Brush.radialGradient(listOf(color, color.copy(alpha = 0f)), origin, size.height * .54f)
                origin to brush
            }
            onDrawBehind {
                val pulse = breath?.value ?: .5f
                drawOval(orbit, topLeft = Offset(size.width * .08f, size.height * .35f), alpha = .3f,
                    size = Size(size.width * .84f, size.height * .48f), style = Stroke(1.dp.toPx()))
                if (lit) {
                    scale(.93f + .14f * pulse) {
                        for ((origin, brush) in halo) {
                            drawCircle(brush, size.height * .54f, origin, alpha = .34f + .36f * pulse)
                        }
                    }
                    drawOval(orbit, topLeft = Offset(size.width * .15f, size.height * .28f), alpha = .22f,
                        size = Size(size.width * .70f, size.height * .62f), style = Stroke(.7.dp.toPx()))
                }
                drawCircle(rim, size.height * .43f, style = Stroke(1.dp.toPx()))
                drawCircle(rim, size.height * .38f, style = Stroke(5.dp.toPx()))
                if (lit) drawCircle(Color.White.copy(alpha = .77f), size.height * .38f, style = Stroke(.9.dp.toPx()))
                drawCircle(rim, size.height * .39f, alpha = .16f + .18f * pulse, style = Stroke(15.dp.toPx()))
            }
        })
        Box(
            Modifier.size(99.dp).clip(CircleShape)
                .background(Brush.radialGradient(listOf(scheme.surfaceContainerHigh, scheme.background)))
                .border(1.dp, Brush.sweepGradient(ring.map { it.copy(alpha = .5f) }), CircleShape)
                .clickable(enabled = action != ConnectionAction.WAIT, role = Role.Button) {
                    if (connected || starting) viewModel.disconnect() else viewModel.connect()
                }.semantics { contentDescription = hint },
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(YuyIcons.PowerSettingsNew, null, Modifier.size(27.dp),
                    tint = if (connected) scheme.primary else scheme.onSurfaceVariant)
                Text(connectionTitle(ui.serviceStatus), fontSize = 14.sp, lineHeight = 18.sp)
                Text(hint, fontSize = 10.sp, lineHeight = 14.sp, color = scheme.onSurfaceVariant)
            }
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
private fun TrafficCards(
    status: ConnectionStatus, startedAt: Long, viewModel: MainViewModel, chartHeight: Int, motion: Boolean, root: Boolean,
) {
    // UI only: read the existing stream, no new engine polling or persisted history.
    val traffic by viewModel.trafficFlow.collectAsStateWithLifecycle()
    val latestTraffic by rememberUpdatedState(traffic)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val available = status == ConnectionStatus.STARTED && traffic.available
    var points by remember(available, startedAt) { mutableStateOf<List<TrafficPoint>>(emptyList()) }
    LaunchedEffect(available, startedAt, lifecycle) {
        if (available) {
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
    val colors = TrafficColors(scheme)
    YuyCard(Modifier.fillMaxWidth(),contentPadding=PaddingValues(horizontal=14.dp, vertical=9.dp),tone=GlassCardTone.FEATURE) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            val latest = points.lastOrNull()
            TrafficMetric(tr("上传", "Upload"), latest?.let { formatSpeed(it.up) } ?: "—",
                latest?.let { trafficChange(points, TrafficPoint::up) } ?: "—",
                YuyIcons.ArrowUpward, colors.upload, Modifier.weight(1f))
            TrafficMetric(tr("下载", "Download"), latest?.let { formatSpeed(it.down) } ?: "—",
                latest?.let { trafficChange(points, TrafficPoint::down) } ?: "—",
                YuyIcons.ArrowDownward, colors.download, Modifier.weight(1f))
            TrafficMetric(tr("总流量", "Total"), if (available) formatBytes(traffic.uploadTotal + traffic.downloadTotal) else "—",
                tr("本次会话", "Session"), null, scheme.onSurfaceVariant, Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
            if(!available) Text(if (root) tr("root 会话暂不提供流量统计", "Traffic statistics are unavailable in root sessions")
                else if(status==ConnectionStatus.STARTED) tr("等待流量采样…","Waiting for samples…") else tr("连接后显示实时流量","Connect to see live traffic"),modifier=Modifier.weight(1f),fontSize=10.sp,lineHeight=14.sp,color=scheme.onSurfaceVariant)
            if (available) {
                Text("↑ " + formatBytes(traffic.uploadTotal) + "   ↓ " + formatBytes(traffic.downloadTotal),
                    Modifier.weight(1f), fontSize = 10.sp, lineHeight = 14.sp, color = scheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("● "+tr("下载","Down"),fontSize=10.sp,lineHeight=14.sp,color=colors.download)
            Spacer(Modifier.width(12.dp))
            Text("● "+tr("上传","Up"),fontSize=10.sp,lineHeight=14.sp,color=colors.upload)
        }
        TrafficChart(points, scheme.outline.copy(alpha = .15f), colors.upload, colors.download,
            Modifier.fillMaxWidth().height(chartHeight.dp), animate = motion && available)
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            listOf("−29s","−20s","−10s",tr("实时","Live")).forEach { Text(it,fontSize=9.sp,lineHeight=12.sp,color=scheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun TrafficMetric(title:String,value:String,detail:String,icon:androidx.compose.ui.graphics.vector.ImageVector?,accent:Color,modifier:Modifier) {
    Column(modifier) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            if(icon!=null) { Icon(icon,null,Modifier.size(21.dp).background(accent.copy(alpha=.14f), CircleShape).border(.7.dp,accent.copy(alpha=.5f),CircleShape).padding(2.dp),tint=accent); Spacer(Modifier.width(3.dp)) }
            Text(title,fontSize=11.sp,lineHeight=14.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value,fontSize=15.sp,lineHeight=19.sp,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
        Text(detail,fontSize=9.sp,lineHeight=12.sp,color=accent,maxLines=1,overflow=TextOverflow.Ellipsis)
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
        if (ui.rootStatus.blocksVpn) {
            Text(tr("root 会话暂不提供运行内核的 URL / 链路测速。TCP 测速仅检测本机到节点的连接。",
                "URL and chain tests are unavailable in root sessions. TCP tests check the device-to-profile connection."),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (selected != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { viewModel.testTcp(selected.id) }) { Text(tr("TCP 测速", "TCP test")) }
            }
            return@YuyCard
        }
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
        val urlDelayInfo = ui.liveNodeDelay(selected.id)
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
                    latest == null -> tr("最近一次测速未获得有效延迟", "Last test returned no valid measurement")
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
    val running by com.yuybox.app.service.ServiceState.engine.collectAsStateWithLifecycle()
    val scheme = MaterialTheme.colorScheme
    YuyCard(Modifier.fillMaxWidth(), tone = GlassCardTone.FEATURE) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = CircleShape, color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer) {
                Box(Modifier.size(27.dp), contentAlignment = Alignment.Center) {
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
            when {
                dashboardProbeUsesVpn(ui, running) -> tr(
                    "检测使用 YUY-Box 自身的 VPN 路由。其他应用的出口取决于各自匹配的规则。",
                    "This checks YUY-Box’s VPN route. Other apps may match different rules.",
                )
                ui.serviceStatus == ConnectionStatus.STARTED && ui.connectedServiceMode == ServiceMode.VPN.name -> tr(
                    "当前内核将 YUY-Box 排除在 VPN 外。这里只显示本机出口，请在目标应用内核对代理出口。",
                    "This engine excludes YUY-Box from the VPN. This is the device exit. Verify the proxy in the target app.",
                )
                else -> tr("当前检测显示本机出口。", "This checks the device exit.")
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
