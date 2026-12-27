package com.yuybox.app.engine.singbox

/** sing-box CommandClient 断开回调处理策略：只有当前 epoch、正在运行且确实连接中的 client 才需要重连/告警。 */
object CommandClientPolicy {
    fun isCurrent(epoch: Int, currentEpoch: Int): Boolean = epoch == currentEpoch

    fun shouldHandleDisconnect(epoch: Int, currentEpoch: Int, stopping: Boolean, connected: Boolean): Boolean =
        epoch == currentEpoch && !stopping && connected
}
