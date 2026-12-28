package com.yuybox.app.sub

import com.yuybox.app.service.ConnectionStatus

/**
 * 1.0.16 F 线 31：后台任务（订阅 / 规则集 / geodata）更新成功且数据实际变化后的 reload 决策（纯逻辑，便于单测）。
 *
 * - 数据没变（304 未变化 / 校验和一致 / 无新内容）：什么都不做，不触发 reload；
 * - 数据有变化但当前未连接：数据已经落盘（仓库 / 缓存），不启动服务、不重载；
 * - 数据有变化且当前已连接（STARTED / STARTING）：触发一次热重载，让新数据进入运行中的配置。
 */
object BackgroundUpdateReloadPolicy {
    enum class Decision { NOTHING_CHANGED, WRITE_ONLY_NOT_CONNECTED, RELOAD }

    fun decide(dataChanged: Boolean, connected: Boolean): Decision = when {
        !dataChanged -> Decision.NOTHING_CHANGED
        !connected -> Decision.WRITE_ONLY_NOT_CONNECTED
        else -> Decision.RELOAD
    }

    /** 与 MainViewModel.reloadIfConnected 口径一致：STARTED / STARTING 视为“已连接可热重载”。 */
    fun isConnected(status: ConnectionStatus?): Boolean =
        status == ConnectionStatus.STARTED || status == ConnectionStatus.STARTING

    /** 1.0.16 追加审计：user-stop marker 存在时后台 reload 必须跳过，断开后不得复活连接。 */
    fun shouldSkipForUserStop(userStopMarker: Boolean): Boolean = userStopMarker

    fun logMessage(source: String, decision: Decision): String = when (decision) {
        Decision.NOTHING_CHANGED -> "[BG] $source: no data change, reload skipped"
        Decision.WRITE_ONLY_NOT_CONNECTED ->
            "[BG] $source: data changed, not connected (written to disk only, no reload)"
        Decision.RELOAD -> "[BG] $source: data changed and connected, reload requested"
    }
}
