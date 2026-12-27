package com.yuybox.app.engine

import com.yuybox.core.model.KernelEngine

/** 切内核时的进程隔离策略（纯逻辑，便于单测）：同一进程只加载一个内核原生库。 */
object EngineProcessPolicy {
    const val RESTART_DELAY_MS = 700L

    /** 运行中从 [current] 切到 [target] 是否需要重启进程（不同内核且进程已加载原生库）。 */
    fun requiresRestart(current: KernelEngine?, target: KernelEngine, loadedEngine: KernelEngine?): Boolean {
        if (current == null) return false
        if (current == target) return false
        val loaded = loadedEngine ?: current
        return loaded != target
    }
}
