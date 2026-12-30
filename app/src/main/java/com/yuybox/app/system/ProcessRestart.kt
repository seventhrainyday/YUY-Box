package com.yuybox.app.system

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat
import com.yuybox.app.MainActivity
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.service.GuardVpnService
import com.yuybox.app.service.GuardTakeoverRegistrar
import com.yuybox.app.service.StartDispatchOutcome
import com.yuybox.app.service.StartDispatchRetryDriver
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock

/**
 * 内核切换时的进程重启跳板：
 * 1) 需要 VPN 连接时先启动独立 :guard 进程的守卫 VPN（短暂黑洞 TUN，fail-closed，防直连泄漏）；
 * 2) 守卫就绪后启动独立 :restart 进程的跳板 Activity，结束旧进程；
 * 3) 跳板等旧进程真正退出后拉起新进程 MainActivity（复用原任务）并自动恢复连接；
 * 4) 新引擎建立 VPN 后替换守卫，守卫 onRevoke/stop 退出。
 */
object ProcessRestart {
    internal val guardTakeovers = GuardTakeoverRegistrar()
    private var restartGuardLease: GuardTakeoverRegistrar.Lease? = null
    const val EXTRA_AUTO_CONNECT = "com.yuybox.app.extra.AUTO_CONNECT_AFTER_RESTART"
    const val EXTRA_RESTORE_AFTER_SWITCH = "com.yuybox.app.extra.RESTORE_AFTER_SWITCH"
    const val EXTRA_TARGET_ENGINE = "com.yuybox.app.extra.TARGET_ENGINE"
    const val EXTRA_RESTART_GENERATION = "com.yuybox.app.extra.RESTART_GENERATION"
    /** 1.0.16 追加审计：显式用户发起的 ACTION_START（UI 连接/通知重试）才清除 user-stop marker。 */
    const val EXTRA_USER_INITIATED = "com.yuybox.app.extra.USER_INITIATED"
    const val PREFS = "process_restart"
    const val KEY_AUTO_CONNECT = "auto_connect_after_restart"
    const val KEY_TARGET_ENGINE = "target_engine"
    const val RESTORE_STATUS_FILE = "restore-status"
    const val RESTORE_REQUEST_FILE = "restore-request"
    const val TRAMPOLINE_GENERATION_FILE = "restart-trampoline-generation"
    const val SESSION_GENERATION_FILE = "session-generation"
    const val USER_STOP_MARKER_FILE = "guard-user-stop"
    /** 1.0.16 第十四轮：restore-status 读-判-写的跨进程锁文件。 */
    private const val RESTORE_STATUS_LOCK_FILE = "restore-status.lock"
    /** 同进程内先串行，避免 FileChannel 锁的 OverlappingFileLockException。 */
    private val restoreStatusLock = Any()
    private const val RESTORE_WAIT_INTERVAL_MS = 100L
    private const val RESTORE_WAIT_ATTEMPTS = 80
    private const val GUARD_WAIT_INTERVAL_MS = 100L
    private const val GUARD_WAIT_ATTEMPTS = 64
    const val TRAMPOLINE_READY_MARKER = "restart-trampoline-ready"
    private const val TRAMPOLINE_WAIT_INTERVAL_MS = RestoreHandoffPolicy.TRAMPOLINE_READY_WAIT_INTERVAL_MS
    // :restart 进程可能是冷启动；等待跳板写出 ready marker 的时间放宽到 4 秒，
    // 避免旧进程过早 abort 导致守卫已建立但新进程永不启动。
    private const val TRAMPOLINE_WAIT_ATTEMPTS = RestoreHandoffPolicy.TRAMPOLINE_READY_WAIT_ATTEMPTS
    /** 26：进程重启单飞（同一时刻只允许一轮切核重启在尝试）。 */
    private val restartInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var restartRoundGeneration: String? = null

    /** 1.0.16 第十一轮追加审计：恢复 START 提前返回时用于判断是否正在进程重启交接中。 */
    fun isRestartInFlight(): Boolean = restartInFlight.get()

    fun markAutoConnect(
        context: Context,
        enabled: Boolean,
        targetEngine: String? = null,
        generation: String? = null,
    ) {
        val normalizedTarget = targetEngine?.trim().orEmpty()
        check(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CONNECT, enabled)
            .putString(KEY_TARGET_ENGINE, normalizedTarget)
            .commit()) { "Cannot save restart preferences" }
        // :restart 跳板与本主进程的 SharedPreferences 缓存互相不可见，恢复参数必须走磁盘文件；
        // prefs 仅保留给新主进程的 MainActivity consumeAutoConnect 兜底使用。
        writeRestoreRequest(context, enabled, normalizedTarget, generation)
        if (enabled) {
            // 1.0.16 第十四轮：与 beginRestoreRound 同代次，再次进入同轮时只刷新未终局状态，
            // 不能把本轮已写出的 started/failed 终局重置回 requested。
            check(writeRestoreStatus(context, RestoreHandoffPolicy.STATUS_REQUESTED, generation) ==
                RestoreStatusWriteOutcome.WRITTEN) { "Cannot save restore request status" }
        } else {
            // 1.0.16 第十四轮：未请求恢复/abort 是明确终局 failed（不能写成 started 假成功）；
            // 走原子读-判-写，已有终局（含 started）不覆盖。
            writeFailedTerminalIfNotTerminal(
                context,
                RestoreHandoffPolicy.failedStatus("restore-disabled"),
                generation,
            )
        }
    }

    fun consumeAutoConnect(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val value = prefs.getBoolean(KEY_AUTO_CONNECT, false)
        if (value) {
            prefs.edit()
                .remove(KEY_AUTO_CONNECT)
                .remove(KEY_TARGET_ENGINE)
                .commit()
        }
        return value
    }

    fun peekAutoConnect(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_CONNECT, false)

    fun peekTargetEngine(context: Context): String? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TARGET_ENGINE, null)?.takeIf { it.isNotBlank() }

    private fun writeRestoreRequest(
        context: Context,
        enabled: Boolean,
        targetEngine: String?,
        generation: String? = null,
    ) {
        writeTextAtomically(
            context,
            RESTORE_REQUEST_FILE,
            RestoreHandoffPolicy.encodeRestoreRequest(enabled, targetEngine, generation),
        )
    }

    /** 每次直接读磁盘（不走 SharedPreferences 缓存），供 :restart 跳板读取最新恢复请求/取消标记。 */
    fun readRestoreRequestText(context: Context): String? =
        runCatching { java.io.File(context.filesDir, RESTORE_REQUEST_FILE).readText() }.getOrNull()

    fun readRestoreStatus(context: Context): String? =
        runCatching { java.io.File(context.filesDir, RESTORE_STATUS_FILE).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    fun clearRestoreStatus(context: Context) {
        runCatching { java.io.File(context.filesDir, RESTORE_STATUS_FILE).delete() }
    }

    /** 1.0.16 第十四轮：restore-status 写入结果（终局/旧轮次写入一律被拒绝，不覆盖真终局）。 */
    enum class RestoreStatusWriteOutcome {
        WRITTEN,
        SKIPPED_TERMINAL,
        SKIPPED_STALE_GENERATION,
        SKIPPED_NOT_PENDING_ACK,
        FAILED,
    }

    /** 同一把锁内完成 restore-status 的读-判-写；跨进程用文件锁，同进程用对象锁串行。 */
    private inline fun <T> withRestoreStatusLock(app: Context, block: () -> T): T {
        synchronized(restoreStatusLock) {
            var channel: FileChannel? = null
            var lock: FileLock? = null
            try {
                val dir = app.filesDir
                if (!dir.exists()) dir.mkdirs()
                channel = RandomAccessFile(File(dir, RESTORE_STATUS_LOCK_FILE), "rw").channel
                lock = channel.lock()
                return block()
            } finally {
                runCatching { lock?.release() }
                runCatching { channel?.close() }
            }
        }
    }

    /**
     * 1.0.16 第十四轮：新一轮开始（已生成新 token）。把 generation 与 status=requested 一起写入：
     * 上一轮的终局属于旧轮次，可以被新轮次明确重置；此后只有新 token 且未终局的更新才被接受。
     */
    fun beginRestoreRound(context: Context, generation: String) {
        val app = context.applicationContext ?: context
        withRestoreStatusLock(app) {
            writeTrampolineGenerationLocked(app, generation)
            // 新一轮开始：上一轮终局属于旧代次，明确重置为 requested。
            writeTextAtomically(app, RESTORE_STATUS_FILE, RestoreHandoffPolicy.STATUS_REQUESTED)
        }
    }

    /**
     * 受 token 与状态迁移约束的 restore-status 更新；同轮真实 started 可纠正此前 failed。
     */
    fun writeRestoreStatus(
        context: Context,
        status: String,
        generation: String?,
    ): RestoreStatusWriteOutcome {
        val app = context.applicationContext ?: context
        return runCatching {
            withRestoreStatusLock(app) {
                val currentStatus = readRestoreStatus(app)
                val currentGeneration = readTrampolineGeneration(app)
                val skip = when {
                    !RestoreHandoffPolicy.canUpdateRestoreStatus(
                        currentStatus = currentStatus,
                        nextStatus = status,
                        writerGeneration = generation,
                        currentGeneration = currentGeneration,
                    ) -> if (RestoreHandoffPolicy.isStartedTerminal(currentStatus)) {
                        RestoreStatusWriteOutcome.SKIPPED_TERMINAL
                    } else if (!RestoreHandoffPolicy.generationOwnedBy(currentGeneration, generation)) {
                        RestoreStatusWriteOutcome.SKIPPED_STALE_GENERATION
                    } else {
                        RestoreStatusWriteOutcome.SKIPPED_NOT_PENDING_ACK
                    }
                    else -> null
                }
                if (skip != null) skip
                else {
                    writeTextAtomically(app, RESTORE_STATUS_FILE, status)
                    RestoreStatusWriteOutcome.WRITTEN
                }
            }
        }.getOrDefault(RestoreStatusWriteOutcome.FAILED)
    }

    /**
     * 1.0.16 第十四轮：写 failed 终局的原子操作（读-判-写同一锁，不共用 .tmp）。
     * 已有终局不覆盖；旧轮次/不同/过期 token 不覆盖；onlyIfNotAcked 时 starting 也不覆盖。
     */
    fun writeFailedTerminalIfNotTerminal(
        context: Context,
        terminalStatus: String,
        generation: String?,
        onlyIfNotAcked: Boolean = false,
    ): RestoreStatusWriteOutcome {
        val app = context.applicationContext ?: context
        return runCatching {
            withRestoreStatusLock(app) {
                val currentStatus = readRestoreStatus(app)
                val currentGeneration = readTrampolineGeneration(app)
                when {
                    !RestoreHandoffPolicy.canWriteFailedTerminal(
                        currentStatus = currentStatus,
                        terminalStatus = terminalStatus,
                        writerGeneration = generation,
                        currentGeneration = currentGeneration,
                        onlyIfNotAcked = onlyIfNotAcked,
                    ) -> when {
                        RestoreHandoffPolicy.isTerminalStatus(currentStatus) ->
                            RestoreStatusWriteOutcome.SKIPPED_TERMINAL
                        !RestoreHandoffPolicy.generationOwnedBy(currentGeneration, generation) ->
                            RestoreStatusWriteOutcome.SKIPPED_STALE_GENERATION
                        onlyIfNotAcked && currentStatus != null &&
                            currentStatus != RestoreHandoffPolicy.STATUS_REQUESTED ->
                            RestoreStatusWriteOutcome.SKIPPED_NOT_PENDING_ACK
                        else -> RestoreStatusWriteOutcome.SKIPPED_STALE_GENERATION
                    }
                    else -> {
                        writeTextAtomically(app, RESTORE_STATUS_FILE, terminalStatus)
                        RestoreStatusWriteOutcome.WRITTEN
                    }
                }
            }
        }.getOrDefault(RestoreStatusWriteOutcome.FAILED)
    }

    /** 每次切核写一个新的跳板令牌；跳板实例据此判断自己是否已被更新的重启取代。 */
    fun writeTrampolineGeneration(context: Context, generation: String) {
        // 1.0.16 第十四轮：generation 与 restore-status 的读-判-写共用同一把锁，
        // 避免 generation 切换与状态判定交错（判定看到的不是当前轮次）。
        val app = context.applicationContext ?: context
        runCatching { withRestoreStatusLock(app) { writeTrampolineGenerationLocked(app, generation) } }
    }

    private fun writeTrampolineGenerationLocked(app: Context, generation: String) {
        writeTextAtomically(app, TRAMPOLINE_GENERATION_FILE, generation)
    }

    fun readTrampolineGeneration(context: Context): String? =
        runCatching { java.io.File(context.filesDir, TRAMPOLINE_GENERATION_FILE).readText() }.getOrNull()

    fun isTrampolineGenerationCurrent(context: Context, generation: String?): Boolean =
        RestoreHandoffPolicy.trampolineGenerationMatches(readTrampolineGeneration(context), generation)

    /** 1.0.16 追加审计：跨进程持久化 session generation，新进程从上次值继续递增（不恒为 0）。 */
    fun readSessionGeneration(context: Context): Long =
        runCatching {
            java.io.File((context.applicationContext ?: context).filesDir, SESSION_GENERATION_FILE)
                .readText().trim().toLongOrNull()
        }.getOrNull() ?: 0L

    fun writeSessionGeneration(context: Context, generation: Long): Boolean {
        if (generation <= 0L) return false
        val app = context.applicationContext ?: context
        // A disk error must not interrupt onStartCommand(STOP)/onRevoke before actual cleanup.
        return persistStopState({ writeTextAtomically(app, SESSION_GENERATION_FILE, generation.toString()) })
    }

    private fun persistStopState(vararg operations: () -> Unit): Boolean =
        RestoreStateFiles.persistAll(*operations, onFailure = { failure ->
            PersistentLog.append("ERROR", "[ENGINE] stop state persistence failed: ${failure.javaClass.simpleName}; cleanup continues")
        })

    /** Unique sibling temporary + fsync + atomic replacement; callers must handle persistence failure. */
    private fun writeTextAtomically(context: Context, name: String, text: String) {
        val app = context.applicationContext ?: context
        RestoreStateFiles.write(File(app.filesDir, name), text)
    }

    /** 26：用户主动停止标记（守卫看门狗据此不再自动恢复，只保持阻断等待用户操作）。 */
    fun writeUserStopMarker(context: Context) {
        val app = context.applicationContext ?: context
        writeTextAtomically(app, USER_STOP_MARKER_FILE, System.currentTimeMillis().toString())
    }

    fun clearUserStopMarker(context: Context) {
        val app = context.applicationContext ?: context
        runCatching { java.io.File(app.filesDir, USER_STOP_MARKER_FILE).delete() }
    }

    fun hasUserStopMarker(context: Context): Boolean {
        val app = context.applicationContext ?: context
        return runCatching { java.io.File(app.filesDir, USER_STOP_MARKER_FILE).isFile }.getOrDefault(false)
    }

    /**
     * 1.0.16 追加审计：用户主动停止时一次性完成防复活记录：
     * - 写 user-stop marker（看门狗/跳板/排队 START/后台 reload 都据此拒绝自动恢复）；
     * - restore-request 写回 enabled=false（旧恢复请求立即失效）；
     * - trampoline generation 失效（已发出的跳板/看门狗恢复请求全部作废）；
     * - 清 auto-connect 标记，避免下一进程重启后自动复活连接。
     */
    fun recordUserStop(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val currentGeneration = readTrampolineGeneration(app)
        val aborted = GuardRestorePolicy.abortedGeneration(currentGeneration)
        return persistStopState(
            { writeUserStopMarker(app) },
            // Preserve terminal ownership, then independently invalidate every restore fence.
            {
                check(writeRestoreStatus(app, RestoreHandoffPolicy.failedStatus("user-stop"), currentGeneration) !=
                    RestoreStatusWriteOutcome.FAILED) { "Cannot persist user-stop status" }
            },
            { withRestoreStatusLock(app) { writeTrampolineGenerationLocked(app, aborted) } },
            { writeRestoreRequest(app, enabled = false, targetEngine = peekTargetEngine(app), generation = aborted) },
            {
                check(app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_CONNECT, false)
                    .remove(KEY_TARGET_ENGINE)
                    .commit()) { "Cannot persist disabled auto-connect preference" }
            },
        )
    }

    /**
     * 重启 App 进程以切换内核。调用前 active 配置（新内核）已落盘。
     * @param wasConnected 重启前是否需要自动恢复连接
     * @param vpnMode 当前/目标是否为 VPN 服务模式（true 时用守卫 VPN 防直连泄漏）
     */
    fun restartForEngineSwitch(
        context: Context,
        wasConnected: Boolean,
        vpnMode: Boolean = true,
        targetEngine: String? = null,
        onFailure: ((String) -> Unit)? = null,
        /** 1.0.16 第二轮追加审计：只有显式用户发起（UI 连接/通知重试）才允许清 user-stop。 */
        userInitiated: Boolean = false,
    ) {
        val app = context.applicationContext
        // 1.0.16 第二轮追加审计：入口先按 user-stop 门控判定（顺序：先判定/清 user-stop，再处理重启）。
        when (GuardRestorePolicy.decideStartRequest(hasUserStopMarker(app), userInitiated)) {
            GuardRestorePolicy.StartRequestGateDecision.REJECT_USER_STOP -> {
                // 1.0.16 追加审计：用户已停止代理时不得再启动切内核重启（断开后不复活连接）。
                PersistentLog.append(
                    "WARN",
                    "[ENGINE] process restart rejected: user-stop marker present (disconnected; no restart)",
                )
                runCatching { onFailure?.invoke("用户已停止代理，已取消切内核重启") }
                return
            }
            GuardRestorePolicy.StartRequestGateDecision.CLEAR_USER_STOP_AND_PROCEED -> {
                clearUserStopMarker(app)
                PersistentLog.append(
                    "INFO",
                    "[ENGINE] user-initiated engine switch: user-stop marker cleared before processing restart",
                )
            }
            GuardRestorePolicy.StartRequestGateDecision.PROCEED -> Unit
        }
        // 26：单飞：并发切核请求只保留第一轮（其余明确失败回调，不产生多轮杀进程/守卫竞态）。
        val roundGeneration = RestoreHandoffPolicy.newRestoreToken()
        val accepted = synchronized(this) {
            if (!restartInFlight.compareAndSet(false, true)) false
            else {
                restartRoundGeneration = roundGeneration
                true
            }
        }
        if (!accepted) {
            PersistentLog.append("WARN", "[ENGINE] process restart rejected: another engine-switch restart is already in flight")
            runCatching { onFailure?.invoke("切内核重启已在进行中，已忽略重复请求") }
            return
        }
        // 1.0.16 第十四轮：新一轮重启入口就生成唯一 token，并在同一把锁内把 generation + status=requested
        // 一起写入。上一轮终局属于旧代次，可被新轮次明确重置；此后所有更新都必须带同一轮 token 且未终局。
        if (runCatching { beginRestoreRound(app, roundGeneration) }.isFailure) {
            abortRestart(app, "无法保存切内核恢复状态，已取消重启", false, onFailure, roundGeneration)
            return
        }
        PersistentLog.append(
            "INFO",
            "[ENGINE] process restart requested for engine switch (wasConnected=$wasConnected, vpnMode=$vpnMode); old process will exit",
        )
        PersistentLog.flush()
        if (!vpnMode && !EngineSwitchGuardPolicy.prepareProxyRestart(
                guardPresent = { GuardVpnService.isBlocking(app) || GuardVpnService.isGuardProcessAlive(app) },
                stopGuard = {
                    // 代理模式没有新 TUN 替换守卫；存活但尚未建立的守卫也必须停止并确认。
                    PersistentLog.append("WARN", "[ENGINE] proxy-only engine switch: releasing leftover guard VPN before process restart")
                    GuardVpnService.stopForProxyModeSwitch(app)
                },
            )
        ) {
            abortRestart(app, "代理模式切内核前未确认守卫 VPN 已停止，已取消重启；请重试或手动停止代理",
                guardActive = true, onFailure = onFailure, roundGeneration = roundGeneration)
            return
        }
        if (!wasConnected || !vpnMode) {
            prepareAndLaunch(app, wasConnected, targetEngine, false, onFailure, roundGeneration)
            return
        }
        // 所有切核入口（含 UI）先登记 token，再派发；已有阻断也必须确认本轮所有权。
        restartGuardLease = guardTakeovers.begin(roundGeneration)
        val handler = Handler(Looper.getMainLooper())
        StartDispatchRetryDriver(schedule = { delayMs, retry ->
            handler.postDelayed({ retry() }, delayMs)
        }).submit(
            dispatch = {
                if (!restartInFlight.get() || restartRoundGeneration != roundGeneration || hasUserStopMarker(app) ||
                    !RestoreHandoffPolicy.generationOwnedBy(readTrampolineGeneration(app), roundGeneration)
                ) StartDispatchOutcome.STALE
                else {
                    StartDispatchRetryDriver.serviceStart {
                        ContextCompat.startForegroundService(
                            app,
                            Intent(app, GuardVpnService::class.java).setAction(GuardVpnService.ACTION_START)
                                .putExtra(GuardVpnService.EXTRA_OWNER_TOKEN, roundGeneration),
                        )
                    }
                }
            },
            onExhausted = {
                abortRestart(app, "防泄漏守卫 VPN 启动请求未送达，自动重试已用尽",
                    guardActive = GuardVpnService.isBlocking(app), onFailure = onFailure, roundGeneration = roundGeneration)
            },
        )
        if (!restartInFlight.get()) return
        waitGuardReady(
            app,
            attempt = 0,
            targetEngine = targetEngine,
            onFailure = onFailure,
            roundGeneration = roundGeneration,
        )
    }

    private fun waitGuardReady(
        app: Context,
        attempt: Int,
        targetEngine: String?,
        onFailure: ((String) -> Unit)?,
        roundGeneration: String,
    ) {
        val handler = Handler(Looper.getMainLooper())
        val scheduled = handler.postDelayed({
            if (!restartInFlight.get() || restartRoundGeneration != roundGeneration) return@postDelayed
            if (hasUserStopMarker(app)) {
                abortRestart(
                    app,
                    "用户已停止代理，已取消切内核并保持（不复活连接）",
                    guardActive = false,
                    onFailure = onFailure,
                    roundGeneration = roundGeneration,
                )
                return@postDelayed
            }
            if (!RestoreHandoffPolicy.generationOwnedBy(readTrampolineGeneration(app), roundGeneration)) {
                abortRestart(app, "切内核请求已失效，已取消本轮守卫等待",
                    guardActive = GuardVpnService.isBlocking(app), onFailure = onFailure, roundGeneration = roundGeneration)
                return@postDelayed
            }
            // 必须做存活校验（marker + :guard 进程文件锁），不能只看 marker 文件：守卫进程死亡后
            // 残留 marker 会把「没有 VPN」误判为「守卫已阻断」，随后杀旧进程就会造成直连。
            if (GuardVpnService.isOwnedBlockingConfirmed(app, roundGeneration)) {
                PersistentLog.append("INFO", "[ENGINE] guard VPN ready; proceeding with process restart")
                prepareAndLaunch(app, true, targetEngine, true, onFailure, roundGeneration)
            } else if (attempt < GUARD_WAIT_ATTEMPTS) {
                waitGuardReady(app, attempt + 1, targetEngine, onFailure, roundGeneration)
            } else {
                // 超时最后一刻再确认一次：守卫可能恰好在超时瞬间接管，此时必须继续重启而不是取消。
                if (GuardVpnService.isOwnedBlockingConfirmed(app, roundGeneration)) {
                    PersistentLog.append("INFO", "[ENGINE] guard VPN became ready at timeout; proceeding with process restart")
                    prepareAndLaunch(app, true, targetEngine, true, onFailure, roundGeneration)
                } else {
                    abortRestart(
                        app,
                        "守卫 VPN 未在等待时间内就绪，已取消切内核并保留旧连接",
                        guardActive = false,
                        onFailure = onFailure,
                        roundGeneration = roundGeneration,
                    )
                }
            }
        }, GUARD_WAIT_INTERVAL_MS)
        if (!scheduled) abortRestart(app, "守卫确认等待无法排队，已取消切内核",
            guardActive = GuardVpnService.isBlocking(app), onFailure = onFailure, roundGeneration = roundGeneration)
    }

    @Synchronized
    private fun abortRestart(
        app: Context,
        reason: String,
        guardActive: Boolean,
        onFailure: ((String) -> Unit)?,
        roundGeneration: String? = null,
    ) {
        // Late callbacks belong only to their own in-process attempt, even after persisted generation changes.
        if (roundGeneration != restartRoundGeneration) return
        restartInFlight.set(false)
        restartRoundGeneration = null
        restartGuardLease?.finish()
        restartGuardLease = null
        if (roundGeneration != null && !GuardVpnService.markOwnerRevoked(app, roundGeneration)) {
            PersistentLog.append("ERROR", "[ENGINE] abort could not persist guard ownership revocation; manual cleanup required")
        }
        // 即使调用方认为守卫未就绪，也要再按存活校验确认一次：绝不停止已经接管 TUN 的守卫。
        val guardBlocking = guardActive || GuardVpnService.isBlocking(app)
        PersistentLog.append("ERROR", "[ENGINE] engine switch aborted: $reason")
        // 1.0.16 第十三轮：abort 收尾顺序——先带本轮 generation 校验写终局，再清 restore-request enabled /
        // 失效 generation / 清 auto-connect。旧轮次的 abort 不得覆盖新轮次的终局或清掉新轮次的恢复请求。
        val currentGeneration = readTrampolineGeneration(app)
        val ownsRound = RestoreHandoffPolicy.abortOwnsGeneration(roundGeneration, currentGeneration)
        val status = readRestoreStatus(app)
        val steps = RestoreHandoffPolicy.abortCleanupSteps(
            roundOwnsGeneration = ownsRound,
            terminalAlreadyWritten = RestoreHandoffPolicy.isTerminalStatus(status),
        )
        if (!ownsRound) {
            PersistentLog.append(
                "WARN",
                "[ENGINE] abort cleanup skipped: round generation=" +
                    "${RestoreHandoffPolicy.tokenFingerprintForLog(roundGeneration)} is no longer current " +
                    "(${RestoreHandoffPolicy.tokenFingerprintForLog(currentGeneration)}); " +
                    "newer round owns restore terminal/request",
            )
        }
        if (RestoreHandoffPolicy.AbortCleanupStep.WRITE_TERMINAL in steps) {
            // 1.0.16 第十二/十三轮：abort 必须留下明确 failed 终局，且只在尚无终局时写，绝不覆盖真终局。
            // 1.0.16 第十四轮：经 token 约束的原子写，旧轮次/终局一律不覆盖。
            writeRestoreStatus(
                app,
                RestoreHandoffPolicy.failedStatus(if (hasUserStopMarker(app)) "user-stop" else "restart-aborted"),
                roundGeneration,
            )
        }
        if (RestoreHandoffPolicy.AbortCleanupStep.CLEAR_RESTORE_REQUEST in steps ||
            RestoreHandoffPolicy.AbortCleanupStep.INVALIDATE_GENERATION in steps
        ) {
            // 26：abort 替换 generation，使已发出的旧跳板/旧守卫自动恢复请求立即失效。
            val aborted = GuardRestorePolicy.abortedGeneration(currentGeneration)
            if (RestoreHandoffPolicy.AbortCleanupStep.CLEAR_RESTORE_REQUEST in steps) {
                runCatching {
                    writeRestoreRequest(app, enabled = false, targetEngine = peekTargetEngine(app), generation = aborted)
                }
            }
            if (RestoreHandoffPolicy.AbortCleanupStep.INVALIDATE_GENERATION in steps) {
                runCatching { writeTrampolineGeneration(app, aborted) }
            }
            runCatching {
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_AUTO_CONNECT, false)
                    .remove(KEY_TARGET_ENGINE)
                    .commit()
            }
        }
        if (hasUserStopMarker(app)) {
            // 1.0.16 追加审计：用户已停止代理时取消切内核必须释放守卫，不能留下黑洞。
            PersistentLog.append("WARN", "[ENGINE] engine switch aborted after user stop; stopping guard VPN")
            runCatching { GuardVpnService.stop(app) }
        } else if (EngineSwitchGuardPolicy.shouldStopGuardOnAbort(guardBlocking)) {
            // 让 :guard 进程自己串行判断：只有尚未建立 TUN 才停止，已接管则忽略停止请求；
            // 避免「本进程检查时未就绪、stopService 到达时刚好接管」的竞态把 VPN 关掉。
            GuardVpnService.cancelStartIfNotBlocking(app, ownerToken = roundGeneration)
        } else {
            PersistentLog.append("WARN", "[ENGINE] guard VPN still owns tunnel; keeping it active on abort (fail-closed)")
        }
        // abort 必须回调 UI 清 busy 并展示错误；守卫仍阻断时在文案里明确提示。
        val uiExit = EngineSwitchGuardPolicy.blockedUiExit(aborted = true)
        if (uiExit == EngineSwitchGuardPolicy.BlockedUiExit.CLEAR_BUSY_AND_SHOW_ERROR) {
            val message = if (guardBlocking) {
                "$reason（守卫 VPN 仍在阻断网络，请重试连接或手动停止代理）"
            } else {
                reason
            }
            runCatching { onFailure?.invoke(message) }
        }
    }

    private fun prepareAndLaunch(
        app: Context,
        restore: Boolean,
        targetEngine: String?,
        guardActive: Boolean,
        onFailure: ((String) -> Unit)?,
        roundGeneration: String,
    ) {
        try {
            markAutoConnect(app, restore, targetEngine, roundGeneration)
            launchTrampolineAndKill(app, guardActive, onFailure, roundGeneration)
        } catch (failure: Exception) {
            PersistentLog.append("ERROR", "[ENGINE] restart state persistence failed: ${failure.javaClass.simpleName}")
            abortRestart(app, "无法保存切内核恢复请求，已取消重启", guardActive, onFailure, roundGeneration)
            RestartExitLock.release()
        }
    }

    private fun launchTrampolineAndKill(
        app: Context,
        guardActive: Boolean,
        onFailure: ((String) -> Unit)?,
        roundGeneration: String,
    ) {
        // 用文件锁做旧进程退出握手，跳板只有在锁释放（旧进程真正死亡）后才启动新进程。
        if (!RestartExitLock.hold(app)) {
            abortRestart(
                app,
                "无法建立进程退出握手锁；已取消切内核并保留旧连接",
                guardActive,
                onFailure,
                roundGeneration,
            )
            return
        }
        val oldPid = Process.myPid()
        // 跳板必须写出 ready marker 才能确认 Activity 真正启动；未确认前绝不杀旧进程。
        // 26：删旧 marker 失败直接 abort（残留旧 marker 会让旧进程误以为跳板已就绪而提前自杀）。
        val staleReadyMarker = java.io.File(app.filesDir, TRAMPOLINE_READY_MARKER)
        if (staleReadyMarker.exists() && !staleReadyMarker.delete()) {
            abortRestart(
                app,
                "无法删除旧的跳板 ready marker；已取消切内核并保留旧连接",
                guardActive,
                onFailure,
                roundGeneration,
            )
            RestartExitLock.release()
            return
        }
        // 每轮切核唯一令牌（已在 restartForEngineSwitch 入口生成并写入 generation/status）；
        // 1.0.16 第十三轮：令牌带随机部分与 TTL，过期令牌不被跳板/看门狗/服务接受。
        val generation = roundGeneration
        val restoreAfterSwitch = peekAutoConnect(app)
        val targetEngine = peekTargetEngine(app)
        // 26：把本轮 generation 写进 restore-request，守卫看门狗重试前校验 generation/target。
        writeRestoreRequest(app, restoreAfterSwitch, targetEngine, generation)
        PersistentLog.append(
            "INFO",
            "[ENGINE] launching restart trampoline restore=$restoreAfterSwitch target=${targetEngine ?: "active"} " +
                "generation=${RestoreHandoffPolicy.tokenFingerprintForLog(generation)}",
        )
        val launchRestart = runCatching {
            app.startActivity(
                Intent(app, EngineRestartActivity::class.java)
                    // 与主 Activity 默认 taskAffinity 相同：NEW_TASK 把原主任务（或新建同 affinity 任务）
                    // 带到前台，并在其中创建一个全新的跳板实例。
                    // 绝不能加 CLEAR_TOP|SINGLE_TOP：会复用旧跳板实例只回调 onNewIntent，
                    // 旧实例的 launched/等待状态不再重跑，ACTION_START 不发、restore 卡在 requested。
                    // 注意：不要加 FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS，它会把已有任务从最近任务里隐藏。
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_RESTORE_AFTER_SWITCH, restoreAfterSwitch)
                    .putExtra(EXTRA_TARGET_ENGINE, targetEngine.orEmpty())
                    .putExtra(EXTRA_RESTART_GENERATION, generation)
            )
        }
        if (launchRestart.isFailure) {
            PersistentLog.append(
                "ERROR",
                "[ENGINE] unable to launch restart trampoline: ${launchRestart.exceptionOrNull()?.message}",
            )
            abortRestart(
                app,
                "无法拉起重启跳板 Activity：" + (launchRestart.exceptionOrNull()?.message ?: "unknown") +
                    if (guardActive) "；守卫 VPN 正在阻断网络，请重试或手动停止" else "；已保留旧连接",
                guardActive,
                onFailure,
                generation,
            )
            // abort 必须先把 restore-request 写成 enabled=false，再释放退出握手锁：
            // 否则跳板可能在锁释放后立刻读到旧的 enabled=true，在仍存活的旧进程里启动恢复。
            RestartExitLock.release()
            return
        }
        waitTrampolineReadyThenKill(
            app,
            attempt = 0,
            oldPid = oldPid,
            guardActive = guardActive,
            onFailure = onFailure,
            roundGeneration = generation,
        )
    }

    private fun waitTrampolineReadyThenKill(
        app: Context,
        attempt: Int,
        oldPid: Int,
        guardActive: Boolean,
        onFailure: ((String) -> Unit)?,
        roundGeneration: String,
    ) {
        val handler = Handler(Looper.getMainLooper())
        val scheduled = handler.postDelayed({
            if (!restartInFlight.get() || restartRoundGeneration != roundGeneration) return@postDelayed
            if (hasUserStopMarker(app)) {
                abortRestart(
                    app,
                    "用户已停止代理，已取消切内核且不杀旧进程",
                    guardActive = guardActive,
                    onFailure = onFailure,
                    roundGeneration = roundGeneration,
                )
                RestartExitLock.release()
                return@postDelayed
            }
            if (!RestoreHandoffPolicy.generationOwnedBy(readTrampolineGeneration(app), roundGeneration)) {
                abortRestart(app, "切内核请求已失效，已取消跳板等待", guardActive, onFailure, roundGeneration)
                RestartExitLock.release()
                return@postDelayed
            }
            val ready = java.io.File(app.filesDir, TRAMPOLINE_READY_MARKER).isFile
            if (ready && EngineSwitchGuardPolicy.shouldKillOldProcess(ready)) {
                PersistentLog.append("INFO", "[ENGINE] restart trampoline ready; killing old process for engine switch")
                PersistentLog.flush()
                val killScheduled = handler.postDelayed({
                    if (restartInFlight.get() && restartRoundGeneration == roundGeneration) {
                        if (hasUserStopMarker(app) ||
                            !RestoreHandoffPolicy.generationOwnedBy(readTrampolineGeneration(app), roundGeneration)
                        ) {
                            abortRestart(app, "用户已停止代理，已取消切内核且不杀旧进程", guardActive, onFailure, roundGeneration)
                            RestartExitLock.release()
                        } else {
                            Process.killProcess(oldPid)
                            kotlin.system.exitProcess(0)
                        }
                    }
                }, 300L)
                if (!killScheduled) {
                    abortRestart(app, "进程退出任务无法排队，已取消切内核", guardActive, onFailure, roundGeneration)
                    RestartExitLock.release()
                }
                return@postDelayed
            }
            if (attempt < TRAMPOLINE_WAIT_ATTEMPTS) {
                waitTrampolineReadyThenKill(app, attempt + 1, oldPid, guardActive, onFailure, roundGeneration)
            } else {
                abortRestart(
                    app,
                    "重启跳板未确认拉起（未写出 ready marker），已取消切内核且不杀旧进程" +
                        if (guardActive) "；守卫 VPN 正在阻断网络，请重试或手动停止" else "；已保留旧连接",
                    guardActive,
                    onFailure,
                    roundGeneration,
                )
                // 先写取消标记（markAutoConnect(false)）再释放锁，避免跳板抢跑启动恢复。
                RestartExitLock.release()
            }
        }, TRAMPOLINE_WAIT_INTERVAL_MS)
        if (!scheduled) {
            abortRestart(app, "跳板确认等待无法排队，已取消切内核", guardActive, onFailure, roundGeneration)
            RestartExitLock.release()
        }
    }

    /**
     * 跳板（EngineRestartActivity，:restart 进程）确认旧进程退出后调用：
     * 只在本进程为前台 Activity 的时间窗内启动 YuyVpnService ACTION_START，不依赖 MainActivity 创建。
     * 恢复参数由跳板从 Intent extras / restore-request 文件解析后显式传入，绝不在此重新读
     * SharedPreferences（:restart 进程缓存可能停留在上一次切内核的旧值）。
     */
    fun startRestoreServiceFromTrampoline(
        context: Context,
        targetEngine: String?,
        generation: String? = null,
    ): Boolean {
        val app = context.applicationContext ?: context
        val handler = Handler(Looper.getMainLooper())
        return StartDispatchRetryDriver(schedule = { delayMs, retry ->
            handler.postDelayed({ retry() }, delayMs)
        }).submit(
            dispatch = {
                if (hasUserStopMarker(app) ||
                    !RestoreHandoffPolicy.trampolineGenerationMatches(readTrampolineGeneration(app), generation)
                ) {
                    dispatchRestoreServiceFromTrampoline(app, targetEngine, generation)
                    StartDispatchOutcome.STALE
                }
                else if (dispatchRestoreServiceFromTrampoline(app, targetEngine, generation)) StartDispatchOutcome.DISPATCHED
                else StartDispatchOutcome.FAILED
            },
            onExhausted = {
                PersistentLog.append("ERROR", "[ENGINE] restore ACTION_START retries exhausted; request remains pending for watchdog/manual retry")
            },
        ) == StartDispatchOutcome.DISPATCHED
    }

    private fun dispatchRestoreServiceFromTrampoline(
        context: Context,
        targetEngine: String?,
        generation: String?,
    ): Boolean {
        val app = context.applicationContext ?: context
        if (hasUserStopMarker(app)) {
            // 1.0.16 追加审计：用户停止后跳板不得再发 ACTION_START 复活连接。
            PersistentLog.append(
                "WARN",
                "[ENGINE] auto-restore blocked by user-stop marker; abort restore (no resurrection)",
            )
            writeRestoreStatus(app, RestoreHandoffPolicy.failedStatus("user-stop"), generation)
            return false
        }
        // 26：跳板恢复启动前做最后一次 generation 校验，旧请求/被更新重启取代/令牌过期时必须放弃。
        val generationFailure = RestoreHandoffPolicy.trampolineGenerationFailureReason(
            readTrampolineGeneration(app),
            generation,
        )
        if (generationFailure != null) {
            PersistentLog.append(
                "WARN",
                "[ENGINE] auto-restore generation check failed: " +
                    "incoming=${RestoreHandoffPolicy.tokenFingerprintForLog(generation)} " +
                    "current=${RestoreHandoffPolicy.tokenFingerprintForLog(readTrampolineGeneration(app))}; abort restore",
            )
            // 1.0.16 第十三轮：过期/无效令牌写明确 failed 终局，不覆盖已有终局。
            // 1.0.16 第十四轮：原子读-判-写，旧轮次/终局一律不覆盖。
            if (RestoreHandoffPolicy.generationOwnedBy(readTrampolineGeneration(app), generation)) {
                writeFailedTerminalIfNotTerminal(
                    app,
                    RestoreHandoffPolicy.failedStatus(generationFailure),
                    generation,
                )
            }
            return false
        }
        val intent = Intent(app, com.yuybox.app.service.YuyVpnService::class.java)
            .setAction(com.yuybox.app.service.YuyVpnService.ACTION_START)
            .putExtra(EXTRA_RESTORE_AFTER_SWITCH, true)
            .putExtra(EXTRA_TARGET_ENGINE, targetEngine.orEmpty())
            // 1.0.16 第十一轮追加审计：把本轮跳板 requestToken 一并传给服务，destroy 重派时保留。
            .putExtra(EXTRA_RESTART_GENERATION, generation.orEmpty())
        val started = runCatching {
            StartDispatchRetryDriver.serviceStart {
                androidx.core.content.ContextCompat.startForegroundService(app, intent)
            }
        }
        if (started.getOrNull() != StartDispatchOutcome.DISPATCHED) {
            PersistentLog.append(
                "ERROR",
                "[ENGINE] auto-restore startForegroundService failed: ${started.exceptionOrNull()?.javaClass?.simpleName}: ${started.exceptionOrNull()?.message}",
            )
            // 派发失败不代表本轮恢复终局：保留 requested，允许主页/守卫按同 token 重试。
            return false
        } else {
            PersistentLog.append(
                "INFO",
                "[ENGINE] auto-restore service ACTION_START requested from trampoline target=${targetEngine?.takeIf { it.isNotBlank() } ?: "active"}",
            )
            return true
        }
    }

    /**
     * 把 MainActivity 拉回前台（复用原任务）。跳板与服务共用：服务一收到 ACTION_START 就调用，
     * 跳板在服务 ack/500ms 超时后调用；失败只记日志，不影响已由服务恢复的连接或守卫阻断。
     */
    fun launchMainActivity(context: Context): Boolean {
        val app = context.applicationContext ?: context
        val intent = Intent(app, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
        }
        return runCatching { app.startActivity(intent) }.fold(
            onSuccess = {
                PersistentLog.append("INFO", "[ENGINE] MainActivity launch requested (NEW_TASK|CLEAR_TOP|SINGLE_TOP)")
                true
            },
            onFailure = {
                PersistentLog.append(
                    "ERROR",
                    "[ENGINE] unable to launch MainActivity: ${it.javaClass.simpleName}: ${it.message}",
                )
                false
            },
        )
    }
}
