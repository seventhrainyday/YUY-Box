package com.yuybox.app.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yuybox.app.MainActivity
import com.yuybox.app.YuyBoxApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 小部件开关按钮的专用接收器。清单中配置为 exported=false，因此只有通过本应用创建的
 * PendingIntent（或同 UID）才能触发，第三方应用无法用广播启停 VPN。
 */
class WidgetToggleReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TOGGLE) return
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val app = context.applicationContext as YuyBoxApp
                val result = runCatching { BackgroundControl.toggle(app) }.getOrNull()
                if (result == ToggleResult.NEEDS_UI || result == ToggleResult.FAILED) {
                    runCatching {
                        context.startActivity(
                            Intent(context, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                .putExtra(MainActivity.EXTRA_OPEN_SCREEN, "profiles"),
                        )
                    }
                }
            } finally {
                YuyWidgetProvider.updateAll(context)
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_TOGGLE = "com.yuybox.app.action.WIDGET_TOGGLE"
    }
}
