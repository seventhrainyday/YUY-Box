package com.yuybox.app.sub

import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ServiceState

/**
 * 1.0.16 F 线 31：后台数据更新（订阅 / 规则集 / geodata）成功后，按 [BackgroundUpdateReloadPolicy] 决定是否热重载。
 *
 * - 数据没有变化：不重载；
 * - 有变化但当前未连接：只落盘（数据已写入仓库/缓存），不启动服务；
 * - 有变化且已连接：重新构建配置 → 拿不到配置时保持旧连接不动 → 否则 persistActive + ACTION_RELOAD。
 *
 * 与 MainViewModel.reloadIfConnected 同样的语义（失败不改变当前连接），但不依赖 UI/ViewModel。
 */
object BackgroundUpdateReload {
    /**
     * 返回决策后的实际结果：数据没变/未连接返回 false（没有发出 reload）；已发出 reload 返回 true。
     * 构建失败时保持旧连接（返回 false）并写 WARN 日志。
     */
    suspend fun afterDataUpdate(app: YuyBoxApp, source: String, dataChanged: Boolean): Boolean {
        val connected = BackgroundUpdateReloadPolicy.isConnected(ServiceState.status.value)
        val decision = BackgroundUpdateReloadPolicy.decide(dataChanged, connected)
        PersistentLog.append("INFO", BackgroundUpdateReloadPolicy.logMessage(source, decision))
        if (decision != BackgroundUpdateReloadPolicy.Decision.RELOAD) return false
        return when (val outcome = ConnectionManager.build(app)) {
            is ConnectionManager.BuildOutcome.Failure -> {
                // 不改变当前连接：配置无法生成时旧会话继续用旧配置。
                PersistentLog.append(
                    "WARN",
                    "[BG] $source: config rebuild failed (${outcome.errors.firstOrNull()?.code ?: "UNKNOWN"}), current connection kept",
                )
                false
            }
            is ConnectionManager.BuildOutcome.Success -> {
                ConnectionManager.startService(app, outcome, reload = true)
                true
            }
        }
    }
}
