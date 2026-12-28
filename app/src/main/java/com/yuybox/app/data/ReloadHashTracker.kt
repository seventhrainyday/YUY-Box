package com.yuybox.app.data

/**
 * reload 去重跟踪器（审计残留修复第 5 项）：
 * - 只有成功应用的配置 hash 才应阻止下一次相同配置的 reload；
 * - 失败时必须清空，保证同一配置可以重试。
 *
 * 23：ViewModel 只记录「服务确认的 applied hash」。发送 reload 时只写 [candidateHash]（候选），
 * 发送失败/超时（服务未确认）由 [clearCandidate] 清掉候选；只有服务把 applied hash 回写
 * （[onServiceApplied]）后候选才升级为 [lastAppliedHash]，从而阻止重复 reload。
 */
class ReloadHashTracker {
    var lastAppliedHash: String? = null
        private set

    var candidateHash: String? = null
        private set

    fun shouldSkip(hash: String): Boolean = hash.isNotBlank() && hash == lastAppliedHash

    fun markApplied(hash: String) {
        lastAppliedHash = hash
        if (candidateHash == hash) candidateHash = null
    }

    /** 已发出 reload、等待服务确认：仅记录候选，不能用于跳过下一次 reload。 */
    fun markCandidate(hash: String) {
        candidateHash = hash
    }

    /**
     * 服务确认的 applied hash：确认值与候选不一致（例如服务回滚了旧会话）时清掉候选。
     * 空值/空白视为未确认，不改动已应用的 hash。
     */
    fun onServiceApplied(appliedHash: String?) {
        val applied = appliedHash?.trim().orEmpty()
        if (applied.isEmpty()) return
        lastAppliedHash = applied
        // 服务确认的 applied（无论与候选一致还是已回滚旧会话）都结束候选等待。
        candidateHash = null
    }

    /** 发送失败/超时：清候选，保持已确认的 applied hash 不变。 */
    fun clearCandidate() {
        candidateHash = null
    }

    fun hasPendingCandidate(): Boolean = candidateHash != null

    fun clear() {
        lastAppliedHash = null
        candidateHash = null
    }
}
