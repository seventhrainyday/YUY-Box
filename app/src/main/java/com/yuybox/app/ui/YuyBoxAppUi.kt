package com.yuybox.app.ui

import com.yuybox.app.ui.icons.YuyIcons

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.LocalActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.windowInsetsPadding
import com.yuybox.app.ui.theme.FrostedGlass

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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.yuybox.app.data.DeepLinkAction
import com.yuybox.app.data.SettingsIssue
import com.yuybox.app.BuildConfig
import com.yuybox.app.R
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.ui.components.GlassCapsule
import com.yuybox.app.ui.screens.AboutScreen
import com.yuybox.app.ui.screens.AppearancePreviewBar
import com.yuybox.app.ui.screens.BackupScreen
import com.yuybox.app.ui.screens.ChainBuilderScreen
import com.yuybox.app.ui.screens.ConfigPreviewScreen
import com.yuybox.app.ui.screens.ConnectionsScreen
import com.yuybox.app.ui.screens.DashboardScreen
import com.yuybox.app.ui.screens.DnsScreen
import com.yuybox.app.ui.screens.LogsScreen
import com.yuybox.app.ui.screens.NodePageState
import com.yuybox.app.ui.screens.ProfilesScreen
import com.yuybox.app.ui.screens.RoutingScreen
import com.yuybox.app.ui.screens.SettingsBackButton
import com.yuybox.app.ui.screens.SettingsEntry
import com.yuybox.app.ui.screens.SettingsScreen
import com.yuybox.app.ui.screens.SubscriptionsScreen
import com.yuybox.app.ui.screens.linksTo
import com.yuybox.app.ui.screens.rememberNodePageState
import com.yuybox.app.ui.state.AppScreen
import com.yuybox.app.ui.state.MainViewModel
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearanceBackdrop
import com.yuybox.app.ui.theme.AppearanceState
import com.yuybox.app.ui.theme.LocalGlass
import com.yuybox.app.ui.theme.YuyBoxTheme
import com.yuybox.app.ui.theme.connectionDotColor
import com.yuybox.app.ui.theme.formatBytes
import com.yuybox.app.ui.theme.formatSpeed
import com.yuybox.app.ui.theme.tr
import kotlinx.coroutines.launch

private data class DrawerEntry(val screen: AppScreen, val zh: String, val en: String, val icon: ImageVector)

private val drawerEntries = listOf(
    DrawerEntry(AppScreen.DASHBOARD, "主页", "Dashboard", YuyIcons.Home),
    DrawerEntry(AppScreen.PROFILES, "节点", "Profiles", YuyIcons.List),
    DrawerEntry(AppScreen.CHAIN, "链式构建", "Chain Builder", YuyIcons.SwapVert),
    DrawerEntry(AppScreen.ROUTING, "路由与分应用", "Routing & Apps", YuyIcons.Tune),
    DrawerEntry(AppScreen.DNS, "DNS", "DNS", YuyIcons.Dns),
    DrawerEntry(AppScreen.SUBSCRIPTIONS, "订阅", "Subscriptions", YuyIcons.Cloud),
    DrawerEntry(AppScreen.CONNECTIONS, "连接", "Connections", YuyIcons.SwapVert),
    DrawerEntry(AppScreen.LOGS, "日志", "Logs", YuyIcons.Article),
    DrawerEntry(AppScreen.BACKUP, "备份与同步", "Backup & Sync", YuyIcons.Share),
    DrawerEntry(AppScreen.SETTINGS, "设置", "Settings", YuyIcons.Settings),
    DrawerEntry(AppScreen.CONFIG_PREVIEW, "配置预览", "Config Preview", YuyIcons.Article),
    DrawerEntry(AppScreen.ABOUT, "关于", "About", YuyIcons.Info),
)

@Composable
private fun screenTitle(screen: AppScreen): String = when (screen) {
    AppScreen.DASHBOARD -> tr("YUY-Box", "YUY-Box")
    AppScreen.PROFILES -> tr("节点", "Profiles")
    AppScreen.CHAIN -> tr("链式构建器", "Chain Builder")
    AppScreen.ROUTING -> tr("路由与分应用", "Routing & Apps")
    AppScreen.DNS -> tr("DNS", "DNS")
    AppScreen.SUBSCRIPTIONS -> tr("订阅", "Subscriptions")
    AppScreen.CONNECTIONS -> tr("连接", "Connections")
    AppScreen.LOGS -> tr("日志", "Logs")
    AppScreen.BACKUP -> tr("备份与同步", "Backup & Sync")
    AppScreen.SETTINGS -> tr("设置", "Settings")
    AppScreen.CONFIG_PREVIEW -> tr("配置预览", "Config Preview")
    AppScreen.ABOUT -> tr("关于", "About")
}

@Composable
fun YuyBoxAppUi(viewModel: MainViewModel) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val appearance = remember(context) { AppearanceState(context) }
    val appearanceScope = rememberCoroutineScope()
    val wallpaperPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) appearanceScope.launch { appearance.replacePhoto(uri) }
    }
    val vpnLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        viewModel.onVpnPermissionResult(result.resultCode == android.app.Activity.RESULT_OK)
    }
    LaunchedEffect(Unit) {
        viewModel.vpnConsentRequests.collect { intent -> vpnLauncher.launch(intent) }
    }
    // 1.0.16 首次连接时运行时申请通知权限（Android 13+ POST_NOTIFICATIONS）。
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> viewModel.onNotificationPermissionResult(granted) }
    LaunchedEffect(Unit) {
        viewModel.notificationPermissionRequests.collect {
            notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val previewSettings = appearance.preview?.let { preset ->
        ui.settings.copy(dynamicColor = false, themeMode = preset.themeModeOnSelect(ui.settings.themeMode))
    } ?: ui.settings
    val options = appearance.options
    YuyBoxTheme(previewSettings, appearance.palette, options.opacity, options.corners,
        options.compactNodes, options.accent, dynamicBase = appearance.activePalette) {
        MatchSystemBarIcons()
        when {
            ui.settingsUnreadable -> SettingsRecoveryScreen(ui, viewModel)
            !ui.settingsLoaded -> LoadingSplash()
            ui.locked -> LockScreen(ui, viewModel)
            else -> {
                // A subscription alert can move the scaffold into or out of the banner container.
                val nodePage = rememberNodePageState(ui.profiles)
                SettingsRecoveryBanner(ui, onAcknowledgeMixed = {
                    viewModel.updateSettings { it.copy(localMixedMigrationNotice = false) }
                }) {
                    MainScaffold(
                        ui, viewModel, appearance,
                        onChoosePhoto = { wallpaperPicker.launch("image/*") },
                        onClearPhoto = { appearanceScope.launch { appearance.resetPhoto() } },
                        nodePage = nodePage,
                    )
                }
            }
        }
        if (ui.settingsUnreadable) return@YuyBoxTheme
        ui.pendingDeepLink?.let { action ->
            DeepLinkConfirmDialog(
                action = action,
                locked = ui.locked || !ui.settingsLoaded,
                onConfirm = { viewModel.confirmDeepLink() },
                onDismiss = { viewModel.cancelDeepLink() },
            )
        }
        ui.ruleDegradePrompt?.let { prompt ->
            RuleDegradeDialog(
                prompt = prompt,
                locked = ui.locked,
                onSkipOnce = { viewModel.skipUnsupportedRulesOnce() },
                onDisable = { viewModel.disableUnsupportedRules() },
                onCancel = { viewModel.cancelRuleDegrade() },
            )
        }
    }
}

@Composable
private fun MatchSystemBarIcons() {
    val activity = LocalActivity.current ?: return
    val view = LocalView.current
    val useDarkIcons = !LocalGlass.current.dark
    SideEffect {
        WindowCompat.getInsetsController(activity.window, view).apply {
            isAppearanceLightStatusBars = useDarkIcons
            isAppearanceLightNavigationBars = useDarkIcons
        }
    }
}

@Composable
private fun SettingsRecoveryScreen(ui: UiState, viewModel: MainViewModel) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(tr("无法读取本地设置", "Local settings are unreadable"), style = MaterialTheme.typography.headlineSmall)
            Text(
                if (SettingsIssue.MALFORMED_JSON in ui.settingsIssues) {
                    tr("设置格式损坏；原数据未改写，已阻止使用默认设置启动连接。", "The settings format is damaged. Original data was not overwritten, and connections cannot start with defaults.")
                } else {
                    tr("设置文件暂不可读；原数据未改写，已阻止使用默认设置启动连接。", "The settings file is inaccessible. Original data was not overwritten, and connections cannot start with defaults.")
                },
            )
            Text(tr("请先解锁设备，再重试读取。若重启后仍失败，请保留应用数据和已有备份，以便恢复；不要先清除数据。", "Unlock the device, then retry. If the error persists after restart, keep the app data and any existing backups for recovery. Do not clear data first."))
            Button(onClick = viewModel::retrySettingsRead) { Text(tr("重试读取", "Retry reading")) }
            if (ui.serviceStatus == ConnectionStatus.STARTED || ui.serviceStatus == ConnectionStatus.STARTING) {
                TextButton(onClick = viewModel::disconnect) { Text(tr("断开连接", "Disconnect")) }
            }
        }
    }
}

@Composable
private fun SettingsRecoveryBanner(ui: UiState, onAcknowledgeMixed: () -> Unit, content: @Composable () -> Unit) {
    val context = LocalContext.current
    if (ui.settingsIssues.isEmpty() && !ui.settings.localMixedMigrationNotice && ui.subscriptionAlertBanners.isEmpty()) {
        content()
        return
    }
    Column(Modifier.fillMaxSize().navigationBarsPadding()) {
        Box(Modifier.weight(1f)) { content() }
        Surface(color = MaterialTheme.colorScheme.errorContainer) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                if (SettingsIssue.WEB_DAV_PASSWORD in ui.settingsIssues) {
                    Text(tr("WebDAV 密码无法解密：请到「备份与同步」重新输入并保存。", "WebDAV password could not be decrypted. Re-enter and save it in Backup & Sync."))
                }
                if (SettingsIssue.LAN_PASSWORD in ui.settingsIssues) {
                    Text(tr("局域网共享密码无法解密：请在设置中重新输入密码，或关闭共享。", "The LAN sharing password could not be decrypted. Re-enter it in Settings or turn off sharing."))
                }
                if (ui.settingsIssues.isNotEmpty()) {
                    Text(tr("无法解密的密文未被自动覆盖。", "Unreadable password data was not automatically overwritten."))
                }
                if (ui.settings.localMixedMigrationNotice) {
                    Text(tr("升级安全提示：旧版本本地 SOCKS/HTTP 入站已关闭，避免绕过分应用限制。如需手动代理或局域网共享，请到「设置 → TUN 与入站」重新开启；端口和共享凭据均保留。", "Upgrade notice: the legacy local SOCKS/HTTP inbound was turned off to prevent bypassing per-app restrictions. To use manual proxy clients or LAN sharing, re-enable it in Settings → TUN & inbounds. Your port and sharing credentials are preserved."))
                    TextButton(onClick = onAcknowledgeMixed) { Text(tr("知道了，保持关闭", "Understood, keep it off")) }
                }
                ui.subscriptionAlertBanners.values.forEach { message -> Text(message) }
                if (ui.subscriptionAlertBanners.isNotEmpty()) {
                    TextButton(onClick = {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
                        })
                    }) { Text(tr("打开系统通知设置", "Open notification settings")) }
                }
            }
        }
    }
}

/**
 * 三选一降级弹窗：一条不支持规则不许绑架整份配置。
 * 取消是默认/阻断选项（fail-closed）；未选择前不会生成或应用新配置。
 */
@Composable
private fun RuleDegradeDialog(
    prompt: com.yuybox.app.ui.state.RuleDegradePrompt,
    locked: Boolean,
    onSkipOnce: () -> Unit,
    onDisable: () -> Unit,
    onCancel: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(tr("有当前内核不支持的规则", "Rules unsupported by the current engine")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    tr(
                        "新配置因下列规则被阻断（当前保持 fail-closed，旧连接/配置未改动）。请选择处理方式：",
                        "The new config is blocked by the rules below (fail-closed: the current connection/config is untouched). Choose how to proceed:",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    tr(
                        "共 ${prompt.items.size} 条规则；默认阻断（点取消、返回键或点外面都不会应用新配置）。",
                        "${prompt.items.size} rule(s); blocked by default (Cancel, Back or tapping outside applies nothing).",
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (locked) {
                    // 1.0.16 追加审计：应用锁定时降级弹窗不许绕过锁（禁用跳过本次/自动禁用，只允许取消/保持阻断）。
                    Text(
                        tr(
                            "应用已锁定：解锁后才能选择「跳过本次」或「自动禁用」；现在只能取消并保持阻断。",
                            "App is locked: unlock before skipping or disabling rules; only Cancel (keep blocked) is available now.",
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Spacer(Modifier.height(6.dp))
                prompt.items.forEach { item ->
                    Text(
                        "• ${item.label}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        "   ${item.reason}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onSkipOnce, enabled = !locked) {
                    Text(tr("跳过这些规则（仅本次）", "Skip these rules (this time)"))
                }
                TextButton(onClick = onDisable, enabled = !locked) {
                    Text(tr("自动禁用这些规则", "Disable these rules"))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(tr("取消（保持阻断）", "Cancel (keep blocked)")) }
        },
    )
}

/** 深链接确认弹窗：有副作用的链接必须由用户明确确认后才执行。 */
@Composable
private fun DeepLinkConfirmDialog(
    action: DeepLinkAction,
    locked: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = when (action.kind) {
        DeepLinkAction.Kind.TOGGLE -> tr("确认切换连接状态？", "Confirm toggle connection?")
        DeepLinkAction.Kind.ON -> tr("确认连接 VPN？", "Confirm connect VPN?")
        DeepLinkAction.Kind.OFF -> tr("确认断开 VPN？", "Confirm disconnect VPN?")
        DeepLinkAction.Kind.IMPORT -> tr("确认导入节点？", "Confirm import profiles?")
        DeepLinkAction.Kind.SUBSCRIPTION -> tr("确认添加订阅？", "Confirm add subscription?")
        DeepLinkAction.Kind.PROFILE -> tr("确认切换到该节点？", "Confirm switch profile?")
        else -> tr("确认执行操作？", "Confirm action?")
    }
    val detail = when (action.kind) {
        DeepLinkAction.Kind.IMPORT -> action.url ?: action.text ?: ""
        DeepLinkAction.Kind.SUBSCRIPTION -> action.url ?: ""
        DeepLinkAction.Kind.PROFILE -> action.profileId ?: ""
        else -> ""
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(
                    tr(
                        "外部链接请求执行以下操作。只有点击「确认」后才会执行；取消不会做任何改动。",
                        "An external link requests this action. It runs only after you tap Confirm; Cancel changes nothing.",
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                if (detail.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        detail.take(200),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (locked) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        tr("应用锁未解锁：解锁前不会执行该操作。", "App is locked: the action will not run until unlocked."),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !locked) { Text(tr("确认", "Confirm")) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("取消", "Cancel")) } },
    )
}

@Composable
private fun LoadingSplash() {
    Box(
        modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text("YUY-Box", style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun LockScreen(ui: UiState, viewModel: MainViewModel) {
    var pin by remember { mutableStateOf("") }
    val bg = Brush.verticalGradient(
        listOf(MaterialTheme.colorScheme.background, MaterialTheme.colorScheme.surfaceContainerLow),
    )
    Box(
        modifier = Modifier.fillMaxSize().background(bg).navigationBarsPadding().padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(76.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(YuyIcons.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(36.dp))
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(tr("YUY-Box 已锁定", "YUY-Box is locked"), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(6.dp))
            Text(
                tr("输入应用锁 PIN 继续", "Enter your app lock PIN to continue"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(20.dp))
            OutlinedTextField(
                value = pin,
                onValueChange = { pin = it.filter { ch -> ch.isDigit() }.take(12) },
                label = { Text(tr("PIN", "PIN")) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                shape = MaterialTheme.shapes.medium,
                isError = ui.lockError != null,
                supportingText = ui.lockError?.let { { Text(it) } },
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { viewModel.unlock(pin) }, enabled = pin.length >= 4, modifier = Modifier.fillMaxWidth()) {
                Text(tr("解锁", "Unlock"))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MainScaffold(
    ui: UiState,
    viewModel: MainViewModel,
    appearance: AppearanceState,
    onChoosePhoto: () -> Unit,
    onClearPhoto: () -> Unit,
    nodePage: NodePageState,
) {
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(ui.actionError) {
        ui.actionError?.let {
            snackbarHostState.showSnackbar(it, withDismissAction = true, duration = SnackbarDuration.Long)
            viewModel.dismissActionError()
        }
    }
    LaunchedEffect(ui.actionMessage) {
        ui.actionMessage?.let {
            snackbarHostState.showSnackbar(it, duration = SnackbarDuration.Short)
            viewModel.clearActionMessage()
        }
    }
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val settingsList = rememberLazyListState()
    var settingsPage by rememberSaveable { mutableStateOf<SettingsEntry?>(null) }
    val editor = if (ui.openTunSettings) SettingsEntry.TUN else settingsPage?.takeIf { it.screen == null }
    fun openSettings(page: SettingsEntry?) {
        settingsPage = page
        val target = page?.screen ?: AppScreen.SETTINGS
        if (ui.selectedScreen != target || ui.openTunSettings) viewModel.selectScreen(target)
    }
    // A linked screen opened from the directory returns to the same scroll position. A tab
    // or drawer navigation starts a fresh visit, including a direct IPv6 shortcut to TUN.
    val linkedScreen = settingsPage.linksTo(ui.selectedScreen)
    LaunchedEffect(ui.selectedScreen) {
        if (!linkedScreen && ui.selectedScreen != (settingsPage?.screen ?: AppScreen.SETTINGS)) settingsPage = null
    }
    val inSettingsChild = linkedScreen || (ui.selectedScreen == AppScreen.SETTINGS && editor != null)
    val returnFromSettings = { openSettings(editor.takeIf { linkedScreen }) }
    val nodeDetail = !linkedScreen && ui.selectedScreen != AppScreen.PROFILES && ui.selectedScreen.navigationTab == AppScreen.PROFILES
    BackHandler(enabled = (nodeDetail || inSettingsChild || appearance.preview != null) && !drawerState.isOpen) {
        when {
            nodeDetail -> viewModel.selectScreen(AppScreen.PROFILES)
            appearance.preview != null && !linkedScreen -> appearance.cancelPreview()
            else -> returnFromSettings()
        }
    }
    AppearanceBackdrop(appearance) { hasPhoto ->
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = drawerState.isOpen,
            drawerContent = {
                ModalDrawerSheet(
                    modifier = Modifier.width(300.dp),
                    drawerShape = RoundedCornerShape(topEnd = glass.radius(28.dp), bottomEnd = glass.radius(28.dp)),
                    drawerContainerColor = glass.chrome(scheme, minimum = 0.96f),
                ) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                        Spacer(Modifier.height(20.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 12.dp)) {
                            Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.size(44.dp)) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(YuyIcons.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                                }
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text("YUY-Box", style = MaterialTheme.typography.titleLarge)
                                Text(
                                    "v${BuildConfig.VERSION_NAME} · sing-box ${BuildConfig.LIBBOX_VERSION}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        drawerEntries.forEach { entry ->
                            NavigationDrawerItem(
                                label = { Text(tr(entry.zh, entry.en), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                selected = ui.selectedScreen == entry.screen,
                                onClick = {
                                    settingsPage = null
                                    viewModel.selectScreen(entry.screen)
                                    scope.launch { drawerState.close() }
                                },
                                icon = {
                                    if (entry.screen == AppScreen.ABOUT && ui.updateState.newer == true) {
                                        BadgedBox(badge = { Badge { Text(tr("新", "New")) } }) {
                                            Icon(entry.icon, contentDescription = tr("有新版本", "Update available"))
                                        }
                                    } else {
                                        Icon(entry.icon, contentDescription = null)
                                    }
                                },
                                colors = NavigationDrawerItemDefaults.colors(
                                    selectedContainerColor = scheme.primaryContainer,
                                    selectedTextColor = scheme.onPrimaryContainer,
                                    selectedIconColor = scheme.onPrimaryContainer,
                                ),
                                modifier = Modifier.padding(vertical = 1.dp),
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        if (ui.settings.appLockEnabled) {
                            NavigationDrawerItem(
                                label = { Text(tr("立即锁定", "Lock now")) },
                                selected = false,
                                onClick = {
                                    scope.launch { drawerState.close() }
                                    viewModel.lockNow()
                                },
                                icon = { Icon(YuyIcons.Lock, contentDescription = null) },
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        Text(
                            tr("GPL-3.0 开源 · 内核 sing-box 1.14.12", "GPL-3.0 · core sing-box 1.14.12"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            },
        ) {
            Scaffold(
                containerColor = Color.Transparent,
                contentColor = scheme.onBackground,
                topBar = {
                    if (ui.selectedScreen != ui.selectedScreen.navigationTab) CenterAlignedTopAppBar(
                        title = {
                            GlassCapsule {
                                Text(
                                    screenTitle(ui.selectedScreen),
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        },
                        navigationIcon = {
                            if (linkedScreen) {
                                SettingsBackButton(returnFromSettings, toAppearance = editor == SettingsEntry.APPEARANCE)
                            } else {
                                OpenMenuButton { scope.launch { drawerState.open() } }
                            }
                        },
                        actions = {
                            if (linkedScreen) OpenMenuButton { scope.launch { drawerState.open() } }
                            if (ui.settings.appLockEnabled) {
                                GlassCapsule {
                                    IconButton(onClick = { viewModel.lockNow() }) {
                                        Icon(YuyIcons.Lock, contentDescription = tr("锁定应用", "Lock app"))
                                    }
                                }
                            }
                        },
                        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                            containerColor = Color.Transparent,
                            scrolledContainerColor = Color.Transparent,
                        ),
                    )
                },
                bottomBar = {
                    Column(
                        Modifier.fillMaxWidth().windowInsetsPadding(
                            WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
                        ),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        appearance.preview?.let { preset ->
                            AppearancePreviewBar(preset, onCancel = appearance::cancelPreview) {
                                appearance.selectPalette(preset)
                                viewModel.updateSettings { s ->
                                    s.copy(dynamicColor = false, themeMode = preset.themeModeOnSelect(s.themeMode))
                                }
                            }
                        }
                        Column(Modifier.widthIn(max = 560.dp).fillMaxWidth()
                            .padding(horizontal = 16.dp).padding(bottom = 8.dp)) {
                            if (ui.selectedScreen != AppScreen.DASHBOARD) ConnectionBar(ui, viewModel)
                            FloatingNavigation(ui.selectedScreen) {
                                settingsPage = null
                                if (it == AppScreen.SETTINGS) settingsList.requestScrollToItem(0)
                                viewModel.selectScreen(it)
                            }
                        }
                    }
                },
                contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                snackbarHost = { SnackbarHost(snackbarHostState) },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    when (ui.selectedScreen) {
                        AppScreen.DASHBOARD -> DashboardScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.PROFILES -> ProfilesScreen(ui, viewModel, nodePage, Modifier.fillMaxSize())
                        AppScreen.CHAIN -> ChainBuilderScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.ROUTING -> RoutingScreen(
                            ui, viewModel, Modifier.fillMaxSize(),
                            onOpenGeo = { openSettings(SettingsEntry.GEO) },
                            onOpenInbound = { openSettings(SettingsEntry.TUN) },
                        )
                        AppScreen.DNS -> DnsScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.SUBSCRIPTIONS -> SubscriptionsScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.CONNECTIONS -> ConnectionsScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.LOGS -> LogsScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.BACKUP -> BackupScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.SETTINGS -> SettingsScreen(
                            ui, viewModel, appearance, hasPhoto, onChoosePhoto, onClearPhoto, Modifier.fillMaxSize(),
                            page = editor,
                            menuState = settingsList,
                            onOpenPage = { openSettings(it) },
                            onOpenMenu = { scope.launch { drawerState.open() } },
                        )
                        AppScreen.CONFIG_PREVIEW -> ConfigPreviewScreen(ui, viewModel, Modifier.fillMaxSize())
                        AppScreen.ABOUT -> AboutScreen(ui, viewModel, Modifier.fillMaxSize())
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenMenuButton(onClick: () -> Unit) {
    GlassCapsule {
        IconButton(onClick = onClick) {
            Icon(YuyIcons.Menu, contentDescription = tr("打开菜单", "Open menu"))
        }
    }
}

@Composable
private fun ConnectionBar(ui: UiState, viewModel: MainViewModel) {
    val status = ui.serviceStatus
    val connected = status == ConnectionStatus.STARTED
    val starting = status == ConnectionStatus.STARTING
    val action = connectionAction(status, ui.busy)
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val traffic by viewModel.trafficFlow.collectAsStateWithLifecycle()
    val currentLabel = when (ui.connectedProfileName) {
        "direct" -> tr("直连模式", "Direct mode")
        "block" -> tr("阻断", "Block")
        else -> ui.connectedProfileName
    }.ifBlank { tr("当前节点", "Current profile") }
    val statusColor by animateColorAsState(
        targetValue = when (status) {
            ConnectionStatus.STARTED -> connectionDotColor(glass.dark, starting = false)
            ConnectionStatus.STARTING -> connectionDotColor(glass.dark, starting = true)
            ConnectionStatus.FAILED -> scheme.error
            else -> scheme.outline
        },
        label = "statusColor",
    )
    GlassCapsule(
        Modifier.fillMaxWidth().padding(bottom = 5.dp),
        // Scaled corners keep the side controls clear if large fonts make the bar unusually tall.
        shape = MaterialTheme.shapes.extraLarge,
    ) {
        Box {
            if (starting) {
                Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 36.dp)
                    .height(2.dp).background(statusColor, CircleShape))
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .background(statusColor.copy(alpha = 0.16f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.size(10.dp).background(statusColor, CircleShape))
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f).clickable { viewModel.selectScreen(AppScreen.DASHBOARD) }) {
                    Text(
                        text = when (status) {
                            ConnectionStatus.STARTED -> tr("已连接", "Connected")
                            ConnectionStatus.STARTING -> tr("正在启动…", "Starting…")
                            ConnectionStatus.STOPPING -> tr("正在停止…", "Stopping…")
                            ConnectionStatus.FAILED -> tr("启动失败", "Failed")
                            ConnectionStatus.STOPPED -> tr("未连接", "Disconnected")
                        },
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            connected || status == ConnectionStatus.STARTING ->
                                currentLabel
                            status == ConnectionStatus.FAILED -> ui.serviceError?.takeIf { it.isNotBlank() } ?: tr("查看错误详情", "See error")
                            status == ConnectionStatus.STOPPING -> tr("请等待服务停止", "Waiting for shutdown")
                            else -> tr(
                                "点击右侧按钮连接（手动停止后不会自动重连）",
                                "Tap to connect (manual stop disables auto-reconnect)",
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (connected) {
                        Text(
                            text = if (!traffic.available) tr("流量暂不可用", "Traffic unavailable") else "↑ ${formatSpeed(traffic.uplinkBps)}  ↓ ${formatSpeed(traffic.downlinkBps)}  ·  ${tr("会话", "Session")} ${formatBytes(traffic.uploadTotal + traffic.downloadTotal)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                ConnectedButton(
                    connected = connected,
                    starting = starting,
                    enabled = action != ConnectionAction.WAIT,
                    onClick = {
                        when (action) {
                            ConnectionAction.CONNECT -> viewModel.connect()
                            ConnectionAction.DISCONNECT -> viewModel.disconnect()
                            ConnectionAction.WAIT -> Unit
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ConnectedButton(connected: Boolean, starting: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val scale by animateFloatAsState(if (starting) 1.04f else 1f, label = "buttonScale")
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(48.dp).scale(scale),
        shape = CircleShape,
        color = if (connected) scheme.primary else if (starting) scheme.tertiaryContainer else scheme.primaryContainer,
        contentColor = if (connected) scheme.onPrimary else if (starting) scheme.onTertiaryContainer else scheme.onPrimaryContainer,
        tonalElevation = 0.dp,
        shadowElevation = 1.dp,
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                YuyIcons.PowerSettingsNew,
                contentDescription = if (!enabled) tr("请稍候", "Please wait") else if (connected || starting) tr("断开连接", "Disconnect") else tr("连接", "Connect"),
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

@Composable
private fun FloatingNavigation(current: AppScreen, onOpen: (AppScreen) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    val shape = MaterialTheme.shapes.extraLarge
    val highlight = Brush.linearGradient(listOf(scheme.primaryContainer, scheme.surfaceContainerHigh))
    val glowColor = glass.accent2(scheme).copy(alpha = .28f)
    FrostedGlass(Modifier.fillMaxWidth().testTag("navigation-capsule"), CircleShape, minimumPhotoOpacity = .82f) {
        Row(
            Modifier.fillMaxWidth().selectableGroup().padding(5.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            navigationTabs.forEach { (screen, zh, en, icon) ->
                val selected = current.navigationTab == screen
                val fill = if (selected) Modifier.background(highlight, shape)
                    .border(1.dp, glass.outline(scheme, selected = true), shape) else Modifier
                val glow = if (selected && glass.dark) Modifier.drawBehind {
                    val radius = size.width * .82f
                    drawCircle(Brush.radialGradient(listOf(glowColor, Color.Transparent), center, radius), radius)
                } else Modifier
                Column(
                    Modifier.weight(1f).heightIn(min = 48.dp).clip(shape).then(fill).testTag("nav-" + screen.name)
                        .selectable(selected, role = Role.Tab) { onOpen(screen) }.padding(vertical = 5.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(icon, null, Modifier.size(23.dp).then(glow),
                        tint = if (selected) scheme.primary else scheme.onSurfaceVariant)
                    Text(tr(zh, en), fontSize = 11.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) scheme.onPrimaryContainer else scheme.onSurfaceVariant)
                }
            }
        }
    }
}
