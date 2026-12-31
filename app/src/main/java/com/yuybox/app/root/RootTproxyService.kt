package com.yuybox.app.root

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.yuybox.app.MainActivity
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.PersistentLog
import com.yuybox.core.config.root.RootError
import kotlinx.coroutines.*

/** Explicit control service. It never creates a TUN or falls back to VpnService. */
class RootTproxyService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var effects: AndroidRootEffects
    private lateinit var controller: RootSessionController
    private var health: Job? = null
    private val packageReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) {
            if (!RootRuntime.hasResidual(this@RootTproxyService)) return
            val token = controller.accept()
            health?.cancel()
            scope.launch { controller.fault(token, RootError.ROOT_PACKAGE_CHANGED) }
        }
    }
    override fun onCreate() {
        super.onCreate()
        RootRuntime.restore(this)
        effects = AndroidRootEffects(application as YuyBoxApp)
        controller = RootSessionController(effects) { state ->
            RootRuntime.status.value = state
            PersistentLog.append(if (state.error == null) "INFO" else "ERROR", "[ROOT] " + state.phase.name + " " + (state.error?.name ?: if (state.probePassed) "ROOT_PROBE_OK" else "ROOT_STATE") + " mode=" + state.mode)
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(state.message))
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Root TPROXY", NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, notification(RootRuntime.status.value.message))
        val packages = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED); addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        androidx.core.content.ContextCompat.registerReceiver(this, packageReceiver, packages, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) RootRuntime.commands.stop()
        if (intent?.action == START && !intent.getBooleanExtra(USER_INITIATED, true) && !RootRuntime.commands.automaticStartAllowed()) {
            PersistentLog.append("INFO", "[ROOT] ROOT_CANCELLED: delayed configuration edit rejected after explicit stop")
            return START_NOT_STICKY
        }
        health?.cancel()
        val token = controller.accept()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && intent?.action == START) {
            RootRuntime.status.value = RootStatus(if (effects.residual()) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED, RootError.ROOT_NOTIFICATION_DENIED)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        scope.launch {
            when (intent?.action) {
                START -> controller.start(token)
                STOP -> controller.stop(token)
                PROBE -> controller.probeOnly(token)
                else -> controller.fault(token, RootError.ROOT_PROCESS_DIED)
            }
            if (RootRuntime.status.value.phase == RootPhase.RUNNING && RootRuntime.status.value.generation == token) {
                health = scope.launch {
                    while (isActive) {
                        delay(3000)
                        val error = runCatching { effects.health() }.getOrDefault(RootError.ROOT_NETWORK_CHANGED)
                        if (error != null) { controller.fault(token, error); break }
                    }
                }
            } else if (!RootRuntime.status.value.blocksVpn) stopSelf(startId)
        }
        return START_NOT_STICKY
    }
    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(this, 1, Intent(this, RootTproxyService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("YUY-Box root TPROXY").setContentText(message).setContentIntent(open)
            .addAction(0, "停止并清理", stop).setOngoing(true).build()
    }
    override fun onDestroy() {
        // Firewall stays persistent if Android kills this service; never remove protection in onDestroy.
        runCatching { unregisterReceiver(packageReceiver) }
        scope.cancel()
        if (RootRuntime.status.value.phase == RootPhase.RUNNING) {
            java.io.File(RootRuntime.directory(this), "heartbeat").delete()
            RootRuntime.status.value = RootStatus(RootPhase.FAILED_BLOCKED, RootError.ROOT_PROCESS_DIED)
        }
        super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
    companion object {
        const val START = "com.yuybox.app.root.START"
        const val STOP = "com.yuybox.app.root.STOP"
        const val PROBE = "com.yuybox.app.root.PROBE"
        const val USER_INITIATED = "root_user_initiated"
        private const val CHANNEL = "root_tproxy"
        private const val NOTIFICATION = 20200
    }
}
