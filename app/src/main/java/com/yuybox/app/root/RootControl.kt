package com.yuybox.app.root

import com.yuybox.core.config.root.RootError

/** No privileged output in toString, logs or thrown exceptions. */
internal class RootResult(val exitCode: Int, val output: String = "", val stderr: String = "") {
    val ok: Boolean get() = exitCode == 0
    override fun toString() = "RootResult(exitCode=" + exitCode + ")"
}

internal fun interface RootShell {
    suspend fun run(script: String): RootResult
}

enum class RootPhase {
    STOPPED, PROBING, BLOCKING, STARTING, RUNNING, STOPPING, FAILED_UNOWNED, FAILED_BLOCKED,
}

data class RootStatus(
    val phase: RootPhase = RootPhase.STOPPED,
    val error: RootError? = null,
    val mode: String = "",
    val generation: Long = 0,
    val probePassed: Boolean = false,
    val engine: String = "",
    val startedAt: Long = 0,
) {
    val blocksVpn: Boolean get() = phase !in setOf(RootPhase.STOPPED, RootPhase.FAILED_UNOWNED)
    val message: String get() = error?.let { it.name + ": " + it.description } ?: when (phase) {
        RootPhase.STOPPED -> if (probePassed) "ROOT_PROBE_OK：所选 root 模式能力探测通过，尚未截流" else "root 截流已停止"
        RootPhase.PROBING -> "正在探测 root 权限与内核能力"
        RootPhase.BLOCKING -> "受管流量已进入阻断准备"
        RootPhase.STARTING -> "正在启动所选 root 内核与后端并核对接管状态"
        RootPhase.RUNNING -> (mode.removePrefix("ROOT_").ifBlank { "root" }) +
            if (mode == "ROOT_REDIRECT") " 运行中（IPv4 TCP / DNS；其余 UDP 和 IPv6 阻断）" else " 运行中（IPv4；IPv6 阻断）"
        RootPhase.STOPPING -> "正在确认 root 进程、规则与路由清理"
        RootPhase.FAILED_UNOWNED -> "root 未接管网络，不能宣称已阻断"
        RootPhase.FAILED_BLOCKED -> "root 接管异常；阻断保护或残留标记保留"
    }
}
