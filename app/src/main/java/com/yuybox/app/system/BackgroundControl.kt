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

/**
 * 磁贴/小部件/开机自启使用的无界面开关。
 * 需要 VPN 授权而当前未授权时返回 NEEDS_UI，由调用方打开主界面请求授权。
 */
enum class ToggleResult { STARTED, STOPPED, NEEDS_UI, FAILED }

object BackgroundControl {
    /** 磁贴/小部件/开机自启并发触发时串行化，避免连点导致重复启停。 */
    private val toggleMutex = Mutex()

    suspend fun toggle(app: YuyBoxApp): ToggleResult = toggleMutex.withLock {
        val status = ServiceState.status.value
        if (status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING) {
            ConnectionManager.stopService(app)
            return@withLock ToggleResult.STOPPED
        }
        val settings = try {
            app.settingsRepository.currentState().requireConnectionSettings()
        } catch (e: com.yuybox.app.data.SettingsUnavailableException) {
            ServiceState.error.value = LogRedactor.redact(e.message.orEmpty())
            return@withLock ToggleResult.FAILED
        }
        if (settings.selectedProfileId.isNullOrBlank()) return@withLock ToggleResult.NEEDS_UI
        if (settings.serviceMode == ServiceMode.VPN && VpnService.prepare(app) != null) {
            return@withLock ToggleResult.NEEDS_UI
        }
        when (val outcome = ConnectionManager.build(app)) {
            is ConnectionManager.BuildOutcome.Success -> {
                ConnectionManager.startService(app, outcome)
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
