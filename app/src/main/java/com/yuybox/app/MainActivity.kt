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
import com.yuybox.app.system.ForegroundRestoreSource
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
        // 仅在首次创建时处理启动 Intent，避免屏幕旋转/配置变更导致深链接（如 toggle）被重复执行。
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // 只消费本应用保存的恢复标记，不读导出 Activity 的外部 Intent。旧进程不能接手新一轮。
        val app = applicationContext
        if (ProcessRestart.isRestartInFlight() || !ProcessRestart.consumeAutoConnect(app)) return
        val status = ProcessRestart.readRestoreStatus(app)
        if (RestoreHandoffPolicy.shouldSkipUiAutoConnect(status)) {
            PersistentLog.append(
                if (RestoreHandoffPolicy.isFailedStatus(status)) "WARN" else "INFO",
                "[ENGINE] foreground restore skipped, status=$status",
            )
            return
        }
        val request = RestoreHandoffPolicy.decodeRestoreRequest(ProcessRestart.readRestoreRequestText(app))
        if (request == null || !ProcessRestart.startRestoreServiceFromForeground(
                app, request.targetEngine, request.generation, ForegroundRestoreSource.MAIN,
            )
        ) {
            PersistentLog.append("WARN", "[ENGINE] foreground restore not dispatched, guard retained")
        }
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
