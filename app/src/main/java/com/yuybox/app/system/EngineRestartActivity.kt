package com.yuybox.app.system

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.yuybox.app.MainActivity

/**
 * 独立 :restart 进程里的重启跳板（无 UI）。主进程保存新 active 配置并调用
 * [ProcessRestart.restartForEngineSwitch] 后自杀；本 Activity 存活下来，等旧进程退出后
 * 拉起新 main 进程的 MainActivity（新进程只会加载目标内核原生库）。
 */
class EngineRestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Handler(Looper.getMainLooper()).postDelayed({
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
            runCatching { startActivity(intent) }
            finish()
        }, 900L)
    }
}
