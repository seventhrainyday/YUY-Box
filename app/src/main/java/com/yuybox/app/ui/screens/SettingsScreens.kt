package com.yuybox.app.ui.screens

import com.yuybox.app.ui.icons.YuyIcons

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import com.yuybox.app.ui.theme.LocalWallpaper
import com.yuybox.app.ui.theme.LocalGlass
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import com.yuybox.app.ui.components.GlassCapsule
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.yuybox.app.BuildConfig
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.engine.xray.XrayHealthProbe
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.ui.components.BannerTone
import com.yuybox.app.ui.components.CodeText
import com.yuybox.app.ui.components.DropdownField
import com.yuybox.app.ui.components.InfoBanner
import com.yuybox.app.ui.components.LabeledField
import com.yuybox.app.ui.components.SwitchRow
import com.yuybox.app.ui.components.YuyCard
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearanceState
import com.yuybox.app.ui.theme.tr
import com.yuybox.app.util.UpdateDownload
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.LogLevel
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.ThemeMode
import com.yuybox.core.model.TunStack
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

@Composable
private fun SettingsCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    YuyCard(Modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(6.dp))
        content()
    }
}

@Composable
private fun AppearanceSettingsCard(
    ui: UiState,
    viewModel: MainViewModel,
    appearance: AppearanceState,
    hasPhoto: Boolean,
    onChoosePhoto: () -> Unit,
    onClearPhoto: () -> Unit,
    onBack: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    var moreOpen by remember { mutableStateOf(false) }
    var confirmSystemAccent by remember { mutableStateOf(false) }
    val previewing = appearance.preview != null
    val dynamic = appearance.palette == null && ui.settings.dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingsBackButton(onBack)
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(tr("外观与主题", "Appearance & themes"), style = MaterialTheme.typography.titleMedium)
                Text(tr("个性化你的代理体验", "Make your proxy feel yours"), style = MaterialTheme.typography.bodySmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = scheme.onSurfaceVariant)
            }
            GlassCapsule {
                TextButton(
                    modifier = Modifier.testTag("open-logs"),
                    contentPadding = PaddingValues(horizontal = 10.dp),
                    onClick = { viewModel.selectScreen(AppScreen.LOGS) },
                ) {
                    Icon(YuyIcons.Article, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("日志", "Logs"), maxLines = 1)
                }
            }
            Spacer(Modifier.width(6.dp))
            Box {
                GlassCapsule { IconButton(onClick = { moreOpen = true }) { Icon(YuyIcons.MoreVert, tr("更多外观设置", "More appearance settings")) } }
                DropdownMenu(expanded = moreOpen, onDismissRequest = { moreOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(tr("动态取色：", "Dynamic color: ") + if (dynamic) tr("已开启", "On") else tr("已关闭", "Off")) },
                        enabled = !previewing && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                        onClick = {
                            moreOpen = false
                            if (dynamic) {
                                appearance.selectPalette(appearance.activePalette)
                                viewModel.updateSettings { it.copy(dynamicColor = false) }
                            } else confirmSystemAccent = true
                        },
                    )
                    if (hasPhoto) DropdownMenuItem(text = { Text(tr("恢复默认背景", "Reset background")) }, enabled = !previewing && !appearance.changingPhoto, onClick = { onClearPhoto(); moreOpen = false })
                    DropdownMenuItem(text = { Text(tr("关于 YUY-Box", "About YUY-Box")) }, onClick = { viewModel.selectScreen(AppScreen.ABOUT); moreOpen = false })
                }
            }
        }
        if (confirmSystemAccent) AlertDialog(
            onDismissRequest = { confirmSystemAccent = false },
            title = { Text(tr("开启动态取色？", "Use dynamic accents?")) },
            text = { Text(tr("系统壁纸将提供按钮和选中态的强调色。保留当前主题的背景与卡片，关闭后恢复原强调色。",
                "Use wallpaper accents for buttons and selections. Your theme's background and cards stay in place. Turn this off to restore your accents.")) },
            confirmButton = { TextButton(onClick = {
                confirmSystemAccent = false
                appearance.followSystemPalette()
                viewModel.updateSettings { it.copy(dynamicColor = true) }
            }) { Text(tr("开启", "Enable")) } },
            dismissButton = { TextButton(onClick = { confirmSystemAccent = false }) { Text(tr("取消", "Cancel")) } },
        )
        if (dynamic) Text(tr("动态取色已开启，仅使用系统强调色。", "Dynamic accents are on. Your theme surfaces are unchanged."), style = MaterialTheme.typography.bodySmall)
        ThemePalettePicker(appearance.activePalette, appearance.options.accent, onSelect = appearance::previewPalette)
        if (previewing) Text(tr("可切换页面预览。请先应用或取消，再更换图片、动态取色或深浅模式。",
            "Visit other screens to preview. Apply or cancel before changing the image, dynamic accents or light mode."),
            style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        if (!previewing) YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)) {
            AppearanceOptionRow(YuyIcons.Tune, Color(0xFF559BDB), tr("跟随系统深色", "Follow system appearance"), tr("开启后将跟随系统外观自动切换", "Automatically switch with system appearance")) {
                Switch(checked = ui.settings.themeMode == ThemeMode.SYSTEM, onCheckedChange = { checked -> viewModel.updateSettings { it.copy(themeMode = if (checked) ThemeMode.SYSTEM else ThemeMode.DARK) } })
            }
            if (ui.settings.themeMode != ThemeMode.SYSTEM) {
                Row(Modifier.fillMaxWidth().padding(top = 1.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        ThemeMode.LIGHT to tr("浅色", "Light"),
                        ThemeMode.DARK to tr("深色", "Dark"),
                        ThemeMode.SCHEDULED to tr("定时", "Schedule"),
                    ).forEach { (mode, label) ->
                        FilterChip(selected = ui.settings.themeMode == mode, onClick = { viewModel.updateSettings { it.copy(themeMode = mode) } }, label = { Text(label) })
                    }
                }
                if (ui.settings.themeMode == ThemeMode.SCHEDULED) ThemeScheduleControls()
            }
        }
        YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp), onClick = if (previewing || appearance.changingPhoto) null else onChoosePhoto) {
            AppearanceOptionRow(YuyIcons.Article, Color(0xFF9464E9), tr("自定义背景图片", "Custom background image"), tr("使用自己的图片作为界面背景", "Use your own image as the background")) {
                val photo = LocalWallpaper.current?.photo
                Box(Modifier.size(width = 56.dp, height = 40.dp).clip(MaterialTheme.shapes.small)
                    .background(Brush.linearGradient(listOf(scheme.primaryContainer, scheme.tertiaryContainer))), contentAlignment = Alignment.Center) {
                    if (photo != null) Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Icon(YuyIcons.Article, null, tint = scheme.primary)
                }
                Text(" ›", fontSize = 26.sp, color = scheme.onSurfaceVariant)
            }
            if (!hasPhoto && LocalGlass.current.clear) Text(tr("未设置图片，使用默认渐变。", "Using the default gradient until you choose a photo."),
                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            if (hasPhoto) TextButton(onClick = onClearPhoto, enabled = !previewing && !appearance.changingPhoto) { Text(tr("恢复默认背景", "Reset background")) }
            if (appearance.changingPhoto) Text(tr("正在应用背景…", "Applying background…"), style = MaterialTheme.typography.bodySmall)
            if (appearance.photoError) InfoBanner(tr("图片无法读取，已保留当前背景。", "Could not read that image. The current background was kept."), tone = BannerTone.ERROR)
        }
        AppearanceControls(appearance, hasPhoto, dynamic)
    }
}

@Composable
private fun AppearanceOptionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    title: String,
    subtitle: String,
    trailing: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp).background(Brush.linearGradient(listOf(tint.copy(alpha = .5f), tint)), CircleShape), contentAlignment = Alignment.Center) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(20.dp)) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        trailing()
    }
}

internal fun kernelDisplayName(engine: KernelEngine): String = when (engine) {
    KernelEngine.SING_BOX -> "sing-box"
    KernelEngine.MIHOMO -> "Mihomo"
    KernelEngine.XRAY -> "Xray"
}

@Composable
internal fun SettingsScreen(
    ui: UiState,
    viewModel: MainViewModel,
    appearance: AppearanceState,
    hasPhoto: Boolean,
    onChoosePhoto: () -> Unit,
    onClearPhoto: () -> Unit,
    modifier: Modifier,
    page: SettingsEntry?,
    menuState: LazyListState,
    onOpenPage: (SettingsEntry?) -> Unit,
    onOpenMenu: () -> Unit,
) {
    if (page == null) {
        SettingsMenu(ui, appearance.activePalette, menuState, modifier, onOpen = { entry ->
            if (entry == SettingsEntry.UPDATE) viewModel.checkForUpdates()
            onOpenPage(entry)
        }, onOpenMenu = onOpenMenu, onLock = viewModel::lockNow)
        return
    }
    val back = { onOpenPage(null) }
    if (page == SettingsEntry.APPEARANCE) {
        LazyColumn(modifier, contentPadding = PaddingValues(16.dp)) {
            item(key = "appearance") {
                AppearanceSettingsCard(ui, viewModel, appearance, hasPhoto, onChoosePhoto, onClearPhoto, back)
            }
        }
        return
    }
    val group = SettingsGroup.entries.first { page in it.links }
    Column(modifier) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            SettingsBackButton(back)
            Text(tr(group.zh, group.en), style = MaterialTheme.typography.titleLarge)
        }
        if (page == SettingsEntry.UPDATE) {
            AboutScreen(ui, viewModel, Modifier.weight(1f), updatesOnly = true)
        } else {
            SettingsEditor(ui, viewModel, page, Modifier.weight(1f))
        }
    }
}

@Composable
internal fun SettingsBackButton(onBack: () -> Unit, toAppearance: Boolean = false) {
    GlassCapsule {
        IconButton(onClick = onBack, modifier = Modifier.testTag("settings-back")) {
            val label = if (toAppearance) tr("返回外观", "Back to Appearance") else tr("返回我的", "Back to Mine")
            Text("‹", fontSize = 32.sp, modifier = Modifier.clearAndSetSemantics { contentDescription = label })
        }
    }
}

@Composable
private fun SettingsEditor(ui: UiState, viewModel: MainViewModel, page: SettingsEntry, modifier: Modifier) {
    var mtuText by remember(ui.settings.tunMtu) { mutableStateOf(ui.settings.tunMtu.toString()) }
    var portText by remember(ui.settings.localSocksPort) { mutableStateOf(ui.settings.localSocksPort.toString()) }
    var lanUser by remember(ui.settings.lanUsername) { mutableStateOf(ui.settings.lanUsername) }
    var lanPass by remember(ui.settings.lanPassword) { mutableStateOf(ui.settings.lanPassword) }
    var testUrl by remember(ui.settings.testUrl) { mutableStateOf(ui.settings.testUrl) }
    var timeoutText by remember(ui.settings.testTimeoutMs) { mutableStateOf(ui.settings.testTimeoutMs.toString()) }
    var concurrencyText by remember(ui.settings.testConcurrency) { mutableStateOf(ui.settings.testConcurrency.toString()) }
    var intervalText by remember(ui.settings.subscriptionIntervalHours) { mutableStateOf(ui.settings.subscriptionIntervalHours.toString()) }
    var healthIntervalText by remember(ui.settings.nodeHealthCheckIntervalSeconds) { mutableStateOf(ui.settings.nodeHealthCheckIntervalSeconds.toString()) }
    var healthCooldownText by remember(ui.settings.nodeHealthCheckCooldownSeconds) { mutableStateOf(ui.settings.nodeHealthCheckCooldownSeconds.toString()) }
    var healthError by remember { mutableStateOf<String?>(null) }
    var healthCooldownError by remember { mutableStateOf<String?>(null) }
    var tunError by remember { mutableStateOf<String?>(null) }
    var speedError by remember { mutableStateOf<String?>(null) }
    var subError by remember { mutableStateOf<String?>(null) }
    var pinDialogEnable by remember { mutableStateOf<Boolean?>(null) }
    val mtuErrorMsg = tr("MTU 必须是 1280 到 65535 的整数", "MTU must be 1280..65535")
    val portErrorMsg = tr("本地入站端口必须是 1 到 65535 的整数", "Port must be 1..65535")
    val speedUrlErrorMsg = tr("测速地址必须是 http(s) URL", "Test URL must be http(s)")
    val speedTimeoutErrorMsg = tr("超时必须在 500 到 30000 毫秒之间", "Timeout must be 500..30000 ms")
    val speedConcurrencyErrorMsg = tr("并发数必须在 1 到 32 之间", "Concurrency must be 1..32")
    val intervalErrorMsg = tr("订阅更新间隔必须在 1 到 168 小时之间", "Interval must be 1..168 hours")
    val healthIntervalErrorMsg = tr("健康检查间隔必须在 15 到 600 秒之间", "Health check interval must be 15..600 seconds")
    val healthCooldownErrorMsg = tr("自动切换冷却必须在 10 到 600 秒之间", "Failover cooldown must be 10..600 seconds")

    LazyColumn(
        modifier = modifier.testTag("editor-" + page.name),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (page == SettingsEntry.LANGUAGE) item(key = "language") {
            SettingsCard(tr("语言", "Language")) {
                DropdownField(
                    label = tr("界面语言", "Interface language"),
                    value = ui.settings.language,
                    options = listOf(
                        "system" to tr("跟随系统", "Follow system"),
                        "zh" to "中文",
                        "en" to "English",
                    ),
                    onSelect = { viewModel.updateSettings { s -> s.copy(language = it) } },
                )
            }
        }
        if (page == SettingsEntry.SERVICE) item(key = "service") {
            SettingsCard(tr("服务模式与网络", "Service & network")) {
                DropdownField(
                    label = tr("运行模式", "Service mode"),
                    value = ui.settings.serviceMode.name,
                    options = listOf(
                        ServiceMode.VPN.name to tr("VPN（TUN 全局隧道）", "VPN (TUN tunnel)"),
                        ServiceMode.ROOT_TPROXY.name to "TPROXY (ROOT)",
                        ServiceMode.ROOT_TUN.name to "TUN (ROOT)",
                        ServiceMode.ROOT_EBPF.name to "eBPF (ROOT)",
                        ServiceMode.ROOT_TUN2SOCKS.name to "TUN2SOCKS (ROOT)",
                        ServiceMode.ROOT_BPF2SOCKS.name to "BPF2SOCKS (ROOT)",
                        ServiceMode.ROOT_REDIRECT.name to "REDIRECT (ROOT)",
                        ServiceMode.PROXY_ONLY.name to tr("仅代理（本地 SOCKS/HTTP 入站）", "Proxy only (local SOCKS/HTTP)"),
                    ),
                    onSelect = { viewModel.updateSettings { s -> s.copy(serviceMode = ServiceMode.valueOf(it)) } },
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    when (ui.settings.serviceMode) {
                        ServiceMode.VPN -> tr("通过 Android VpnService 建立 TUN 虚拟网卡，应用流量进入所选内核。需要授予 VPN 权限。", "Uses Android VpnService to create a TUN interface; requires VPN permission.")
                        ServiceMode.PROXY_ONLY -> tr("不建立 VPN，只在本机提供 SOCKS/HTTP 混合入站（默认 127.0.0.1:${ui.settings.localSocksPort}）；应用需手动设置代理。", "No VPN tunnel; serves a local SOCKS/HTTP inbound only.")
                        ServiceMode.ROOT_TPROXY -> tr("三核均使用透明代理入站接管 IPv4 TCP/UDP，保留按应用分流。", "All three cores use transparent IPv4 TCP/UDP inbounds with app routing.")
                        ServiceMode.ROOT_TUN -> tr("sing-box / Mihomo 使用原生 TUN；Xray 使用 TUN2SOCKS 桥接。", "Native TUN for sing-box / Mihomo; TUN2SOCKS bridge for Xray.")
                        ServiceMode.ROOT_EBPF -> tr("实验模式：按应用截流后，由 TC/eBPF 将 IPv4 TCP/UDP 送入 sing-box / Mihomo 原生 TUN；Xray 不支持。", "Experimental TC/eBPF capture feeds IPv4 TCP/UDP into the native sing-box / Mihomo TUN. Xray is unsupported.")
                        ServiceMode.ROOT_TUN2SOCKS -> tr("独立 TUN2SOCKS 将流量送入所选内核的 SOCKS 入站，三核均可用。", "A separate TUN2SOCKS bridge feeds the selected core's SOCKS inbound.")
                        ServiceMode.ROOT_BPF2SOCKS -> tr("实验模式：TC/eBPF 将流量送入 TUN2SOCKS 桥，再接所选内核的 SOCKS 入站。需要系统 TC/eBPF 支持。", "Experimental TC/eBPF capture feeds a TUN2SOCKS bridge into the selected core's SOCKS inbound. Requires TC/eBPF support.")
                        ServiceMode.ROOT_REDIRECT -> tr("兼容模式：透明转发 TCP 与 DNS；其余受管 UDP 阻断。", "Compatibility mode: redirects TCP and DNS; blocks other managed UDP.")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (ui.settings.serviceMode.isRoot || ui.rootStatus.blocksVpn) {
                    Spacer(Modifier.height(8.dp))
                    com.yuybox.app.root.RootControlPanel()
                }
                Spacer(Modifier.height(4.dp))
                SwitchRow(
                    title = tr("允许应用绕过 VPN（allowBypass）", "Allow apps to bypass VPN"),
                    subtitle = tr(
                        "泄漏面开关：开启后部分应用可绕过 VPN 直接出网（不受代理/规则约束）；与 DENYLIST 分应用叠加时，被排除应用同样直连。普通场景不必开启。",
                        "Leak-surface switch: lets some apps send traffic outside the VPN (bypassing proxy/rules); stacks with per-app DENYLIST exclusions. Usually unnecessary.",
                    ),
                    checked = ui.settings.allowBypass,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(allowBypass = checked) } },
                )
                SwitchRow(
                    title = tr("开机自动连接", "Connect on boot"),
                    subtitle = tr(
                        "仅在系统已保存 VPN 授权时生效；否则静默跳过不打扰。手动停止（断开）过一次后，开机自连会失效，需要你在应用里手动点连接。",
                        "Only when VPN consent is already granted; otherwise silently skipped. After you manually disconnect once, connect-on-boot stops working until you tap Connect manually.",
                    ),
                    checked = ui.settings.autoConnectOnBoot,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(autoConnectOnBoot = checked) } },
                )
                Text(
                    tr("断线后会自动重连（指数退避）；网络切换由内核的默认网络监控处理。", "Reconnects automatically with backoff; network changes are handled by the core's default-network monitor."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (page == SettingsEntry.SERVICE) item(key = "engine") {
            SettingsCard(tr("内核", "Kernel")) {
                val unavailableLabel = tr("（不可用）", " (unavailable)")
                DropdownField(
                    label = tr("默认内核", "Default kernel"),
                    value = ui.settings.defaultEngine.name,
                    options = KernelEngine.entries.map { engine ->
                        val version = EngineRegistry.version(engine)
                        val available = EngineRegistry.isAvailable(engine)
                        engine.name to buildString {
                            append(EngineRegistry.displayName(engine))
                            if (version.isNotBlank()) append(" · $version")
                            if (!available) append(unavailableLabel)
                        }
                    },
                    onSelect = { selected ->
                        val engine = KernelEngine.valueOf(selected)
                        viewModel.updateSettings { s -> s.copy(defaultEngine = engine) }
                    },
                )
                Spacer(Modifier.height(6.dp))
                for (engine in KernelEngine.entries) {
                    val initError = EngineRegistry.initError(engine)
                    if (!initError.isNullOrBlank()) {
                        InfoBanner(
                            "${EngineRegistry.displayName(engine)}: $initError",
                            tone = BannerTone.WARN,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                }
                Text(
                    tr(
                        "节点可在编辑页单独覆盖内核；所选内核不可用时会明确报错，不会回退到其他内核。修改默认内核会触发热重载，运行中切换内核时自动停旧引擎并启动新引擎。",
                        "Each node can override the kernel; an unavailable kernel fails explicitly without falling back. Changing the default reloads and switches the running kernel when needed.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (page == SettingsEntry.TUN) item(key = "tun") {
            SettingsCard(tr("TUN 与入站", "TUN & inbounds")) {
                DropdownField(
                    label = tr("TUN 栈", "TUN stack"),
                    value = ui.settings.tunStack.name,
                    options = listOf(
                        TunStack.SYSTEM.name to "system",
                        TunStack.GVISOR.name to "gvisor",
                        TunStack.MIXED.name to "mixed",
                    ),
                    onSelect = { viewModel.updateSettings { s -> s.copy(tunStack = TunStack.valueOf(it)) } },
                )
                Spacer(Modifier.height(8.dp))
                DropdownField(
                    label = tr("IPv6 模式", "IPv6 mode"),
                    value = ui.settings.ipv6Mode.name,
                    options = buildList {
                        add(Ipv6Mode.DISABLED.name to tr("关：拦截 VPN 内的 IPv6 流量，屏蔽 AAAA", "Off · Block IPv6 traffic and AAAA replies in the VPN"))
                        add(Ipv6Mode.AUTO.name to tr("自动：当前网络有全局 IPv6 地址和默认路由时启用", "Auto · Enable with a global IPv6 address and default route"))
                        add(Ipv6Mode.ENABLED.name to tr("开：分配 IPv6 并代理全部 IPv6", "On: assign IPv6 and proxy it"))
                        if (ui.settings.ipv6Mode == Ipv6Mode.PROXY_ONLY) {
                            add(Ipv6Mode.PROXY_ONLY.name to tr("仅代理（旧兼容）：公网 IPv6 走代理，局域网绕过", "Proxy-only (legacy): global IPv6 proxied, LAN bypassed"))
                        }
                    },
                    onSelect = { viewModel.updateSettings { s -> s.copy(ipv6Mode = Ipv6Mode.valueOf(it)) } },
                )
                Spacer(Modifier.height(4.dp))
                SwitchRow(
                    title = tr("协议嗅探 sniff", "Protocol sniffing"),
                    subtitle = tr("TUN 入站启用 sniff，便于按域名/协议分流", "Enable sniffing on the TUN inbound"),
                    checked = ui.settings.sniffEnabled,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(sniffEnabled = checked) } },
                )
                LabeledField(mtuText, { mtuText = it.filter { ch -> ch.isDigit() }.take(5) }, tr("MTU（1280–65535）", "MTU (1280–65535)"), keyboardType = KeyboardType.Number)
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = {
                    val mtu = mtuText.toIntOrNull()
                    if (mtu == null || mtu !in 1280..65535) {
                        tunError = mtuErrorMsg
                    } else {
                        tunError = null
                        viewModel.updateSettings { s -> s.copy(tunMtu = mtu) }
                    }
                }) { Text(tr("应用 MTU", "Apply MTU")) }
                tunError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(8.dp))
                SwitchRow(
                    title = tr("本地 SOCKS/HTTP 混合入站", "Local SOCKS/HTTP mixed inbound"),
                    subtitle = tr(
                        "默认关闭。开启后其他本机应用可经此入站绕过分应用 VPN 限制。规则自检使用独立认证通道，无需开启此项。",
                        "Off by default. Local apps can bypass per-app VPN restrictions through this inbound. Rule checks use a separate authenticated connection and work with this switch off.",
                    ),
                    checked = ui.settings.localMixedEnabled,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(localMixedEnabled = checked, localMixedMigrationNotice = false) } },
                )
                LabeledField(portText, { portText = it.filter { ch -> ch.isDigit() }.take(5) }, tr("本地入站端口", "Local inbound port"), keyboardType = KeyboardType.Number)
                Spacer(Modifier.height(4.dp))
                SwitchRow(
                    title = tr("局域网共享", "Share on LAN"),
                    subtitle = tr("监听 0.0.0.0（请设置用户名密码）；同网段设备可使用此代理", "Listen on 0.0.0.0 (set username/password)"),
                    checked = ui.settings.lanShareEnabled,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(lanShareEnabled = checked) } },
                )
                if (ui.settings.lanShareEnabled) {
                    LabeledField(lanUser, { lanUser = it }, tr("局域网用户名", "LAN username"))
                    Spacer(Modifier.height(6.dp))
                    LabeledField(lanPass, { lanPass = it }, tr("局域网密码", "LAN password"), visualTransformation = PasswordVisualTransformation())
                    Spacer(Modifier.height(6.dp))
                }
                OutlinedButton(onClick = {
                    val port = portText.toIntOrNull()
                    if (port == null || port !in 1..65535) {
                        tunError = portErrorMsg
                    } else {
                        tunError = null
                        val user = lanUser
                        val pass = lanPass
                        viewModel.updateSettings { s ->
                            s.copy(localSocksPort = port, lanUsername = user, lanPassword = pass)
                        }
                    }
                }) { Text(tr("应用入站与局域网设置", "Apply inbound & LAN settings")) }
                tunError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("请只在可信网络共享，并填写用户名和密码。仅代理模式下必须启用本地入站。", "Use LAN sharing only on trusted networks and set a username and password. Proxy-only mode requires the local inbound."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (page == SettingsEntry.SPEED) item(key = "speed") {
            SettingsCard(tr("测速与健康检查", "Speed & health checks")) {
                LabeledField(testUrl, { testUrl = it }, tr("URL 测速地址", "Test URL"), hint = "https://www.gstatic.com/generate_204", keyboardType = KeyboardType.Uri)
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabeledField(timeoutText, { timeoutText = it.filter { ch -> ch.isDigit() }.take(5) }, tr("超时（毫秒）", "Timeout (ms)"), keyboardType = KeyboardType.Number, modifier = Modifier.weight(1f))
                    LabeledField(concurrencyText, { concurrencyText = it.filter { ch -> ch.isDigit() }.take(2) }, tr("并发数", "Concurrency"), keyboardType = KeyboardType.Number, modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = {
                    val timeout = timeoutText.toIntOrNull()
                    val concurrency = concurrencyText.toIntOrNull()
                    val url = testUrl.trim()
                    when {
                        !(url.startsWith("http://") || url.startsWith("https://")) ->
                            speedError = speedUrlErrorMsg
                        timeout == null || timeout !in 500..30000 ->
                            speedError = speedTimeoutErrorMsg
                        concurrency == null || concurrency !in 1..32 ->
                            speedError = speedConcurrencyErrorMsg
                        else -> {
                            speedError = null
                            viewModel.updateSettings { s -> s.copy(testUrl = url, testTimeoutMs = timeout, testConcurrency = concurrency) }
                        }
                    }
                }) { Text(tr("应用测速设置", "Apply speed test settings")) }
                speedError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("TCP 测速直接用当前网络连接节点；URL 测速通过运行中的内核出站完成，需要先连接，且不会打断已有连接。", "TCP tests connect to the node directly; URL tests run through the active core and require a connection."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                SwitchRow(
                    title = tr("节点健康检查（自动故障转移）", "Node health check (auto failover)"),
                    subtitle = tr(
                        "默认开启。单节点连续 3 次探活失败时，尝试切换到同订阅或分组内延迟最低的可用节点。" +
                            "Xray 选择组的固定默认成员仅监控并通知。需要自动切换时请清除组默认成员后重连。" +
                            "监控范围：仅单节点（未分组/文件夹节点、SELECTOR 组当前选中节点）；URL_TEST/CHAIN 组与 detour 链不接管；" +
                            "sing-box 和 Mihomo 按节点标签探活，Xray 经独立认证通道向当前节点发送 HTTPS 请求。探活不需要开启本地入站，也不受用户路由规则影响。" +
                            "切换后已建立的存量长连接不会自动断开，仍走旧节点直到重连；息屏时探活间隔拉长。",
                        "After 3 consecutive failures, tries the lowest-latency available node in the same group or subscription. " +
                            "Fixed Xray selector defaults support monitoring and alerts only. Clear the default and reconnect to allow failover. " +
                            "Scope: single node only (ungrouped/folder node, SELECTOR group's current node); URL_TEST/CHAIN groups and detour chains are not taken over; " +
                            "sing-box and Mihomo probe the node by tag. Xray sends HTTPS requests through the selected node using a private authenticated listener. Probes work with the local proxy off and bypass user routing rules. " +
                            "Existing long-lived connections are not closed and keep using the old node until they reconnect; probe interval is longer with the screen off.",
                    ),
                    checked = ui.settings.nodeHealthCheckEnabled,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(nodeHealthCheckEnabled = checked) } },
                )
                if (ui.settings.nodeHealthCheckEnabled && XrayHealthProbe.target(ui.settings.testUrl) == null) {
                    InfoBanner(tr(
                        "当前测速地址无法用于 Xray 节点健康检查，请使用 443 端口且不含账号密码的 HTTPS 地址。",
                        "Xray health checks are unavailable for this test URL. Use HTTPS on port 443 without credentials.",
                    ), tone = BannerTone.WARN)
                }
                Spacer(Modifier.height(4.dp))
                LabeledField(
                    healthIntervalText,
                    { healthIntervalText = it.filter { ch -> ch.isDigit() }.take(3) },
                    tr("健康检查间隔（秒，15–600）", "Health check interval (s, 15–600)"),
                    keyboardType = KeyboardType.Number,
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = {
                    val seconds = healthIntervalText.toIntOrNull()
                    if (seconds == null || seconds !in 15..600) {
                        healthError = healthIntervalErrorMsg
                    } else {
                        healthError = null
                        viewModel.updateSettings { s -> s.copy(nodeHealthCheckIntervalSeconds = seconds) }
                    }
                }) { Text(tr("应用健康检查间隔", "Apply health check interval")) }
                healthError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(4.dp))
                LabeledField(
                    healthCooldownText,
                    { healthCooldownText = it.filter { ch -> ch.isDigit() }.take(3) },
                    tr("自动切换冷却（秒，10–600）", "Failover cooldown (s, 10–600)"),
                    keyboardType = KeyboardType.Number,
                )
                Spacer(Modifier.height(4.dp))
                OutlinedButton(onClick = {
                    val seconds = healthCooldownText.toIntOrNull()
                    if (seconds == null || seconds !in 10..600) {
                        healthCooldownError = healthCooldownErrorMsg
                    } else {
                        healthCooldownError = null
                        viewModel.updateSettings { s -> s.copy(nodeHealthCheckCooldownSeconds = seconds) }
                    }
                }) { Text(tr("应用自动切换冷却", "Apply failover cooldown")) }
                healthCooldownError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(onClick = { viewModel.resetAllTraffic() }, modifier = Modifier.fillMaxWidth()) {
                    Text(tr("重置全部节点流量统计", "Reset all node traffic stats"))
                }
            }
        }
        if (page == SettingsEntry.SUBSCRIPTION_UPDATES) item(key = "subscription-updates") {
            SettingsCard(tr("订阅更新与通知", "Subscription updates & notifications")) {
                LabeledField(intervalText, { intervalText = it.filter { ch -> ch.isDigit() }.take(3) }, tr("订阅更新间隔（小时）", "Subscription interval (hours)"), keyboardType = KeyboardType.Number)
                Spacer(Modifier.height(6.dp))
                OutlinedButton(onClick = {
                    val hours = intervalText.toIntOrNull()
                    if (hours == null || hours !in 1..168) {
                        subError = intervalErrorMsg
                    } else {
                        subError = null
                        viewModel.updateSettings { s -> s.copy(subscriptionIntervalHours = hours) }
                    }
                }) { Text(tr("应用订阅间隔", "Apply interval")) }
                subError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(6.dp))
                SwitchRow(
                    title = tr("订阅更新经当前选中代理 (proxy)", "Update subscriptions via selected proxy"),
                    subtitle = tr(
                        "默认直连；开启后经当前代理的本地 SOCKS/HTTP 入站下载，需要已连接且本地入站开启。单个订阅可在编辑里覆盖。",
                        "Direct by default; when on, downloads go through the active proxy's local SOCKS/HTTP inbound (requires a connection and local inbound). Each subscription can override this.",
                    ),
                    checked = ui.settings.subscriptionUpdateViaProxy,
                    onCheckedChange = { checked ->
                        viewModel.updateSettings { s -> s.copy(subscriptionUpdateViaProxy = checked) }
                    },
                )
                Spacer(Modifier.height(6.dp))
                // 1.0.16 第三轮：订阅通知开关（此前只有数据字段没有 UI 入口）。同一开关同时控制
                // 「订阅更新失败通知」与「后台/手动更新删除当前节点并自动切换」的 fallback 通知。
                SwitchRow(
                    title = tr("订阅更新通知（含当前节点被删自动切换）", "Subscription update notifications (incl. auto-switch)"),
                    subtitle = tr(
                        "控制订阅更新失败通知，以及订阅更新删除当前选中节点并自动切换到其它节点时的通知；" +
                            "关闭后仍会写入日志（不静默），可在日志页查看。",
                        "Controls subscription update failure notifications and notifications when an update deletes the selected profile and switches to a fallback node. When off, the change is still logged (never silent) and visible in Logs.",
                    ),
                    checked = ui.settings.notificationEnabled,
                    onCheckedChange = { checked ->
                        viewModel.updateSettings { s -> s.copy(notificationEnabled = checked) }
                    },
                )
            }
        }
        if (page == SettingsEntry.PRIVACY) item(key = "security") {
            SettingsCard(tr("安全与隐私", "Security & privacy")) {
                SwitchRow(
                    title = tr("应用锁（PIN）", "App lock (PIN)"),
                    subtitle = tr("启动或切回时要求输入 PIN；PIN 以 PBKDF2 哈希保存", "Require a PIN at launch; stored as a PBKDF2 hash"),
                    checked = ui.settings.appLockEnabled,
                    onCheckedChange = { want -> pinDialogEnable = want },
                )
                SwitchRow(
                    title = tr("禁止截屏/录屏", "Block screenshots/recording"),
                    subtitle = tr("对最近任务界面隐藏内容（FLAG_SECURE）", "Hide content in screenshots and recents (FLAG_SECURE)"),
                    checked = ui.settings.secureScreen,
                    onCheckedChange = { checked -> viewModel.updateSettings { s -> s.copy(secureScreen = checked) } },
                )
                Text(
                    tr("节点凭据、订阅 URL 与 WebDAV/局域网友口令以 AES-GCM 加密存储；密钥优先放在 Android Keystore。日志与配置预览会自动脱敏。", "Credentials and passwords are stored with AES-GCM using Android Keystore. Logs and config preview are redacted."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (ui.about?.fallbackCipher == true) {
                    Spacer(Modifier.height(6.dp))
                    InfoBanner(tr("注意：本机正在使用应用私有目录内的随机备用密钥（曾发生 Keystore 异常，安全性弱于 Keystore）；为保持旧数据可读，暂保留此密钥。", "Note: an app-private fallback key is in use after a Keystore outage. It is retained to keep existing data readable and offers weaker protection than Keystore."), tone = BannerTone.WARN)
                }
            }
        }
        if (page == SettingsEntry.LOG_LEVEL) item(key = "logs") {
            SettingsCard(tr("日志", "Logs")) {
                DropdownField(
                    label = tr("日志级别", "Log level"),
                    value = ui.settings.logLevel.name,
                    options = LogLevel.values().map { it.name to it.name.lowercase() },
                    onSelect = { viewModel.updateSettings { s -> s.copy(logLevel = LogLevel.valueOf(it)) } },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    tr("级别在连接/重载时下发给内核；界面始终只保留最近 ${ui.settings.logMaxLines} 行，空闲时不轮询。", "The level is sent on connect/reload; at most the latest ${ui.settings.logMaxLines} lines are kept; no polling when idle."),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (page == SettingsEntry.SERVICE) item(key = "kernels") {
            SettingsCard(tr("内核版本", "Kernel versions")) {
                InfoRow(tr("默认内核", "Default core"), kernelDisplayName(ui.settings.defaultEngine))
                InfoRow("sing-box", BuildConfig.LIBBOX_VERSION)
                InfoRow("Mihomo", BuildConfig.MIHOMO_VERSION)
                InfoRow("Xray", BuildConfig.XRAY_VERSION)
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "节点/链路实际使用的内核由全局默认内核与节点级覆盖共同决定（节点覆盖优先）；上面三行是本 APK 内置的固定内核版本。",
                        "A node/chain uses the core chosen by the global default plus the per-node override (override wins); the three versions above are the fixed cores bundled in this APK.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (page == SettingsEntry.GEO) item(key = "geodata") {
            SettingsCard(tr("Geo 数据与规则集", "Geo data & rule sets")) {
                val geodata = ui.geodataStatus
                val busy = ui.ruleDataBusy
                if (ui.ruleBatchSaving) {
                    Text(tr("正在保存分流规则，请稍后再更新。", "Saving routing rules. Please wait before updating."),
                        style = MaterialTheme.typography.bodySmall)
                }
                GeoDataHistory(geodata)
                InfoRow(
                    tr("数据来源", "Source"),
                    geodata.source ?: tr("未知", "Unknown"),
                )
                Spacer(Modifier.height(6.dp))
                GeoDataModePicker(ui.settings.geoDataMode, busy) { mode ->
                    viewModel.updateSettings { it.withGeoDataMode(mode) }
                }
                GeoDataMirrorEditor(ui.settings.geoDataMirror, busy) { origin ->
                    viewModel.updateSettings { it.copy(geoDataMirror = origin) }
                }
                if (ui.geodataUpdateError != null) {
                    GeoDataErrorDetails(ui)
                } else if (geodata.state != GeoDataState.READY && !ui.geodataBusy) {
                    Spacer(Modifier.height(6.dp))
                    InfoBanner(
                        geodata.detail ?: tr(
                            "geodata 尚未就绪：Mihomo/Xray 首次使用前需要联网下载。",
                            "Geodata not ready: a network download is required before first use of Mihomo/Xray.",
                        ),
                        tone = BannerTone.WARN,
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { viewModel.updateGeoData() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("settings-update-geo"),
                ) {
                    if (ui.geodataBusy) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        if (ui.geodataBusy) tr("正在更新…", "Updating…")
                        else if (ui.geodataUpdateError != null) tr("重试更新", "Retry update")
                        else tr("立即更新 GeoIP/GeoSite", "Update GeoIP/GeoSite now"),
                    )
                }
                OutlinedButton(
                    onClick = viewModel::refreshRuleSets,
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth().testTag("settings-update-srs"),
                ) {
                    if (ui.ruleSetsBusy) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(if (ui.ruleSetsBusy) tr("正在更新规则集…", "Updating rule sets…")
                        else tr("更新 sing-box 规则集", "Update sing-box rule sets"))
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "GeoIP/GeoSite 每 12 小时检查，校验通过后才替换。sing-box 规则集使用相同通道，从官方源补齐缺失项并刷新缓存。",
                        "GeoIP and GeoSite are checked every 12 hours and verified before installation. Sing-box uses this route to fetch missing rule sets and refresh cached ones from official sources.",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    pinDialogEnable?.let { enable ->
        PinDialog(
            enable = enable,
            onDismiss = { pinDialogEnable = null },
            onConfirm = { pin ->
                pinDialogEnable = null
                viewModel.setAppLock(enable, pin)
            },
        )
    }
}

@Composable
private fun PinDialog(enable: Boolean, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var pin by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val pinMinMsg = tr("PIN 至少 4 位", "PIN must be at least 4 digits")
    val pinMismatchMsg = tr("两次输入的 PIN 不一致", "PINs do not match")
    val pinCurrentMsg = tr("请输入当前 PIN", "Enter the current PIN")
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (enable) tr("开启应用锁", "Enable app lock") else tr("关闭应用锁", "Disable app lock")) },
        text = {
            Column {
                if (enable) {
                    Text(tr("设置 4–12 位数字 PIN。请牢记：忘记 PIN 需要清除应用数据。", "Choose a 4–12 digit PIN. If you forget it you must clear app data."), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    LabeledField(pin, { pin = it.filter { ch -> ch.isDigit() }.take(12) }, tr("新 PIN", "New PIN"), keyboardType = KeyboardType.NumberPassword, visualTransformation = PasswordVisualTransformation())
                    Spacer(Modifier.height(8.dp))
                    LabeledField(confirm, { confirm = it.filter { ch -> ch.isDigit() }.take(12) }, tr("确认 PIN", "Confirm PIN"), keyboardType = KeyboardType.NumberPassword, visualTransformation = PasswordVisualTransformation())
                } else {
                    Text(tr("输入当前 PIN 以关闭应用锁。", "Enter the current PIN to disable app lock."), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    LabeledField(pin, { pin = it.filter { ch -> ch.isDigit() }.take(12) }, tr("当前 PIN", "Current PIN"), keyboardType = KeyboardType.NumberPassword, visualTransformation = PasswordVisualTransformation())
                }
                error?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (enable) {
                    if (pin.length < 4) {
                        error = pinMinMsg
                    } else if (pin != confirm) {
                        error = pinMismatchMsg
                    } else {
                        onConfirm(pin)
                    }
                } else {
                    if (pin.length < 4) {
                        error = pinCurrentMsg
                    } else {
                        onConfirm(pin)
                    }
                }
            }) { Text(tr("确定", "Confirm")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@Composable
private fun InfoRow(label: String, value: String, valueColor: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurface) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.Top) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(112.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = valueColor, modifier = Modifier.weight(1f))
    }
}

@Composable
fun AboutScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier, updatesOnly: Boolean = false) {
    val context = LocalContext.current
    val about = ui.about
    val update = ui.updateState
    var downloadId by rememberSaveable(update.assetUrl) { mutableStateOf<Long?>(null) }
    var downloadStatus by remember(update.assetUrl) { mutableStateOf<UpdateDownload.Status?>(null) }
    var launchFailed by remember(update.assetUrl, update.url) { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(downloadId, lifecycle) {
        val id = downloadId ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val status = withContext(Dispatchers.IO) { UpdateDownload.status(context, id) }
                downloadStatus = status
                if (status != UpdateDownload.Status.ACTIVE) break
                delay(2_000)
            } while (true)
        }
    }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!updatesOnly) item(key = "header") {
            YuyCard(Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(com.yuybox.app.R.drawable.ic_tile),
                        contentDescription = null,
                        modifier = Modifier.size(52.dp).padding(6.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("YUY-Box", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            tr("三内核 Android 代理客户端 · GPL-3.0", "Multi-core Android proxy client · GPL-3.0"),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                InfoRow(tr("应用版本", "App version"), "${about?.appVersion ?: BuildConfig.VERSION_NAME} (${about?.versionCode ?: BuildConfig.VERSION_CODE})")
                val reported = about?.reportedKernel?.takeIf { it.isNotBlank() } ?: tr("未读取到", "unavailable")
                InfoRow(
                    tr("sing-box 内核", "sing-box core"),
                    tr("预期 ${about?.expectedKernel ?: BuildConfig.LIBBOX_VERSION} · 实际报告 $reported", "expected ${about?.expectedKernel ?: BuildConfig.LIBBOX_VERSION} · reported $reported"),
                )
                InfoRow("Mihomo 内核", about?.expectedMihomo ?: BuildConfig.MIHOMO_VERSION)
                InfoRow("Xray 内核", about?.expectedXray ?: BuildConfig.XRAY_VERSION)
                InfoRow(tr("默认内核", "Default core"), kernelDisplayName(ui.settings.defaultEngine))
                InfoRow(tr("设备", "Device"), "${about?.device ?: ""} · Android SDK ${about?.androidSdk ?: 0}")
                val initError = about?.libboxInitError
                if (!initError.isNullOrBlank()) {
                    Spacer(Modifier.height(6.dp))
                    InfoBanner(initError, tone = BannerTone.ERROR)
                }
            }
        }
        item(key = "update") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("检查更新", "Check for updates"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "只查询本项目仓库（${about?.updateRepo ?: BuildConfig.UPDATE_REPO}）的正式发布；只有远端版本严格高于当前版本时才会提示更新，绝不提示降级。",
                        "Only checks this project's repository (${about?.updateRepo ?: BuildConfig.UPDATE_REPO}) for stable releases; only strictly newer versions are offered, never downgrades.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                Button(onClick = { viewModel.checkForUpdates() }, enabled = !update.checking) {
                    if (update.checking) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    } else {
                        Icon(YuyIcons.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (update.checking) tr("检查中…", "Checking…") else tr("检查更新", "Check for updates"))
                }
                val err = update.error
                if (!err.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    InfoBanner(err, tone = BannerTone.ERROR)
                }
                when (update.newer) {
                    true -> {
                        Spacer(Modifier.height(8.dp))
                        InfoBanner(
                            tr(
                                "发现新版本 v${update.latestVersion}（当前 v${about?.appVersion ?: BuildConfig.VERSION_NAME}）。",
                                "New version v${update.latestVersion} is available (current v${about?.appVersion ?: BuildConfig.VERSION_NAME}).",
                            ),
                            tone = BannerTone.OK,
                            icon = YuyIcons.Check,
                        )
                        if (update.notes.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(
                                tr("更新日志：", "Release notes:"),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                update.notes.take(4000),
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 20,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        if (update.assetUrl.isNotBlank()) {
                            Button(
                                enabled = downloadStatus != UpdateDownload.Status.ACTIVE,
                                onClick = {
                                    launchFailed = false
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                        try {
                                            downloadId = UpdateDownload.enqueue(context, update.assetUrl, update.assetName)
                                            downloadStatus = UpdateDownload.Status.ACTIVE
                                        } catch (_: Exception) {
                                            downloadId = null
                                            downloadStatus = UpdateDownload.Status.FAILED
                                        }
                                    } else {
                                        launchFailed = runCatching {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.assetUrl)))
                                        }.isFailure
                                    }
                                },
                            ) {
                                Text(
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) tr("下载 APK（系统下载器）", "Download APK (system downloader)")
                                    else tr("在浏览器中下载 APK", "Download APK in browser"),
                                )
                            }
                            if (update.assetName.isNotBlank()) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    tr("安装包：${update.assetName}", "Package: ${update.assetName}"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                        }
                        OutlinedButton(enabled = update.url.isNotBlank(), onClick = {
                            launchFailed = runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.url)))
                            }.isFailure
                        }) { Text(tr("打开发布页（手动下载安装）", "Open release page (manual download)")) }
                        if (launchFailed) {
                            InfoBanner(tr("未能打开浏览器或下载器，请使用其他浏览器访问项目发布页。", "Could not launch a browser or downloader. Open the release page in another browser."), tone = BannerTone.ERROR)
                        }
                        when (downloadStatus) {
                            UpdateDownload.Status.ACTIVE -> Text(tr("系统正在处理下载…", "Download in progress…"))
                            UpdateDownload.Status.COMPLETE -> InfoBanner(tr("APK 已下载至系统下载目录。", "APK saved to the system Downloads folder."), tone = BannerTone.OK)
                            UpdateDownload.Status.FAILED -> InfoBanner(tr("APK 下载失败，请重试或在发布页手动下载。", "APK download failed. Retry or download manually from the release page."), tone = BannerTone.ERROR)
                            UpdateDownload.Status.UNAVAILABLE -> InfoBanner(tr("无法确认下载状态，请查看系统下载记录。", "Download status unavailable. Check system Downloads."))
                            null -> Unit
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            tr(
                                "下载由系统浏览器/下载器完成，本项目不提供应用内静默安装；请下载签名 APK 后手工安装。",
                                "Downloads are handled by the system browser/download manager; no in-app silent install. Install the signed APK manually.",
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    false -> {
                        Spacer(Modifier.height(8.dp))
                        InfoBanner(
                            tr(
                                "当前已是最新版本（最新正式版：v${update.latestVersion}）。",
                                "You are up to date (latest stable: v${update.latestVersion}).",
                            ),
                            tone = BannerTone.OK,
                            icon = YuyIcons.Check,
                        )
                    }
                    null -> Unit
                }
            }
        }
        if (!updatesOnly) item(key = "tools") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("工具", "Tools"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        viewModel.selectScreen(AppScreen.CONFIG_PREVIEW)
                        viewModel.generatePreview()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(tr("查看当前生成的配置（按所选内核，脱敏）", "View generated config for the selected kernel (redacted)")) }
            }
        }
        if (!updatesOnly) item(key = "license") {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("开源许可与版权", "License & copyright"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                Text(
                    tr(
                        "YUY-Box 是全新项目，以 GNU 通用公共许可证第 3 版（GPL-3.0-or-later）发布，包含/链接同样以 GPL-3.0 发布的 sing-box 内核（libbox 1.14.12）。完整许可证见仓库根目录 LICENSE。\n\n" +
                            "界面布局与交互仅参考 NekoBox 的公开信息结构，不包含其代码、图标、素材或商标。\n\n" +
                            "Copyright (C) 2026 YUY-Box contributors.",
                        "YUY-Box is a new project licensed under GNU GPL v3 or later and links sing-box (libbox 1.14.12), also GPL-3.0. See the LICENSE file in the repository.\n\n" +
                            "Layout and interactions only reference NekoBox's public information structure; no NekoBox code, assets, icons or trademarks are used.\n\n" +
                            "Copyright (C) 2026 YUY-Box contributors.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("源码仓库：https://github.com/${about?.updateRepo ?: BuildConfig.UPDATE_REPO}", "Source: https://github.com/${about?.updateRepo ?: BuildConfig.UPDATE_REPO}"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun ConfigPreviewScreen(ui: UiState, viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val preview = ui.configPreview
    LaunchedEffect(Unit) {
        if (preview.json == null && !preview.loading && preview.errors.isEmpty() && preview.kernelError == null) {
            viewModel.generatePreview()
        }
    }
    Column(
        modifier = modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    tr("当前生成的完整配置（脱敏版）", "Generated config (redacted)"),
                    style = MaterialTheme.typography.titleSmall,
                )
                val previewEngine = preview.engine?.let { EngineRegistry.displayName(it) }
                val previewFormat = when (preview.format?.wire) {
                    "mihomo-yaml" -> "YAML"
                    "xray-json", "sing-box-json" -> "JSON"
                    else -> null
                }
                if (previewEngine != null || previewFormat != null) {
                    Text(
                        listOfNotNull(previewEngine, previewFormat).joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(onClick = { viewModel.generatePreview() }, enabled = !preview.loading) {
                if (preview.loading) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                }
                Text(tr("重新生成", "Regenerate"))
            }
        }
        InfoBanner(
            tr(
                "预览与连接使用同一套生成逻辑；密码、UUID、私钥、预共享密钥、认证串、Cookie 等会替换为 ***。校验错误带 field path，便于定位。",
                "Preview uses the same generator as connecting; passwords, UUIDs, keys, auth strings and cookies are replaced with ***. Errors carry a field path.",
            ),
            tone = BannerTone.INFO,
        )
        if (preview.loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp))
                Text(tr("正在生成并校验…", "Generating & validating…"))
            }
        }
        preview.kernelError?.let {
            InfoBanner(tr("内核校验未通过：", "Kernel validation failed: ") + it, tone = BannerTone.ERROR)
        }
        if (preview.errors.isNotEmpty()) {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("配置生成错误（${preview.errors.size}）", "Config errors (${preview.errors.size})"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(4.dp))
                preview.errors.forEach { msg ->
                    Column(Modifier.padding(vertical = 4.dp)) {
                        Text("• ${msg.message}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                        Text("  ${msg.code} @ ${msg.path}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (msg.hint.isNotBlank()) {
                            Text("  ${msg.hint}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
        if (preview.warnings.isNotEmpty()) {
            YuyCard(Modifier.fillMaxWidth()) {
                Text(tr("警告（不影响其余配置）", "Warnings"), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.tertiary)
                Spacer(Modifier.height(4.dp))
                preview.warnings.forEach { msg ->
                    Column(Modifier.padding(vertical = 3.dp)) {
                        Text("• ${msg.message}", style = MaterialTheme.typography.bodySmall)
                        Text("  ${msg.code} @ ${msg.path}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        val json = preview.json
        if (json != null) {
            Text(
                tr("配置长度 ${preview.rawLength} 字符（已脱敏）", "${preview.rawLength} chars (redacted)"),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            YuyCard(Modifier.fillMaxWidth(), contentPadding = PaddingValues(12.dp)) {
                SelectionContainer {
                    CodeText(json)
                }
            }
        } else if (!preview.loading && preview.errors.isEmpty() && preview.kernelError == null) {
            Text(tr("点击「重新生成」查看当前配置。", "Tap Regenerate to build the current config."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
