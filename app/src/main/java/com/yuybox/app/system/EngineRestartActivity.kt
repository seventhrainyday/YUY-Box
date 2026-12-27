package com.yuybox.app.system

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.yuybox.app.MainActivity
import com.yuybox.app.logging.PersistentLog
import java.io.File

/**
 * 独立 :restart 进程里的重启跳板（无 UI，excludeFromRecents + noHistory，taskAffinity 独立）。
 * 等旧主进程真正退出后拉起 MainActivity（NEW_TASK|CLEAR_TOP|SINGLE_TOP 复用原主任务），
 * 随后 finishAndRemoveTask() 清掉跳板自己的任务，最近任务只保留一张 YUY-Box 卡片。
 */
class EngineRestartActivity : Activity() {
    private var launched = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val oldPid = intent?.getIntExtra(ProcessRestart.EXTRA_OLD_PID, -1) ?: -1
        waitOldProcessThenLaunch(oldPid, attempt = 0)
    }

    private fun waitOldProcessThenLaunch(oldPid: Int, attempt: Int) {
        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            val alive = oldPid > 0 && File("/proc/$oldPid").exists()
            if (alive && attempt < 40) {
                waitOldProcessThenLaunch(oldPid, attempt + 1)
                return@postDelayed
            }
            if (launched) return@postDelayed
            launched = true
            if (alive) {
                PersistentLog.append("ERROR", "[ENGINE] old process still alive after wait; launching new activity anyway pid=$oldPid")
            }
            val intent = Intent(this, MainActivity::class.java).apply {
                // 复用原主任务：NEW_TASK 定向 MainActivity 默认 taskAffinity，CLEAR_TOP|SINGLE_TOP 复用已有任务；
                // 不使用 CLEAR_TASK，避免清掉原任务并产生第二张最近任务卡片。
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { startActivity(intent) }
            finishAndRemoveTask()
        }, 100L)
    }
}
