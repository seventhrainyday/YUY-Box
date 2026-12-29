package com.yuybox.app

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.system.ProcessRestart
import com.yuybox.app.system.RestoreHandoffPolicy
import com.yuybox.app.system.StartupTrace
import com.yuybox.app.ui.YuyBoxAppUi
import com.yuybox.app.ui.state.MainViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        StartupTrace.markActivity("activity_create")
        enableEdgeToEdge()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                (application as YuyBoxApp).settingsRepository.settings.collect { settings ->
                    if (settings.secureScreen) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }
            }
        }
        setContent { YuyBoxAppUi(viewModel) }
        StartupTrace.markActivity("activity_content")
        StartupTrace.logActivity(BuildConfig.DEBUG)
        // 切内核重启进程后，如果跳板未独立恢复连接（或恢复失败），在用户已授权 VPN 且设置加载后
        // 由 UI 触发一次自动恢复。不能以 savedInstanceState==null 为前提：进程重建/任务恢复时
        // 系统会带 saved state，否则 auto-connect 标记永远不会被消费（1.0.8 真机两次切内核无网根因）。
        if (ProcessRestart.consumeAutoConnect(applicationContext)) {
            val restoreStatus = ProcessRestart.readRestoreStatus(applicationContext)
            if (RestoreHandoffPolicy.shouldSkipUiAutoConnect(restoreStatus)) {
                // 服务已接管（starting/started）或自动恢复明确失败：不由 UI 重复 startEngine。
                // requested/无状态（包括跳板 ack 等待超时）仍走主页兜底；失败后保留手动重试入口。
                PersistentLog.append(
                    if (RestoreHandoffPolicy.isFailedStatus(restoreStatus)) "WARN" else "INFO",
                    "[ENGINE] auto-connect after restart skipped: auto-restore status=$restoreStatus (service owns restore or failed; keeping guard VPN/notification, no duplicate startEngine)",
                )
            } else {
                viewModel.autoConnectAfterEngineRestart()
            }
        }
        // 仅在首次创建时处理启动 Intent，避免屏幕旋转/配置变更导致深链接（如 toggle）被重复执行。
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val screen = intent.getStringExtra(EXTRA_OPEN_SCREEN)
        val data = intent.dataString
        if (screen == null && data == null) return
        // 不读取任何 auto_connect 之类的启动 extra：外部 Intent 不能直接触发 VPN 连接。
        viewModel.handleIntent(data, screen)
    }

    companion object {
        const val EXTRA_OPEN_SCREEN = "screen"
    }
}
