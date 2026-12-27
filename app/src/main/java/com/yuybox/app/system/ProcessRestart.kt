package com.yuybox.app.system

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.GuardVpnService
import java.io.File

/**
 * 内核切换时的进程重启跳板：
 * 1) 需要 VPN 连接时先启动独立 :guard 进程的守卫 VPN（短暂黑洞 TUN，fail-closed，防直连泄漏）；
 * 2) 守卫就绪后启动独立 :restart 进程的跳板 Activity，结束旧进程；
 * 3) 跳板等旧进程真正退出后拉起新进程 MainActivity（复用原任务）并自动恢复连接；
 * 4) 新引擎建立 VPN 后替换守卫，守卫 onRevoke/stop 退出。
 */
object ProcessRestart {
    const val EXTRA_AUTO_CONNECT = "com.yuybox.app.extra.AUTO_CONNECT_AFTER_RESTART"
    const val PREFS = "process_restart"
    const val KEY_AUTO_CONNECT = "auto_connect_after_restart"
    const val EXTRA_OLD_PID = "old_pid"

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
     * @param wasConnected 重启前是否需要自动恢复连接
     * @param vpnMode 当前/目标是否为 VPN 服务模式（true 时用守卫 VPN 防直连泄漏）
     */
    fun restartForEngineSwitch(context: Context, wasConnected: Boolean, vpnMode: Boolean = true) {
        val app = context.applicationContext
        PersistentLog.append(
            "INFO",
            "[ENGINE] process restart requested for engine switch (wasConnected=$wasConnected, vpnMode=$vpnMode); old process will exit",
        )
        PersistentLog.flush()
        if (wasConnected && vpnMode) {
            val marker = File(app.filesDir, GuardVpnService.READY_MARKER)
            runCatching { marker.delete() }
            val started = runCatching {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, GuardVpnService::class.java).setAction(GuardVpnService.ACTION_START),
                )
            }
            if (started.isFailure) {
                abortRestart(app, "无法启动防泄漏守卫 VPN：${started.exceptionOrNull()?.message}")
                return
            }
            waitGuardReady(app, attempt = 0)
        } else {
            markAutoConnect(app, wasConnected)
            launchTrampolineAndKill(app)
        }
    }

    private fun waitGuardReady(app: Context, attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            if (File(app.filesDir, GuardVpnService.READY_MARKER).exists()) {
                PersistentLog.append("INFO", "[ENGINE] guard VPN ready; proceeding with process restart")
                markAutoConnect(app, true)
                launchTrampolineAndKill(app)
            } else if (attempt < 24) {
                waitGuardReady(app, attempt + 1)
            } else {
                abortRestart(app, "守卫 VPN 未在 2.5 秒内就绪，取消切内核以保留旧连接")
            }
        }, 100L)
    }

    private fun abortRestart(app: Context, reason: String) {
        PersistentLog.append("ERROR", "[ENGINE] engine switch aborted: $reason")
        markAutoConnect(app, false)
        GuardVpnService.stop(app)
    }

    private fun launchTrampolineAndKill(app: Context) {
        val oldPid = Process.myPid()
        val launchRestart = runCatching {
            app.startActivity(
                Intent(app, EngineRestartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                    .putExtra(EXTRA_OLD_PID, oldPid),
            )
        }
        if (launchRestart.isFailure) {
            PersistentLog.append(
                "ERROR",
                "[ENGINE] unable to launch restart trampoline: ${launchRestart.exceptionOrNull()?.message}",
            )
        }
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            PersistentLog.append("INFO", "[ENGINE] killing old process for engine switch")
            PersistentLog.flush()
            Process.killProcess(oldPid)
            kotlin.system.exitProcess(0)
        }, 300L)
    }
}
