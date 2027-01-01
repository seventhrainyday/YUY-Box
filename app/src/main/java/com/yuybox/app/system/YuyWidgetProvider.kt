package com.yuybox.app.system

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.YuyNotifications
import com.yuybox.app.service.RuntimeModeUi
import com.yuybox.app.root.RootRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class YuyWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        appWidgetIds.forEach { id -> updateWidget(context, appWidgetManager, id) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        // 只处理系统的小部件更新广播；任何未知 action（包括旧版 toggle action）一律忽略，
        // 真正的开关请求由非导出的 WidgetToggleReceiver 处理。
        when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_UPDATE -> super.onReceive(context, intent)
            else -> return
        }
    }

    companion object {

        fun updateAll(context: Context) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context)
                val ids = manager.getAppWidgetIds(ComponentName(context, YuyWidgetProvider::class.java))
                ids.forEach { updateWidget(context, manager, it) }
            }
        }

        private fun updateWidget(context: Context, manager: AppWidgetManager, id: Int) {
            val views = RemoteViews(context.packageName, R.layout.widget_yuy)
            RootRuntime.restore(context)
            val root = RootRuntime.status.value
            val status = RuntimeModeUi.connectionStatus(ServiceState.status.value, root)
            val connected = status == ConnectionStatus.STARTED
            val profile = ServiceState.connectedProfileName.value
            val traffic = ServiceState.traffic.value
            val subtitle = when (status) {
                ConnectionStatus.STARTED -> {
                    if (root.blocksVpn) RuntimeModeUi.rootMode(root)?.let(RuntimeModeUi::label) ?: "root 已连接" else {
                    val name = profile.ifBlank { "已连接" }
                    val speed = "↑${YuyNotifications.formatSpeed(traffic.uplinkBps)} ↓${YuyNotifications.formatSpeed(traffic.downlinkBps)}"
                    "$name · $speed"
                    }
                }
                ConnectionStatus.STARTING -> "正在启动…"
                ConnectionStatus.STOPPING -> "正在停止…"
                ConnectionStatus.FAILED -> if (root.blocksVpn) "root 异常 · 请清理" else "启动失败"
                ConnectionStatus.STOPPED -> "未连接"
            }
            views.setTextViewText(R.id.widget_status, subtitle)
            views.setTextViewText(
                R.id.widget_button,
                if (root.blocksVpn && status == ConnectionStatus.FAILED) "清理" else when (status) {
                    ConnectionStatus.STARTED, ConnectionStatus.STARTING -> "断开"
                    else -> "连接"
                },
            )
            val toggleIntent = Intent(context, WidgetToggleReceiver::class.java).setAction(WidgetToggleReceiver.ACTION_TOGGLE)
            val togglePending = PendingIntent.getBroadcast(
                context,
                1,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_button, togglePending)
            val openPending = PendingIntent.getActivity(
                context,
                2,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPending)
            views.setImageViewResource(R.id.widget_icon, R.drawable.ic_tile)
            manager.updateAppWidget(id, views)
        }
    }
}
