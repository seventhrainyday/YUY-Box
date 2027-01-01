package com.yuybox.app.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.util.Log
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.sub.SubscriptionScheduler
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** 开机自启：仅当设置开启且在系统已保存 VPN 授权时自动连接；否则不打扰用户。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as YuyBoxApp
                val settings = app.settingsRepository.current()
                SubscriptionScheduler.ensureScheduled(app, settings.subscriptionIntervalHours)
                if (!settings.autoConnectOnBoot || ProcessRestart.hasUserStopMarker(app)) return@launch
                if (settings.serviceMode.isRoot) {
                    BackgroundControl.startSelected(app, userInitiated = false)
                    return@launch
                }
                if (settings.selectedProfileId.isNullOrBlank()) return@launch
                val needsConsent = settings.serviceMode == ServiceMode.VPN && VpnService.prepare(app) != null
                if (needsConsent) {
                    Log.i(TAG, "autoConnectOnBoot skipped: VPN consent not granted")
                    return@launch
                }
                when (val outcome = ConnectionManager.build(app)) {
                    // 1.0.16 追加审计：开机自启不是用户刚刚的显式连接，不能清除 user-stop 标记复活连接。
                    is ConnectionManager.BuildOutcome.Success ->
                        ConnectionManager.startService(app, outcome, userInitiated = false)
                    is ConnectionManager.BuildOutcome.Failure -> Log.w(TAG, LogRedactor.redact("autoConnectOnBoot build failed: ${outcome.errors.firstOrNull()?.code}"))
                }
            } catch (t: Throwable) {
                Log.w(TAG, LogRedactor.redact("boot receiver failed: ${t.javaClass.simpleName}"))
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
