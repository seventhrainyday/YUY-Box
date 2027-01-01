package com.yuybox.app.system

import android.net.VpnService
import com.yuybox.app.YuyBoxApp
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ServiceState
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.ServiceMode
import com.yuybox.app.root.RootRuntime
import com.yuybox.app.root.RootTproxyService

/**
 * 磁贴/小部件/开机自启使用的无界面开关。
 * 需要 VPN 授权而当前未授权时返回 NEEDS_UI，由调用方打开主界面请求授权。
 */
enum class ToggleResult { STARTED, STOPPED, START_REQUESTED, STOP_REQUESTED, NEEDS_UI, FAILED }

object BackgroundControl {
    /** 磁贴/小部件/开机自启并发触发时串行化，避免连点导致重复启停。 */
    private val toggleMutex = Mutex()

    suspend fun toggle(app: YuyBoxApp): ToggleResult = toggleMutex.withLock {
        RootRuntime.restore(app)
        if (RootRuntime.blocksVpn(app)) {
            RootRuntime.dispatch(app, RootTproxyService.STOP)
            return@withLock ToggleResult.STOP_REQUESTED
        }
        val status = ServiceState.status.value
        if (status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING) {
            ConnectionManager.stopService(app)
            return@withLock ToggleResult.STOPPED
        }
        startSelected(app)
    }

    /** One selection-aware entry for tiles, widgets and boot; root owns its complete transaction. */
    suspend fun startSelected(app: YuyBoxApp, userInitiated: Boolean = true): ToggleResult {
        val settings = try {
            app.settingsRepository.currentState().requireConnectionSettings()
        } catch (e: com.yuybox.app.data.SettingsUnavailableException) {
            ServiceState.error.value = LogRedactor.redact(e.message.orEmpty())
            return ToggleResult.FAILED
        }
        if (settings.selectedProfileId.isNullOrBlank() && settings.routeMode != com.yuybox.core.model.RouteMode.DIRECT) return ToggleResult.NEEDS_UI
        if (settings.serviceMode.isRoot) {
            if (!userInitiated && ProcessRestart.hasUserStopMarker(app)) return ToggleResult.STOPPED
            RootRuntime.dispatch(app, RootTproxyService.START, userInitiated, automaticRestore = !userInitiated)
            return ToggleResult.START_REQUESTED
        }
        if (settings.serviceMode == ServiceMode.VPN && VpnService.prepare(app) != null) {
            return ToggleResult.NEEDS_UI
        }
        return when (val outcome = ConnectionManager.build(app)) {
            is ConnectionManager.BuildOutcome.Success -> {
                ConnectionManager.startService(app, outcome, userInitiated = userInitiated)
                ToggleResult.STARTED
            }
            is ConnectionManager.BuildOutcome.Failure -> {
                // 1.0.16 第三轮：UI 错误原文统一脱敏。
                ServiceState.error.value = LogRedactor.redact(outcome.errors.joinToString("\n") { it.message })
                ToggleResult.FAILED
            }
        }
    }
}
