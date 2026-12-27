package com.yuybox.app.system

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.yuybox.app.MainActivity
import com.yuybox.app.logging.PersistentLog

/**
 * 独立 :restart 进程里的重启跳板（无 UI，excludeFromRecents + noHistory，taskAffinity 独立）。
 * 等旧主进程真正退出后拉起 MainActivity（NEW_TASK|CLEAR_TOP|SINGLE_TOP 复用原主任务），
 * 随后 finishAndRemoveTask() 清掉跳板自己的任务，最近任务只保留一张 YUY-Box 卡片。
 */
class EngineRestartActivity : Activity() {
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                PersistentLog.append("ERROR", "[ENGINE] old process exit lock still held after wait; launching new activity anyway")
            }
            val intent = Intent(this, MainActivity::class.java).apply {
                // 跳板与主 Activity 同 taskAffinity；CLEAR_TOP|SINGLE_TOP 复用原任务并自动回到前台。
                // 不使用 CLEAR_TASK，也不在这里 finishAndRemoveTask（会移除整个主任务）。
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { startActivity(intent) }
            finish()
        }, 100L)
    }
}
