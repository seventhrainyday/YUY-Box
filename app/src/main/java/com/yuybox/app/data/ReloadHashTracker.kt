package com.yuybox.app.data

/**
 * reload 去重跟踪器（审计残留修复第 5 项）：
 * - 只有成功应用的配置 hash 才应阻止下一次相同配置的 reload；
 * - 失败时必须清空，保证同一配置可以重试。
 */
class ReloadHashTracker {
    var lastAppliedHash: String? = null
        private set

    fun shouldSkip(hash: String): Boolean = hash.isNotBlank() && hash == lastAppliedHash

    fun markApplied(hash: String) {
        lastAppliedHash = hash
    }

    fun clear() {
        lastAppliedHash = null
    }
}
