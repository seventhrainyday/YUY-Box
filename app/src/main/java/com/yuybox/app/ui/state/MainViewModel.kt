package com.yuybox.app.ui.state

import android.app.Application
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.yuybox.app.BuildConfig
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.data.ConfirmedProfiles
import com.yuybox.app.data.DeepLinkAction
import com.yuybox.app.data.DeepLinkPolicy
import com.yuybox.app.data.LatencyRecord
import com.yuybox.app.data.ReloadHashTracker
import com.yuybox.app.data.RepoSnapshot
import com.yuybox.app.data.SettingsIssue
import com.yuybox.app.data.SettingsUnavailableException
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.logging.BuildIdentity
import com.yuybox.app.security.PinHasher
import com.yuybox.app.ui.theme.AppLanguage
import com.yuybox.app.ui.theme.resolveLanguage
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ConnectionView
import com.yuybox.app.service.DelayInfo
import com.yuybox.app.service.EngineCommands
import com.yuybox.app.service.ExitIpInfo
import com.yuybox.app.service.GroupView
import com.yuybox.app.service.LogLine
import com.yuybox.app.service.NodeTrafficRecord
import com.yuybox.app.service.OutboundTraffic
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.RuntimeModeUi
import com.yuybox.app.root.RootPhase
import com.yuybox.app.root.RootRuntime
import com.yuybox.app.root.RootStatus
import com.yuybox.app.root.RootTproxyService
import com.yuybox.app.service.TrafficStats
import com.yuybox.app.sub.BackgroundSelectionFallbackPolicy
import com.yuybox.app.sub.BackgroundUpdateReload
import com.yuybox.app.sub.SubscriptionUpdateResult
import com.yuybox.app.sub.SubscriptionScheduler
import com.yuybox.app.system.GeoDataFailure
import com.yuybox.app.system.GeoDataProvisioner
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataStatus
import com.yuybox.app.system.GeoDataTransaction
import com.yuybox.app.system.GeoDataUpdateResult
import com.yuybox.app.system.availableGeoTags
import com.yuybox.app.test.TcpProbeOutcome
import com.yuybox.app.test.TcpTester
import com.yuybox.app.util.ConfigHash
import com.yuybox.app.util.UpdateChecker
import com.yuybox.app.util.UpdateCheckException
import com.yuybox.app.util.UpdateCheckPolicy
import com.yuybox.app.util.UpdateCheckRequests
import com.yuybox.core.backup.BackupCodec
import com.yuybox.core.backup.BackupException
import com.yuybox.core.backup.BackupPayload
import com.yuybox.core.backup.WebDavClient
import com.yuybox.core.backup.WebDavConfig
import com.yuybox.core.backup.WebDavException
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.ConfigMessage
import com.yuybox.app.service.AppRouteHost
import com.yuybox.core.config.ConfigRedactor
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineCapabilities
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.link.LinkBuilder
import com.yuybox.core.link.SubscriptionParser
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DetourSource
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KERNEL_VERSION
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.MIHOMO_VERSION
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.ProfileImportDedupe
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.Subscription
import com.yuybox.core.model.SubscriptionDedupe
import com.yuybox.core.model.SubscriptionRefreshPolicy
import com.yuybox.core.model.SubscriptionWarningUi
import com.yuybox.core.model.XRAY_VERSION
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class AppScreen {
    DASHBOARD, PROFILES, CHAIN, ROUTING, DNS, SUBSCRIPTIONS, CONNECTIONS, LOGS, BACKUP, SETTINGS, ABOUT, CONFIG_PREVIEW,
}

data class ImportIssue(val line: Int, val message: String, val field: String?)

data class ImportReport(
    val title: String,
    val added: Int,
    val errors: List<ImportIssue> = emptyList(),
    val format: String = "",
    val detail: String = "",
)

data class TestProgress(val label: String, val done: Int, val total: Int)

/** 单条规则保存前预检结果（引擎 + EngineValidator 的 error/warning 混合列表）。 */
data class RulePreflightResult(val engine: KernelEngine, val messages: List<ConfigMessage>, val includeGfw: Boolean = false)

data class ConfigPreviewState(
    val loading: Boolean = false,
    /** 当前内核格式的配置文本（JSON 或 YAML，已脱敏）；字段名沿用 json 以兼容现有 UI。 */
    val json: String? = null,
    val errors: List<ConfigMessage> = emptyList(),
    val warnings: List<ConfigMessage> = emptyList(),
    val kernelError: String? = null,
    val rawLength: Int = 0,
    val engine: KernelEngine? = null,
    val format: ConfigFormat? = null,
)

data class UpdateState(
    val checking: Boolean = false,
    val newer: Boolean? = null,
    val latestVersion: String = "",
    val url: String = "",
    val assetUrl: String = "",
    val assetName: String = "",
    val notes: String = "",
    val error: String? = null,
)

data class BackupExport(
    val text: String,
    val suggestedName: String,
    val encrypted: Boolean,
)

data class AboutInfo(
    val appVersion: String,
    val versionCode: Int,
    val expectedKernel: String,
    val expectedMihomo: String,
    val expectedXray: String,
    val reportedKernel: String,
    val libboxInitError: String?,
    val androidSdk: Int,
    val device: String,
    val updateRepo: String,
    val fallbackCipher: Boolean,
)

data class UiState(
    val settingsLoaded: Boolean = false,
    val settingsIssues: Set<SettingsIssue> = emptySet(),
    val settingsUnreadable: Boolean = false,
    val settings: AppSettings = AppSettings(),
    val profiles: List<ProxyProfile> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RouteRule> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val latencies: Map<String, LatencyRecord> = emptyMap(),
    val serviceStatus: ConnectionStatus = ConnectionStatus.STOPPED,
    val rootStatus: RootStatus = RootStatus(),
    val serviceError: String? = null,
    val serviceWarnings: List<String> = emptyList(),
    /** 1.0.16 #34：通知权限关闭时健康告警的替代提示（主页应用内横幅）；null=无。 */
    val healthAlertBanner: String? = null,
    val subscriptionAlertBanners: Map<String, String> = emptyMap(),
    /** 1.0.16 第三轮：lanShare 通配监听未校验（/proc 不可读回退 loopback connect）的应用内横幅。 */
    val lanShareWildcardBanner: String? = null,
    val outboundDelays: Map<String, DelayInfo> = emptyMap(),
    val groupsState: Map<String, GroupView> = emptyMap(),
    val outboundTraffic: Map<String, OutboundTraffic> = emptyMap(),
    val nodeTraffic: Map<String, NodeTrafficRecord> = emptyMap(),
    val exitIp: ExitIpInfo? = null,
    val exitIpError: String? = null,
    val exitIpChecking: Boolean = false,
    val profileTags: Map<String, String> = emptyMap(),
    val tagProfiles: Map<String, String> = emptyMap(),
    /** CHAIN 组 id → 各跳出站 tag（首跳…末跳），来自最近一次成功生成的配置，用于逐跳测速与展示。 */
    val chainHopTags: Map<String, List<String>> = emptyMap(),
    val connectedProfileName: String = "",
    val connectedServiceMode: String = "VPN",
    val startedAt: Long = 0L,
    val locked: Boolean = false,
    val lockError: String? = null,
    val busy: Boolean = false,
    val refreshingSubscriptions: Boolean = false,
    val actionError: String? = null,
    val actionMessage: String? = null,
    val configErrors: List<ConfigMessage> = emptyList(),
    val configWarnings: List<ConfigMessage> = emptyList(),
    /** 25：界面设置与运行中会话分叉（新配置已提交但服务尚未确认 applied）时显示「待重连生效」。 */
    val pendingRestartNotice: String? = null,
    val selectedScreen: AppScreen = AppScreen.DASHBOARD,
    val openTunSettings: Boolean = false,
    val importReport: ImportReport? = null,
    val testProgress: TestProgress? = null,
    val configPreview: ConfigPreviewState = ConfigPreviewState(),
    val restorePreview: RestorePreviewState? = null,
    val backupBusy: Boolean = false,
    val ruleSetsBusy: Boolean = false,
    val hasRuleUndo: Boolean = false,
    val ruleBatchSaving: Boolean = false,
    /** GeoIP/GeoSite 数据状态（设置页显示数据日期；不触发网络）。 */
    val geodataStatus: GeoDataStatus = GeoDataStatus(GeoDataState.MISSING, detail = "尚未读取"),
    val geodataBusy: Boolean = false,
    val geodataUpdateError: String? = null,
    val geodataFailure: GeoDataFailure? = null,
    // A fast retry may finish between frames, so a busy flag alone cannot invalidate the index.
    val geodataRevision: Long = 0,
    val updateState: UpdateState = UpdateState(),
    val about: AboutInfo? = null,
    /** 等待用户确认的深链接动作（toggle/on/off/import/subscription/profile）。 */
    val pendingDeepLink: DeepLinkAction? = null,
    /** 不支持规则降级三选一弹窗（跳过本次 / 自动禁用 / 取消阻断）。 */
    val ruleDegradePrompt: RuleDegradePrompt? = null,
) {
    val ruleDataBusy: Boolean get() = geodataBusy || ruleSetsBusy || ruleBatchSaving
}

/** Template confirmation can download SRS and read Geo data. Reserve both before leaving the UI thread. */
private inline fun MutableStateFlow<UiState>.tryStartRuleUpdate(markBusy: (UiState) -> UiState): Boolean {
    while (true) {
        val current = value
        if (current.ruleDataBusy) return false
        if (compareAndSet(current, markBusy(current))) return true
    }
}

/** Both the nodes and subscriptions screens share this gate. Drop duplicate taps instead of queuing refreshes. */
internal suspend fun MutableStateFlow<UiState>.runSubscriptionRefresh(refresh: suspend () -> Unit) {
    while (true) {
        val current = value
        if (current.busy || current.refreshingSubscriptions) return
        if (compareAndSet(current, current.copy(refreshingSubscriptions = true))) break
    }
    try {
        refresh()
    } finally {
        update { it.copy(refreshingSubscriptions = false) }
    }
}

/** Keep diagnostics out of global errors and leave any unrelated connection operation alone. */
internal suspend fun MutableStateFlow<UiState>.runGeoUpdate(
    refresh: suspend () -> Pair<GeoDataUpdateResult, GeoDataStatus>,
): GeoDataUpdateResult? {
    if (!tryStartRuleUpdate { it.copy(geodataBusy = true, geodataUpdateError = null, geodataFailure = null) }) return null
    var status: GeoDataStatus? = null
    var failure: GeoDataFailure? = null
    var detail: String? = null
    try {
        val (result, installed) = refresh()
        status = installed
        if (result.success && installed.state == GeoDataState.READY) return result
        failure = result.failure
        detail = LogRedactor.redact(if (result.success) installed.detail.orEmpty() else result.message)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        detail = LogRedactor.redactThrowable(e)
    } finally {
        update { it.copy(
            geodataStatus = status ?: it.geodataStatus,
            geodataBusy = false, geodataUpdateError = detail, geodataFailure = failure, geodataRevision = it.geodataRevision + 1,
        ) }
    }
    return GeoDataUpdateResult(success = false, message = detail.orEmpty(), failure = failure, path = failure?.path)
}

/**
 * 应用唯一 ViewModel：持有仓库/服务状态的组合视图，并把所有用户操作编排为可测试的意图。
 * UI 只读取 [ui] 并调用本类方法，不直接触碰数据库、libbox 或网络安全逻辑。
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app: YuyBoxApp get() = getApplication()
    private val settingsRepository get() = app.settingsRepository
    private val repository get() = app.repository

    private val _ui = MutableStateFlow(UiState())
    val ui = _ui.asStateFlow()

    /**
     * 高频状态（流量/日志/连接）独立暴露为 Flow，由需要它们的「叶子」Composable 直接收集；
     * 不再进 UiState，避免每 500ms 流量刷新导致整个页面重组（审计第 16 项）。
     */
    val trafficFlow: StateFlow<TrafficStats> = combine(ServiceState.traffic, RootRuntime.status, RuntimeModeUi::traffic)
        .stateIn(viewModelScope, SharingStarted.Eagerly, TrafficStats())
    val logsFlow: StateFlow<List<LogLine>> = ServiceState.logs
    val connectionsFlow: StateFlow<List<ConnectionView>> = combine(ServiceState.connections, RootRuntime.status) { connections, root ->
        if (root.blocksVpn) emptyList() else connections.values.sortedByDescending { it.createdAt }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val connectionMutex = Mutex()
    private var connectionJob: Job? = null
    private var pendingOutcome: ConnectionManager.BuildOutcome.Success? = null
    private var userWantsConnected = false
    /**
     * 1.0.16 第四轮追加审计：最近一次用户停止请求（disconnect/删节点断开）是否尚未被新的连接取代。
     * 用于 connect() 在快速 stop→start 时不被「旧状态仍是 STARTED/STARTING」吞掉用户的新 START。
     */
    @Volatile
    private var stopRequested = false
    private var unlockedInSession = false
    private var testJob: Job? = null
    private val tcpRuns = TcpTestRuns {
        TcpSession(ServiceState.appliedGeneration.value, ServiceState.status.value,
            ServiceState.engine.value, ServiceState.serviceMode.value)
    }
    private val updateChecks = UpdateCheckRequests()
    private val processedDelays = LinkedHashSet<String>()
    private var lastScheduledAuto: Boolean? = null
    private var lastScheduledInterval: Int? = null
    // 必须在 init 启动的 ServiceState 收集器之前初始化：init 中的 Main.immediate 协程会同步触发
    // 状态收集 lambda（status STOPPED），若此处尚未初始化，`lastReloadHash = null` 会通过 setter
    // 访问未初始化的 reloadHashes 导致启动 NPE（v1.0.2 闪退根因）。
    private val reloadHashes = ReloadHashTracker()
    /**
     * 用户选择「跳过不支持的规则（本次）」的规则 id；进程内会话态（见 ConnectionManager.sessionSkippedRuleIds），
     * 服务侧自动重载沿用同一集合；断开/重连/切核/规则被编辑增删启停后清空重算（RuleSkipState）。
     */
    private var skippedRuleIds: Set<String>
        get() = ConnectionManager.sessionSkippedRuleIds
        set(value) {
            ConnectionManager.setSessionSkippedRuleIds(value)
        }

    private val _vpnConsent = Channel<Intent>(Channel.BUFFERED)
    val vpnConsentRequests: Flow<Intent> = _vpnConsent.receiveAsFlow()

    /** 1.0.16 首次连接时运行时申请通知权限（Android 13+ POST_NOTIFICATIONS）。 */
    private val _notificationPermissionRequests = Channel<Unit>(Channel.BUFFERED)
    val notificationPermissionRequests: Flow<Unit> = _notificationPermissionRequests.receiveAsFlow()
    private var notificationPermissionRequested = false

    private val _backupExports = Channel<BackupExport>(Channel.BUFFERED)
    val backupExports: Flow<BackupExport> = _backupExports.receiveAsFlow()

    init {
        _ui.update {
            it.copy(
                about = AboutInfo(
                    appVersion = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    expectedKernel = KERNEL_VERSION,
                    expectedMihomo = MIHOMO_VERSION,
                    expectedXray = XRAY_VERSION,
                    reportedKernel = app.libboxReportedVersion,
                    libboxInitError = app.libboxInitError,
                    androidSdk = Build.VERSION.SDK_INT,
                    device = "${Build.MANUFACTURER} ${Build.MODEL}",
                    updateRepo = BuildConfig.UPDATE_REPO,
                    fallbackCipher = app.cipher.usingFallbackKey,
                ),
            )
        }
        // First install and the worker can finish while the routing editor is visible.
        viewModelScope.launch {
            app.geoDataUpdater.lastUpdate.collect { result -> refreshGeoStatus(result) }
        }
        // 守卫阻断提示必须延迟到服务自动恢复有机会接管之后：跳板会先启动 YuyVpnService ACTION_START，
        // 服务把状态置为 STARTING/STARTED。1.0.8 这里在 init 立即判 guard blocking 导致 UI 误报
        // FAILED/blocked，即使服务随后已恢复。只有 1.2s 后仍为 STOPPED 且守卫仍在阻断时才报告。
        viewModelScope.launch {
            delay(1200)
            if (com.yuybox.app.service.GuardVpnService.isBlocking(app) &&
                ServiceState.status.value == ConnectionStatus.STOPPED
            ) {
                val blockedReason = com.yuybox.app.service.GuardVpnService.blockedReason(app)
                val reasonSuffix = blockedReason?.takeIf { it.isNotBlank() }?.let { "（原因：$it）" }.orEmpty()
                ServiceState.status.value = ConnectionStatus.FAILED
                ServiceState.error.value =
                    "上次内核切换未完成，网络已被守卫 VPN 阻断以防直连$reasonSuffix；请重试连接或点击断开以恢复直连。"
                PersistentLog.append(
                    "WARN",
                    "[ENGINE] delayed startup check: guard VPN still blocking with no active service; " +
                        "UI set FAILED/blocked blockedReason=${blockedReason ?: "none"}",
                )
            }
        }
        viewModelScope.launch {
            app.nodeTrafficStore.records.collect { records ->
                _ui.update { it.copy(nodeTraffic = records) }
            }
        }
        collectData()
        // 旧版规则 payload 是明文 JSON：启动后一次性迁移为密文（不升 Room schema；失败跳过不丢规则）。
        viewModelScope.launch {
            val migrated = runCatching { repository.migratePlaintextRulePayloads() }.getOrDefault(0)
            if (migrated > 0) {
                PersistentLog.append("INFO", "[RULE] migrated $migrated legacy plaintext rule payload(s) to encrypted storage")
            }
        }
        collectServiceState()
        collectSettings()
        collectDelayResults()
        // 启动后自动检查一次正式版更新；失败只写日志，手动「检查更新」才展示错误。
        viewModelScope.launch {
            delay(AUTO_UPDATE_CHECK_DELAY_MS)
            checkForUpdates(manual = false)
        }
    }

    private fun collectData() {
        viewModelScope.launch {
            // Publish the changed rows with matching live tags in a single update. A still-running
            // old config may keep reporting the old endpoint until a reload has succeeded.
            combine(repository.profiles, ServiceState.urlSession) { profiles, session ->
                withContext(Dispatchers.Default) { profiles to session?.matchingTags(profiles).orEmpty() }
            }.collect { (list, tags) -> _ui.update { it.copy(profiles = list, profileTags = tags) } }
        }
        viewModelScope.launch {
            repository.groups.collect { list -> _ui.update { it.copy(groups = list) } }
        }
        viewModelScope.launch {
            repository.rules.collect { list -> _ui.update { it.copy(rules = list) } }
        }
        viewModelScope.launch {
            repository.ruleUndoAvailable.collect { available -> _ui.update { it.copy(hasRuleUndo = available) } }
        }
        viewModelScope.launch {
            repository.subscriptions.collect { list -> _ui.update { it.copy(subscriptions = list) } }
        }
        viewModelScope.launch {
            repository.latencies.collect { map -> _ui.update { it.copy(latencies = map) } }
        }
    }

    private fun collectServiceState() {
        RootRuntime.restore(app)
        viewModelScope.launch {
            combine(ServiceState.status, RootRuntime.status) { vpn, root ->
                RuntimeModeUi.connectionStatus(vpn, root) to root
            }.collect { (status, root) ->
                _ui.update { it.copy(serviceStatus = status, rootStatus = root) }
                if (status == ConnectionStatus.FAILED || (status == ConnectionStatus.STOPPED &&
                        !RuntimeModeUi.keepConnectingAfterStop(status, connectionJob?.isActive == true, stopRequested))) {
                    userWantsConnected = false
                    lastReloadHash = null
                    reloadHashes.clearCandidate()
                    // 服务侧断开/失败（含通知栏/系统停止）同样结束「本次连接」：清空仅本次跳过。
                    clearRuleSkips(RuleSkipState.Reason.DISCONNECT)
                    // 失败/阻断/停止都必须退出 busy，绝不能永久转圈；错误通过 serviceError/actionError 显示。
                    _ui.update { it.copy(busy = false, pendingRestartNotice = null) }
                } else if (status == ConnectionStatus.STARTED) {
                    _ui.update { it.copy(busy = false) }
                }
            }
        }
        viewModelScope.launch {
            combine(ServiceState.error, RootRuntime.status) { vpn, root ->
                if (root.error != null) root.message else if (root.blocksVpn) null else vpn
            }.collect { e ->
                // 1.0.16 第三轮：内核/引擎错误原文出口（UI 错误横幅）统一脱敏，不展示凭据。
                _ui.update { it.copy(serviceError = e?.let { LogRedactor.redact(it) }) }
                // reload 失败（包括恢复旧配置时的错误）后清空 hash，允许重试同一配置。
                if (!e.isNullOrBlank()) lastReloadHash = null
            }
        }
        // 23：只把服务确认回写的 applied hash 记为已应用；确认后清「待重连生效」提示。
        viewModelScope.launch {
            combine(ServiceState.appliedConfigHash, ServiceState.urlSession) { hash, _ -> hash }.collect { applied ->
                if (!applied.isNullOrBlank()) {
                    reloadHashes.onServiceApplied(applied)
                    _ui.update { it.copy(pendingRestartNotice = null) }
                }
            }
        }
        viewModelScope.launch {
            combine(ServiceState.warnings, RootRuntime.status) { warnings, root -> if (root.blocksVpn) emptyList() else warnings }
                .collect { w -> _ui.update { it.copy(serviceWarnings = w) } }
        }
        viewModelScope.launch {
            combine(ServiceState.healthAlertBanner, RootRuntime.status) { banner, root -> banner.takeUnless { root.blocksVpn } }.collect { banner ->
                _ui.update { it.copy(healthAlertBanner = banner) }
            }
        }
        viewModelScope.launch {
            ServiceState.subscriptionAlertBanners.collect { banners ->
                _ui.update { it.copy(subscriptionAlertBanners = banners) }
            }
        }
        viewModelScope.launch {
            ServiceState.lanShareWildcardBanner.collect { banner ->
                _ui.update { it.copy(lanShareWildcardBanner = banner) }
            }
        }
        viewModelScope.launch {
            combine(ServiceState.outboundDelays, RootRuntime.status) { values, root -> if (root.blocksVpn) emptyMap() else values }
                .collect { d -> _ui.update { it.copy(outboundDelays = d) } }
        }
        viewModelScope.launch {
            combine(ServiceState.groups, RootRuntime.status) { values, root -> if (root.blocksVpn) emptyMap() else values }
                .collect { g -> _ui.update { it.copy(groupsState = g) } }
        }
        viewModelScope.launch {
            combine(ServiceState.outboundTraffic, RootRuntime.status) { values, root -> if (root.blocksVpn) emptyMap() else values }
                .collect { t -> _ui.update { it.copy(outboundTraffic = t) } }
        }
        viewModelScope.launch {
            ServiceState.exitIpChecks.state.collect { check ->
                _ui.update { it.copy(exitIp = check.info, exitIpChecking = check.checking, exitIpError = check.error) }
            }
        }
        viewModelScope.launch {
            ServiceState.tagProfiles.collect { t -> _ui.update { it.copy(tagProfiles = t) } }
        }
        viewModelScope.launch {
            ServiceState.chainHopTags.collect { t -> _ui.update { it.copy(chainHopTags = t) } }
        }
        viewModelScope.launch {
            combine(ServiceState.connectedProfileName, RootRuntime.status) { name, root -> if (root.blocksVpn) "" else name }
                .collect { n -> _ui.update { it.copy(connectedProfileName = n) } }
        }
        viewModelScope.launch {
            combine(ServiceState.startedAt, RootRuntime.status) { time, root -> if (root.blocksVpn) root.startedAt else time }
                .collect { t -> _ui.update { it.copy(startedAt = t) } }
        }
        viewModelScope.launch {
            combine(ServiceState.serviceMode, RootRuntime.status, ::Pair).collect { (vpn, root) ->
                _ui.update { it.copy(connectedServiceMode = RuntimeModeUi.connectedMode(vpn, root).name) }
            }
        }
    }

    private fun collectSettings() {
        viewModelScope.launch {
            settingsRepository.readState.collect { read ->
                val s = read.settings
                if (s == null) {
                    _ui.update { it.copy(settingsIssues = read.issues, settingsUnreadable = true) }
                    return@collect
                }
                val first = !_ui.value.settingsLoaded
                val enabled = s.appLockEnabled
                _ui.update { state ->
                    state.copy(
                        settingsLoaded = true,
                        settings = s,
                        settingsIssues = read.issues,
                        settingsUnreadable = false,
                        locked = when {
                            first -> enabled
                            !enabled -> false
                            else -> state.locked
                        },
                    )
                }
                if (first && !enabled) unlockedInSession = true
                scheduleWorkersIfNeeded(s)
            }
        }
    }

    fun retrySettingsRead() = settingsRepository.retryRead()

    private fun scheduleWorkersIfNeeded(s: AppSettings) {
        val interval = s.subscriptionIntervalHours.coerceAtLeast(1)
        if (lastScheduledAuto == s.subscriptionAutoUpdate && lastScheduledInterval == interval) return
        lastScheduledAuto = s.subscriptionAutoUpdate
        lastScheduledInterval = interval
        com.yuybox.app.sub.SubscriptionSchedulePolicy.apply(s,
            schedule = { SubscriptionScheduler.ensureScheduled(app, it) },
            cancel = { SubscriptionScheduler.cancelSubscriptionUpdates(app) },
        )
    }

    private fun collectDelayResults() {
        viewModelScope.launch {
            ServiceState.outboundDelays.collect { map ->
                val session = ServiceState.activeUrlSession() ?: return@collect
                for ((tag, info) in map) {
                    val profileId = session.profileId(info) ?: continue
                    val key = "${session.generation}:$tag:${info.timeSeconds}:${info.delayMs}"
                    if (processedDelays.add(key)) {
                        repository.recordUrlLatency(profileId, info.delayMs.takeIf { it > 0 }, now = info.timeSeconds * 1000L) { profile ->
                            ServiceState.activeUrlSession() === session && session.tagFor(profile) == tag
                        }
                    }
                }
                if (processedDelays.size > 4000) processedDelays.clear()
            }
        }
    }

    // ======================= 导航/提示 =======================
    fun selectScreen(screen: AppScreen, openTunSettings: Boolean = false) {
        _ui.update {
            it.copy(
                selectedScreen = screen,
                openTunSettings = screen == AppScreen.SETTINGS && openTunSettings,
            )
        }
        if (screen == AppScreen.SETTINGS) viewModelScope.launch { refreshGeoStatus() }
    }

    // The transaction lock also protects network downloads. Never wait on it on the UI thread.
    private suspend fun refreshGeoStatus(result: GeoDataUpdateResult? = null) {
        val before = _ui.value
        if (before.geodataBusy) return
        val installed = withContext(Dispatchers.IO) { GeoDataProvisioner.status(app) }
        _ui.update { current ->
            when {
                current.geodataBusy || current.geodataRevision != before.geodataRevision -> current
                result == null -> current.copy(geodataStatus = installed)
                app.geoDataUpdater.lastUpdate.value !== result -> current
                else -> current.copy(
                    geodataStatus = installed,
                    geodataUpdateError = if (result.success) null else LogRedactor.redact(result.message),
                    geodataFailure = result.failure,
                    geodataRevision = current.geodataRevision + 1,
                )
            }
        }
    }

    fun dismissActionError() {
        _ui.update { it.copy(actionError = null) }
    }

    /** 1.0.16 #34：关闭主页的健康告警应用内横幅（同时清 ServiceState，避免重新进入又出现）。 */
    fun dismissHealthAlertBanner() {
        ServiceState.healthAlertBanner.value = null
        _ui.update { it.copy(healthAlertBanner = null) }
    }

    fun clearActionMessage() {
        _ui.update { it.copy(actionMessage = null) }
    }

    fun clearImportReport() {
        _ui.update { it.copy(importReport = null) }
    }

    fun clearConfigErrors() {
        _ui.update { it.copy(configErrors = emptyList(), configWarnings = emptyList()) }
    }

    private fun fail(message: String) {
        // 1.0.16 第三轮：UI 错误出口统一脱敏（内核/引擎错误原文可能夹带凭据/链接/UUID）。
        _ui.update { it.copy(actionError = LogRedactor.redact(message), busy = false) }
    }

    private fun note(message: String) {
        // 1.0.16 第三轮：界面提示出口也统一脱敏（可能夹带内核/引擎错误原文）。
        _ui.update { it.copy(actionMessage = LogRedactor.redact(message)) }
    }

    /** 供 UI 在本地 I/O（如保存文件）完成后反馈结果。 */
    fun reportUiMessage(message: String) = note(message)

    fun reportUiError(message: String) = fail(message)

    private fun summarize(errors: List<ConfigMessage>): String {
        val first = errors.firstOrNull() ?: return "配置校验失败"
        val raw = first.message + if (first.hint.isNotBlank()) "（${first.hint}）" else ""
        return LogRedactor.redact(raw)
    }

    // ======================= 连接 =======================
    fun isSettingsLoaded(): Boolean = _ui.value.settingsLoaded

    fun connect() {
        if (_ui.value.settings.serviceMode.isRoot) {
            stopRequested = false
            clearRuleSkips(RuleSkipState.Reason.RECONNECT)
            connectInternal()
            return
        }
        val alreadyConnected = ServiceState.status.value == ConnectionStatus.STARTED ||
            ServiceState.status.value == ConnectionStatus.STARTING
        // 1.0.16 第四轮追加审计：刚点过断开（stopRequested=true）时 ServiceState 可能还没翻到 STOPPED，
        // 不能因此把用户紧接着的连接请求当成「已连接」幂等空操作吞掉；快速 stop→start 必须发出 START。
        if (alreadyConnected && !stopRequested) return
        stopRequested = false
        // 用户重新发起连接：上一次「仅本次跳过」不再适用，必须清空（不能沿用内存里的跳过集合静默跳过）。
        clearRuleSkips(RuleSkipState.Reason.RECONNECT)
        connectInternal()
    }

    /** 真正发起连接；「三选一 · 仅本次跳过」重试走这里（保留本次 skippedRuleIds）。 */
    private fun connectInternal() {
        maybeRequestNotificationPermission()
        connectionJob?.cancel()
        userWantsConnected = true
        // 1.0.16 第二轮追加审计：不在这里提前清 user-stop（ProcessRestart.clearUserStopMarker）。
        // 显式用户发起的连接由服务在 ACTION_START(EXTRA_USER_INITIATED=true) 入口先清 marker
        // 再处理 START；提前清会让迟到的跳板/看门狗/后台非用户 START 复活连接。
        connectionJob = viewModelScope.launch {
            connectionMutex.withLock {
                _ui.update { it.copy(busy = true, actionError = null, configErrors = emptyList()) }
                if (_ui.value.settings.serviceMode.isRoot) {
                    runCatching { RootRuntime.dispatch(app, RootTproxyService.START) }.onFailure {
                        userWantsConnected = false
                        fail("ROOT_SERVICE_START_FAILED：root 前台服务启动失败，请保持应用在前台后重试")
                        _ui.update { state -> state.copy(busy = false) }
                    }
                    return@withLock
                }
                if (RootRuntime.blocksVpn(app)) {
                    val cleaned = runCatching {
                        RootRuntime.dispatch(app, RootTproxyService.STOP, userInitiated = false)
                        withTimeoutOrNull(15_000) {
                            RootRuntime.status.first { it.phase == RootPhase.STOPPED && !RootRuntime.hasResidual(app) }
                        } != null
                    }.getOrDefault(false)
                    if (!cleaned || !userWantsConnected) {
                        _ui.update { it.copy(busy = false, actionError = "ROOT_CLEANUP_FAILED：root 清理尚未确认，未启动其他服务模式；请重试停止并清理") }
                        return@withLock
                    }
                }
                val outcome = ConnectionManager.build(app)
                if (!userWantsConnected) {
                    _ui.update { it.copy(busy = false) }
                    return@withLock
                }
                when (outcome) {
                    is ConnectionManager.BuildOutcome.Failure -> {
                        val degrade = ruleDegradeItems(outcome.errors)
                        if (degrade != null) {
                            // fail-closed：不生成/应用配置，弹出三选一由用户决定跳过、自动禁用或取消。
                            _ui.update {
                                it.copy(
                                    busy = false,
                                    configErrors = outcome.errors,
                                    ruleDegradePrompt = RuleDegradePrompt(degrade, retryConnect = true),
                                )
                            }
                        } else {
                            userWantsConnected = false
                            _ui.update {
                                it.copy(
                                    busy = false,
                                    configErrors = outcome.errors,
                                    actionError = summarize(outcome.errors),
                                )
                            }
                        }
                    }
                    is ConnectionManager.BuildOutcome.Success -> {
                        _ui.update { it.copy(configWarnings = outcome.warnings) }
                        val consent = if (outcome.settings.serviceMode == ServiceMode.VPN) VpnService.prepare(app) else null
                        if (EngineRegistry.requiresProcessRestart(outcome.engine)) {
                            // 本进程此前已加载过其它内核原生库（如关闭代理后再切内核连接），必须重启进程。
                            // 重启前先走 VPN 授权（若需要）；授权结果由 onVpnPermissionResult 再次检测并重启。
                            if (consent != null) {
                                pendingOutcome = outcome
                                _vpnConsent.trySend(consent)
                            } else {
                                com.yuybox.app.logging.PersistentLog.append(
                                    "INFO",
                                    "[ENGINE] connect requires process restart: loaded=${EngineRegistry.loadedEngine()?.wire} target=${outcome.engine.wire}",
                                )
                                ConnectionManager.persistActive(app, outcome)
                                _ui.update { it.copy(busy = true) }
                                com.yuybox.app.system.ProcessRestart.restartForEngineSwitch(
                                    app,
                                    wasConnected = true,
                                    vpnMode = outcome.settings.serviceMode == ServiceMode.VPN,
                                    targetEngine = outcome.engine.wire,
                                    userInitiated = true,
                                    onFailure = { msg -> _ui.update { it.copy(busy = false, actionError = "切内核失败：${LogRedactor.redact(msg)}") } },
                                )
                            }
                            return@withLock
                        }
                        if (consent != null) {
                            pendingOutcome = outcome
                            _vpnConsent.trySend(consent)
                        } else {
                            ConnectionManager.startService(app, outcome)
                            _ui.update { it.copy(busy = false) }
                        }
                    }
                }
            }
        }
    }

    fun onVpnPermissionResult(granted: Boolean) {
        val outcome = pendingOutcome
        pendingOutcome = null
        if (granted && outcome != null) {
            if (EngineRegistry.requiresProcessRestart(outcome.engine)) {
                com.yuybox.app.logging.PersistentLog.append(
                    "INFO",
                    "[ENGINE] connect (after VPN consent) requires process restart: loaded=${EngineRegistry.loadedEngine()?.wire} target=${outcome.engine.wire}",
                )
                ConnectionManager.persistActive(app, outcome)
                _ui.update { it.copy(busy = true) }
                com.yuybox.app.system.ProcessRestart.restartForEngineSwitch(
                    app,
                    wasConnected = true,
                    vpnMode = outcome.settings.serviceMode == ServiceMode.VPN,
                    targetEngine = outcome.engine.wire,
                    userInitiated = true,
                    onFailure = { msg -> _ui.update { it.copy(busy = false, actionError = "切内核失败：${LogRedactor.redact(msg)}") } },
                )
                return
            }
            ConnectionManager.startService(app, outcome)
            _ui.update { it.copy(busy = false) }
        } else {
            userWantsConnected = false
            _ui.update {
                it.copy(
                    busy = false,
                    actionError = "未授予 VPN 权限，无法建立隧道。可以重试，或在设置中改用「仅代理」模式。",
                )
            }
        }
    }

    /**
     * 1.0.16 通知权限运行时申请（首次连接）：
     * Android 13+ 未授予 POST_NOTIFICATIONS 时，首次连接请求一次（同一进程只问一次，不反复打扰）；
     * 拒绝后连接仍继续，只是健康/失败告警改为应用内横幅（ServiceState.healthAlertBanner）。
     */
    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (notificationPermissionRequested) return
        val granted = ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) return
        notificationPermissionRequested = true
        _notificationPermissionRequests.trySend(Unit)
    }

    /** 1.0.16 通知权限申请结果：未授予时明确提示（不静默），并记录日志。 */
    fun onNotificationPermissionResult(granted: Boolean) {
        PersistentLog.append(
            "INFO",
            "[NOTIFY] runtime notification permission result: granted=$granted",
        )
        if (!granted) {
            note("未授予通知权限：健康检查/故障转移等提醒不会出现在通知栏，改为主页应用内横幅提示（可在系统设置中开启通知）。")
        }
    }

    fun disconnect() {
        lastReloadHash = null
        reloadHashes.clearCandidate()
        reloadJob?.cancel()
        userWantsConnected = false
        stopRequested = true
        connectionJob?.cancel()
        pendingOutcome = null
        // 断开即结束「本次连接」：「仅本次跳过」必须清除，下次连接重新提示。
        clearRuleSkips(RuleSkipState.Reason.DISCONNECT)
        if (RootRuntime.blocksVpn(app)) {
            runCatching { RootRuntime.dispatch(app, RootTproxyService.STOP) }.onFailure {
                fail("ROOT_SERVICE_START_FAILED：root 停止请求未送达，阻断保护与清理责任保留")
            }
            _ui.update { it.copy(busy = false, pendingRestartNotice = null) }
            return
        }
        val stopConfirmed = ConnectionManager.stopService(app)
        _ui.update { it.copy(busy = false, pendingRestartNotice = null) }
        // 1.0.16 第二轮追加审计：把「手动停止一次后不自动恢复（含开机自连失效，需手动连接）」写进 UI 说明。
        // 1.0.16 第三轮追加审计：守卫停止未确认时绝不能提示「已断开」成功，要提示可再次点击重试。
        if (!stopConfirmed) {
            note(
                "已请求停止，但停止收尾尚未确认（守卫 VPN 或引擎仍可能在运行）；请再次点击断开重试，" +
                    "或查看错误提示。手动停止后不会自动重连。",
            )
        } else {
            note("已断开。手动停止后不会自动重连（开机自动连接也会失效），需要时请手动点击连接。")
        }
    }

    private var reloadJob: Job? = null
    private var lastReloadHash: String?
        get() = reloadHashes.lastAppliedHash
        set(value) {
            if (value == null) reloadHashes.clear() else reloadHashes.markApplied(value)
        }

    /**
     * 配置/设置变更后热重载：300ms 合并去抖（同一时间窗口内只构建/重载最后一次），
     * 配置 hash 与上次相同则跳过；校验失败时旧连接/旧配置保持不动。
     */
    fun reloadIfConnected() {
        if (com.yuybox.app.root.RootRuntime.status.value.phase in setOf(
                com.yuybox.app.root.RootPhase.PROBING, com.yuybox.app.root.RootPhase.BLOCKING,
                com.yuybox.app.root.RootPhase.STARTING, com.yuybox.app.root.RootPhase.RUNNING,
            )) {
            reloadJob?.cancel()
            reloadJob = viewModelScope.launch {
                kotlinx.coroutines.delay(RELOAD_DEBOUNCE_MS)
                val root = com.yuybox.app.root.RootRuntime.status.value.phase
                if (root !in setOf(com.yuybox.app.root.RootPhase.STOPPING,
                        com.yuybox.app.root.RootPhase.STOPPED, com.yuybox.app.root.RootPhase.FAILED_BLOCKED,
                        com.yuybox.app.root.RootPhase.FAILED_UNOWNED)) {
                    if (!_ui.value.settings.serviceMode.isRoot) {
                        if (!stopRequested) connectInternal()
                        return@launch
                    }
                    runCatching { com.yuybox.app.root.RootRuntime.dispatch(app, com.yuybox.app.root.RootTproxyService.START, userInitiated = false) }
                        .onFailure { fail("ROOT_SERVICE_START_FAILED：root 配置重新应用请求失败") }
                }
            }
            return
        }
        val status = ServiceState.status.value
        if (status != ConnectionStatus.STARTED && status != ConnectionStatus.STARTING) return
        if (_ui.value.settings.serviceMode.isRoot) {
            reloadJob?.cancel()
            reloadJob = viewModelScope.launch {
                delay(RELOAD_DEBOUNCE_MS)
                if (ServiceState.status.value in setOf(ConnectionStatus.STARTED, ConnectionStatus.STARTING) && !stopRequested) connectInternal()
            }
            return
        }
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            kotlinx.coroutines.delay(RELOAD_DEBOUNCE_MS)
            reloadNow()
        }
    }

    private suspend fun reloadNow() {
            connectionMutex.withLock {
                val current = ServiceState.status.value
                if (current != ConnectionStatus.STARTED && current != ConnectionStatus.STARTING) return@withLock
                if (com.yuybox.app.system.ProcessRestart.hasUserStopMarker(app)) {
                    // 1.0.16 追加审计：断开后排队/延迟的 UI reload 不得复活连接。
                    com.yuybox.app.logging.PersistentLog.append(
                        "INFO",
                        "[ENGINE] reload skipped: user-stop marker present (no resurrection after disconnect)",
                    )
                    return@withLock
                }
                when (val outcome = ConnectionManager.build(app)) {
                    is ConnectionManager.BuildOutcome.Failure -> {
                        lastReloadHash = null
                        reloadHashes.clearCandidate()
                        val degrade = ruleDegradeItems(outcome.errors)
                        if (degrade != null) {
                            // 运行中切内核/reload：保持旧连接不动（fail-closed），弹三选一。
                            _ui.update {
                                it.copy(
                                    configErrors = outcome.errors,
                                    configWarnings = emptyList(),
                                    actionError = "配置未生效，当前连接保持不变：存在当前内核不支持的规则",
                                    ruleDegradePrompt = RuleDegradePrompt(degrade, retryConnect = false),
                                    busy = false,
                                )
                            }
                        } else {
                            _ui.update {
                                it.copy(
                                    configErrors = outcome.errors,
                                    configWarnings = emptyList(),
                                    actionError = "配置未生效，当前连接保持不变：${summarize(outcome.errors)}",
                                    busy = false,
                                )
                            }
                        }
                    }
                    is ConnectionManager.BuildOutcome.Success -> {
                        val latest = ServiceState.status.value
                        if (latest != ConnectionStatus.STARTED && latest != ConnectionStatus.STARTING) return@withLock
                        // hash 必须纳入 engine+format+TUN 参数指纹：同一配置文本但 per-app/allowBypass/MTU/IPv6
                        // 等 TUN 参数变化，绝不能被幂等逻辑静默跳过（必须交给 service/引擎明确拒绝或重建）。
                        val effectiveSettingsForHash = outcome.effectiveIpv6Mode?.let { mode ->
                            runCatching { outcome.settings.copy(ipv6Mode = com.yuybox.core.model.Ipv6Mode.valueOf(mode)) }.getOrNull()
                        } ?: outcome.settings
                        val tunFingerprint = com.yuybox.app.engine.TunFingerprint.of(outcome.engine, effectiveSettingsForHash)
                        val hash = ConfigHash.of(outcome.engine, outcome.format, outcome.configJson, tunFingerprint,
                            com.yuybox.app.util.ConfigDataFingerprint.of(app.filesDir))
                        if (hash == lastReloadHash && ServiceState.activeUrlSession()?.targetKeys == outcome.network?.latencyTargets) {
                            _ui.update { it.copy(configWarnings = outcome.warnings) }
                            return@withLock
                        }
                        // 运行中切换内核：同一进程不能加载第二个内核原生库，必须重启进程（新进程只加载目标内核）。
                        if (com.yuybox.app.engine.EngineProcessPolicy.requiresRestart(
                                current = ServiceState.engine.value,
                                target = outcome.engine,
                                loadedEngine = EngineRegistry.loadedEngine(),
                            ) || EngineRegistry.requiresProcessRestart(outcome.engine)
                        ) {
                            lastReloadHash = null
                            com.yuybox.app.logging.PersistentLog.append("INFO", "[ENGINE] running engine switch ${ServiceState.engine.value.wire} -> ${outcome.engine.wire} (loaded=${EngineRegistry.loadedEngine()?.wire}): restarting app process")
                            ConnectionManager.persistActive(app, outcome)
                            _ui.update { it.copy(configWarnings = outcome.warnings, busy = true) }
                            com.yuybox.app.system.ProcessRestart.restartForEngineSwitch(
                                app,
                                wasConnected = true,
                                vpnMode = outcome.settings.serviceMode == ServiceMode.VPN,
                                targetEngine = outcome.engine.wire,
                                onFailure = { msg -> _ui.update { it.copy(busy = false, actionError = "切内核失败：${LogRedactor.redact(msg)}") } },
                            )
                            return@withLock
                        }
                        ConnectionManager.startService(app, outcome, reload = true)
                        // 23：发送 reload 只记候选 hash；只有服务回写 applied hash/generation 后才算已应用。
                        // 发送失败/超时（服务未确认）清候选，保证同一配置可重试；界面明确显示「待重连生效」。
                        reloadHashes.markCandidate(hash)
                        _ui.update {
                            it.copy(
                                configWarnings = outcome.warnings,
                                pendingRestartNotice = "新配置已提交，等待服务确认生效（待重连生效）",
                            )
                        }
                    }
                }
            }
    }

    // ======================= 节点 =======================
    fun selectProfile(id: String) {
        viewModelScope.launch {
            val profiles = repository.snapshotProfiles()
            val profile = profiles.firstOrNull { it.id == id }
            val targetGroup = repository.snapshotGroups().firstOrNull { it.id == id }
            val chainGroup = targetGroup?.takeIf { it.type == GroupType.CHAIN }
            // 保存选中前做引用校验：必须是真实存在的节点/分组（否则生成期 NO_ACTIVE_PROFILE），
            // 文件夹分组不能作为出站，也不能写进 selectedProfileId。
            if (profile == null && targetGroup == null) {
                fail("选中的节点/分组不存在（可能已被删除），未更改当前选中")
                return@launch
            }
            if (targetGroup != null && targetGroup.type == GroupType.FOLDER) {
                fail("文件夹分组不能作为出站，请选择具体节点、选择组或链式组")
                return@launch
            }
            val settings = settingsRepository.current()
            settingsRepository.update { it.copy(selectedProfileId = id) }
            // 换选中目标可能通过节点 engineOverride 切内核：清空「仅本次跳过」，新目标重新走完整校验/提示。
            clearRuleSkips(RuleSkipState.Reason.SELECTION_CHANGED)
            if (chainGroup != null) {
                note("已设为当前链路：${chainGroup.name}")
                reloadIfConnected()
                return@launch
            }
            if (targetGroup != null) {
                // 直接选中 selector / urltest 组（三核一致支持）：最终出站就是该组出站。
                note("已设为当前分组：${targetGroup.name}")
                reloadIfConnected()
                return@launch
            }
            // 组内节点：把默认成员持久化到组上（三内核生成器据此排首位/作默认项），reload/重启后选中不漂移。
            val groupId = profile?.groupId
            if (groupId != null) {
                val ownerGroup = repository.snapshotGroups().firstOrNull { it.id == groupId }
                if (ownerGroup != null && ownerGroup.type != GroupType.FOLDER && ownerGroup.type != GroupType.CHAIN &&
                    ownerGroup.defaultMemberId != id
                ) {
                    repository.saveGroup(ownerGroup.copy(defaultMemberId = id))
                }
            }
            // 同组选节点：若运行中的该分组是选择组（selector），直接通过内核 selectOutbound 切换，
            // 不重建隧道；其他情况才 reload。tag 必须使用生成器输出（groupTags/profileTags），不再手拼 g_/p_。
            // 若目标节点的内核覆盖变化导致内核切换，则必须走 reload（由服务完成引擎切换）。
            val desiredEngine = if (profile != null) {
                EngineSelection.forProfile(profile, settings)
            } else {
                settings.defaultEngine
            }
            if (groupId != null &&
                ServiceState.status.value == ConnectionStatus.STARTED &&
                desiredEngine == ServiceState.engine.value
            ) {
                val group = repository.snapshotGroups().firstOrNull { it.id == groupId }
                if (group != null && group.type != GroupType.FOLDER) {
                    val groupTag = ServiceState.groupTags.value[groupId]
                    val profileTag = ServiceState.profileTags.value[id]
                    val active = groupTag?.let { ServiceState.groups.value[it] }
                    if (groupTag != null && profileTag != null && active != null && active.selectable) {
                        val error = EngineCommands.selectOutbound(groupTag, profileTag)
                        if (error == null) {
                            // 组内切换成功：同步 ServiceState 与 active meta（selectedMemberTag），
                            // 且组上 defaultMemberId 已更新，reload 后按同一成员生成，不漂移。
                            ConnectionManager.syncGroupSelection(
                                app = app,
                                groupId = groupId,
                                groupName = group.name,
                                profileName = profile?.name ?: "",
                                groupTag = groupTag,
                                profileTag = profileTag,
                            )
                            note("已在分组内切换节点")
                            return@launch
                        }
                        note("内核内切换分组节点失败，已改为重载配置：$error")
                    }
                }
            }
            reloadIfConnected()
        }
    }

    /**
     * 保存节点。id 为空（或列表中不存在）视为新增；新增节点排在最前并返回其 id。
     * 编辑不会改变来源/订阅归属与排序位置。
     */
    fun saveProfile(profile: ProxyProfile) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val snapshot = repository.snapshotProfiles()
            val existing = snapshot.firstOrNull { it.id == profile.id && it.id.isNotBlank() }
            val cleanName = profile.name.trim().ifBlank { profile.server.trim().ifBlank { "未命名节点" } }
            val server = profile.server.trim()
            // 保存前引用校验：链式代理目标/所属分组必须存在（否则生成期报错整条连接不可用）。
            val detourId = profile.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
            if (detourId != null && detourId != profile.id && snapshot.none { it.id == detourId }) {
                fail("链式代理目标节点不存在，请重新选择或清除「先经由」设置")
                return@launch
            }
            val ownerGroupId = profile.groupId?.trim()?.takeIf { it.isNotEmpty() }
            if (ownerGroupId != null && repository.snapshotGroups().none { it.id == ownerGroupId }) {
                fail("所属分组不存在，请重新选择分组或设为未分组")
                return@launch
            }
            if (existing != null && existing.engineOverride != profile.engineOverride) {
                // 节点内核覆盖改变 = 切核：清空「仅本次跳过」，重新校验并提示。
                clearRuleSkips(RuleSkipState.Reason.ENGINE_SWITCH)
            }
            if (existing == null) {
                val id = UUID.randomUUID().toString()
                val created = profile.copy(
                    id = id,
                    name = cleanName,
                    server = server,
                    source = ProfileSource.MANUAL,
                    subscriptionId = null,
                    // 手动新增节点：选了 detour 即本地设置；之后订阅刷新（若该节点被并入订阅）不复活。
                    detourSource = if (detourId != null) DetourSource.LOCAL else DetourSource.LEGACY,
                    sortOrder = repository.nextTopSortOrder(1),
                    createdAt = now,
                    updatedAt = now,
                )
                repository.saveProfile(created)
                if (_ui.value.settings.selectedProfileId == null) {
                    settingsRepository.update { it.copy(selectedProfileId = id) }
                }
                note("节点已添加")
            } else {
                // 1.0.16 第四轮：按编辑前后 detour 变化记录来源——手动设置→LOCAL、清空→CLEARED、
                // 未改动则保留原来源（订阅下发的 UPSTREAM 语义不被一次普通编辑破坏）。
                val detourSource = SubscriptionRefreshPolicy.detourSourceAfterUserEdit(
                    existingDetourId = existing.detourProfileId,
                    existingSource = existing.detourSource,
                    editedDetourId = detourId,
                    // 1.0.16 第五轮：编辑页「采用上游 / 标记为本地」一键迁移显式改变来源。
                    // 1.0.16 第六轮：「采用上游」立即写入远端 detour（含上游已清除的空值）并置 UPSTREAM，
                    // 显式来源优先于目标变化判定（否则保存又会被改回 LOCAL）。
                    editedSource = profile.detourSource,
                )
                repository.saveProfile(
                    profile.copy(
                        name = cleanName,
                        server = server,
                        detourProfileId = detourId,
                        detourSource = detourSource,
                        // 1.0.16 第六轮：上游 detour 观察值只由订阅刷新写入，编辑保存不得用旧草稿覆盖它。
                        lastRemoteDetourId = existing.lastRemoteDetourId,
                        lastRemoteDetourKnown = existing.lastRemoteDetourKnown,
                        sortOrder = existing.sortOrder,
                        createdAt = existing.createdAt,
                        source = existing.source,
                        subscriptionId = existing.subscriptionId,
                        updatedAt = now,
                    ),
                )
                note("节点已保存")
            }
            reloadIfConnected()
        }
    }

    fun setProfileEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            repository.setProfileEnabled(id, enabled)
            reloadIfConnected()
        }
    }

    internal fun deleteProfiles(confirmed: ConfirmedProfiles) {
        viewModelScope.launch {
            val selected = _ui.value.settings.selectedProfileId
            val wasConnected = ServiceState.status.value == ConnectionStatus.STARTED || ServiceState.status.value == ConnectionStatus.STARTING
            if (!repository.deleteProfiles(confirmed)) {
                fail("所选节点已变更，未删除任何节点，请重新选择")
                return@launch
            }
            pruneNodeTraffic()
            if (selected != null && selected in confirmed.ids) {
                if (wasConnected) {
                    stopRequested = true
                    ConnectionManager.stopService(app)
                    note("当前节点已删除，连接已断开")
                }
            } else {
                reloadIfConnected()
            }
        }
    }

    private suspend fun pruneNodeTraffic() {
        repository.pruneNodeTraffic()
    }

    /** 节点卡片/详情：重置单个节点的累计流量。 */
    fun resetProfileTraffic(profileId: String) {
        app.nodeTrafficStore.reset(profileId)
        note("已重置该节点的流量统计")
    }

    /** 设置：重置全部节点累计流量。 */
    fun resetAllTraffic() {
        app.nodeTrafficStore.resetAll()
        note("已重置全部节点的流量统计")
    }

    fun cloneProfile(id: String) {
        viewModelScope.launch {
            val clone = repository.cloneProfile(id)
            if (clone == null) fail("节点不存在，无法克隆") else note("已创建副本")
        }
    }

    fun dedupeProfiles() {
        viewModelScope.launch {
            val removed = repository.dedupeProfiles()
            pruneNodeTraffic()
            note(if (removed == 0) "没有发现重复节点" else "已删除 $removed 个重复节点")
            reloadIfConnected()
        }
    }

    fun renameProfiles(ids: Set<String>, find: String, replace: String, prefix: String, suffix: String) {
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val changed = repository.renameProfiles(ids, find, replace, prefix, suffix)
            note(if (changed == 0) "没有节点的名称发生变化" else "已重命名 $changed 个节点")
            reloadIfConnected()
        }
    }

    /**
     * 拖拽排序：传完整的节点 id 顺序。过滤/搜索状态下由 UI 用 ProfileOrder.moveVisible
     * 把可见拖拽合并回全量顺序；仓库也会用 mergeSubset 保护未列出的节点。
     */
    fun reorderProfiles(orderedIds: List<String>) {
        viewModelScope.launch {
            repository.reorderProfiles(orderedIds)
            reloadIfConnected()
        }
    }

    fun linkFor(profile: ProxyProfile): String? = LinkBuilder.toLink(profile)

    // ======================= 分组 =======================
    fun saveGroup(group: ProxyGroup) {
        viewModelScope.launch {
            val snapshot = repository.snapshotGroups()
            val existing = snapshot.firstOrNull { it.id == group.id && it.id.isNotBlank() }
            val toSave = if (existing == null) {
                val now = System.currentTimeMillis()
                group.copy(
                    id = UUID.randomUUID().toString(),
                    name = group.name.trim().ifBlank { "未命名分组" },
                    sortOrder = (snapshot.maxOfOrNull { it.sortOrder } ?: -1) + 1,
                    createdAt = now,
                )
            } else {
                group.copy(
                    name = group.name.trim().ifBlank { existing.name },
                    sortOrder = existing.sortOrder,
                    createdAt = existing.createdAt,
                )
            }
            repository.saveGroup(toSave)
            note("分组已保存")
            reloadIfConnected()
        }
    }

    fun deleteGroup(id: String) {
        viewModelScope.launch {
            val wasSelectedGroup = _ui.value.settings.selectedProfileId == id
            repository.deleteGroup(id)
            if (wasSelectedGroup) {
                settingsRepository.update { settings ->
                    if (settings.selectedProfileId == id) settings.copy(selectedProfileId = null) else settings
                }
            }
            val cleanupReports = repository.lastReferenceReport()
            if (cleanupReports.isEmpty()) {
                note("分组已删除；组内节点已移到未分组，相关规则改为指向当前节点")
            } else {
                note("分组已删除；组内节点已移到未分组，相关引用已清理：${cleanupReports.joinToString("；")}")
            }
            reloadIfConnected()
        }
    }

    // ======================= 链式构建器 =======================
    /**
     * 保存链式组并可选地设为当前链路。
     * 链组 id 为空（新建）时生成 UUID 并返回其 id（通过 [onSaved] 回调给 UI）。
     * 其他分组类型保持原行为；CHAIN 组的成员顺序由 [ProxyGroup.members] 决定。
     */
    fun saveChainGroup(group: ProxyGroup, setActive: Boolean, onSaved: ((ProxyGroup) -> Unit)? = null) {
        viewModelScope.launch {
            val snapshot = repository.snapshotGroups()
            val existing = snapshot.firstOrNull { it.id == group.id && it.id.isNotBlank() }
            val now = System.currentTimeMillis()
            val toSave = if (existing == null) {
                group.copy(
                    id = if (group.id.isNotBlank()) group.id else UUID.randomUUID().toString(),
                    name = group.name.trim().ifBlank { "未命名链路" },
                    type = GroupType.CHAIN,
                    sortOrder = (snapshot.maxOfOrNull { it.sortOrder } ?: -1) + 1,
                    createdAt = now,
                )
            } else {
                group.copy(
                    name = group.name.trim().ifBlank { existing.name },
                    type = GroupType.CHAIN,
                    sortOrder = existing.sortOrder,
                    createdAt = existing.createdAt,
                )
            }
            repository.saveGroup(toSave)
            if (setActive) {
                settingsRepository.update { it.copy(selectedProfileId = toSave.id) }
            }
            note(if (setActive) "链路「${toSave.name}」已保存并设为当前链路" else "链路「${toSave.name}」已保存")
            onSaved?.invoke(toSave)
            reloadIfConnected()
        }
    }

    /** 整链 URL 测速：对末跳出站 tag 触发内核 URL 测速。 */
    fun testChainUrl(chainGroupId: String) {
        viewModelScope.launch {
            if (ServiceState.status.value != ConnectionStatus.STARTED) {
                fail("URL 测速失败：请先连接后测速")
                return@launch
            }
            val group = _ui.value.groups.firstOrNull { it.id == chainGroupId && it.type == GroupType.CHAIN }
            if (group == null) {
                fail("URL 测速失败：链式组不存在")
                return@launch
            }
            val lastTag = ServiceState.chainHopTags.value[group.id]?.lastOrNull()
            if (lastTag == null) {
                fail("URL 测速失败：该链路尚未展开为可用出站，请检查各跳后重新连接")
                return@launch
            }
            val settings = settingsRepository.current()
            val error = EngineCommands.urlTest(lastTag, url = settings.testUrl, timeoutMs = settings.testTimeoutMs)
            if (error != null) {
                fail(urlTestFailure(error))
            } else if (ServiceState.engine.value == KernelEngine.XRAY) {
                note("已触发整链应用层端到端测速（HEAD 经整条链路），结果稍后显示")
            } else {
                note("已触发整链测速，结果稍后显示")
            }
        }
    }

    // ======================= 路由规则 =======================
    /** 把 build 失败归类为「不支持规则」降级候选；含其它阻断错误时返回 null（不提供降级）。 */
    private suspend fun ruleDegradeItems(errors: List<ConfigMessage>): List<RuleDegradePolicy.Item>? =
        // 传入与 build 相同口径的 skippedRuleIds：按规则 id 过滤后再按 rules[N] 下标映射（跳过按 id 不按下标）。
        RuleDegradePolicy.candidates(errors, repository.snapshotRules(), skippedRuleIds)

    /** 清空「仅本次跳过」的规则 id（并收起可能残留的降级弹窗）；每次清除都记日志便于核对。 */
    private fun clearRuleSkips(reason: RuleSkipState.Reason) {
        val hadSkips = skippedRuleIds.isNotEmpty()
        val hadPrompt = _ui.value.ruleDegradePrompt != null
        if (!hadSkips && !hadPrompt) return
        if (hadSkips) {
            com.yuybox.app.logging.PersistentLog.append(
                "INFO",
                "[RULE] clear skip-once rule ids (${reason.name.lowercase()}): count=${skippedRuleIds.size} ids=${skippedRuleIds.joinToString()}",
            )
        }
        skippedRuleIds = RuleSkipState.after(reason, skippedRuleIds)
        _ui.update { it.copy(ruleDegradePrompt = null) }
    }

    /** 三选一 · 跳过不支持的规则（仅本次，不落库）：把规则 id 排除出本次 build 后重试。 */
    fun skipUnsupportedRulesOnce() {
        val prompt = _ui.value.ruleDegradePrompt ?: return
        // 1.0.16 追加审计：应用锁定时降级弹窗不许绕过锁（跳过=不改存储地应用新配置），只允许取消/保持阻断。
        if (!RuleDegradePolicy.bypassAllowed(_ui.value.locked)) {
            note("应用已锁定：请先解锁后再选择「跳过这些规则（仅本次）」；当前保持阻断")
            return
        }
        skippedRuleIds = RuleSkipState.add(skippedRuleIds, prompt.items.map { it.ruleId })
        _ui.update {
            it.copy(
                ruleDegradePrompt = null,
                actionMessage = "已跳过 ${prompt.items.size} 条不支持的规则（仅本次生效，未修改存储）",
            )
        }
        retryAfterRuleDegrade(prompt.retryConnect)
    }

    /** 三选一 · 自动禁用这些规则（落库 enabled=false）后重试。 */
    fun disableUnsupportedRules() {
        val prompt = _ui.value.ruleDegradePrompt ?: return
        // 1.0.16 追加审计：应用锁定时禁止改库/应用新配置（自动禁用会落库并阻断当前连接），只允许取消。
        if (!RuleDegradePolicy.bypassAllowed(_ui.value.locked)) {
            note("应用已锁定：请先解锁后再选择「自动禁用这些规则」；当前保持阻断")
            return
        }
        viewModelScope.launch {
            val ids = prompt.items.map { it.ruleId }.toSet()
            val rules = repository.snapshotRules().filter { it.id in ids }
            rules.forEach { repository.saveRule(it.copy(enabled = false)) }
            skippedRuleIds = RuleSkipState.remove(skippedRuleIds, ids)
            _ui.update { it.copy(ruleDegradePrompt = null) }
            note("已自动禁用 ${rules.size} 条当前内核不支持的规则")
            retryAfterRuleDegrade(prompt.retryConnect)
        }
    }

    /** 三选一 · 取消：保持 fail-closed（不生成/不应用新配置）。 */
    fun cancelRuleDegrade() {
        _ui.update { it.copy(ruleDegradePrompt = null) }
        userWantsConnected = false
        note("已取消：保持 fail-closed，未应用新配置")
    }

    private fun retryAfterRuleDegrade(fromConnect: Boolean) {
        // 重试保留本次 skippedRuleIds；不能走 public connect()（那会按「重连」清空跳过集）。
        if (fromConnect) connectInternal() else reloadIfConnected()
    }

    /**
     * 规则编辑器保存前的单规则预检：按连接时会用的同一内核/同一 EngineValidator 规则校验口径执行。
     */
    fun preflightRule(rule: RouteRule): RulePreflightResult {
        val state = _ui.value
        val settings = state.settings
        val engine = EngineSelection.resolve(
            ConfigRequest(
                profiles = state.profiles,
                groups = state.groups,
                rules = emptyList(),
                selectedProfileId = settings.selectedProfileId,
                settings = settings,
            ),
        )
        if (settings.serviceMode.isRoot || com.yuybox.app.root.RootRuntime.hasResidual(app)) {
            val messages = try {
                val pm = app.packageManager
                val sessionSettings = com.yuybox.core.config.root.RootPolicy.sessionSettings(settings)
                val plan = com.yuybox.core.config.root.RootUidPlan.resolve(sessionSettings, listOf(rule), android.os.Process.myUid(),
                    { runCatching { pm.getPackageUid(it, 0) }.getOrNull() },
                    { pm.getPackagesForUid(it)?.toList().orEmpty() })
                val request = ConfigRequest(
                    profiles = state.profiles, groups = state.groups, rules = listOf(rule),
                    selectedProfileId = settings.selectedProfileId, settings = sessionSettings,
                    availableRuleSets = app.ruleSetUpdater.cachedTags(),
                    ruleSetDir = app.ruleSetUpdater.directory.absolutePath,
                    platform = com.yuybox.core.config.ConfigPlatform(isAndroid = false, tunAvailable = false, ipv6Available = false),
                )
                when (val result = com.yuybox.core.config.root.RootConfigCompiler.generate(request, plan)) {
                    is com.yuybox.core.config.ConfigResult.Success -> result.warnings
                    is com.yuybox.core.config.ConfigResult.Failure -> result.errors
                }
            } catch (failure: com.yuybox.core.config.root.RootFailure) {
                listOf(ConfigMessage(failure.code.name, "rules", failure.code.description))
            }
            return RulePreflightResult(engine, messages)
        }
        val host = AppRouteHost.read(app, listOf(rule), settings, excludeSelf = engine != KernelEngine.SING_BOX)
        val assets = rulePreflightAssets(engine, rule,
            hasSrs = { app.ruleSetUpdater.readCached(it) != null },
            datTags = { availableGeoTags(app.filesDir) },
        )
        val messages = EngineCapabilities.rulePreflight(
            platform = host.platform,
            packageUidMap = host.packageUids,
            engine = engine,
            rule = rule,
            profiles = state.profiles,
            groups = state.groups,
            settings = settings,
            availableRuleSets = assets.cachedSrs,
            geoDataAvailable = assets.missingDat.isEmpty(),
        ).map { message ->
            if (message.code != "ERROR_GEODATA_MISSING") message else message.copy(
                message = "以下 Geo 规则集缺失或未通过校验：" + assets.missingDat.take(8).joinToString(),
                hint = "请更新 Geo 数据，再重新保存规则",
            )
        }
        return RulePreflightResult(engine, messages, assets.includeGfw)
    }

    internal suspend fun routingAssets(): RoutingAssets = withContext(Dispatchers.IO) {
        val cached = app.ruleSetUpdater.cachedTags()
        // Read the date and the verified tags under one lock, including after scheduled updates.
        synchronized(GeoDataTransaction.lock) {
            val status = GeoDataProvisioner.status(app)
            if (status.state != GeoDataState.READY) return@synchronized RoutingAssets(emptySet(), cached, status)
            try {
                RoutingAssets(availableGeoTags(app.filesDir), cached, status)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                RoutingAssets(emptySet(), cached, status.copy(state = GeoDataState.INVALID, detail = LogRedactor.redactThrowable(e)))
            }
        }
    }

    internal suspend fun undoRoutingPreview(): RoutingBatch = withContext(Dispatchers.IO) {
        val ui = _ui.value
        check(!ui.locked)
        val rules = checkNotNull(repository.ruleUndoSnapshot())
        RoutingBatch.undo(ui, rules)
    }

    internal fun confirmRoutingBatch(batch: RoutingBatch, onResult: (String?) -> Unit) {
        if (!_ui.tryStartRuleUpdate { it.copy(ruleBatchSaving = true) }) {
            onResult("正在更新规则数据，请稍后重试")
            return
        }
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { batch.apply(app) { _ui.value } }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val detail = if (e is IllegalStateException) e.message else null
                onResult(LogRedactor.redact(detail ?: "规则或资源读取失败，请检查本地存储和 Geo 数据"))
                return@launch
            } finally {
                _ui.update { it.copy(ruleBatchSaving = false) }
            }
            clearRuleSkips(RuleSkipState.Reason.RULE_CHANGED)
            note(if (batch.restore) "已恢复应用模板前的规则" else "分流规则已保存，可在规则页撤销")
            reloadIfConnected()
            onResult(null)
        }
    }

    fun saveRule(rule: RouteRule) {
        viewModelScope.launch {
            clearRuleSkips(RuleSkipState.Reason.RULE_CHANGED)
            // 保存前引用校验：节点/分组出站必须存在；未知出站拒绝保存（避免生成期悬空）。
            val ref = rule.outbound.trim()
            when {
                OutboundRefs.isProfile(ref) -> {
                    if (repository.snapshotProfiles().none { it.id == OutboundRefs.profileId(ref) }) {
                        fail("规则引用的节点不存在，请重新选择出站")
                        return@launch
                    }
                }
                OutboundRefs.isGroup(ref) -> {
                    if (repository.snapshotGroups().none { it.id == OutboundRefs.groupId(ref) }) {
                        fail("规则引用的分组不存在，请重新选择出站")
                        return@launch
                    }
                }
                ref == OutboundRefs.DIRECT || ref == OutboundRefs.BLOCK || ref == OutboundRefs.DNS ||
                    ref == OutboundRefs.PROXY -> Unit
                else -> {
                    fail("规则出站无效，请重新选择出站")
                    return@launch
                }
            }
            val all = repository.snapshotRules()
            val existing = all.firstOrNull { it.id == rule.id && it.id.isNotBlank() }
            val toSave = if (existing == null) {
                rule.copy(
                    id = UUID.randomUUID().toString(),
                    // 新规则默认插入列表顶部：PACKAGE/UID 等按应用规则若追加到域名/GEOSITE
                    // 规则后面会被提前截胡，用户会误以为规则无效。需要时可在列表里拖拽/上下移调整。
                    sortOrder = (all.minOfOrNull { it.sortOrder } ?: 1) - 1,
                    value = RuleValues.normalize(rule.type, rule.value),
                )
            } else {
                rule.copy(sortOrder = existing.sortOrder, value = RuleValues.normalize(rule.type, rule.value))
            }
            repository.saveRule(toSave)
            note(if (existing == null) "规则已保存（默认插入列表顶部，可拖拽调整顺序）" else "规则已保存")
            reloadIfConnected()
        }
    }

    fun deleteRule(id: String) {
        viewModelScope.launch {
            clearRuleSkips(RuleSkipState.Reason.RULE_CHANGED)
            repository.deleteRules(setOf(id))
            reloadIfConnected()
        }
    }

    fun setRuleEnabled(rule: RouteRule, enabled: Boolean) {
        viewModelScope.launch {
            clearRuleSkips(RuleSkipState.Reason.RULE_CHANGED)
            repository.saveRule(rule.copy(enabled = enabled))
            reloadIfConnected()
        }
    }

    fun moveRule(id: String, up: Boolean) {
        viewModelScope.launch {
            clearRuleSkips(RuleSkipState.Reason.RULE_CHANGED)
            val ordered = repository.snapshotRules().sortedWith(compareBy({ it.sortOrder }, { it.id })).toMutableList()
            val index = ordered.indexOfFirst { it.id == id }
            if (index < 0) return@launch
            val target = if (up) index - 1 else index + 1
            if (target !in ordered.indices) return@launch
            val item = ordered.removeAt(index)
            ordered.add(target, item)
            repository.reorderRules(ordered.map { it.id })
            reloadIfConnected()
        }
    }

    /** 拖拽排序：order 为完整规则 id 顺序（payload 与索引列一起写回）。 */
    fun reorderRules(orderedIds: List<String>) {
        viewModelScope.launch {
            clearRuleSkips(RuleSkipState.Reason.RULE_CHANGED)
            repository.reorderRules(orderedIds)
            reloadIfConnected()
        }
    }

    // ======================= DNS =======================
    fun updateDns(transform: (DnsSettings) -> DnsSettings) {
        updateSettings { it.copy(dns = transform(it.dns)) }
    }

    fun saveDnsRule(rule: DnsRule) {
        updateDns { dns ->
            val list = dns.rules.toMutableList()
            val existing = list.firstOrNull { it.id == rule.id && it.id.isNotBlank() }
            if (existing == null) {
                list += rule.copy(
                    id = UUID.randomUUID().toString(),
                    value = rule.value.trim(),
                    sortOrder = (list.maxOfOrNull { it.sortOrder } ?: -1) + 1,
                )
            } else {
                val idx = list.indexOfFirst { it.id == rule.id }
                list[idx] = rule.copy(sortOrder = existing.sortOrder, value = rule.value.trim())
            }
            dns.copy(rules = list)
        }
    }

    fun deleteDnsRule(id: String) {
        updateDns { dns -> dns.copy(rules = dns.rules.filterNot { it.id == id }) }
    }

    fun moveDnsRule(id: String, up: Boolean) {
        updateDns { it.moveRule(id, up) }
    }

    // ======================= 设置 =======================
    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch {
            // 24：transform 在 DataStore edit 内对最新值执行并返回 (before, after)；
            // 禁止先 current() 再整对象写回（并发连改/通知切模式/健康检查会互相覆盖回滚）。
            val (before, after) = try {
                settingsRepository.update(transform)
            } catch (e: SettingsUnavailableException) {
                fail(e.message.orEmpty())
                return@launch
            }
            if (before.defaultEngine != after.defaultEngine || before.selectedProfileId != after.selectedProfileId) {
                // 切内核 / 换选中目标：之前按旧内核计算的「仅本次跳过」必须清空（下次连接重新提示）。
                clearRuleSkips(RuleSkipState.Reason.ENGINE_SWITCH)
            }
            if (before.subscriptionAutoUpdate != after.subscriptionAutoUpdate ||
                before.subscriptionIntervalHours != after.subscriptionIntervalHours
            ) {
                scheduleWorkersIfNeeded(after)
            }
            if (before.logLevel != after.logLevel || before.logMaxLines != after.logMaxLines) {
                // 日志级别/行数运行中立即生效，不触发 reload。
                ServiceState.applyLogLevel(after.logLevel, after.logMaxLines)
            }
            if (affectsKernel(before, after)) reloadIfConnected()
        }
    }

    private fun affectsKernel(a: AppSettings, b: AppSettings): Boolean {
        return a.serviceMode != b.serviceMode ||
            a.defaultEngine != b.defaultEngine ||
            a.routeMode != b.routeMode ||
            a.bypassLan != b.bypassLan ||
            a.bypassCn != b.bypassCn ||
            a.selectedProfileId != b.selectedProfileId ||
            a.tunStack != b.tunStack ||
            a.tunMtu != b.tunMtu ||
            a.ipv6Mode != b.ipv6Mode ||
            a.sniffEnabled != b.sniffEnabled ||
            a.localMixedEnabled != b.localMixedEnabled ||
            a.localSocksPort != b.localSocksPort ||
            a.lanShareEnabled != b.lanShareEnabled ||
            a.lanUsername != b.lanUsername ||
            a.lanPassword != b.lanPassword ||
            a.perAppVpnEnabled != b.perAppVpnEnabled ||
            a.perAppVpnMode != b.perAppVpnMode ||
            a.perAppVpnPackages != b.perAppVpnPackages ||
            a.allowBypass != b.allowBypass ||
            a.dns != b.dns
            // logLevel 仅影响本地日志展示阈值，不触发 reload（审计第 13 项）。
    }

    fun setWebDavSettings(url: String, username: String, password: String, path: String) {
        updateSettings {
            it.copy(
                webDavUrl = url.trim(),
                webDavUsername = username.trim(),
                webDavPassword = password,
                webDavPath = path.trim().ifBlank { "/YUY-Box/backup.json" },
            )
        }
    }

    // ======================= 应用锁 =======================
    fun unlock(pin: String) {
        val s = _ui.value.settings
        if (!s.appLockEnabled) {
            unlockedInSession = true
            _ui.update { it.copy(locked = false, lockError = null) }
            return
        }
        viewModelScope.launch {
            val ok = withContext(Dispatchers.Default) { PinHasher.verify(pin, s.appLockPinSalt, s.appLockPinHash) }
            if (ok) {
                unlockedInSession = true
                _ui.update { it.copy(locked = false, lockError = null) }
            } else {
                _ui.update { it.copy(lockError = "PIN 不正确") }
            }
        }
    }

    fun lockNow() {
        if (!_ui.value.settings.appLockEnabled) return
        unlockedInSession = false
        _ui.update { it.copy(locked = true, lockError = null) }
    }

    fun setAppLock(enabled: Boolean, pin: String?) {
        viewModelScope.launch {
            if (enabled) {
                if (pin.isNullOrBlank() || pin.length < 4) {
                    fail("PIN 至少需要 4 位")
                    return@launch
                }
                val salt = PinHasher.newSalt()
                val hash = withContext(Dispatchers.Default) { PinHasher.hash(pin, salt) }
                settingsRepository.update {
                    it.copy(appLockEnabled = true, appLockPinSalt = salt, appLockPinHash = hash)
                }
                unlockedInSession = true
                _ui.update { it.copy(locked = false, lockError = null) }
                note("应用锁已开启")
            } else {
                val current = _ui.value.settings
                if (current.appLockEnabled) {
                    val ok = pin != null && withContext(Dispatchers.Default) {
                        PinHasher.verify(pin, current.appLockPinSalt, current.appLockPinHash)
                    }
                    if (!ok) {
                        fail("当前 PIN 不正确，应用锁保持开启")
                        return@launch
                    }
                }
                settingsRepository.update {
                    it.copy(appLockEnabled = false, appLockPinSalt = "", appLockPinHash = "")
                }
                unlockedInSession = true
                _ui.update { it.copy(locked = false) }
                note("应用锁已关闭")
            }
        }
    }

    // ======================= 导入 =======================
    fun importText(raw: String) {
        val text = raw.trim()
        if (text.isEmpty()) {
            fail("剪贴板或文件内容为空")
            return
        }
        viewModelScope.launch {
            val singleLine = !text.contains('\n')
            val looksLikeSubUrl = singleLine && (text.startsWith("http://") || text.startsWith("https://")) &&
                !text.substringAfter("://").substringBefore('/').contains('@')
            if (looksLikeSubUrl) {
                addSubscription("", text)
                return@launch
            }
            val result = withContext(Dispatchers.Default) { runCatching { SubscriptionParser.parse(text) }.getOrNull() }
            if (result == null) {
                fail("导入内容无法解析")
                return@launch
            }
            val issues = result.errors.map { ImportIssue(it.line, it.message, it.field) }
            if (result.profiles.isEmpty()) {
                _ui.update {
                    it.copy(
                        importReport = ImportReport(
                            title = "导入失败",
                            added = 0,
                            errors = issues,
                            format = result.format,
                            detail = "没有解析出可用节点；请根据下方行号与原因修正后重试。",
                        ),
                    )
                }
                return@launch
            }
            val importedRaw = result.profiles.map { it.copy(source = ProfileSource.MANUAL, subscriptionId = null) }
            // 导入去重：与库中或本批重复的连接参数（协议/服务器/端口/全部 fields）跳过并明确报告，
            // 不重复写入第二条一样的节点（本地已有节点不会被改名/覆盖）。
            val (imported, duplicateCount) = ProfileImportDedupe.filter(repository.snapshotProfiles(), importedRaw)
            if (imported.isNotEmpty()) repository.insertProfiles(imported)
            if (imported.isNotEmpty() && _ui.value.settings.selectedProfileId == null) {
                settingsRepository.update { it.copy(selectedProfileId = imported.first().id) }
            }
            val dedupeDetail = if (duplicateCount > 0) "有 $duplicateCount 个节点与现有节点连接参数相同（重复），已跳过。" else ""
            _ui.update {
                it.copy(
                    importReport = ImportReport(
                        title = if (issues.isEmpty() && duplicateCount == 0) "导入完成" else if (imported.isEmpty()) "导入完成（无新增）" else "部分导入完成",
                        added = imported.size,
                        errors = issues,
                        format = result.format,
                        detail = listOf(
                            if (issues.isEmpty()) "" else "有 ${issues.size} 行解析失败，已保留其余 ${imported.size} 个节点（不会静默丢弃）。",
                            dedupeDetail,
                        ).filter { it.isNotEmpty() }.joinToString(" "),
                    ),
                )
            }
            if (imported.isNotEmpty()) reloadIfConnected()
        }
    }

    fun importFromUri(uri: Uri) {
        viewModelScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        val out = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (out.size() + read > MAX_IMPORT_BYTES) throw IllegalArgumentException("文件超过 5MB 限制")
                            out.write(buffer, 0, read)
                        }
                        out.toString(Charsets.UTF_8.name())
                    } ?: throw IllegalArgumentException("无法打开文件")
                }
            }
            text.fold(
                onSuccess = { importText(it) },
                onFailure = { fail("读取导入文件失败：${it.message ?: it.javaClass.simpleName}") },
            )
        }
    }

    // ======================= 订阅 =======================
    fun addSubscription(name: String, url: String) {
        val trimmed = url.trim()
        if (!(trimmed.startsWith("http://") || trimmed.startsWith("https://"))) {
            fail("订阅地址必须以 http:// 或 https:// 开头")
            return
        }
        viewModelScope.launch {
            // 添加去重：同一地址（trim 后）已有订阅时明确拒绝，不新建第二条重复订阅。
            val duplicate = SubscriptionDedupe.duplicateOf(repository.snapshotSubscriptions(), trimmed)
            if (duplicate != null) {
                fail("该订阅地址已存在（订阅「${duplicate.name}」），未重复添加")
                return@launch
            }
            _ui.update { it.copy(busy = true) }
            val sub = app.subscriptionManager.newSubscription(name, trimmed)
            repository.saveSubscription(sub)
            val result = app.subscriptionManager.update(sub.id)
            _ui.update {
                it.copy(
                    busy = false,
                    importReport = when (result) {
                        is SubscriptionUpdateResult.Updated -> ImportReport(
                            title = "订阅已更新",
                            added = result.count,
                            errors = result.warnings.map { e -> ImportIssue(e.line, e.message, e.field) },
                            format = result.format,
                            // 1.0.16 第八轮：刷新 warning（引用清理/迁移/服务端身份/歧义丢定制）必须进 UI 弹窗，
                            // 不能只写进订阅 lastError 而让用户看不到。
                            detail = SubscriptionWarningUi.updatedDetail(result.warning, result.warnings.size),
                        )
                        SubscriptionUpdateResult.NotModified -> ImportReport("订阅未变化", 0, detail = "服务器返回 304，未修改本地节点。")
                        is SubscriptionUpdateResult.Failed -> ImportReport("订阅更新失败", 0, detail = result.message)
                    },
                )
            }
            reloadIfConnected()
        }
    }

    private fun launchSubscriptionRefresh(refresh: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                _ui.runSubscriptionRefresh(refresh)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _ui.update { it.copy(actionError = LogRedactor.redact("订阅更新异常：" + (error.message ?: error.javaClass.simpleName))) }
            }
        }
    }

    fun updateSubscription(id: String) {
        launchSubscriptionRefresh {
            // 1.0.16 第三轮：手动更新同样记录更新前的选中节点；被删改选必须与后台共用同一 policy/通知，不静默。
            val previousSelectedId = settingsRepository.current().selectedProfileId
            val previousSelectedName = previousSelectedId?.let { sid ->
                repository.snapshotProfiles().firstOrNull { it.id == sid }?.name
            }
            when (val result = app.subscriptionManager.update(id)) {
                is SubscriptionUpdateResult.Updated -> {
                    _ui.update {
                        it.copy(
                            importReport = ImportReport(
                                title = "订阅已更新",
                                added = result.count,
                                errors = result.warnings.map { e -> ImportIssue(e.line, e.message, e.field) },
                                format = result.format,
                                // 1.0.16 第八轮：刷新 warning 必须真到 UI（弹窗 detail），不能只写 lastError。
                                detail = SubscriptionWarningUi.warningText(result.warning),
                            ),
                        )
                    }
                    notifyManualUpdateSelectionFallback("manual-update", previousSelectedId, previousSelectedName)
                    if (!settingsRepository.current().selectedProfileId.isNullOrBlank()) reloadIfConnected()
                }
                SubscriptionUpdateResult.NotModified -> note("订阅未变化（304），旧节点保留")
                is SubscriptionUpdateResult.Failed -> _ui.update { it.copy(actionError = LogRedactor.redact(result.message)) }
            }
        }
    }

    fun updateAllSubscriptions() {
        launchSubscriptionRefresh {
            val previousSelectedId = settingsRepository.current().selectedProfileId
            val previousSelectedName = previousSelectedId?.let { sid ->
                repository.snapshotProfiles().firstOrNull { it.id == sid }?.name
            }
            val (ok, failed) = app.subscriptionManager.updateAll(autoOnly = false)
            // 1.0.16 第八轮：全部更新后把各订阅自己的 warning 汇总提示（每订阅独立 lastError，互不覆盖）。
            // 只汇总刷新成功（lastUpdatedAt >= lastAttemptAt）的 warning；失败原因已由 failed 计数与订阅卡片展示。
            val warnings = repository.snapshotSubscriptions()
                .filter { it.lastUpdatedAt >= it.lastAttemptAt }
                .mapNotNull { sub -> SubscriptionWarningUi.warningOf(sub)?.let { "「${sub.name}」$it" } }
            note(
                if (warnings.isEmpty()) {
                    "订阅更新完成：成功 $ok，失败 $failed（失败的订阅保留旧节点）"
                } else {
                    "订阅更新完成：成功 $ok，失败 $failed；警告：${warnings.joinToString("；")}"
                },
            )
            notifyManualUpdateSelectionFallback("manual-update-all", previousSelectedId, previousSelectedName)
            if (!settingsRepository.current().selectedProfileId.isNullOrBlank()) reloadIfConnected()
        }
    }

    /**
     * 手动订阅更新（单个/全部）选中节点被删除时，复用后台同一
     * [BackgroundSelectionFallbackPolicy] + [com.yuybox.app.sub.SubscriptionNotifier]：写 WARN 日志并弹通知
     * （通知开关关闭时只写日志），同时在界面给出提示，绝不静默改选。
     * 升级首刷同一节点 id 被 remap 时 `idMap` 使判定不误报。
     */
    private suspend fun notifyManualUpdateSelectionFallback(
        source: String,
        previousSelectedId: String?,
        previousSelectedName: String?,
    ) {
        if (previousSelectedId.isNullOrBlank()) return
        val idMap = app.repository.lastReplaceIdMap()
        val handled = BackgroundUpdateReload.notifySelectionFallbackIfChanged(
            app = app,
            source = source,
            previousSelectedId = previousSelectedId,
            previousSelectedName = previousSelectedName,
            idMap = idMap,
        )
        if (!handled) return
        val notice = BackgroundSelectionFallbackPolicy.resolve(
            source = source,
            previousSelectedId = previousSelectedId,
            previousSelectedName = previousSelectedName,
            currentSelectedId = settingsRepository.current().selectedProfileId,
            profiles = repository.snapshotProfiles(),
            idMap = idMap,
        )
        note(notice?.contentText ?: "订阅更新删除了原选中节点，请核对当前选择（详见通知/日志）")
    }

    fun setSubscriptionEnabled(id: String, enabled: Boolean) {
        viewModelScope.launch {
            val sub = repository.snapshotSubscriptions().firstOrNull { it.id == id } ?: return@launch
            repository.updateSubscription(sub.copy(enabled = enabled))
            // 订阅启停传播：禁用时该订阅节点立即不可用（ConnectionManager 生成前过滤），
            // 若当前选中的节点属于该订阅则清空并明确断开，不能切换到任意出口。
            val affected = repository.snapshotProfiles().filter { it.subscriptionId == id }.map { it.id }.toSet()
            val selected = settingsRepository.current().selectedProfileId
            val wasConnected = ServiceState.status.value == ConnectionStatus.STARTED ||
                ServiceState.status.value == ConnectionStatus.STARTING
            if (!enabled && selected != null && selected in affected) {
                settingsRepository.update { if (it.selectedProfileId == selected) it.copy(selectedProfileId = null) else it }
                if (settingsRepository.current().selectedProfileId != null) return@launch
                if (wasConnected) {
                    stopRequested = true
                    ConnectionManager.stopService(app)
                }
                note("当前节点所属订阅已禁用，已清空选中项，请手动选择其他节点")
            } else {
                reloadIfConnected()
            }
        }
    }

    fun setSubscriptionAutoUpdate(id: String, auto: Boolean) {
        viewModelScope.launch {
            val sub = repository.snapshotSubscriptions().firstOrNull { it.id == id } ?: return@launch
            repository.updateSubscription(sub.copy(autoUpdate = auto))
        }
    }

    fun saveSubscription(subscription: Subscription) {
        viewModelScope.launch {
            val trimmedUrl = subscription.url.trim()
            // 编辑订阅同样按地址去重（排除自身），避免两条订阅指向同一地址互相覆盖节点。
            val duplicate = SubscriptionDedupe.duplicateOf(repository.snapshotSubscriptions(), trimmedUrl)
            if (duplicate != null && duplicate.id != subscription.id) {
                fail("该订阅地址已存在（订阅「${duplicate.name}」），未保存")
                return@launch
            }
            repository.updateSubscription(
                subscription.copy(name = subscription.name.trim().ifBlank { subscription.name }, url = trimmedUrl),
            )
            note("订阅已保存")
        }
    }

    fun deleteSubscription(id: String) {
        viewModelScope.launch {
            val affected = repository.snapshotProfiles().filter { it.subscriptionId == id }.map { it.id }.toSet()
            val selected = _ui.value.settings.selectedProfileId
            val wasConnected = ServiceState.status.value == ConnectionStatus.STARTED || ServiceState.status.value == ConnectionStatus.STARTING
            repository.deleteSubscription(id)
            if (selected != null && selected in affected && wasConnected) {
                stopRequested = true
                ConnectionManager.stopService(app)
                note("当前订阅已删除并断开连接")
            } else {
                reloadIfConnected()
            }
        }
    }

    // ======================= 规则集 =======================
    private fun beginRuleSetUpdate() = _ui.tryStartRuleUpdate { it.copy(ruleSetsBusy = true) }

    /** The editor owns cancellation. Never save the draft or reload a live tunnel on download. */
    internal suspend fun downloadDraftSrs(rule: RouteRule): DraftSrsResult {
        if (!beginRuleSetUpdate()) return DraftSrsResult.BUSY
        try {
            val initial = _ui.value
            val mode = initial.settings.geoDataMode
            val session = ServiceState.geoProxyRoute()
            fun current(): Boolean {
                val now = _ui.value
                return !now.locked && now.settingsLoaded && !now.settingsUnreadable && now.settings == initial.settings &&
                    (mode == GeoDataMode.DIRECT || session === ServiceState.geoProxyRoute())
            }
            return withContext(Dispatchers.IO) {
                if (!current() || settingsRepository.current().geoDataMode != mode) return@withContext DraftSrsResult.STALE
                fetchDraftSrs(rule, mode, ::current,
                    verified = { app.ruleSetUpdater.readCached(it) != null },
                    ensure = app.ruleSetUpdater::ensureAvailable,
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            return DraftSrsResult.FAILED
        } finally {
            _ui.update { it.copy(ruleSetsBusy = false) }
        }
    }

    fun refreshRuleSets() {
        viewModelScope.launch {
            if (!beginRuleSetUpdate()) return@launch
            try {
                val settings = settingsRepository.current()
                val rules = repository.snapshotRules()
                val needed = ConnectionManager.neededRuleSetTags(settings, rules)
                val summary = app.ruleSetUpdater.refreshCached(settings.geoDataMode, requiredTags = needed)
                val missing = withContext(Dispatchers.IO) { needed - app.ruleSetUpdater.cachedTags() }
                val failedMissing = withContext(Dispatchers.IO) { app.ruleSetUpdater.ensureAvailable(missing, settings.geoDataMode) }
                val totalFailed = summary.failed + failedMissing.distinct().size
                val installedMissing = withContext(Dispatchers.IO) { missing.intersect(app.ruleSetUpdater.cachedTags()).size }
                val changed = summary.changed || installedMissing > 0
                note(
                    "规则集更新完成：已更新 ${summary.updated + installedMissing}，" +
                        "失败 $totalFailed（失败时保留旧缓存，缺失项请检查 Geo 更新通道后重试）",
                )
                if (changed) reloadIfConnected()
            } catch (t: Throwable) {
                fail("规则集更新失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                _ui.update { it.copy(ruleSetsBusy = false) }
            }
        }
    }

    fun cachedRuleSetTags(): Set<String> = app.ruleSetUpdater.cachedTags()

    // ======================= GeoIP/GeoSite 数据 =======================
    /** The routing editor shows its own status row. Other entry points still need a notice. */
    fun updateGeoData(includeGfw: Boolean = false, showFeedback: Boolean = true) {
        viewModelScope.launch {
            val result = _ui.runGeoUpdate {
                withContext(Dispatchers.IO) {
                    val settings = settingsRepository.current()
                    val needsGfw = includeGfw || RuleSets.requiresGfw(settings, repository.snapshotRules())
                    app.geoDataUpdater.update(includeGfw = needsGfw, mode = settings.geoDataMode, mirror = settings.geoDataMirror) to GeoDataProvisioner.status(app)
                }
            } ?: return@launch
            if (result.success && result.changed) reloadIfConnected()
            if (!showFeedback) return@launch
            val en = resolveLanguage(_ui.value.settings.language) == AppLanguage.EN
            val date = (result.dataDate ?: _ui.value.geodataStatus.dataDate)?.let {
                if (en) " · Data date $it" else " · 数据日期 $it"
            }.orEmpty()
            note(when {
                !result.success -> if (en) "GeoIP / GeoSite update failed. Check your network and update settings, then retry."
                    else "GeoIP / GeoSite 更新失败，请检查网络和更新设置后重试"
                result.changed -> if (en) "GeoIP / GeoSite updated$date" else "GeoIP / GeoSite 已更新$date"
                else -> if (en) "GeoIP / GeoSite is up to date$date" else "GeoIP / GeoSite 已是最新$date"
            })
        }
    }

    // ======================= 测速 =======================
    /** Re-read after acquiring a slot and check the exact same rows again when publishing. */
    private suspend fun probeTcp(profile: ProxyProfile, timeout: Int, current: (String) -> Boolean): TcpProbeOutcome? {
        if (!current(profile.id)) return null
        val target = repository.tcpTarget(profile) ?: return null
        if (!current(profile.id)) return null
        val outcome = TcpTester.testDetailed(profile.server, profile.port, timeout)
        return outcome.takeIf { repository.recordTcpLatency(target, it) { current(profile.id) } }
    }

    fun testTcp(profileId: String) {
        val profile = _ui.value.profiles.firstOrNull { it.id == profileId } ?: return
        viewModelScope.launch {
            val outcome = try {
                tcpRuns.run(listOf(profile)) { probeTcp(profile, _ui.value.settings.testTimeoutMs, it) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("无法读取节点或保存 TCP 测速结果")
                return@launch
            }
            when (outcome) {
                null -> fail("节点、订阅、连接或测速任务已变化，本次结果已作废")
                is TcpProbeOutcome.Ok -> note("「${profile.name}」TCP ${outcome.ms}ms")
                TcpProbeOutcome.ProtectFailed -> {
                    PersistentLog.append("WARN", "[tcp] protect failed for ${profile.name}; test aborted (not through TUN)")
                    fail("「${profile.name}」TCP 测速失败：VPN 保护失败，已中止测速（不会进入 TUN 代答）")
                }
                TcpProbeOutcome.Timeout -> note("「${profile.name}」TCP 测速失败（超时）")
                TcpProbeOutcome.Unreachable -> note("「${profile.name}」TCP 测速失败（不可达）")
            }
        }
    }

    // Recheck at dispatch. The selection may predate a profile edit or a subscription being disabled.
    private suspend fun batchTargets(requested: List<ProxyProfile>): List<ProxyProfile>? = try {
        withContext(Dispatchers.IO) {
            batchTestProfiles(repository.snapshotProfiles(), repository.snapshotSubscriptions(), requested)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        fail("无法读取最新节点或订阅状态，已中止批量测速")
        null
    }

    fun testBatchTcp(requested: List<ProxyProfile>) {
        if (testJob?.isActive == true) return
        testJob = viewModelScope.launch {
            val profiles = requested.distinctBy { it.id }
            if (profiles.isEmpty()) {
                fail("没有可测速的节点，请检查节点或订阅是否已变更或停用")
                return@launch
            }
            val settings = _ui.value.settings
            val timeout = settings.testTimeoutMs.coerceIn(500, 30_000)
            val slots = Semaphore(settings.testConcurrency.coerceIn(1, 64))
            var done = 0
            _ui.update { it.copy(testProgress = TestProgress("TCP 测速", 0, profiles.size)) }
            val results = try {
                tcpRuns.run(profiles) { current ->
                    coroutineScope {
                        profiles.map { profile ->
                            async {
                                slots.withPermit {
                                    // Room dispatches transactions to its executor and TcpTester uses IO.
                                    // Keep progress updates on the view model's main dispatcher.
                                    val result = probeTcp(profile, timeout, current)
                                    done++
                                    if (isActive) _ui.update { it.copy(testProgress = TestProgress("TCP 测速", done, profiles.size)) }
                                    result
                                }
                            }
                        }.awaitAll()
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("无法读取节点或保存 TCP 测速结果，已中止批量测速")
                return@launch
            } finally {
                // cancelTests already cleared the progress and may have started a new batch.
                if (isActive) _ui.update { it.copy(testProgress = null) }
            }
            val ok = results.count { it is TcpProbeOutcome.Ok }
            val pf = results.count { it == TcpProbeOutcome.ProtectFailed }
            val skipped = results.count { it == null }
            val tested = profiles.size - skipped
            val skippedNote = if (skipped == 0) "" else "，因节点、订阅、连接或任务变化已跳过 $skipped 个"
            when {
                tested == 0 -> fail("本轮无有效测速结果$skippedNote")
                pf > 0 -> {
                    PersistentLog.append("WARN", "[tcp] batch protect failed count=$pf/$tested")
                    fail("TCP 测速完成：$ok/$tested 成功，$pf 个因 VPN 保护失败中止（不进入 TUN）$skippedNote")
                }
                else -> note("TCP 测速完成：$ok/$tested 成功$skippedNote")
            }
        }
    }

    private fun urlTestFailure(error: String): String {
        val clean = LogRedactor.redact(error)
            .replace(Regex("\\bp_[0-9A-Za-z]+\\b"), "该节点")
            .removePrefix("URL 测速失败：")
            .removePrefix("应用层 URL 测速失败：")
            .removePrefix("Xray 应用层 URL 测速失败：")
        return "URL 测速失败：$clean"
    }

    fun testUrl(profileId: String) {
        viewModelScope.launch {
            val session = ServiceState.activeUrlSession()
            if (session == null) {
                fail("URL 测速失败：请先连接后测速")
                return@launch
            }
            val profile = _ui.value.profiles.firstOrNull { it.id == profileId }
            val settings = settingsRepository.current()
            val engineError = profile?.let { profileEngineMismatch(it, settings) }
            if (engineError != null) {
                fail("URL 测速失败：$engineError")
                return@launch
            }
            val tag = profile?.let(session::tagFor)
            if (profile == null || tag == null || repository.tcpTarget(profile) == null || ServiceState.activeUrlSession() !== session) {
                fail("URL 测速失败：节点或订阅与当前连接不一致，请重连后重试")
                return@launch
            }
            val error = EngineCommands.urlTest(tag, url = settings.testUrl, timeoutMs = settings.testTimeoutMs)
            if (ServiceState.activeUrlSession() !== session) {
                fail("URL 测速时连接已变化，请重新测速")
            } else if (error != null) {
                fail(urlTestFailure(error))
            } else if (ServiceState.engine.value == KernelEngine.XRAY) {
                note("已触发应用层 URL 测速（HEAD 经当前链路端到端），结果稍后进入延迟历史")
            } else {
                note("已触发 URL 测速，结果稍后显示")
            }
        }
    }

    internal val batchUrlSession = combine(
        ServiceState.status, ServiceState.urlSession,
    ) { _, _ -> ServiceState.activeUrlSession() }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(), null)

    internal fun testUrlAll(requested: List<ProxyProfile>, session: BatchUrlSession) {
        viewModelScope.launch {
            val profiles = batchTargets(requested) ?: return@launch
            val settings = settingsRepository.current()
            val targets = session.targets(profiles, settings)
            if (targets.isEmpty()) {
                fail("URL 测速失败：节点、订阅或内核设置已变更，请重新选择")
                return@launch
            }
            val skipped = requested.size - targets.size
            val skippedNote = if (skipped > 0) "，已跳过 $skipped 个已变更或不可用节点" else ""
            val errors = session.dispatch(targets, ServiceState::activeUrlSession, { repository.tcpTarget(it) != null }) { tag ->
                EngineCommands.urlTest(tag, url = settings.testUrl, timeoutMs = settings.testTimeoutMs)
            }
            if (errors == null) {
                fail("URL 测速时节点、订阅或连接已变化，请重新测速")
            } else if (errors > 0) {
                fail("URL 测速失败：${errors} 个节点测速触发失败$skippedNote")
            } else {
                note(
                    if (session.engine == KernelEngine.XRAY) {
                        "已触发应用层 URL 测速（当前链路端到端），结果稍后显示$skippedNote"
                    } else {
                        "已触发 ${targets.size} 个节点 URL 测速（不影响现有连接）$skippedNote"
                    },
                )
            }
        }
    }

    /**
     * 链式组逐跳 URL 测速：使用生成器给出的 chainHopTags[chainId]（首跳…末跳），每一跳单独测速，
     * 结果经内核事件写入 ServiceState.outboundDelays。
     */
    fun testChain(chainId: String) {
        viewModelScope.launch {
            if (ServiceState.status.value != ConnectionStatus.STARTED) {
                fail("URL 测速失败：请先连接后测速")
                return@launch
            }
            if (ServiceState.engine.value == KernelEngine.XRAY) {
                fail("URL 测速失败：Xray 不支持逐跳 URL 测速，请使用「整链测速」测端到端延迟")
                return@launch
            }
            val tags = ServiceState.chainHopTags.value[chainId]
            if (tags.isNullOrEmpty()) {
                fail("URL 测速失败：该链式组当前没有参与生成的配置")
                return@launch
            }
            val settings = settingsRepository.current()
            var errors = 0
            for (tag in tags) {
                if (EngineCommands.urlTest(tag, url = settings.testUrl, timeoutMs = settings.testTimeoutMs) != null) errors++
            }
            if (errors > 0) {
                fail("URL 测速失败：${errors} 跳测速触发失败")
            } else {
                note("已触发链式组 ${tags.size} 跳的 URL 测速")
            }
        }
    }

    /** 节点内核覆盖与当前运行内核不一致时返回明确错误（不静默走错内核/不静默回退）。 */
    private fun profileEngineMismatch(profile: ProxyProfile, settings: AppSettings): String? {
        val desired = EngineSelection.forProfile(profile, settings)
        if (desired == ServiceState.engine.value) return null
        val unavailable = EngineRegistry.initError(desired)
        val detail = if (unavailable != null) "（$unavailable）" else ""
        return "该节点指定使用 ${EngineRegistry.displayName(desired)} 内核$detail，当前运行的是 " +
            "${EngineRegistry.displayName(ServiceState.engine.value)}；请切换内核并重新连接后再测速"
    }

    fun cancelTests() {
        testJob?.cancel()
        testJob = null
        _ui.update { it.copy(testProgress = null) }
    }

    // ======================= 出口检测 =======================
    fun checkExitIp() {
        viewModelScope.launch { ServiceState.exitIpChecks.check { app.exitIpChecker.check() } }
    }

    // ======================= 日志 =======================
    fun clearLogs() {
        // 即使当前内核不是 Xray（或服务层无当前引擎），也清 Xray access/error 源文件，避免异核清空后残留。
        runCatching { com.yuybox.app.engine.xray.XrayLogFiles.clearAll(app.filesDir) }
        viewModelScope.launch { EngineCommands.clearLogs() }
    }

    fun closeConnection(id: String) {
        viewModelScope.launch {
            val error = EngineCommands.closeConnection(id)
            if (error != null) fail("关闭连接失败：${LogRedactor.redact(error)}")
        }
    }

    fun closeAllConnections() {
        viewModelScope.launch {
            val error = EngineCommands.closeConnections()
            if (error != null) fail("关闭全部连接失败：${LogRedactor.redact(error)}")
        }
    }

    fun buildLogExportText(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val engine = ServiceState.engine.value
        val engineVersion = ServiceState.engineVersion.value.ifBlank { EngineRegistry.version(engine) }
        val header = buildString {
            appendLine("YUY-Box ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("build: ${BuildIdentity.current}")
            appendLine("${EngineRegistry.displayName(engine)} ${engineVersion.ifBlank { KERNEL_VERSION }}")
            appendLine(ServiceState.engineTag(engine, engineVersion))
            appendLine("sing-box ${app.libboxReportedVersion.ifBlank { KERNEL_VERSION }}")
            appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL}, Android SDK ${Build.VERSION.SDK_INT}")
            appendLine("exportedAt: ${sdf.format(Date())}")
            appendLine("note: credentials, UUIDs, subscription links and tokens are redacted automatically.")
            appendLine("persistentLogs: files/logs (recent 3 files; PROCESS START/LOG CONTEXT identify source builds; history may come from older APKs, missing revision is unverified)")
            appendLine("---")
        }
        // 导出包含历史进程日志（files/logs 实时落盘）；若落盘不可用则退回内存日志。
        val persistent = PersistentLog.exportText()
        val body = if (persistent.isNotBlank()) {
            persistent
        } else {
            logsFlow.value.joinToString("\n") { line ->
                "${sdf.format(Date(line.time))} [${line.levelName}] ${line.message}"
            }
        }
        return LogRedactor.redact(header + body)
    }

    // ======================= 配置预览 =======================
    fun generatePreview() {
        viewModelScope.launch {
            _ui.update { it.copy(configPreview = ConfigPreviewState(loading = true)) }
            val state = withContext(Dispatchers.Default) {
                val settings = settingsRepository.current()
                val ipv6Available = ConnectionManager.hasGlobalIpv6(app)
                val baseRequest = ConfigRequest(
                    profiles = repository.snapshotProfiles(),
                    groups = repository.snapshotGroups(),
                    rules = repository.snapshotRules(),
                    selectedProfileId = settings.selectedProfileId,
                    settings = settings,
                    ruleSetDir = app.ruleSetUpdater.directoryPath(),
                    availableRuleSets = app.ruleSetUpdater.cachedTags(),
                    workingDir = app.filesDir.absolutePath,
                    geoDataAvailable = GeoDataProvisioner.status(app.filesDir).state == GeoDataState.READY,
                )
                // 预览与连接使用同一套选择/生成/校验逻辑：按 EngineSelection 选内核，按对应工厂校验。
                val engine = EngineSelection.resolve(baseRequest)
                val host = AppRouteHost.read(app, baseRequest.rules, settings, excludeSelf = engine != KernelEngine.SING_BOX)
                val request = baseRequest.copy(
                    platform = host.platform.copy(ipv6Available = ipv6Available, lanDnsServers = ConnectionManager.lanDnsServers(app)),
                    packageUidMap = host.packageUids,
                )
                // 配置预览只在已初始化时做内核级校验；绝不为预览加载内核原生库（否则会把当前进程
                // 绑定到旧内核，随后连接另一内核时被迫重启进程，也增加多 runtime/崩溃面）。
                val initError = EngineRegistry.initError(engine)
                if (initError != null) {
                    return@withContext ConfigPreviewState(
                        errors = listOf(
                            ConfigMessage(
                                "KERNEL_UNAVAILABLE",
                                "engine.${engine.wire}",
                                initError,
                                "所选内核不可用；请在设置中更换默认内核或移除该节点的内核覆盖",
                            ),
                        ),
                        engine = engine,
                    )
                }
                when (val result = EngineConfigs.generate(request, engine)) {
                    is EngineConfigResult.Failure -> ConfigPreviewState(errors = result.errors, engine = engine)
                    is EngineConfigResult.Success -> {
                        val kernelError = if (EngineRegistry.isInitialized(engine)) {
                            EngineRegistry.validateConfig(engine, result.content)
                                ?.let { ConnectionManager.humanizeKernelError(it) }
                        } else {
                            null
                        }
                        val redacted = when (result.format) {
                            ConfigFormat.SING_BOX_JSON, ConfigFormat.XRAY_JSON -> ConfigRedactor.redactJson(result.content)
                            ConfigFormat.MIHOMO_YAML -> ConfigRedactor.redactText(result.content)
                        }
                        ConfigPreviewState(
                            json = redacted,
                            warnings = result.warnings,
                            kernelError = kernelError,
                            rawLength = result.content.length,
                            engine = engine,
                            format = result.format,
                        )
                    }
                }
            }
            _ui.update { it.copy(configPreview = state) }
        }
    }

    // ======================= 备份与恢复 =======================
    private suspend fun currentPayload(): BackupPayload {
        val snapshot = repository.snapshot()
        return BackupPayload(
            appVersion = BuildConfig.VERSION_NAME,
            kernelVersion = KERNEL_VERSION,
            createdAt = System.currentTimeMillis(),
            device = "${Build.MANUFACTURER} ${Build.MODEL}",
            profiles = snapshot.profiles,
            groups = snapshot.groups,
            rules = snapshot.rules,
            subscriptions = snapshot.subscriptions,
            settings = settingsRepository.current(),
        )
    }

    /** 生成本地备份；结果通过 [backupExports] 事件交给 UI 保存或分享。 */
    fun requestExport(password: String?) {
        viewModelScope.launch {
            _ui.update { it.copy(backupBusy = true) }
            try {
                val payload = currentPayload()
                val pw = password?.takeIf { it.isNotEmpty() }
                val text = withContext(Dispatchers.Default) { BackupCodec.encode(payload, pw?.toCharArray()) }
                val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
                _backupExports.send(
                    BackupExport(
                        text = text,
                        suggestedName = "yuybox-backup-$stamp.json",
                        encrypted = pw != null,
                    ),
                )
            } catch (t: Throwable) {
                fail("生成备份失败：${describeBackupError(t)}")
            } finally {
                _ui.update { it.copy(backupBusy = false) }
            }
        }
    }

    fun previewRestore(text: String, password: String?, sourceLabel: String = "") {
        viewModelScope.launch {
            _ui.update { it.copy(backupBusy = true) }
            try {
                val incoming = withContext(Dispatchers.Default) {
                    BackupCodec.decode(text, password?.takeIf { it.isNotEmpty() }?.toCharArray())
                }
                val current = currentPayload()
                val preview = withContext(Dispatchers.Default) { restorePreview(current, incoming) }
                _ui.update { it.copy(restorePreview = preview) }
                if (sourceLabel.isNotBlank()) note("已读取$sourceLabel，请确认差异后决定是否恢复")
            } catch (t: Throwable) {
                fail("读取备份失败：${describeBackupError(t)}")
            } finally {
                _ui.update { it.copy(backupBusy = false) }
            }
        }
    }

    fun cancelRestore() {
        _ui.update { it.copy(restorePreview = null) }
    }

    /** 默认保留本机的应用锁、WebDAV、局域网共享、订阅 URL、Geo 通道与镜像。 */
    fun setRestoreImportSensitive(enabled: Boolean) {
        _ui.update { state ->
            val preview = state.restorePreview ?: return@update state
            state.copy(restorePreview = preview.copy(importSensitive = enabled))
        }
    }

    fun applyRestore() {
        val preview = _ui.value.restorePreview ?: return
        // Validate before replacing any database rows, even if confirmation bypasses the dialog.
        if (preview.invalidMirrorSelected) {
            fail("备份中的 Geo 备用镜像地址无效，请取消导入安全字段后重试")
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(backupBusy = true) }
            val incoming = preview.incoming
            var restoreReports: List<String> = emptyList()
            try {
                withContext(Dispatchers.IO) {
                    val importSensitive = preview.importSensitive
                    val currentSubs = repository.snapshotSubscriptions()
                    restoreReports = repository.restoreAll(
                        RepoSnapshot(
                            profiles = incoming.profiles,
                            groups = incoming.groups,
                            rules = incoming.rules,
                            // 订阅 URL 视为安全字段：默认保留本机 URL，不导入备份里未知订阅。
                            subscriptions = com.yuybox.app.data.RestorePolicy.mergeSubscriptions(
                                currentSubs,
                                incoming.subscriptions,
                                importSensitive,
                            ),
                        ),
                    )
                    settingsRepository.update { current ->
                        // 安全字段默认不导入，勾选后才应用备份中的设置。
                        com.yuybox.app.data.RestorePolicy.mergeSettings(current, incoming.settings, importSensitive)
                    }
                }
                _ui.update { it.copy(restorePreview = null, backupBusy = false, locked = false) }
                unlockedInSession = true
                _ui.value.settings.let { scheduleWorkersIfNeeded(it) }
                note(
                    "备份已恢复：${incoming.profiles.size} 个节点、${incoming.groups.size} 个分组、${incoming.rules.size} 条规则" +
                        if (restoreReports.isEmpty()) "" else "（${restoreReports.joinToString("；")}）",
                )
                reloadIfConnected()
            } catch (t: Throwable) {
                _ui.update { it.copy(backupBusy = false) }
                fail("恢复失败，旧数据保持不变：${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun describeBackupError(t: Throwable): String = when (t) {
        is BackupException -> when (t.code) {
            "BAD_PASSWORD_OR_TAMPERED" -> "备份口令错误，或备份文件已被篡改"
            "PASSWORD_REQUIRED" -> "该备份已加密，需要输入备份口令"
            "INVALID_BACKUP" -> "备份文件格式无效或不完整"
            "BACKUP_TOO_LARGE" -> "备份文件过大（上限约 50 MB）"
            "INVALID_ENVELOPE" -> "加密信封格式损坏"
            else -> t.message ?: t.code
        }
        else -> t.message ?: t.javaClass.simpleName
    }

    // ======================= WebDAV =======================
    private suspend fun webDavClient(): WebDavClient {
        val read = settingsRepository.currentState()
        val s = read.settings ?: throw SettingsUnavailableException(read.issues.first())
        if (SettingsIssue.WEB_DAV_PASSWORD in read.issues) throw SettingsUnavailableException(SettingsIssue.WEB_DAV_PASSWORD)
        if (s.webDavUrl.isBlank()) throw WebDavException("INVALID_BASE_URL", "尚未配置 WebDAV 地址")
        return WebDavClient(WebDavConfig(s.webDavUrl, s.webDavUsername, s.webDavPassword, s.webDavPath))
    }

    fun testWebDav() {
        viewModelScope.launch {
            _ui.update { it.copy(backupBusy = true) }
            try {
                val result = withContext(Dispatchers.IO) {
                    val client = webDavClient()
                    client.testConnection()
                }
                _ui.update { it.copy(backupBusy = false) }
                if (result.ok) note("WebDAV 连接成功（HTTP ${result.httpCode}）")
                else fail("WebDAV 连接失败：${result.message}")
            } catch (t: Throwable) {
                _ui.update { it.copy(backupBusy = false) }
                fail("WebDAV 连接失败：${webDavError(t)}")
            }
        }
    }

    /** WebDAV 上传强制加密：必须提供备份口令，不再允许把明文凭据传上远端。 */
    fun webDavUpload(password: String?) {
        val pw = password?.takeIf { it.isNotEmpty() }
        if (pw == null) {
            fail("WebDAV 上传必须设置备份口令（备份包含节点凭据与订阅链接，不能明文上传）")
            return
        }
        viewModelScope.launch {
            _ui.update { it.copy(backupBusy = true) }
            try {
                val client = webDavClient()
                val payload = currentPayload()
                val text = withContext(Dispatchers.Default) { BackupCodec.encode(payload, pw.toCharArray()) }
                val result = withContext(Dispatchers.IO) {
                    client.upload(text)
                }
                _ui.update { it.copy(backupBusy = false) }
                note("已上传到 WebDAV（HTTP ${result.httpCode}，已加密）")
            } catch (t: Throwable) {
                _ui.update { it.copy(backupBusy = false) }
                fail("WebDAV 上传失败：${webDavError(t)}")
            }
        }
    }

    /** 测试 WebDAV 连接；http:// 且设置了用户名时明确提示明文凭据风险（由 WebDavClient 拒绝发送 Basic）。 */
    fun webDavIsPlainHttp(): Boolean = _ui.value.settings.webDavUrl.trim().startsWith("http://", ignoreCase = true)

    fun webDavDownload(password: String?) {
        viewModelScope.launch {
            _ui.update { it.copy(backupBusy = true) }
            try {
                val client = webDavClient()
                val download = withContext(Dispatchers.IO) { client.download() }
                if (download == null) {
                    _ui.update { it.copy(backupBusy = false) }
                    note("远端还没有备份文件，请先上传")
                    return@launch
                }
                val incoming = withContext(Dispatchers.Default) {
                    BackupCodec.decode(download.content, password?.takeIf { it.isNotEmpty() }?.toCharArray())
                }
                val current = currentPayload()
                val preview = withContext(Dispatchers.Default) { restorePreview(current, incoming) }
                _ui.update { it.copy(backupBusy = false, restorePreview = preview) }
            } catch (t: Throwable) {
                _ui.update { it.copy(backupBusy = false) }
                fail("WebDAV 下载失败：${webDavError(t)}")
            }
        }
    }

    private fun webDavError(t: Throwable): String = when (t) {
        is WebDavException -> when (t.code) {
            "AUTH_FAILED" -> "认证失败（401/403），请检查 WebDAV 用户名与密码"
            "INVALID_BASE_URL" -> "WebDAV 地址无效，需要 http:// 或 https:// 开头的完整地址"
            "INVALID_REMOTE_PATH" -> "备份路径无效"
            "PRECONDITION_FAILED" -> "远端备份已被其他设备修改，请先下载最新备份再上传"
            "MKCOL_FAILED" -> "无法创建远端目录"
            "UPLOAD_FAILED", "DOWNLOAD_FAILED", "LIST_FAILED" -> t.message ?: t.code
            "NETWORK_ERROR" -> "网络错误：${t.message ?: ""}"
            else -> t.message ?: t.code
        }
        is BackupException -> describeBackupError(t)
        else -> t.message ?: t.javaClass.simpleName
    }

    // ======================= 更新检查 =======================
    /**
     * [manual] 来自「检查更新」按钮：成功（有更新/已是最新）或失败都要给出结果。
     * 自动检查只在发现严格更新的正式版时展示；失败/无更新静默，仅恢复原状态并写日志。
     */
    fun checkForUpdates(manual: Boolean = true) {
        viewModelScope.launch {
            val previous = _ui.value.updateState
            val (trigger, result) = updateChecks.run(manual) {
                _ui.update { state ->
                    val initial = if (manual) UpdateState() else previous
                    state.copy(updateState = initial.copy(checking = true))
                }
                UpdateChecker.check(
                    repo = BuildConfig.UPDATE_REPO,
                    currentVersion = BuildConfig.VERSION_NAME,
                    preferredAbi = Build.SUPPORTED_ABIS.firstOrNull(),
                )
            } ?: return@launch
            _ui.update { state ->
                result.fold(
                    onSuccess = { info ->
                        val next = UpdateState(
                            newer = info.newer,
                            latestVersion = info.latestVersion,
                            url = info.releaseUrl,
                            assetUrl = info.assetUrl,
                            assetName = info.assetName,
                            notes = info.notes,
                        )
                        if (UpdateCheckPolicy.shouldShowResult(trigger, info.newer)) {
                            state.copy(updateState = next)
                        } else {
                            PersistentLog.append(
                                "INFO",
                                "[UPDATE] automatic check: already on latest stable v${info.latestVersion} (current ${BuildConfig.VERSION_NAME})",
                            )
                            state.copy(updateState = previous.copy(checking = false))
                        }
                    },
                    onFailure = { t ->
                        val message = if (t is UpdateCheckException) LogRedactor.redact(t.message ?: "检查更新失败")
                            else UpdateChecker.describeNetworkFailure(t)
                        if (UpdateCheckPolicy.shouldShowFailure(trigger)) {
                            PersistentLog.append("WARN", "[UPDATE] manual check failed: $message")
                            state.copy(updateState = UpdateState(error = message))
                        } else {
                            PersistentLog.append("WARN", "[UPDATE] automatic check failed: $message")
                            state.copy(updateState = previous.copy(checking = false))
                        }
                    },
                )
            }
        }
    }

    // ======================= 已安装应用（按应用代理/路由选择） =======================
    /**
     * 读取已安装应用（含 uid）。读取失败/权限异常返回 null，由 UI 提示重试并保留手动输入兜底；
     * 真正的 PackageManager 扫描在 IO 线程完成，不阻塞主线程。
     */
    suspend fun installedAppsOrNull(): List<InstalledApp>? = withContext(Dispatchers.IO) {
        runCatching {
            val pm = app.packageManager
            pm.getInstalledApplications(0)
                .map { info ->
                    InstalledApp(
                        label = runCatching { pm.getApplicationLabel(info).toString() }.getOrDefault(info.packageName),
                        packageName = info.packageName,
                        uid = info.uid,
                    )
                }
                .filter { it.packageName != app.packageName }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase() }
        }.getOrNull()
    }

    /** 兼容旧调用：失败时按空列表处理。 */
    suspend fun installedApps(): List<InstalledApp> = installedAppsOrNull().orEmpty()

    // ======================= 深链接 / 启动意图 =======================
    /**
     * 深链接/启动意图入口。有副作用的深链接（toggle/on/off/import/subscription/profile）
     * 一律先进入 [UiState.pendingDeepLink] 等待用户确认，并校验应用锁状态；
     * 未解锁/未确认绝不执行（审计残留修复第 1 项）。网页 BROWSABLE 入口也走这里。
     */
    fun handleIntent(uriString: String?, openScreen: String?) {
        openScreen?.let { mapScreenName(it) }?.let { selectScreen(it) }
        if (!uriString.isNullOrBlank()) {
            val action = DeepLinkPolicy.parse(uriString)
            if (action != null) handleDeepLink(action)
        }
    }

    private fun handleDeepLink(action: DeepLinkAction) {
        when (action.kind) {
            DeepLinkAction.Kind.TOGGLE,
            DeepLinkAction.Kind.ON,
            DeepLinkAction.Kind.OFF,
            DeepLinkAction.Kind.IMPORT,
            DeepLinkAction.Kind.SUBSCRIPTION,
            DeepLinkAction.Kind.PROFILE -> {
                // 有副作用：先记录为待确认；应用锁未解锁时不会执行（由确认弹窗与 canExecute 双重校验）。
                _ui.update { it.copy(pendingDeepLink = action) }
            }
            DeepLinkAction.Kind.NAVIGATE -> {
                action.screen?.let { mapScreenName(it) }?.let { selectScreen(it) }
            }
            DeepLinkAction.Kind.CONFIG -> {
                selectScreen(AppScreen.CONFIG_PREVIEW)
                generatePreview()
            }
            DeepLinkAction.Kind.UNKNOWN -> Unit
        }
    }

    /** 用户点击深链接确认弹窗的「确认」后才执行；再次校验应用锁与确认状态。 */
    fun confirmDeepLink() {
        val action = _ui.value.pendingDeepLink ?: return
        _ui.update { it.copy(pendingDeepLink = null) }
        val state = _ui.value
        val allowed = DeepLinkPolicy.canExecute(
            action = action,
            locked = state.locked,
            appLockEnabled = state.settings.appLockEnabled,
            unlockedInSession = unlockedInSession,
            confirmed = true,
            settingsLoaded = state.settingsLoaded && !state.settingsUnreadable,
        )
        if (!allowed) {
            if (state.settingsUnreadable) {
                fail("本地设置不可读，未执行深链接操作")
            } else if (!state.settingsLoaded) {
                note("设置尚未加载完成，请稍后重试")
            } else if (state.settings.appLockEnabled && (state.locked || !unlockedInSession)) {
                note("应用锁未解锁，已拒绝执行深链接操作")
            } else {
                note("深链接内容不完整，未执行")
            }
            return
        }
        executeDeepLink(action)
    }

    fun cancelDeepLink() {
        _ui.update { it.copy(pendingDeepLink = null) }
    }

    private fun executeDeepLink(action: DeepLinkAction) {
        when (action.kind) {
            DeepLinkAction.Kind.TOGGLE -> {
                val s = ServiceState.status.value
                if (s == ConnectionStatus.STARTED || s == ConnectionStatus.STARTING) disconnect() else connect()
            }
            DeepLinkAction.Kind.ON -> connect()
            DeepLinkAction.Kind.OFF -> disconnect()
            DeepLinkAction.Kind.IMPORT -> {
                selectScreen(AppScreen.PROFILES)
                when {
                    !action.url.isNullOrBlank() -> importText(action.url)
                    !action.text.isNullOrBlank() -> importText(action.text)
                }
            }
            DeepLinkAction.Kind.SUBSCRIPTION -> {
                selectScreen(AppScreen.SUBSCRIPTIONS)
                action.url?.takeIf { it.isNotBlank() }?.let { addSubscription("", it) }
            }
            DeepLinkAction.Kind.PROFILE -> {
                val id = action.profileId
                if (!id.isNullOrBlank()) {
                    selectProfile(id)
                    selectScreen(AppScreen.PROFILES)
                }
            }
            else -> Unit
        }
    }

    private fun mapScreenName(name: String): AppScreen? = when (name.lowercase()) {
        "dashboard", "home" -> AppScreen.DASHBOARD
        "profiles", "nodes" -> AppScreen.PROFILES
        "chain", "chains" -> AppScreen.CHAIN
        "routing", "rules" -> AppScreen.ROUTING
        "dns" -> AppScreen.DNS
        "subscriptions", "subscription" -> AppScreen.SUBSCRIPTIONS
        "connections" -> AppScreen.CONNECTIONS
        "logs", "log" -> AppScreen.LOGS
        "backup" -> AppScreen.BACKUP
        "settings" -> AppScreen.SETTINGS
        "about" -> AppScreen.ABOUT
        "config", "preview" -> AppScreen.CONFIG_PREVIEW
        else -> null
    }

    companion object {
        private const val MAX_IMPORT_BYTES = 5 * 1024 * 1024
        private const val RELOAD_DEBOUNCE_MS = 300L
        private const val AUTO_UPDATE_CHECK_DELAY_MS = 2500L
    }
}
