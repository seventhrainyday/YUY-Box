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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        restoreRequested = intent?.getBooleanExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, false) == true &&
            ProcessRestart.peekAutoConnect(this)
        // 通知旧主进程：跳板 Activity 已被系统创建；旧进程只有看到该 marker 才会退出。
        runCatching {
            java.io.File(filesDir, ProcessRestart.TRAMPOLINE_READY_MARKER)
                .writeText(System.currentTimeMillis().toString())
        }.onFailure {
            PersistentLog.append("ERROR", "[ENGINE] unable to write trampoline ready marker: ${it.javaClass.simpleName}: ${it.message}")
        }
        waitOldProcessThenLaunch(attempt = 0)
    }

    private fun waitOldProcessThenLaunch(attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            // 文件锁由内核在旧进程死亡时确定性释放，不依赖 PID 轮询（无 PID 复用/时序竞态）。
            val oldExited = RestartExitLock.isReleased(this)
            if (!oldExited && attempt < 50) {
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
            if (restoreRequested) {
                // 旧主进程已死亡。跳板现在是可见 Activity：先由这里启动前台服务恢复连接，
                // 不依赖 MainActivity 能否被后台拉起；服务会按 active 配置启动目标内核并在成功后替换守卫。
                ProcessRestart.clearRestoreStatus(this)
                ProcessRestart.startRestoreServiceFromTrampoline(this)
                waitRestoreThenLaunch(attempt = 0)
            } else {
                launchMainActivity()
            }
        }, 100L)
    }

    private fun waitRestoreThenLaunch(attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            val status = ProcessRestart.readRestoreStatus(this)
            if (RestoreHandoffPolicy.shouldWaitMore(status, attempt, MAX_RESTORE_WAIT_ATTEMPTS)) {
                waitRestoreThenLaunch(attempt + 1)
                return@postDelayed
            }
            PersistentLog.append(
                "INFO",
                "[ENGINE] trampoline restore status=${status ?: "timeout"}; launching MainActivity (connection restore is independent of UI)",
            )
            launchMainActivity()
        }, RESTORE_WAIT_INTERVAL_MS)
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
        private const val RESTORE_WAIT_INTERVAL_MS = 100L
        private const val MAX_RESTORE_WAIT_ATTEMPTS = 80
    }
}
