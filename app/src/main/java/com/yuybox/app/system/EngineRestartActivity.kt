package com.yuybox.app.system

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.yuybox.app.MainActivity
import com.yuybox.app.logging.PersistentLog

/**
 * 独立 :restart 进程里的重启跳板（无 UI，excludeFromRecents + noHistory，与主 Activity 同默认
 * taskAffinity）。等旧主进程真正退出后拉起 MainActivity（NEW_TASK|CLEAR_TOP|SINGLE_TOP 复用原主任务），
 * 随后只 finish 自己（不 finishAndRemoveTask，避免把共享的主任务/最近任务卡片一起移除）。
 */
class EngineRestartActivity : Activity() {
    private var launched = false
    private var restoreRequested = false
    private var targetEngine: String? = null
    private var extraRestore = false
    private var extraTarget: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureProcessLog()
        extraRestore = intent?.getBooleanExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, false) == true
        extraTarget = intent?.getStringExtra(ProcessRestart.EXTRA_TARGET_ENGINE)
        // 恢复请求以磁盘 restore-request 文件为准（可观察到旧进程 abort 写入的 enabled=false）；
        // 绝不在 :restart 进程读 SharedPreferences（多进程缓存会停在上一轮切内核的旧值）。
        val request = resolveRequest()
        restoreRequested = request?.enabled == true
        targetEngine = request?.targetEngine
        PersistentLog.append(
            "INFO",
            "[ENGINE] restart trampoline created pid=${android.os.Process.myPid()} restore=$restoreRequested target=${targetEngine ?: "active"} extraRestore=$extraRestore",
        )
        // 通知旧主进程：跳板 Activity 已被系统创建；旧进程只有看到该 marker 才会退出。
        runCatching {
            java.io.File(filesDir, ProcessRestart.TRAMPOLINE_READY_MARKER)
                .writeText(System.currentTimeMillis().toString())
            PersistentLog.append("INFO", "[ENGINE] restart trampoline ready marker written")
        }.onFailure {
            PersistentLog.append("ERROR", "[ENGINE] unable to write trampoline ready marker: ${it.javaClass.simpleName}: ${it.message}")
        }
        waitOldProcessThenLaunch(attempt = 0)
    }

    private fun resolveRequest(): RestoreHandoffPolicy.RestoreRequest? =
        RestoreHandoffPolicy.resolveRestoreRequest(
            ProcessRestart.readRestoreRequestText(this),
            extraRestore,
            extraTarget,
        )

    private fun waitOldProcessThenLaunch(attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            // 文件锁由内核在旧进程死亡时确定性释放，不依赖 PID 轮询（无 PID 复用/时序竞态）。
            val oldExited = RestartExitLock.isReleased(this)
            if (!oldExited && attempt < MAX_OLD_PROCESS_WAIT_ATTEMPTS) {
                waitOldProcessThenLaunch(attempt + 1)
                return@postDelayed
            }
            if (launched) return@postDelayed
            launched = true
            if (!oldExited) {
                // 旧进程仍在：不得在旧进程里启动 MainActivity（会复用旧进程/旧内核）；跳板退出，保持 fail-closed。
                PersistentLog.append("ERROR", "[ENGINE] old process exit lock still held after wait; trampoline exits without launching MainActivity")
                finish()
                return@postDelayed
            }
            // 重新读一次磁盘：旧进程可能在等待期间 abort 并把 enabled 写回 false。
            val request = resolveRequest()
            val shouldRestore = request?.enabled == true
            PersistentLog.append(
                "INFO",
                "[ENGINE] trampoline old process exited; restore=$shouldRestore target=${request?.targetEngine ?: "active"}",
            )
            if (shouldRestore) {
                // 旧主进程已死亡。跳板现在是可见 Activity：先由这里启动前台服务恢复连接，
                // 不依赖 MainActivity 能否被后台拉起；服务会按 active 配置启动目标内核并在成功后替换守卫。
                ProcessRestart.writeRestoreStatus(this, RestoreHandoffPolicy.STATUS_REQUESTED)
                PersistentLog.append(
                    "INFO",
                    "[ENGINE] trampoline starting YuyVpnService ACTION_START target=${request?.targetEngine ?: "active"}",
                )
                ProcessRestart.startRestoreServiceFromTrampoline(this, request?.targetEngine)
                waitRestoreThenLaunch(attempt = 0)
            } else {
                PersistentLog.append(
                    "INFO",
                    if (request != null && !request.enabled) {
                        "[ENGINE] auto-restore disabled (restore-request enabled=false); launching MainActivity without restore"
                    } else {
                        "[ENGINE] no auto-restore requested; launching MainActivity"
                    },
                )
                launchMainActivity()
            }
        }, OLD_PROCESS_WAIT_INTERVAL_MS)
    }

    private fun waitRestoreThenLaunch(attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            val status = ProcessRestart.readRestoreStatus(this)
            if (RestoreHandoffPolicy.shouldWaitForServiceAck(status, attempt, MAX_RESTORE_WAIT_ATTEMPTS)) {
                waitRestoreThenLaunch(attempt + 1)
                return@postDelayed
            }
            val level = if (status == RestoreHandoffPolicy.STATUS_STARTED || status == RestoreHandoffPolicy.STATUS_STARTING) {
                "INFO"
            } else {
                "WARN"
            }
            PersistentLog.append(
                level,
                "[ENGINE] trampoline restore status=${status ?: "timeout"} attempt=$attempt; launching MainActivity (connection restore is independent of UI)",
            )
            launchMainActivity()
        }, RESTORE_WAIT_INTERVAL_MS)
    }

    /** YuyBoxApp 在 :restart 进程提前 return 且不初始化日志；这里补初始化，否则跳板日志全部丢失。 */
    private fun ensureProcessLog() {
        if (logReady) return
        logReady = true
        runCatching { PersistentLog.init(applicationContext) }.onFailure {
            android.util.Log.e(TAG, "unable to init restart trampoline log", it)
        }
    }

    private fun launchMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            // 跳板与主 Activity 同默认 taskAffinity；NEW_TASK 确保把原任务带到前台，
            // CLEAR_TOP|SINGLE_TOP 复用现有 MainActivity（singleTask）并把跳板清出任务栈。
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        runCatching { startActivity(intent) }.onFailure {
            PersistentLog.append(
                "ERROR",
                "[ENGINE] unable to launch MainActivity from restart trampoline: ${it.javaClass.simpleName}: ${it.message}",
            )
        }
        // 弹窗失败不影响已由前台服务恢复的连接；只 finish 自己，绝不移除整个任务。
        finish()
    }

    companion object {
        private const val TAG = "EngineRestart"
        private const val RESTORE_WAIT_INTERVAL_MS = 100L
        // 只等服务确认收到 ACTION_START（starting/started/failed），确认后立即拉起 UI；
        // 5 秒内服务仍无确认则由 UI 兜底自动连接（避免旧版 8 秒等待把恢复拖过守卫超时）。
        private const val MAX_RESTORE_WAIT_ATTEMPTS = 50
        private const val OLD_PROCESS_WAIT_INTERVAL_MS = 100L
        private const val MAX_OLD_PROCESS_WAIT_ATTEMPTS = 60
        @Volatile
        private var logReady = false
    }
}
