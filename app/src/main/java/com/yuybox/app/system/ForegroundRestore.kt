package com.yuybox.app.system

/** 跳板仍持有前台时，给已受理但未 ack 的 START 一次从主进程补发的机会。 */
internal class RestoreAckWait(private val dispatchMs: Long) {
    enum class Action { WAIT, OPEN_FOREGROUND, ACKNOWLEDGED, FAILED, TIMED_OUT }

    private var foregroundRequested = false

    fun poll(status: String?, nowMs: Long, resumed: Boolean): Action {
        if (RestoreHandoffPolicy.isFailedStatus(status)) return Action.FAILED
        if (status == RestoreHandoffPolicy.STATUS_STARTING || status == RestoreHandoffPolicy.STATUS_STARTED) {
            return Action.ACKNOWLEDGED
        }
        val elapsed = nowMs - dispatchMs
        if (elapsed >= RestoreHandoffPolicy.SERVICE_ACK_TIMEOUT_MS) return Action.TIMED_OUT
        if (resumed && !foregroundRequested && elapsed >= FOREGROUND_DELAY_MS) {
            foregroundRequested = true
            return Action.OPEN_FOREGROUND
        }
        return Action.WAIT
    }

    companion object {
        const val FOREGROUND_DELAY_MS = 500L
    }
}

/** 跳板和主页都是同一轮恢复的发送者。看门狗、服务销毁后的重派、用户重试有独立的生命周期。 */
internal enum class ForegroundRestoreSource { TRAMPOLINE, MAIN }

/** 只在服务主线程使用。先送达的前台请求拥有本轮 startId，后到的不能替换 pending 信号。 */
internal class ForegroundRestoreGate {
    private var acceptedGeneration: String? = null

    fun claim(generation: String, status: String?): Boolean {
        if (RestoreHandoffPolicy.shouldSkipUiAutoConnect(status)) return false
        if (generation.isBlank() || generation == acceptedGeneration) return false
        acceptedGeneration = generation
        return true
    }
}
