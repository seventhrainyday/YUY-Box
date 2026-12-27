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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            // 跳板可能被 CLEAR_TOP 提前清掉；只 finish 自己，绝不移除整个任务。
            finish()
        }, 100L)
    }
}
