package com.yuybox.app.sub

import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ServiceState
import com.yuybox.app.system.ProcessRestart
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ActiveSessionStore
import com.yuybox.app.service.ActiveLoadResult
import com.yuybox.app.service.VpnTunPolicy
import com.yuybox.app.service.YuyVpnService
import com.yuybox.app.engine.TunFingerprint
import com.yuybox.app.util.ConfigHash
import com.yuybox.app.util.Hashes
import com.yuybox.core.model.Ipv6Mode
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * 1.0.16 F 线 31：后台数据更新（订阅 / 规则集 / geodata）成功后，按 [BackgroundUpdateReloadPolicy] 决定是否热重载。
 *
 * - 数据没有变化：不重载；
 * - 有变化但当前未连接：只落盘（数据已写入仓库/缓存），不启动服务；
 * - 有变化且已连接：重新构建配置 → 拿不到配置时保持旧连接不动 → 否则 persistActive + ACTION_RELOAD。
 *
 * 与 MainViewModel.reloadIfConnected 同样的语义（失败不改变当前连接），但不依赖 UI/ViewModel。
 */
object BackgroundUpdateReload {
    private val reloadMutex = Mutex()
    fun hasPending(app: YuyBoxApp): Boolean = PendingBackgroundReload(app.filesDir).exists()
    /**
     * 仅服务确认配置已生效才返回 true；失败保留待重试标记，不能把派发当成功。
     * 构建失败时保持旧连接（返回 false）并写 WARN 日志。
     */
    suspend fun afterDataUpdate(app: YuyBoxApp, source: String, dataChanged: Boolean): Boolean = reloadMutex.withLock {
        afterDataUpdateLocked(app, source, dataChanged)
    }

    private suspend fun afterDataUpdateLocked(app: YuyBoxApp, source: String, dataChanged: Boolean): Boolean {
        val pending = PendingBackgroundReload(app.filesDir)
        if (dataChanged) pending.mark()
        // 1.0.16 追加审计：用户已主动停止（user-stop marker）时后台订阅/规则集/geodata reload
        // 不得复活连接（即使 UI 状态仍停在 STARTED/STARTING 的竞态）。
        if (BackgroundUpdateReloadPolicy.shouldSkipForUserStop(ProcessRestart.hasUserStopMarker(app))) {
            PersistentLog.append(
                "INFO",
                "[BG] $source: user-stop marker present, reload skipped (no resurrection after disconnect)",
            )
            return false
        }
        // 记录 build 前的 session generation：build 期间用户停止/停止递增了 generation 则放弃本次 reload。
        val generationBefore = ProcessRestart.readSessionGeneration(app)
        val connected = BackgroundUpdateReloadPolicy.isConnected(ServiceState.status.value)
        val decision = BackgroundUpdateReloadPolicy.decide(dataChanged || pending.exists(), connected)
        PersistentLog.append("INFO", BackgroundUpdateReloadPolicy.logMessage(source, decision))
        if (decision != BackgroundUpdateReloadPolicy.Decision.RELOAD) return false
        return when (val outcome = ConnectionManager.build(app)) {
            is ConnectionManager.BuildOutcome.Failure -> {
                // 不改变当前连接：配置无法生成时旧会话继续用旧配置。
                PersistentLog.append(
                    "WARN",
                    "[BG] $source: config rebuild failed (${outcome.errors.firstOrNull()?.code ?: "UNKNOWN"}), current connection kept",
                )
                SubscriptionNotifier.notifyReloadFailure(app, "后台数据已更新，但配置校验未通过，当前连接保持旧配置；后续将重试")
                false
            }
            is ConnectionManager.BuildOutcome.Success -> {
                val userStopped = ProcessRestart.hasUserStopMarker(app)
                val generationAfter = ProcessRestart.readSessionGeneration(app)
                if (userStopped || generationAfter != generationBefore) {
                    PersistentLog.append(
                        "INFO",
                        "[BG] $source: abort reload after build (userStop=$userStopped " +
                            "generation=$generationBefore->$generationAfter); no resurrection",
                    )
                    return false
                }
                val effectiveSettings = outcome.effectiveIpv6Mode?.let { mode ->
                    outcome.settings.copy(ipv6Mode = Ipv6Mode.valueOf(mode))
                } ?: outcome.settings
                val hashSettings = VpnTunPolicy.mergeXrayDirect(effectiveSettings, outcome.engine, outcome.xrayDisallowedPackages)
                val expectedHash = ConfigHash.of(outcome.engine, outcome.format, outcome.configJson,
                    TunFingerprint.of(outcome.engine, hashSettings), com.yuybox.app.util.ConfigDataFingerprint.of(app.filesDir))
                val rawHash = Hashes.sha256Hex(outcome.configJson)
                val activeStore = ActiveSessionStore(File(app.filesDir, YuyVpnService.ACTIVE_DIR), app.cipher)
                val previousRawHash = (activeStore.load() as? ActiveLoadResult.Ready)?.meta?.configHash
                var dispatched = false
                val result = BackgroundReloadDriver().run(
                    isCurrent = {
                        BackgroundReloadOwnershipPolicy.isCurrent(
                            expectedGeneration = generationBefore,
                            currentGeneration = ProcessRestart.readSessionGeneration(app),
                            userStopped = ProcessRestart.hasUserStopMarker(app),
                        ) &&
                            BackgroundUpdateReloadPolicy.isConnected(ServiceState.status.value) &&
                            app.settingsRepository.current() == outcome.settings &&
                            (!dispatched || (activeStore.load() as? ActiveLoadResult.Ready)?.meta?.configHash
                                in setOfNotNull(rawHash, previousRawHash))
                    },
                    isApplied = { ServiceState.status.value == ConnectionStatus.STARTED &&
                        ServiceState.appliedConfigHash.value == expectedHash },
                    dispatch = {
                        ConnectionManager.startService(app, outcome, reload = true, userInitiated = false)
                        dispatched = true
                    },
                )
                if (result == BackgroundReloadDriver.Result.APPLIED) {
                    pending.clear()
                    SubscriptionNotifier.clearFailure(app, "background-reload")
                    PersistentLog.append("INFO", "[BG] $source: reload confirmed by service applied hash")
                    true
                } else {
                    PersistentLog.append("WARN", "[BG] $source: reload $result; data retained as pending, not reported applied")
                    if (result == BackgroundReloadDriver.Result.FAILED) {
                        SubscriptionNotifier.notifyReloadFailure(app, "后台数据已更新，但服务尚未确认配置生效；已保留待重试状态")
                    }
                    false
                }
            }
        }
    }

    /**
     * 后台更新删除当前节点后写 WARN 日志并通知用户手动选择，不自动切换出口。
     *
     * 必须在 updateAllDetailed（会触发 replaceSubscriptionProfiles 的引用清理）之后、
     * [afterDataUpdate] 触发 reload 之前调用。[previousSelectedId] 是更新前的选中节点。
     * 返回 true 表示发生了「被删改选」并已记录日志/通知。
     */
    suspend fun notifySelectionFallbackIfChanged(
        app: YuyBoxApp,
        source: String,
        previousSelectedId: String?,
        previousSelectedName: String?,
        /** 1.0.16 第三轮：本次订阅刷新的旧 id → 新 id 映射（同一节点换 id 不算被删，不误弹通知）。 */
        idMap: Map<String, String> = emptyMap(),
        log: (String, String) -> Unit = { level, message -> PersistentLog.append(level, message) },
        notify: (BackgroundSelectionFallbackPolicy.Notice) -> Unit = { notice ->
            SubscriptionNotifier.notifySelectionFallback(app, notice)
        },
    ): Boolean {
        val settings = app.settingsRepository.current()
        val profiles = app.repository.snapshotProfiles()
        // 日志必须落：即使用户关了通知或系统通知权限缺失，也能在诊断导出里查到这次改选。
        return BackgroundSelectionFallbackPolicy.handle(
            source = source,
            previousSelectedId = previousSelectedId,
            previousSelectedName = previousSelectedName,
            currentSelectedId = settings.selectedProfileId,
            profiles = profiles,
            notificationsEnabled = SubscriptionUpdateNotificationPolicy.shouldNotify(settings),
            log = log,
            notify = notify,
            idMap = idMap,
        )
    }
}
