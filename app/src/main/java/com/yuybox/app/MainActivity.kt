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
import com.yuybox.app.ui.YuyBoxAppUi
import com.yuybox.app.ui.state.MainViewModel
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
        val autoConnect = intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false)
        val data = intent.dataString
        // 清除一次性 extra，防止后续 onNewIntent/重建重复触发自动连接。
        intent.removeExtra(EXTRA_AUTO_CONNECT)
        if (screen == null && data == null && !autoConnect) return
        viewModel.handleIntent(data, screen, autoConnect)
    }

    companion object {
        const val EXTRA_OPEN_SCREEN = "screen"
        const val EXTRA_AUTO_CONNECT = "auto_connect"
    }
}
