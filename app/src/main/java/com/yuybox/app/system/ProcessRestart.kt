package com.yuybox.app.system

import android.content.Context
import android.content.Intent
import android.os.Process
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.YuyVpnService

/**
 * 内核切换时的进程重启跳板：
 * 1) 保存当前 active 配置与（若原本在运行）停止旧内核服务并持久化「重启后自动连接」标记；
 * 2) 通过 AlarmManager 触发 MainActivity 重新拉起进程；
 * 3) 结束当前进程，保证新进程只加载目标内核的原生库（避免多 Go runtime 同进程冲突）。
 */
object ProcessRestart {
    const val EXTRA_AUTO_CONNECT = "com.yuybox.app.extra.AUTO_CONNECT_AFTER_RESTART"
    const val PREFS = "process_restart"
    const val KEY_AUTO_CONNECT = "auto_connect_after_restart"

    /** 设置重启后自动连接标记（只供本应用内部使用，MainActivity 不信任外部 Intent）。 */
    fun markAutoConnect(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CONNECT, enabled)
            .commit()
    }

    fun consumeAutoConnect(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val value = prefs.getBoolean(KEY_AUTO_CONNECT, false)
        if (value) prefs.edit().remove(KEY_AUTO_CONNECT).commit()
        return value
    }

    /**
     * 重启 App 进程以切换内核。调用前 active 配置（新内核）已落盘。
     * 不直接调用 [Process.killProcess] 而不留触发：先用 AlarmManager 1 秒后拉起 MainActivity，
     * 再停止旧服务并结束进程。
     */
    fun restartForEngineSwitch(context: Context, wasConnected: Boolean) {
        val app = context.applicationContext
        PersistentLog.append(
            "INFO",
            "[ENGINE] process restart requested for engine switch (wasConnected=$wasConnected); old process will exit",
        )
        PersistentLog.flush()
        markAutoConnect(app, wasConnected)
        // 启动独立 :restart 进程的跳板 Activity；它会等旧主进程退出后再拉起 MainActivity。
        val launchRestart = runCatching {
            app.startActivity(
                Intent(app, EngineRestartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS),
            )
        }
        if (launchRestart.isFailure) {
            PersistentLog.append(
                "ERROR",
                "[ENGINE] unable to launch restart trampoline: ${launchRestart.exceptionOrNull()?.message}",
            )
        }
        if (wasConnected) {
            // 停止旧内核服务（避免旧进程被杀后服务被系统以 null Intent 重启并加载旧内核）。
            runCatching { ConnectionManager.stopService(app) }
        }
        // 给日志/跳板 Activity 启动一点时间，然后结束旧进程。
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.postDelayed({
            PersistentLog.append("INFO", "[ENGINE] killing old process for engine switch")
            PersistentLog.flush()
            Process.killProcess(Process.myPid())
            kotlin.system.exitProcess(0)
        }, 350)
    }
}
