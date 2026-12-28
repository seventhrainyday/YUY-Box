package com.yuybox.app.sub

import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ServiceState
import com.yuybox.app.system.ProcessRestart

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
    /**
     * 返回决策后的实际结果：数据没变/未连接返回 false（没有发出 reload）；已发出 reload 返回 true。
     * 构建失败时保持旧连接（返回 false）并写 WARN 日志。
     */
    suspend fun afterDataUpdate(app: YuyBoxApp, source: String, dataChanged: Boolean): Boolean {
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
        val decision = BackgroundUpdateReloadPolicy.decide(dataChanged, connected)
        PersistentLog.append("INFO", BackgroundUpdateReloadPolicy.logMessage(source, decision))
        if (decision != BackgroundUpdateReloadPolicy.Decision.RELOAD) return false
        return when (val outcome = ConnectionManager.build(app)) {
            is ConnectionManager.BuildOutcome.Failure -> {
                // 不改变当前连接：配置无法生成时旧会话继续用旧配置。
                PersistentLog.append(
                    "WARN",
                    "[BG] $source: config rebuild failed (${outcome.errors.firstOrNull()?.code ?: "UNKNOWN"}), current connection kept",
                )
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
                ConnectionManager.startService(app, outcome, reload = true, userInitiated = false)
                true
            }
        }
    }

    /**
     * 1.0.16 #5b：后台（Worker）更新后如果「当前选中节点」已被删除并自动切到 fallback，
     * 必须让用户看见：写 WARN 日志 + 发系统通知，绝不静默改选。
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
