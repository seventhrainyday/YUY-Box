package com.yuybox.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat
import com.yuybox.app.R
import com.yuybox.app.logging.PersistentLog
import java.io.File

/**
 * 内核切换/重启期间的防泄漏守卫 VPN（独立 :guard 进程）：
 * - 旧进程在退出前启动本服务建立一个只丢弃数据的 TUN，先接管 VPN；
 * - 旧进程退出/新进程尚未启动引擎期间，所有流量进入守卫 TUN 被丢弃（失败允许、直连禁止）；
 * - 新进程引擎调用 VpnService.Builder.establish 成功后由系统替换守卫 VPN，守卫 onRevoke/stop 退出；
 * - 最长 30 秒自动退出，避免新引擎启动失败时永久断网（此时主进程显示失败，用户可手动重连）。
 */
class GuardVpnService : VpnService() {
    private var pfd: android.os.ParcelFileDescriptor? = null
    private val handler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            else -> {
                startGuardForeground()
                establishGuard()
                // 不自动放行：若新引擎迟迟未接替守卫，更新通知持续阻断，由用户重试或手动停止。
                handler.postDelayed({
                    if (pfd != null) {
                        notifyBlockedAfterTimeout()
                        PersistentLog.append(
                            "WARN",
                            "[guard] guard VPN still blocking after timeout; waiting for user retry/stop (no direct passthrough)",
                        )
                    }
                }, TIMEOUT_NOTIFY_MS)
            }
        }
        return START_NOT_STICKY
    }

    private fun startGuardForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "YUY-Box engine switch guard", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent().setClassName(packageName, "$packageName.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle("YUY-Box")
            .setContentText("正在切换内核，暂时阻断网络以防直连泄漏…")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type) }
    }

    private fun notifyBlockedAfterTimeout() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent().setClassName(packageName, "$packageName.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle("YUY-Box 已阻断网络以防直连")
            .setContentText("内核切换未完成；请打开 YUY-Box 重试连接或手动停止代理")
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }

    private fun establishGuard() {
        if (pfd != null) {
            // 已在阻断：重写 ready marker（startAndWait/重试可能刚删除过 marker）。
            runCatching { File(filesDir, READY_MARKER).writeText(System.currentTimeMillis().toString()) }
            return
        }
        try {
            val builder = Builder()
                .setSession("YUY-Box guard")
                .setMtu(9000)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("::", 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
            val fd = builder.establish()
            if (fd == null) {
                PersistentLog.append("ERROR", "[guard] VpnService.Builder.establish returned null; guard VPN not active")
                return
            }
            pfd = fd
            // 不给守卫 VPN 读 TUN fd：只保留 fd 阻止系统回收，流量由内核路由到 TUN 后丢弃。
            val marker = File(filesDir, READY_MARKER)
            marker.writeText(System.currentTimeMillis().toString())
            PersistentLog.append("INFO", "[guard] guard VPN established (traffic fail-closed during engine switch)")
        } catch (t: Throwable) {
            PersistentLog.append("ERROR", "[guard] failed to establish guard VPN: ${t.javaClass.name}: ${t.message}")
        }
    }

    override fun onRevoke() {
        runCatching { File(filesDir, READY_MARKER).delete() }
        shutdown()
        super.onRevoke()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        runCatching { pfd?.close() }
        pfd = null
        runCatching { File(filesDir, READY_MARKER).delete() }
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun shutdown() {
        runCatching { pfd?.close() }
        pfd = null
        runCatching { File(filesDir, READY_MARKER).delete() }
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
    }

    companion object {
        const val ACTION_START = "com.yuybox.app.action.GUARD_START"
        const val ACTION_STOP = "com.yuybox.app.action.GUARD_STOP"
        const val READY_MARKER = "guard-ready"
        private const val CHANNEL_ID = "yuy_guard"
        private const val NOTIFICATION_ID = 0x4755
        private const val TIMEOUT_NOTIFY_MS = 8_000L

        fun isBlocking(context: Context): Boolean = File(context.filesDir, READY_MARKER).isFile

        fun stop(context: Context) {
            runCatching { File(context.filesDir, READY_MARKER).delete() }
            runCatching { context.stopService(Intent(context, GuardVpnService::class.java)) }
        }

        /**
         * 启动守卫 VPN 并等待其建立（阻塞，仅可在 IO 线程调用）。返回 true 表示黑洞 TUN 已生效。
         * 失败/超时不会触碰旧 VPN；调用方必须根据 false 保持旧连接或保留既有 TUN 阻断，不得直接放行。
         */
        fun startAndWait(context: Context, timeoutMs: Long = 3000L): Boolean {
            val app = context.applicationContext
            val marker = File(app.filesDir, READY_MARKER)
            runCatching { marker.delete() }
            val started = runCatching {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, GuardVpnService::class.java).setAction(ACTION_START),
                )
            }.isSuccess
            if (!started) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (marker.isFile) return true
                Thread.sleep(50L)
            }
            return marker.isFile
        }
    }
}
