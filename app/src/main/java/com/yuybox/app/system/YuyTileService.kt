package com.yuybox.app.system

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.RuntimeModeUi
import com.yuybox.app.root.RootRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class YuyTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onStartListening() {
        super.onStartListening()
        mainHandler.post { updateTile() }
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as YuyBoxApp
        scope.launch {
            val result = runCatching { BackgroundControl.toggle(app) }.getOrNull()
            if (result == ToggleResult.NEEDS_UI || result == ToggleResult.FAILED) {
                mainHandler.post { openApp() }
            }
            delay(400)
            mainHandler.post { updateTile() }
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        RootRuntime.restore(this)
        val root = RootRuntime.status.value
        val status = RuntimeModeUi.connectionStatus(ServiceState.status.value, root)
        tile.state = when (status) {
            ConnectionStatus.STARTED -> Tile.STATE_ACTIVE
            ConnectionStatus.STARTING, ConnectionStatus.STOPPING -> Tile.STATE_UNAVAILABLE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = "YUY-Box"
        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (status) {
                ConnectionStatus.STARTED -> if (root.blocksVpn) RuntimeModeUi.rootMode(root)?.let(RuntimeModeUi::label) ?: "root 已连接"
                    else ServiceState.connectedProfileName.value.ifBlank { "已连接" }
                ConnectionStatus.STARTING -> "启动中"
                ConnectionStatus.STOPPING -> "正在清理"
                ConnectionStatus.FAILED -> if (root.blocksVpn) "root 异常 · 点击清理" else "启动失败"
                else -> "未连接"
            }
        }
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(MainActivity.EXTRA_OPEN_SCREEN, "profiles")
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pending = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                startActivityAndCollapse(pending)
            } else {
                // API < 33 只有 Intent 重载；用 @SuppressLint 精确屏蔽该 lint 规则。
                startActivityAndCollapseLegacy(intent)
            }
        }
    }

    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        @Suppress("DEPRECATION")
        startActivityAndCollapse(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
