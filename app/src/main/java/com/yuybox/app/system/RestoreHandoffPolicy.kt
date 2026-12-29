package com.yuybox.app.system

/**
 * 切内核自动恢复的纯逻辑策略（JVM 可测）：
 * - 跳板只有在本进程确认旧进程退出后、且重启前处于连接状态时，才直接启动 YuyVpnService ACTION_START；
 * - 目标内核必须与 active meta 一致，否则拒绝启动（fail-closed，不加载错误内核）；
 * - 跨进程恢复参数通过 files/restore-request 文件传递（每次从磁盘读取，不能用跨进程会缓存的
 *   SharedPreferences）；旧进程 abort 时把 enabled 写回 false，跳板必须据此取消自动恢复；
 * - 服务收到 ACTION_START 后立即把 UI 拉回前台；跳板只需短等 ack（总计 500ms，
 *   starting/started/failed 任一状态即停），超时未 ack 也由跳板拉起 UI 兜底。
 * - 跳板每次切核必须是新 Activity 实例；同一次重启的跳板之间用 generation 令牌区分，
 *   旧实例（系统复用/残留等待）读到新令牌后不得再发 ACTION_START 或拉起 UI。
 */
object RestoreHandoffPolicy {
    /** 旧进程已请求恢复、跳板尚未确认服务收到请求。 */
    const val STATUS_REQUESTED = "requested"
    const val STATUS_STARTING = "starting"
    const val STATUS_STARTED = "started"
    const val STATUS_FAILED = "failed"

    /** 跳板等待服务 ack 的总预算；超时只拉起 MainActivity，不把仍可能到达的 START 写成失败终局。 */
    const val SERVICE_ACK_TIMEOUT_MS = 5_000L

    /**
     * 1.0.16 第十四轮：跳板启动段 TTL 与旧进程等待 ready marker 的预算对齐。
     * 旧进程每 50ms 轮询一次、最多 80 次（含最后一次超时复查，共 81 次回调 ≈ 4050ms）；
     * 跳板 TTL 必须不短于该预算，否则冷启动稍慢的正常恢复会被跳板先写 failed 终局判超时。
     */
    const val TRAMPOLINE_READY_WAIT_INTERVAL_MS = 50L
    const val TRAMPOLINE_READY_WAIT_ATTEMPTS = 80
    const val TRAMPOLINE_READY_BUDGET_MS =
        (TRAMPOLINE_READY_WAIT_ATTEMPTS + 1) * TRAMPOLINE_READY_WAIT_INTERVAL_MS
    /** 跳板启动段（onCreate/onNewIntent → onResume）TTL，与 ready 等待预算一致，不收窄正常恢复窗口。 */
    const val TRAMPOLINE_START_TTL_MS = TRAMPOLINE_READY_BUDGET_MS

    /** 跨进程恢复请求（由旧进程主进程写入，:restart 跳板每次从文件重新读取）。 */
    data class RestoreRequest(
        val enabled: Boolean,
        val targetEngine: String?,
        /** 26：本轮切核 generation 令牌（旧版文件没有该行时为 null）。 */
        val generation: String? = null,
    )

    fun shouldStartRestoreService(wasConnected: Boolean, vpnMode: Boolean): Boolean = wasConnected && vpnMode

    fun targetMatches(requested: String?, active: String): Boolean =
        requested.isNullOrBlank() || requested == active

    fun isTerminalStatus(status: String?): Boolean =
        status == STATUS_STARTED || isFailedStatus(status)

    /** 1.0.16 第十四轮：started 是真正终局（已恢复成功），任何迟到写入都不得覆盖成 failed/starting。 */
    fun isStartedTerminal(status: String?): Boolean =
        status == STATUS_STARTED

    fun isFailedStatus(status: String?): Boolean = status?.startsWith(STATUS_FAILED) == true

    fun failedStatus(reason: String): String = STATUS_FAILED + ":" + reason.take(120)

    /**
     * 没有终态时继续等待；超时也拉起 UI（不能因为弹窗失败影响已恢复或仍在恢复的连接）。
     */
    fun shouldWaitMore(status: String?, attempt: Int, maxAttempts: Int): Boolean =
        !isTerminalStatus(status) && attempt < maxAttempts

    /**
     * 跳板拉起 UI 的实际等待条件：服务尚未确认收到 ACTION_START（无状态或只有 requested）时才继续等；
     * 一旦服务写出 starting/started/failed 就立刻拉起 UI；超时也拉起 UI（兜底）。
     */
    fun shouldWaitForServiceAck(status: String?, attempt: Int, maxAttempts: Int): Boolean =
        (status == null || status == STATUS_REQUESTED) && attempt < maxAttempts

    /**
     * 服务已经接管（starting/started）或自动恢复明确失败时，UI 都不能再自动 connect/startEngine：
     * - starting/started：服务已在恢复，UI 只同步真实状态；
     * - failed：保持守卫阻断与失败通知，不重复 startEngine；用户手动重试/停止仍可走正常流程。
     * 只有 requested（服务尚未 ack）或没有恢复记录时，才允许 UI 兜底自动连接。
     */
    fun shouldSkipUiAutoConnect(restoreStatus: String?): Boolean =
        isFailedStatus(restoreStatus) ||
            restoreStatus == STATUS_STARTING ||
            restoreStatus == STATUS_STARTED

    /**
     * 1.0.16 第十三轮：restore/restart token 增加随机部分与时效（TTL）。
     * 令牌格式 v2:<issuedAtMs>:<expiresAtMs>:<nonce>，nonce 为 8..64 位十六进制随机串。
     * 过期、伪造（随机部分不合法/寿命超过 TTL）或旧版格式的令牌一律不被接受。
     */
    const val RESTORE_TOKEN_TTL_MS = 60_000L
    private const val RESTORE_TOKEN_VERSION = "v2"
    private val RESTORE_TOKEN_NONCE = Regex("^[0-9a-f]{8,64}$")

    data class RestoreToken(
        val issuedAtMs: Long,
        val expiresAtMs: Long,
        val nonce: String,
    )

    /** 生成带随机部分与过期时间的新一轮 restore token（跳板/看门狗/服务共用）。 */
    fun newRestoreToken(
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = RESTORE_TOKEN_TTL_MS,
    ): String = newRestoreTokenWithNonce(nowMs, randomTokenNonce(), ttlMs)

    /** 测试/确定性场景可指定 nonce；nonce 不合法时退回随机生成，绝不产出弱令牌。 */
    fun newRestoreTokenWithNonce(
        nowMs: Long,
        nonce: String,
        ttlMs: Long = RESTORE_TOKEN_TTL_MS,
    ): String {
        val normalizedNonce = nonce.trim().lowercase()
        val safeNonce = if (RESTORE_TOKEN_NONCE.matches(normalizedNonce)) normalizedNonce else randomTokenNonce()
        val safeTtl = ttlMs.coerceIn(1L, RESTORE_TOKEN_TTL_MS)
        return "$RESTORE_TOKEN_VERSION:$nowMs:${nowMs + safeTtl}:$safeNonce"
    }

    fun randomTokenNonce(): String =
        java.util.UUID.randomUUID().toString().replace("-", "")

    /**
     * 1.0.16 第十四轮：日志/通知/导出里展示令牌时只允许指纹，绝不输出明文 restore token。
     * 令牌认证仍需要明文持久化到文件（restore-request / trampoline generation），但不进日志。
     */
    fun tokenFingerprintForLog(token: String?): String {
        val raw = token?.trim().orEmpty()
        if (raw.isEmpty()) return "none"
        return runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(raw.toByteArray(Charsets.UTF_8))
            "tok#" + digest.take(4).joinToString("") { "%02x".format(it) }
        }.getOrDefault("tok#redacted")
    }

    fun parseRestoreToken(token: String?): RestoreToken? {
        val raw = token?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split(':')
        if (parts.size != 4 || parts[0] != RESTORE_TOKEN_VERSION) return null
        val issuedAt = parts[1].toLongOrNull() ?: return null
        val expiresAt = parts[2].toLongOrNull() ?: return null
        val nonce = parts[3]
        if (issuedAt <= 0L || expiresAt <= issuedAt) return null
        if (!RESTORE_TOKEN_NONCE.matches(nonce)) return null
        return RestoreToken(issuedAtMs = issuedAt, expiresAtMs = expiresAt, nonce = nonce)
    }

    /** 令牌随机部分合法、寿命不超过 TTL，且 nowMs 落在 [issuedAt, expiresAt] 内才算有效。 */
    fun isRestoreTokenValid(token: String?, nowMs: Long): Boolean {
        val parsed = parseRestoreToken(token) ?: return false
        val lifetime = parsed.expiresAtMs - parsed.issuedAtMs
        if (lifetime <= 0L || lifetime > RESTORE_TOKEN_TTL_MS) return false
        return nowMs >= parsed.issuedAtMs && nowMs <= parsed.expiresAtMs
    }

    fun isRestoreTokenExpired(token: String?, nowMs: Long): Boolean {
        val parsed = parseRestoreToken(token) ?: return false
        return nowMs > parsed.expiresAtMs
    }

    /**
     * 本轮 token 是否仍是磁盘上的当前代次（字符串归属校验，不看时效）。
     * 用于「写终局/清标志」的归属判定：过期令牌仍是本轮，但新轮次令牌绝不能覆盖。
     */
    fun generationOwnedBy(recorded: String?, incoming: String?): Boolean {
        val recordedToken = recorded?.trim().orEmpty()
        val incomingToken = incoming?.trim().orEmpty()
        return recordedToken.isNotEmpty() && incomingToken.isNotEmpty() && recordedToken == incomingToken
    }

    /** 跳板令牌校验失败原因：null=有效；stale-generation=不匹配；expired-token=过期/格式无效但仍是本轮。 */
    fun trampolineGenerationFailureReason(
        recorded: String?,
        incoming: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): String? = when {
        !generationOwnedBy(recorded, incoming) -> "stale-generation"
        isRestoreTokenValid(incoming, nowMs) -> null
        else -> "expired-token"
    }

    /**
     * 1.0.16 第十二/十三轮：跳板 generation 校验必须真实匹配且令牌未过期。
     * 本轮 Intent 与磁盘记录都必须带非空、随机合法、未过期的令牌且完全相等。
     */
    fun trampolineGenerationMatches(
        recorded: String?,
        incoming: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        return trampolineGenerationFailureReason(recorded, incoming, nowMs) == null
    }

    /**
     * 1.0.16 第十二/十三轮：服务入口对跳板/看门狗携带的 restartToken 做真实校验。
     * 令牌必须非空、随机部分合法且未过期，并与磁盘 trampoline generation、
     * restore-request generation 都相等；任一侧缺失/为空时 fail-closed 拒绝。
     */
    fun restoreRestartTokenMatches(
        recordedTrampolineGeneration: String?,
        requestGeneration: String?,
        incoming: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val incomingToken = incoming?.trim().orEmpty()
        if (incomingToken.isEmpty()) return false
        val recorded = recordedTrampolineGeneration?.trim().orEmpty()
        val requested = requestGeneration?.trim().orEmpty()
        // 磁盘两侧令牌都必须存在且与携带的 restartToken 完全一致（fail-closed）。
        if (recorded.isEmpty() || requested.isEmpty()) return false
        if (incomingToken != recorded || incomingToken != requested) return false
        return isRestoreTokenValid(incomingToken, nowMs)
    }

    /**
     * 1.0.16 第十三轮：跳板/服务 TTL 超时兜底终局。
     * 已有终局（started/failed）时返回 null，绝不覆盖；否则返回 failed(reason)。
     */
    fun timeoutTerminalIfNotTerminal(status: String?, reason: String): String? =
        if (isTerminalStatus(status)) null else failedStatus(reason)

    /** restore-status 状态迁移判定；调用方在锁内读-判-写，token 必须属于当前轮次。 */
    fun canUpdateRestoreStatus(
        currentStatus: String?,
        nextStatus: String,
        writerGeneration: String?,
        currentGeneration: String?,
    ): Boolean {
        if (!generationOwnedBy(currentGeneration, writerGeneration)) return false
        return when {
            currentStatus == STATUS_STARTED -> false
            currentStatus == STATUS_STARTING && nextStatus == STATUS_REQUESTED -> false
            isFailedStatus(currentStatus) -> nextStatus == STATUS_STARTED
            else -> true
        }
    }

    /**
     * 1.0.16 第十四轮：写 failed 终局的判定（与 [canUpdateRestoreStatus] 同一规则）。
     * onlyIfNotAcked=true 时仅允许覆盖 null/requested（服务尚未 ack）；starting 已被服务接管，
     * 等待 ack 超时不得把它写成 failed。
     */
    fun canWriteFailedTerminal(
        currentStatus: String?,
        terminalStatus: String,
        writerGeneration: String?,
        currentGeneration: String?,
        onlyIfNotAcked: Boolean = false,
    ): Boolean {
        if (!isFailedStatus(terminalStatus) || !canUpdateRestoreStatus(
                currentStatus = currentStatus,
                nextStatus = terminalStatus,
                writerGeneration = writerGeneration,
                currentGeneration = currentGeneration,
            )
        ) return false
        if (onlyIfNotAcked && currentStatus != null && currentStatus != STATUS_REQUESTED) return false
        return true
    }

    enum class AbortCleanupStep {
        WRITE_TERMINAL,
        CLEAR_RESTORE_REQUEST,
        INVALIDATE_GENERATION,
    }

    /**
     * 1.0.16 第十三轮：abort 收尾顺序固定。
     * - 只有本轮仍拥有磁盘 generation 才允许动共享标志/终局（防覆盖新轮次）；
     * - 必须先写终局（尚无终局时），再清 restore-request enabled，最后失效 generation。
     */
    fun abortCleanupSteps(
        roundOwnsGeneration: Boolean,
        terminalAlreadyWritten: Boolean,
    ): List<AbortCleanupStep> {
        if (!roundOwnsGeneration) return emptyList()
        val steps = mutableListOf<AbortCleanupStep>()
        if (!terminalAlreadyWritten) steps += AbortCleanupStep.WRITE_TERMINAL
        steps += AbortCleanupStep.CLEAR_RESTORE_REQUEST
        steps += AbortCleanupStep.INVALIDATE_GENERATION
        return steps
    }

    /** abort 时本轮是否仍拥有磁盘当前 generation（尚未创建 token 的轮次仅在磁盘也为空时拥有）。 */
    fun abortOwnsGeneration(roundGeneration: String?, currentGeneration: String?): Boolean =
        if (roundGeneration.isNullOrBlank()) {
            currentGeneration.isNullOrBlank()
        } else {
            generationOwnedBy(currentGeneration, roundGeneration)
        }

    /**
     * 1.0.16 追加审计：跳板在写 ready marker / 发 ACTION_START / 拉 UI 前的最终门控。
     * 用户主动停止（user-stop marker）或 generation 已失效时必须放弃自动恢复，断开后不得复活连接。
     */
    fun shouldAbortTrampoline(userStopMarker: Boolean, generationCurrent: Boolean): Boolean =
        userStopMarker || !generationCurrent

    /** 服务侧排队 START/RELOAD、后台订阅 reload 的防复活门控：user-stop marker 存在即拒绝启动。 */
    fun shouldRejectForUserStop(userStopMarker: Boolean): Boolean = userStopMarker

    fun encodeRestoreRequest(enabled: Boolean, targetEngine: String?, generation: String? = null): String =
        (if (enabled) "1" else "0") + "\n" + targetEngine.orEmpty().trim() + "\n" + generation.orEmpty().trim() + "\n"

    fun decodeRestoreRequest(text: String?): RestoreRequest? {
        if (text.isNullOrBlank()) return null
        val lines = text.split('\n')
        val enabled = when (lines.firstOrNull()?.trim()) {
            "1", "true" -> true
            "0", "false" -> false
            else -> return null
        }
        val target = lines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
        val generation = lines.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
        return RestoreRequest(enabled = enabled, targetEngine = target, generation = generation)
    }

    /**
     * 恢复请求以磁盘文件为准（能观察到旧进程 abort 的 enabled=false 与最新 target）；
     * 文件缺失/损坏时才回退到跳板 Intent extras。
     */
    fun resolveRestoreRequest(
        requestFileText: String?,
        extraRestore: Boolean,
        extraTargetEngine: String?,
    ): RestoreRequest? {
        decodeRestoreRequest(requestFileText)?.let { return it }
        if (!extraRestore) return null
        return RestoreRequest(
            enabled = true,
            targetEngine = extraTargetEngine?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}
