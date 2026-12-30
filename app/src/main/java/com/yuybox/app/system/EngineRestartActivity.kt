package com.yuybox.app.system

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.yuybox.app.logging.PersistentLog
import com.yuybox.core.config.LogRedactor

/**
 * 独立 :restart 进程里的重启跳板（无 UI，与主 Activity 同默认 taskAffinity）。
 *
 * 1.0.12 起每次切核都由 ProcessRestart 以 NEW_TASK（不带 CLEAR_TOP|SINGLE_TOP）启动新实例；
 * 万一系统仍复用实例走 onNewIntent，这里也会重置全部状态、重写 ready marker 并重跑流程。
 * 前台写 ready marker，等旧主进程退出后派发恢复。服务通常会先 ack 并拉起主页。
 * 冷启动未及时 ack 时先唤起主进程补发，保留原等待预算及守卫，不把发出请求当作连接成功。
 */
class EngineRestartActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var sequenceStarted = false
    private var oldProcessPhaseDone = false
    private var uiLaunchRequested = false
    private var resumed = false
    private var requestValid = false
    /** 1.0.16 第十二轮：正常拉起 UI 后 finish 不算「跳板被杀」，不写兜底失败。 */
    private var finishedNormally = false
    private var requestToken = ""
    private var requestReceivedAt = 0L
    private var extraRestore = false
    private var extraTarget: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureProcessLog()
        handleRestartIntent(intent, "created")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 即使系统复用了实例（不同 ROM 对 NEW_TASK/affinity 的处理不一致），也必须丢弃
        // 上一轮的等待回调/阶段标记，按本轮 Intent 重新走完整流程。
        resetSequence()
        PersistentLog.append(
            "INFO",
            "[ENGINE] restart trampoline reused via onNewIntent; state reset for new request",
        )
        handleRestartIntent(intent, "new-intent")
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // 必须等 Activity 真正回到前台(RESUMED)后再发 ACTION_START：
        // Android 12+ 限制后台 startForegroundService，跳板未置前台就发会被拦/延迟。
        // ready marker 也必须在 RESUMED 之后才写：onCreate 就写会让旧进程在跳板从未进入
        // 前台（因此从未发 ACTION_START）时自杀，留下守卫黑洞且无人恢复。
        if (requestValid && !sequenceStarted) {
            markTrampolineReady("resumed")
            startRequestSequence("resumed")
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // 1.0.16 第十二轮：跳板被系统/用户销毁而恢复流程尚未写出终局时，兜底写 failed，
        // 不能让看门狗/UI 永远等 requested/starting。
        if (!finishedNormally) {
            // 即使 Activity 尚未走到 handleRestartIntent 就被销毁，也用 Intent 里的令牌确认仍是本轮请求，
            // 避免旧实例销毁误伤已被更新 generation 取代的新一轮恢复。
            val token = requestToken.ifBlank {
                intent?.getStringExtra(ProcessRestart.EXTRA_RESTART_GENERATION).orEmpty()
            }
            // 1.0.16 第十三轮：终局兜底按「归属」判定（过期令牌仍是本轮，也应写 failed），
            // 新轮次令牌已写入磁盘时绝不覆盖。
            val generationCurrent = RestoreHandoffPolicy.generationOwnedBy(
                ProcessRestart.readTrampolineGeneration(this),
                token,
            )
            if (generationCurrent) {
                val request = resolveRequest()
                if (request?.enabled == true) {
                    val status = ProcessRestart.readRestoreStatus(this)
                    // 1.0.16 第十四轮：原子读-判-写（同一锁内校验终局/轮次 token），不再读后再写。
                    val outcome = ProcessRestart.writeFailedTerminalIfNotTerminal(
                        this,
                        RestoreHandoffPolicy.failedStatus("trampoline-destroyed"),
                        token,
                    )
                    if (outcome == ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
                        PersistentLog.append(
                            "WARN",
                            "[ENGINE] restart trampoline destroyed before restore terminal " +
                                "(status=${status ?: "none"}); wrote failed terminal",
                        )
                    }
                }
            }
        }
        super.onDestroy()
    }

    private fun resetSequence() {
        handler.removeCallbacksAndMessages(null)
        sequenceStarted = false
        oldProcessPhaseDone = false
        uiLaunchRequested = false
        finishedNormally = false
    }

    private fun scheduleStartTtl() {
        handler.postDelayed({
            if (sequenceStarted || finishedNormally) return@postDelayed
            PersistentLog.append(
                "WARN",
                "[ENGINE] restart trampoline start TTL expired before onResume; writing failed terminal and exiting",
            )
            writeFailedTerminalIfPending("trampoline-start-timeout")
            finish()
        }, TRAMPOLINE_START_TTL_MS)
    }

    /**
     * 1.0.16 第十三轮：跳板侧 TTL 兜底终局。
     * 仅当本轮仍拥有磁盘 generation 且尚无终局时写 failed；已有终局/已被新轮次取代时不覆盖。
     */
    private fun writeFailedTerminalIfPending(reason: String, onlyIfNotAcked: Boolean = false) {
        val token = requestToken.ifBlank {
            intent?.getStringExtra(ProcessRestart.EXTRA_RESTART_GENERATION).orEmpty()
        }
        val status = ProcessRestart.readRestoreStatus(this)
        // 1.0.16 第十四轮：读-判-写同一把锁内完成（token 归属 + 终局不可覆盖 + onlyIfNotAcked）。
        val outcome = ProcessRestart.writeFailedTerminalIfNotTerminal(
            this,
            RestoreHandoffPolicy.failedStatus(reason),
            token,
            onlyIfNotAcked = onlyIfNotAcked,
        )
        if (outcome == ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
            PersistentLog.append(
                "WARN",
                "[ENGINE] restart trampoline wrote failed terminal ($reason) status=${status ?: "none"}",
            )
        } else {
            PersistentLog.append(
                "INFO",
                "[ENGINE] restart trampoline skipped failed terminal ($reason) outcome=$outcome " +
                    "status=${status ?: "none"} token=${RestoreHandoffPolicy.tokenFingerprintForLog(token)}",
            )
        }
    }

    private fun handleRestartIntent(intent: Intent?, via: String) {
        val currentGeneration = ProcessRestart.readTrampolineGeneration(this)
        val incoming = intent?.getStringExtra(ProcessRestart.EXTRA_RESTART_GENERATION).orEmpty()
        // 先记录本轮令牌，后续 TTL/销毁兜底都以本轮令牌做归属校验（不能沿用上一轮复用实例的旧值）。
        requestToken = incoming
        val generationFailure = RestoreHandoffPolicy.trampolineGenerationFailureReason(
            currentGeneration,
            incoming,
            System.currentTimeMillis(),
        )
        if (generationFailure != null) {
            requestValid = false
            // 1.0.16 第十三轮：令牌过期但仍是本轮（磁盘仍是该令牌）时，必须写 failed 终局，
            // 不能因为拒绝执行就让 restore-status 永远停在 requested；已被新轮次取代则不碰任何状态。
            if (generationFailure == "expired-token") {
                writeFailedTerminalIfPending("expired-token")
            }
            PersistentLog.append(
                "WARN",
                "[ENGINE] restart trampoline rejected request ($via): reason=$generationFailure " +
                    "generation=${RestoreHandoffPolicy.tokenFingerprintForLog(incoming)} " +
                    "current=${RestoreHandoffPolicy.tokenFingerprintForLog(currentGeneration)}; " +
                    "exiting without restore/handoff",
            )
            finish()
            return
        }
        if (RestoreHandoffPolicy.shouldAbortTrampoline(
                userStopMarker = ProcessRestart.hasUserStopMarker(this),
                generationCurrent = true,
            )
        ) {
            // 1.0.16 追加审计：用户已停止代理时跳板不得写 ready marker / 发 ACTION_START / 拉 UI 复活连接。
            requestValid = false
            ProcessRestart.writeRestoreStatus(this, RestoreHandoffPolicy.failedStatus("user-stop"), requestToken)
            PersistentLog.append(
                "WARN",
                "[ENGINE] restart trampoline aborted by user-stop marker ($via); exiting without restore",
            )
            finish()
            return
        }
        requestValid = true
        // 1.0.16 第十三轮：跳板启动段 TTL（onCreate/onNewIntent → onResume）。未在 TTL 内回到前台
        // （因此从未写 ready marker / 发 ACTION_START）时必须写 failed 终局并退出，不能永久悬挂。
        scheduleStartTtl()
        extraRestore = intent?.getBooleanExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, false) == true
        extraTarget = intent?.getStringExtra(ProcessRestart.EXTRA_TARGET_ENGINE)
        // 恢复请求以磁盘 restore-request 文件为准（可观察到旧进程 abort 写入的 enabled=false）；
        // 绝不在 :restart 进程读 SharedPreferences（多进程缓存会停在上一轮切内核的旧值）。
        val request = resolveRequest()
        PersistentLog.append(
            "INFO",
            "[ENGINE] restart trampoline $via pid=${android.os.Process.myPid()} " +
                "restore=${request?.enabled == true} target=${request?.targetEngine ?: "active"} " +
                "extraRestore=$extraRestore generation=${RestoreHandoffPolicy.tokenFingerprintForLog(incoming)}",
        )
        if (resumed) {
            // 复用实例走 onNewIntent 时也必须重写 marker，因为旧进程在启动跳板前已删除 marker。
            markTrampolineReady(via)
            startRequestSequence(via)
        } else {
            // 尚未 resume：绝不写 ready marker（否则旧进程会自杀但恢复流程从未开始），
            // 等 onResume 写 marker 后再进入等待旧进程退出/发 ACTION_START 的流程。
            sequenceStarted = false
            PersistentLog.append(
                "INFO",
                "[ENGINE] restart trampoline $via not resumed yet; deferring ready marker and ACTION_START until onResume",
            )
        }
    }

    /**
     * 通知旧主进程跳板已真正进入前台；旧进程只有在看到该 marker 后才会退出。
     * 未 RESUMED 时拒绝写（调用方为守卫看门狗留出自动恢复的时间窗）。
     */
    private fun markTrampolineReady(via: String) {
        if (!EngineSwitchGuardPolicy.shouldWriteTrampolineReadyMarker(resumed)) {
            PersistentLog.append(
                "WARN",
                "[ENGINE] restart trampoline not resumed; refusing to write ready marker ($via)",
            )
            return
        }
        runCatching {
            java.io.File(filesDir, ProcessRestart.TRAMPOLINE_READY_MARKER)
                .writeText(System.currentTimeMillis().toString())
            PersistentLog.append("INFO", "[ENGINE] restart trampoline ready marker written after resume ($via)")
        }.onFailure {
            PersistentLog.append("ERROR", "[ENGINE] unable to write trampoline ready marker: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun startRequestSequence(trigger: String) {
        resetSequence()
        sequenceStarted = true
        requestReceivedAt = SystemClock.elapsedRealtime()
        PersistentLog.append(
            "INFO",
            "[ENGINE] restart trampoline foreground resumed ($trigger); waiting for old process exit " +
                "generation=${RestoreHandoffPolicy.tokenFingerprintForLog(requestToken)}",
        )
        waitOldProcessThenLaunch(attempt = 0)
    }

    private fun resolveRequest(): RestoreHandoffPolicy.RestoreRequest? =
        RestoreHandoffPolicy.resolveRestoreRequest(
            ProcessRestart.readRestoreRequestText(this),
            extraRestore,
            extraTarget,
        )

    private fun isCurrentGeneration(): Boolean =
        RestoreHandoffPolicy.trampolineGenerationMatches(
            ProcessRestart.readTrampolineGeneration(this),
            requestToken,
        )

    private fun waitOldProcessThenLaunch(attempt: Int) {
        handler.postDelayed({
            if (oldProcessPhaseDone) return@postDelayed
            val userStopped = ProcessRestart.hasUserStopMarker(this)
            val generationFailure = RestoreHandoffPolicy.trampolineGenerationFailureReason(
                ProcessRestart.readTrampolineGeneration(this),
                requestToken,
                System.currentTimeMillis(),
            )
            val generationCurrent = generationFailure == null
            if (RestoreHandoffPolicy.shouldAbortTrampoline(userStopped, generationCurrent)) {
                // 1.0.16 第十三轮：只有本轮仍拥有 generation 且尚无终局时才写 failed，
                // 防止旧跳板覆盖新轮次的终局/恢复请求。
                writeFailedTerminalIfPending(
                    if (userStopped) "user-stop" else (generationFailure ?: "stale-generation"),
                )
                PersistentLog.append(
                    "WARN",
                    "[ENGINE] restart trampoline aborted (userStop=$userStopped reason=$generationFailure); " +
                        "exiting without launching",
                )
                finish()
                return@postDelayed
            }
            // 文件锁由内核在旧进程死亡时确定性释放，不依赖 PID 轮询（无 PID 复用/时序竞态）。
            val oldExited = RestartExitLock.isReleased(this)
            if (!oldExited && attempt < MAX_OLD_PROCESS_WAIT_ATTEMPTS) {
                waitOldProcessThenLaunch(attempt + 1)
                return@postDelayed
            }
            oldProcessPhaseDone = true
            if (!oldExited) {
                // 旧进程仍在：不得在旧进程里启动 MainActivity（会复用旧进程/旧内核）；跳板退出，保持 fail-closed。
                // 1.0.16 第十一轮：跳板放弃且不再拉 UI 时必须写 failed 终态，不能让看门狗/UI 永远等 requested。
                val abortedRequest = resolveRequest()
                if (abortedRequest?.enabled == true) {
                    writeFailedTerminalIfPending("old-process-not-exited")
                }
                PersistentLog.append(
                    "ERROR",
                    "[ENGINE] old process exit lock still held after wait (attempt=$attempt); trampoline exits without launching MainActivity",
                )
                finish()
                return@postDelayed
            }
            // 重新读一次磁盘：旧进程可能在等待期间 abort 并把 enabled 写回 false。
            val request = resolveRequest()
            val shouldRestore = request?.enabled == true
            PersistentLog.append(
                "INFO",
                "[ENGINE] trampoline old process exited; restore=$shouldRestore target=${request?.targetEngine ?: "active"} elapsedMs=${SystemClock.elapsedRealtime() - requestReceivedAt}",
            )
            if (shouldRestore) {
                if (!resumed) {
                    // 跳板不在前台时发 startForegroundService 会被 Android 12+ 拦截；
                    // 不冒险在后台发，直接拉起 MainActivity 兜底（守卫继续 fail-closed）。
                    PersistentLog.append(
                        "WARN",
                        "[ENGINE] trampoline not resumed; skipping background ACTION_START and launching MainActivity fallback",
                    )
                    launchMainActivity()
                    return@postDelayed
                }
                // 旧主进程已死亡。跳板现在是前台可见 Activity：先由这里启动前台服务恢复连接，
                // 不依赖 MainActivity 能否被后台拉起；服务会按 active 配置启动目标内核并在成功后替换守卫。
                // 1.0.16 第十四轮：同轮 token 且未终局才允许把状态置回 requested（终局不可被迟到跳板覆盖）。
                val prepare = ProcessRestart.writeRestoreStatus(
                    this,
                    RestoreHandoffPolicy.STATUS_REQUESTED,
                    requestToken,
                )
                if (prepare != ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
                    PersistentLog.append(
                        "WARN",
                        "[ENGINE] trampoline restore skipped before ACTION_START: status write=$prepare " +
                            "(terminal already written / newer round owns restore / status file write failed)",
                    )
                    launchMainActivity()
                    return@postDelayed
                }
                PersistentLog.append(
                    "INFO",
                    "[ENGINE] trampoline starting YuyVpnService ACTION_START target=${request?.targetEngine ?: "active"} (activity resumed)",
                )
                val wait = RestoreAckWait(SystemClock.elapsedRealtime())
                val started = ProcessRestart.startRestoreServiceFromForeground(
                    this, request?.targetEngine, requestToken, ForegroundRestoreSource.TRAMPOLINE,
                )
                if (!started) {
                    PersistentLog.append(
                        "WARN",
                        "[ENGINE] ACTION_START not delivered; request remains pending for MainActivity/watchdog retry (guard stays)",
                    )
                }
                waitRestoreThenLaunch(wait)
            } else {
                PersistentLog.append(
                    "INFO",
                    if (request != null && !request.enabled) {
                        "[ENGINE] auto-restore disabled (restore-request enabled=false); launching MainActivity without restore"
                    } else {
                        "[ENGINE] no auto-restore requested; launching MainActivity"
                    },
                )
                launchMainActivity()
            }
        }, OLD_PROCESS_WAIT_INTERVAL_MS)
    }

    private fun waitRestoreThenLaunch(wait: RestoreAckWait) {
        val scheduled = handler.postDelayed({
            if (uiLaunchRequested) return@postDelayed
            if (ProcessRestart.hasUserStopMarker(this) || !isCurrentGeneration()) {
                finish()
                return@postDelayed
            }
            val status = ProcessRestart.readRestoreStatus(this)
            val now = SystemClock.elapsedRealtime()
            when (val action = wait.poll(status, now, resumed)) {
                RestoreAckWait.Action.WAIT -> waitRestoreThenLaunch(wait)
                RestoreAckWait.Action.OPEN_FOREGROUND -> {
                    // singleTask 主页可能直接销毁本跳板。正常交接不能被 onDestroy 写成 failed。
                    PersistentLog.append(
                        "WARN",
                        "[ENGINE] trampoline awaiting service ack, requesting foreground retry " +
                            "elapsedMs=${now - requestReceivedAt}",
                    )
                    finishedNormally = ProcessRestart.launchMainActivity(this)
                    // 启动调用返回也不代表主页已就绪。跳板仍存活时继续等到 ack 或原期限。
                    waitRestoreThenLaunch(wait)
                }
                else -> {
                    val reason = when (action) {
                        RestoreAckWait.Action.ACKNOWLEDGED -> "service-ack"
                        RestoreAckWait.Action.FAILED -> "service-failed"
                        else -> if (status == null) "timeout-no-status" else "timeout-no-service-ack"
                    }
                    PersistentLog.append(
                        if (action == RestoreAckWait.Action.ACKNOWLEDGED) "INFO" else "WARN",
                        "[ENGINE] trampoline restore status=${status ?: "none"} reason=$reason " +
                            "elapsedMs=${now - requestReceivedAt}",
                    )
                    launchMainActivity()
                }
            }
        }, RESTORE_WAIT_INTERVAL_MS)
        if (!scheduled) {
            PersistentLog.append("ERROR", "[ENGINE] service ack check not queued, requesting foreground retry")
            launchMainActivity()
        }
    }

    /** YuyBoxApp 在 :restart 进程提前 return 且不初始化日志；这里补初始化，否则跳板日志全部丢失。 */
    private fun ensureProcessLog() {
        if (logReady) return
        logReady = true
        runCatching { PersistentLog.init(applicationContext) }.onFailure {
            // 1.0.16 第五轮追加审计 (d)：异常只记类名/脱敏消息，不把 Throwable 直接交给 logcat。
            android.util.Log.e(TAG, "unable to init restart trampoline log: ${LogRedactor.redactThrowable(it)}")
        }
    }

    private fun launchMainActivity() {
        if (uiLaunchRequested) return
        uiLaunchRequested = true
        // 正常完成路径：无论 UI 拉起成功与否，后续 finish 都不得被 onDestroy 误判为跳板被杀。
        finishedNormally = true
        if (ProcessRestart.hasUserStopMarker(this) || !isCurrentGeneration()) {
            val failure = RestoreHandoffPolicy.trampolineGenerationFailureReason(
                ProcessRestart.readTrampolineGeneration(this),
                requestToken,
                System.currentTimeMillis(),
            )
            if (failure == "expired-token") {
                writeFailedTerminalIfPending(failure)
            }
            PersistentLog.append(
                "WARN",
                "[ENGINE] restart trampoline superseded before UI launch; exiting without launching MainActivity",
            )
            finish()
            return
        }
        val launchedUi = ProcessRestart.launchMainActivity(this)
        if (!launchedUi) {
            PersistentLog.append(
                "ERROR",
                "[ENGINE] unable to launch MainActivity from restart trampoline; finish trampoline (service/guard state kept)",
            )
        }
        // 弹窗/UI 拉起失败不影响已由前台服务恢复的连接；只 finish 自己，绝不移除整个任务。
        finish()
    }

    companion object {
        private const val TAG = "EngineRestart"
        // 50ms 轮询、总预算 5s；超时拉起 UI，但保持未 ack 状态可继续恢复/由主页兜底重试。
        private const val RESTORE_WAIT_INTERVAL_MS = 50L
        // 1.0.16 第十四轮：跳板启动段 TTL 与旧进程等待 ready marker 的预算一致（4.05s），
        // 绝不比 ready 预算短，避免冷启动稍慢的正常恢复被跳板提前判超时。
        private const val TRAMPOLINE_START_TTL_MS = RestoreHandoffPolicy.TRAMPOLINE_START_TTL_MS
        private const val OLD_PROCESS_WAIT_INTERVAL_MS = 100L
        private const val MAX_OLD_PROCESS_WAIT_ATTEMPTS = 60
        @Volatile
        private var logReady = false
    }
}
