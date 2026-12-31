package com.yuybox.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.app.ServiceCompat
import com.yuybox.app.R
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.system.EngineSwitchGuardPolicy
import com.yuybox.app.system.GuardRestorePolicy
import com.yuybox.app.system.ProcessRestart
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppJson
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.atomic.AtomicReference

/**
 * 内核切换/重启期间的防泄漏守卫 VPN（独立 :guard 进程）：
 * - 旧进程在退出前启动本服务建立一个只丢弃数据的 TUN，先接管 VPN；
 * - 旧进程退出/新进程尚未启动引擎期间，所有流量进入守卫 TUN 被丢弃（失败允许、直连禁止）；
 * - 新进程引擎调用 VpnService.Builder.establish 成功后由系统替换守卫 VPN，守卫 onRevoke/stop 退出；
 * - 不自动退出：超过 8 秒后按固定间隔有限次重发 YuyVpnService ACTION_START 尝试恢复，
 *   重试耗尽仍保持阻断并持续通知用户手动重试/停止，绝不关闭 TUN 放行直连。
 *
 * 设计选择（1.0.16 明确）：守卫 TUN 是「全阻断」黑洞，**有意不继承** perApp / allowBypass /
 * MTU / IPv6 设置——切换期间所有 App 流量都必须被丢弃（不能因 allowBypass 或 perApp 白名单
 * 出现直连泄漏面）。UI/通知文案必须写明「切换期间全阻断」，不允许把守卫当成普通代理隧道。
 */
class GuardVpnService : VpnService() {
    private var pfd: ParcelFileDescriptor? = null
    private val revocation = GuardRevokeGate()
    private var lastStartId = 0
    private val handler = Handler(Looper.getMainLooper())
    private var watchdogAttempts = 0
    /** 1.0.16 追加审计：gate 不通过时的有限重排计数（耗尽后不再无限 postDelayed）。 */
    private var watchdogGateFailures = 0
    private val watchdog = Runnable { onGuardWatchdogTimeout() }
    /** 守卫存活锁：:guard 进程持有，进程死亡时由内核释放，用于识别残留的 ready marker。 */
    private var aliveChannel: FileChannel? = null
    private var aliveLock: FileLock? = null
    /** 26：marker 写失败时的明确 blocked 状态（给重试/停止入口）。 */
    @Volatile
    private var blockedStateReason: String? = null
    /** 1.0.16 修正轮：本次守卫启动的 ownership token（回滚只允许停止自己的守卫）。 */
    @Volatile
    private var ownerToken: String? = null

    // Inherit VpnService.onBind so Android can deliver onRevoke via the framework Binder.
    override fun onCreate() {
        super.onCreate()
        // 1.0.16 第二轮追加审计：用户已停止代理时，跨进程迟到的 ACTION_START / 系统重建绝不能再建守卫黑洞。
        if (GuardRestorePolicy.guardStartBlockedByUserStop(ProcessRestart.hasUserStopMarker(this))) {
            PersistentLog.append(
                "WARN",
                "[guard] guard service created but user-stop marker present; refusing to establish guard VPN",
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_STOP && com.yuybox.app.root.RootRuntime.blocksVpn(this)) {
            com.yuybox.app.logging.PersistentLog.append("ERROR", "[ROOT] ROOT_ACTIVE_CONFLICT: guard start refused")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        lastStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_STOP_IF_IDLE -> {
                // 只取消「尚未建立 TUN」的启动；已接管时必须忽略，避免超时/取消竞态把 VPN 关掉。
                val requestedOwner = intent?.getStringExtra(EXTRA_OWNER_TOKEN)
                if (pfd == null) {
                    // 1.0.16 修正轮：带 token 的取消只作用于同 token 的启动；
                    // 不能取消此前已存在/别的轮次尚未建立的守卫启动。
                    // owner 未知时保守不取消：那可能是别的轮次尚未记录 token 的启动。
                    val sameOwner = GuardTakeoverOwnershipPolicy.shouldCancelIdleStart(
                        requestedOwnerToken = requestedOwner,
                        currentOwnerToken = ownerToken,
                    )
                    if (sameOwner) shutdown()
                }
                return START_NOT_STICKY
            }
            ACTION_STOP_OWNED -> {
                // Check the owner in the same main-looper turn that closes the descriptor.
                val requestedOwner = intent.getStringExtra(EXTRA_OWNER_TOKEN)
                val revoked = readRevokedOwners(this)
                if (GuardTakeoverOwnershipPolicy.canStopRevokedGuard(
                        requestedOwner, ownerToken, revoked, ProcessRestart.hasUserStopMarker(this),
                        replacementTunConfirmed = intent.getBooleanExtra(EXTRA_REPLACEMENT_TUN_CONFIRMED, false),
                    )
                ) shutdown()
                else if (pfd == null) stopSelf(startId)
                return START_NOT_STICKY
            }
            else -> {
                if (GuardRestorePolicy.guardStartBlockedByUserStop(ProcessRestart.hasUserStopMarker(this))) {
                    PersistentLog.append(
                        "WARN",
                        "[guard] guard start refused: user-stop marker present (action=${intent?.action}); no blackhole TUN established",
                    )
                    shutdown()
                    return START_NOT_STICKY
                }
                val requestedOwner = intent?.getStringExtra(EXTRA_OWNER_TOKEN)
                // 1.0.16 修正轮：已被回滚撤销的 token 迟到的 ACTION_START 必须拒绝，
                // 即使回滚判定的那一刻守卫尚未建立 TUN，也不能事后迟到建立黑洞新会话。
                if (!GuardTakeoverOwnershipPolicy.startAllowed(
                        requestedOwner,
                        readRevokedOwners(this),
                    )
                ) {
                    PersistentLog.append(
                        "WARN",
                        "[guard] late guard start refused: ownership token revoked (action=${intent?.action})",
                    )
                    if (pfd == null) stopSelf(startId)
                    return START_NOT_STICKY
                }
                // A START queued ahead of Binder cleanup needs a fresh TUN before it can
                // publish a new owner's ready marker.
                if (revocation.revoked) releaseTunnel()
                // 已有 TUN 同样由主线程接受本次 token；历史 blocking 不能确认另一轮接管。
                if (requestedOwner != null) {
                    if (!writeOwnerMarker(requestedOwner)) {
                        PersistentLog.append("ERROR", "[guard] owner marker write failed; takeover not confirmed")
                        if (pfd == null) stopSelf(startId)
                        return START_NOT_STICKY
                    }
                    ownerToken = requestedOwner
                }
                startGuardForeground()
                establishGuard()
                if (pfd == null || revocation.revoked) {
                    PersistentLog.append("ERROR", "[guard] stopping guard service after tunnel setup failed or was revoked")
                    shutdown()
                    return START_NOT_STICKY
                }
                // 不自动放行：若新引擎迟迟未接替守卫，看门狗先通知、再有限次自动重发 ACTION_START；
                // TUN 始终保留阻断，重试耗尽后保持阻断与通知，由用户手动重试或停止。
                handler.removeCallbacks(watchdog)
                watchdogAttempts = 0
                watchdogGateFailures = 0
                scheduleWatchdog(TIMEOUT_NOTIFY_MS)
            }
        }
        return START_NOT_STICKY
    }

    /**
     * 1.0.16 第二轮追加审计：看门狗重排前复查 user-stop marker。
     * 用户停止后绝不重排、绝不自动恢复；若守卫仍在阻断则直接退出（USER_STOP 允许恢复直连）。
     */
    private fun scheduleWatchdog(delayMs: Long) {
        if (GuardRestorePolicy.watchdogAbortedByUserStop(ProcessRestart.hasUserStopMarker(this))) {
            PersistentLog.append(
                "WARN",
                "[guard] watchdog reschedule refused: user-stop marker present; shutting down guard TUN",
            )
            shutdown()
            return
        }
        if (!handler.postDelayed(watchdog, delayMs)) {
            PersistentLog.append("ERROR", "[guard] watchdog scheduling rejected; TUN kept blocking, manual retry required")
            writeBlockedReason("watchdog-schedule-failed")
            notifyBlockedWatchdog(delivered = false, exhausted = true)
        }
    }

    private fun onGuardWatchdogTimeout() {
        if (revocation.revoked) {
            shutdown()
            return
        }
        // 1.0.16 第二轮追加审计：看门狗入口先复查 user-stop。用户已停止代理时不得自动恢复，
        // 也不得继续保留黑洞（USER_STOP 是唯一允许恢复直连的路径）。
        if (GuardRestorePolicy.watchdogAbortedByUserStop(ProcessRestart.hasUserStopMarker(this))) {
            PersistentLog.append(
                "WARN",
                "[guard] watchdog aborted by user-stop marker; shutting down guard TUN (no auto-restore, no blackhole)",
            )
            shutdown()
            return
        }
        // 26：看门狗重试自动恢复前校验 restore-request/generation/target/用户停止标记；
        // 不满足（已被 abort、用户已停止、目标不一致）只保持阻断并通知，绝不自动恢复。
        if (pfd == null) return
        val restoreStatus = ProcessRestart.readRestoreStatus(this)
        val gate = GuardRestorePolicy.watchdogGate(
            restoreRequestText = ProcessRestart.readRestoreRequestText(this),
            trampolineGeneration = ProcessRestart.readTrampolineGeneration(this),
            activeEngineWire = activeEngineWire(),
            userStopMarker = ProcessRestart.hasUserStopMarker(this),
            restoreStatus = restoreStatus,
            nowMs = System.currentTimeMillis(),
        )
        if (gate == GuardRestorePolicy.WatchdogGate.SKIP_USER_STOP) {
            PersistentLog.append(
                "WARN",
                "[guard] watchdog gate=skip_user_stop; shutting down guard TUN (user stopped, no blackhole)",
            )
            shutdown()
            return
        }
        if (gate != GuardRestorePolicy.WatchdogGate.ALLOW_RETRY) {
            watchdogGateFailures += 1
            val action = GuardRestorePolicy.watchdogGateAction(gate, watchdogGateFailures)
            val reason = GuardRestorePolicy.blockedReasonForGate(gate)
            writeBlockedReason(reason)
            val exhausted = action == GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING
            notifyBlockedWatchdog(delivered = false, exhausted = exhausted)
            PersistentLog.append(
                "WARN",
                "[guard] watchdog auto-restore skipped by gate=$gate reason=$reason " +
                    "attempt=$watchdogGateFailures/${GuardRestorePolicy.WATCHDOG_GATE_MAX_RESCHEDULES} " +
                    "action=$action (TUN kept blocking, no direct passthrough)",
            )
            when (action) {
                GuardRestorePolicy.WatchdogGateAction.RETRY_LATER ->
                    scheduleWatchdog(GuardRestorePolicy.retryDelayMs(watchdogGateFailures))
                GuardRestorePolicy.WatchdogGateAction.GIVE_UP_KEEP_BLOCKING ->
                    PersistentLog.append(
                        "ERROR",
                        "[guard] watchdog gate retries exhausted (gate=$gate reason=$reason); " +
                            "guard TUN stays blocking until user retries or stops (no infinite auto retry)",
                    )
            }
            return
        }
        watchdogGateFailures = 0
        when (EngineSwitchGuardPolicy.guardWatchdogAction(pfd != null, watchdogAttempts)) {
            EngineSwitchGuardPolicy.GuardWatchdogAction.NOTHING -> {
                PersistentLog.append("INFO", "[guard] watchdog stopped: guard no longer owns tunnel")
            }
            EngineSwitchGuardPolicy.GuardWatchdogAction.RETRY_KEEP_BLOCKING -> {
                watchdogAttempts += 1
                val delivered = requestEngineRestore()
                val exhausted = watchdogAttempts >= EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS
                notifyBlockedWatchdog(delivered = delivered, exhausted = exhausted)
                PersistentLog.append(
                    if (delivered) "WARN" else "ERROR",
                    "[guard] still blocking after timeout; ACTION_START retry ${watchdogAttempts}/${EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS} delivered=$delivered (TUN kept, no direct passthrough)",
                )
                if (exhausted) {
                    PersistentLog.append(
                        "ERROR",
                        "[guard] automatic restore retries exhausted; guard TUN stays blocking until user retries or stops",
                    )
                } else {
                    scheduleWatchdog(GuardRestorePolicy.retryDelayMs(watchdogAttempts))
                }
            }
            EngineSwitchGuardPolicy.GuardWatchdogAction.GIVE_UP_NOTIFY_KEEP_BLOCKING -> {
                notifyBlockedWatchdog(delivered = false, exhausted = true)
                PersistentLog.append(
                    "ERROR",
                    "[guard] automatic restore retries exhausted; guard TUN stays blocking until user retries or stops",
                )
            }
        }
    }

    /** 自动恢复：向 YuyVpnService 重发 ACTION_START（与跳板恢复同一入口，服务侧按 hash 幂等）。 */
    private fun requestEngineRestore(): Boolean {
        if (pfd == null || revocation.revoked || ProcessRestart.hasUserStopMarker(this)) return false
        // 1.0.16 第十一轮追加审计：看门狗重试必须带本轮 restore 请求的 target/generation，
        // 不能退化成无目标/无令牌的自动恢复（与跳板同一语义）。
        val request = com.yuybox.app.system.RestoreHandoffPolicy.decodeRestoreRequest(
            ProcessRestart.readRestoreRequestText(this),
        )
        // 1.0.16 第十二轮：看门狗真正发 ACTION_START 前再校验一次令牌/目标（gate 到发送之间文件可能已变），
        // 空令牌、旧 generation、已禁用请求或目标不一致一律拒绝，不能只把字段带出去不校验。
        val currentGeneration = ProcessRestart.readTrampolineGeneration(this)
        if (request == null || !request.enabled ||
            !com.yuybox.app.system.RestoreHandoffPolicy.restoreRestartTokenMatches(
                currentGeneration,
                request.generation,
                request.generation,
            ) ||
            !com.yuybox.app.system.RestoreHandoffPolicy.targetMatches(
                request.targetEngine,
                activeEngineWire().orEmpty(),
            )
        ) {
            PersistentLog.append(
                "WARN",
                "[guard] watchdog restore rejected: restore-request/token/target mismatch " +
                    "(enabled=${request?.enabled}, " +
                    "requestGeneration=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(request?.generation)}, " +
                    "currentGeneration=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(currentGeneration)}, " +
                    "target=${request?.targetEngine ?: "active"})",
            )
            return false
        }
        val intent = Intent(this, YuyVpnService::class.java)
            .setAction(YuyVpnService.ACTION_START)
            .putExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, true)
            .putExtra(ProcessRestart.EXTRA_TARGET_ENGINE, request?.targetEngine.orEmpty())
            .putExtra(ProcessRestart.EXTRA_RESTART_GENERATION, request?.generation.orEmpty())
        return runCatching {
            if (revocation.revoked) StartDispatchOutcome.STALE
            else StartDispatchRetryDriver.serviceStart { ContextCompat.startForegroundService(this, intent) }
        }.fold(
            onSuccess = { it == StartDispatchOutcome.DISPATCHED },
            onFailure = {
                PersistentLog.append(
                    "ERROR",
                    "[guard] unable to request engine restore ACTION_START: ${it.javaClass.simpleName}: ${it.message}",
                )
                false
            },
        )
    }

    /** 1.0.16 追加审计：把 gate/停守卫失败原因写入 BLOCKED_MARKER，供 UI/通知显示 blockedReason。 */
    private fun writeBlockedReason(reason: String) {
        blockedStateReason = reason
        runCatching { File(filesDir, BLOCKED_MARKER).writeText(reason) }
    }

    private fun startGuardForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "YUY-Box engine switch guard", NotificationManager.IMPORTANCE_LOW).apply {
                    lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
                },
            )
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent().setClassName(packageName, "$packageName.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle("YUY-Box")
            .setContentText("切换内核中，已阻断防直连")
            .setOngoing(true)
            .setContentIntent(contentIntent)
        val notification = YuyNotifications.protectAlert(builder, this, CHANNEL_ID, YuyNotifications.PublicAlert.GUARD).build()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        runCatching { ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type) }
    }

    private fun notifyBlockedWatchdog(delivered: Boolean, exhausted: Boolean) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent().setClassName(packageName, "$packageName.MainActivity"),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val retryIntent = PendingIntent.getForegroundService(
            this,
            92,
            Intent(this, YuyVpnService::class.java)
                .setAction(YuyVpnService.ACTION_START)
                .putExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, true)
                // 用户手动点「重试连接」：显式用户发起，允许清除 user-stop 标记。
                .putExtra(ProcessRestart.EXTRA_USER_INITIATED, true),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            93,
            Intent(this, YuyVpnService::class.java)
                .setAction(YuyVpnService.ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val blockedReasonText = blockedStateReason?.let(LogRedactor::redact)
            ?.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
        val text = when {
            exhausted -> "自动恢复未成功$blockedReasonText，网络仍阻断以防直连；请打开 YUY-Box 重试或停止"
            delivered ->
                "切换内核中，已阻断防直连；正在自动重试恢复连接（${watchdogAttempts}/${EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS}）"
            else ->
                "切换内核中，已阻断防直连；自动重试未送达（${watchdogAttempts}/${EngineSwitchGuardPolicy.GUARD_RETRY_MAX_ATTEMPTS}）$blockedReasonText，请打开 YUY-Box 重试或停止"
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_yuy)
            .setContentTitle("YUY-Box")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            .addAction(0, "重试连接", retryIntent)
            .addAction(0, "停止代理", stopIntent)
        val notification = YuyNotifications.protectAlert(builder, this, CHANNEL_ID, YuyNotifications.PublicAlert.GUARD).build()
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }

    private fun establishGuard() {
        if (GuardRestorePolicy.guardStartBlockedByUserStop(ProcessRestart.hasUserStopMarker(this))) {
            PersistentLog.append(
                "WARN",
                "[guard] establishGuard refused: user-stop marker present; no guard TUN established",
            )
            return
        }
        if (pfd != null) {
            // 此处处理的是新的 START；不得用它关闭已有的阻断 TUN。
            writeReadyMarker()
            return
        }
        // 1.0.16 修正轮：回滚可能发生在 start 命令处理之后、establish 之前；
        // 已被撤销的 ownership token 绝不允许再建立黑洞 TUN。
        if (!GuardTakeoverOwnershipPolicy.startAllowed(ownerToken, readRevokedOwners(this))) {
            PersistentLog.append(
                "WARN",
                "[guard] establishGuard refused: ownership token revoked; no guard TUN established",
            )
            shutdown()
            return
        }
        // 清理可能残留的旧 marker：本次建立成功并且拿到存活锁后再写入。
        runCatching { File(filesDir, READY_MARKER).delete() }
        var fd: ParcelFileDescriptor? = null
        try {
            // 存活锁必须早于 Builder.establish() 获取：系统替换旧 VPN 触发旧服务 onRevoke 时，
            // 旧服务靠这把锁判断「是守卫正在接管」，而不是权限被撤销/需要停止守卫。
            if (!acquireAliveLock()) {
                PersistentLog.append("ERROR", "[guard] unable to acquire guard alive lock; refusing to establish guard VPN")
                return
            }
            val builder = Builder()
                .setSession("YUY-Box guard")
                .setMtu(9000)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addAddress("fdfe:dcba:9876::1", 126)
                .addRoute("::", 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setMetered(false)
            revocation.begin()
            check(!com.yuybox.app.root.RootRuntime.blocksVpn(this)) {
                com.yuybox.core.config.root.RootError.ROOT_ACTIVE_CONFLICT.description
            }
            val established = builder.establish()
            if (established == null) {
                PersistentLog.append("ERROR", "[guard] VpnService.Builder.establish returned null; guard VPN not active")
                releaseAliveLock()
                return
            }
            fd = established
            pfd = established
            if (revocation.revoked) return
            // 撤销会拒绝尚未建立的 START；若撤销与 establish 交错，已建立 TUN 先保留阻断。
            // 只有用户停止或已确认替代 TUN 的 STOP_OWNED 才能关闭它。
            if (!GuardTakeoverOwnershipPolicy.startAllowed(ownerToken, readRevokedOwners(this))) {
                PersistentLog.append(
                    "WARN",
                    "[guard] ownership token revoked while establishing; retaining blocking TUN until confirmed stop",
                )
            }
            // 1.0.16 第二轮追加审计：建立期间用户刚好停止代理时，立刻关掉守卫 TUN/标记，绝不留黑洞。
            if (GuardRestorePolicy.guardStartBlockedByUserStop(ProcessRestart.hasUserStopMarker(this))) {
                PersistentLog.append(
                    "WARN",
                    "[guard] user-stop marker appeared while establishing; closing guard TUN immediately",
                )
                shutdown()
                return
            }
            // 26：TUN 已建立就先写 blocking marker（即使 ready marker 写失败，isBlocking 也必须
            // 与实际 TUN 状态一致，不能把阻断中的守卫误判为未阻断而放行直连）。
            writeBlockingMarker()
            // 不给守卫 VPN 读 TUN fd：只保留 fd 阻止系统回收，流量由内核路由到 TUN 后丢弃。
            if (writeReadyMarker()) {
                blockedStateReason = null
                runCatching { File(filesDir, BLOCKED_MARKER).delete() }
                PersistentLog.append("INFO", "[guard] guard VPN established (traffic fail-closed during engine switch)")
            } else {
                val blocked = GuardRestorePolicy.blockedState(markerWriteOk = false, tunEstablished = true)
                blockedStateReason = blocked?.reason ?: GuardRestorePolicy.BLOCKED_MARKER_WRITE_FAILED
                runCatching { File(filesDir, BLOCKED_MARKER).writeText(blockedStateReason.orEmpty()) }
                PersistentLog.append("ERROR", "[guard] guard VPN established but ready marker write failed; TUN remains blocking (fail-closed) and onRevoke will mark old service FAILED")
                notifyBlockedWatchdog(delivered = false, exhausted = false)
            }
        } catch (t: Throwable) {
            runCatching { fd?.close() }
            if (pfd === fd) pfd = null
            if (pfd == null) releaseAliveLock()
            PersistentLog.append("ERROR", "[guard] failed to establish guard VPN: ${t.javaClass.name}: ${t.message}")
        }
    }

    private fun writeReadyMarker(): Boolean = runCatching {
        val tmp = File(filesDir, READY_MARKER + ".tmp")
        tmp.writeText(System.currentTimeMillis().toString())
        if (File(filesDir, READY_MARKER).exists()) File(filesDir, READY_MARKER).delete()
        if (!tmp.renameTo(File(filesDir, READY_MARKER))) {
            tmp.copyTo(File(filesDir, READY_MARKER), overwrite = true)
            tmp.delete()
        }
        File(filesDir, READY_MARKER).isFile
    }.getOrElse {
        PersistentLog.append("ERROR", "[guard] unable to write ready marker: ${it.javaClass.simpleName}: ${it.message}")
        false
    }

    /** 26：TUN 建立即写 blocking marker（isBlocking 与实际 TUN 一致，不依赖 ready marker 写成功）。 */
    private fun writeBlockingMarker(): Boolean = runCatching {
        val target = File(filesDir, BLOCKING_MARKER)
        val tmp = File(filesDir, BLOCKING_MARKER + ".tmp")
        tmp.writeText(System.currentTimeMillis().toString())
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        target.isFile
    }.onFailure {
        PersistentLog.append("ERROR", "[guard] unable to write blocking marker: ${it.javaClass.simpleName}: ${it.message}")
    }.getOrDefault(false)

    /** 当前 active meta 的内核 wire（守卫看门狗校验目标内核与恢复请求一致用）。 */
    private fun activeEngineWire(): String? = runCatching {
        val file = File(filesDir, "active/${ConnectionManager.ACTIVE_META}")
        AppJson.decodeFromString(ActiveMeta.serializer(), file.readText()).engine.wire
    }.getOrNull()

    private fun acquireAliveLock(): Boolean {
        releaseAliveLock()
        var channel: FileChannel? = null
        return try {
            val ch = FileOutputStream(File(filesDir, ALIVE_LOCK), true).channel
            channel = ch
            val lock = try {
                ch.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                runCatching { ch.close() }
                false
            } else {
                aliveChannel = channel
                aliveLock = lock
                true
            }
        } catch (_: Throwable) {
            runCatching { channel?.close() }
            false
        }
    }

    private fun releaseAliveLock() {
        val lock = aliveLock
        val channel = aliveChannel
        aliveLock = null
        aliveChannel = null
        runCatching { lock?.release() }
        runCatching { channel?.close() }
    }

    override fun onRevoke() {
        // VpnService's default onRevoke calls unconditional stopSelf(). Serialize the close with
        // START instead, targeting only the TUN that existed at callback time.
        if (!revocation.revoke(handler::post, ::shutdown)) {
            PersistentLog.append("ERROR", "[guard] main looper rejected VPN revocation cleanup")
        }
    }

    override fun onDestroy() {
        releaseTunnel()
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun shutdown() {
        releaseTunnel()
        stopForegroundCompat()
        // A newer START may already be in the system queue but not yet delivered here.
        stopSelf(lastStartId)
    }

    private fun releaseTunnel() {
        revocation.clear()
        handler.removeCallbacksAndMessages(null)
        runCatching { pfd?.close() }
        pfd = null
        releaseAliveLock()
        clearOwnerMarker()
        runCatching { File(filesDir, READY_MARKER).delete() }
        runCatching { File(filesDir, BLOCKING_MARKER).delete() }
        runCatching { File(filesDir, BLOCKED_MARKER).delete() }
    }

    /** 只清理自己的 owner marker；marker 已归别的 token 时绝不覆盖/删除（别的轮次仍在用）。 */
    private fun clearOwnerMarker() {
        val owned = ownerToken
        ownerToken = null
        runCatching {
            val file = File(filesDir, OWNER_MARKER)
            val current = if (file.isFile) file.readText().trim() else null
            if (owned != null && current == owned) file.delete()
        }
    }

    private fun writeOwnerMarker(token: String): Boolean = runCatching {
        writeOwnerFileAtomically(File(filesDir, OWNER_MARKER), token)
        true
    }.getOrDefault(false)

    private fun stopForegroundCompat() {
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
    }

    companion object {
        const val ACTION_START = "com.yuybox.app.action.GUARD_START"
        const val ACTION_STOP = "com.yuybox.app.action.GUARD_STOP"
        const val ACTION_STOP_IF_IDLE = "com.yuybox.app.action.GUARD_STOP_IF_IDLE"
        private const val ACTION_STOP_OWNED = "com.yuybox.app.action.GUARD_STOP_OWNED"
        private const val EXTRA_REPLACEMENT_TUN_CONFIRMED = "replacement_tun_confirmed"
        /** 1.0.16 修正轮：每次守卫接管的 ownership token（只允许回滚自己的守卫）。 */
        const val EXTRA_OWNER_TOKEN = "com.yuybox.app.extra.GUARD_OWNER_TOKEN"
        const val READY_MARKER = "guard-ready"
        /** 26：TUN 已建立即写（不依赖 ready marker），isBlocking 与实际 TUN 状态一致。 */
        const val BLOCKING_MARKER = "guard-blocking"
        /** 26：marker 写失败的明确 blocked 状态文件（内容为原因）。 */
        const val BLOCKED_MARKER = "guard-blocked"
        private const val ALIVE_LOCK = "guard-alive.lock"
        private const val OWNER_MARKER = "guard-owner"
        private const val REVOKED_OWNERS = "guard-owner-revoked"
        private const val REVOKED_OWNERS_LOCK = "guard-owner-revoked.lock"
        private const val REVOKED_OWNERS_MAX = 64
        private const val CHANNEL_ID = "yuy_guard"
        private const val NOTIFICATION_ID = 0x4755
        private const val TIMEOUT_NOTIFY_MS = EngineSwitchGuardPolicy.GUARD_TIMEOUT_NOTIFY_MS
        /** 1.0.16 第二轮追加审计：守卫停止确认的最长等待（非主线程有限轮询）。 */
        private const val STOP_CONFIRM_TIMEOUT_MS = 2_000L
        private const val STOP_CONFIRM_POLL_MS = 50L

        /**
         * 1.0.16 第九轮追加审计：守卫探测三态入口。
         * 探测异常/读不到时 known=false，且 blocking/alive 填保守值 true（仍存在/未确认）；
         * 调用方不得把未知当作「已确认消失」（写 STOPPED）或「已确认阻断」（关旧 TUN/宣告接管成功）。
         */
        fun probe(context: Context): GuardProbe {
            val app = context.applicationContext ?: context
            val blocking = probeBlocking(app)
            val alive = probeAlive(app)
            return GuardProbe(
                blocking = blocking ?: true,
                alive = alive ?: true,
                known = blocking != null && alive != null,
            )
        }

        /**
         * 守卫是否真的在阻断：要求 ready marker 存在，并且 :guard 进程仍持有 guard-alive.lock。
         * 守卫进程死亡/被系统杀掉后内核释放文件锁，残留 marker 会被清理并返回 false，
         * 避免把 stale marker 当成有效阻断而放行切内核。
         *
         * 1.0.16 第九轮：探测异常/读不到时返回 true（保守视为仍存在/未确认），不得默认「无残留」。
         * 需要「已确认阻断」语义（如据此关闭旧 TUN）的调用方必须用 [isBlockingConfirmed]。
         */
        fun isBlocking(context: Context): Boolean =
            probeBlocking(context.applicationContext ?: context) ?: true

        /** 只有探测成功且实测阻断才返回 true；探测异常/读不到返回 false（不能据此关 TUN）。 */
        fun isBlockingConfirmed(context: Context): Boolean =
            probeBlocking(context.applicationContext ?: context) == true

        /** 探测阻断状态；返回 null 表示探测异常/读不到（未知）。 */
        @Synchronized
        private fun probeBlocking(context: Context): Boolean? {
            val app = context.applicationContext ?: context
            return try {
                val dir = app.filesDir
                // 目录不可读/不存在时不能按「没有 marker」当成无残留（返回未知，调用方保守处理）。
                if (!dir.isDirectory) return null
                val ready = File(dir, READY_MARKER)
                val blocking = File(dir, BLOCKING_MARKER)
                if (!ready.isFile && !blocking.isFile) return false
                val aliveFile = File(dir, ALIVE_LOCK)
                var channel: FileChannel? = null
                try {
                    val ch = FileOutputStream(aliveFile, true).channel
                    channel = ch
                    val lock = try {
                        ch.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        return null // Concurrent local lock is not proof of a live TUN.
                    }
                    if (lock == null) {
                        // 其它进程（:guard）持有存活锁 -> 守卫 TUN 有效
                        true
                    } else {
                        // 无人持锁：marker 是守卫进程死亡后的残留，先删 marker 再释放探测锁。
                        runCatching { ready.delete() }
                        runCatching { blocking.delete() }
                        runCatching { lock.release() }
                        false
                    }
                } finally {
                    runCatching { channel?.close() }
                }
            } catch (_: Throwable) {
                null
            }
        }

        /**
         * :guard 进程是否存活（不论 ready marker 是否已写出）。守卫在 Builder.establish() 之前就持有
         * guard-alive.lock，因此旧 VPN 服务的 onRevoke 可用它识别「守卫正在接管 VPN」而不是权限撤销。
         * 1.0.16 第九轮：探测异常/读不到时返回 true（保守视为仍存活）。
         */
        fun isGuardProcessAlive(context: Context): Boolean =
            probeAlive(context.applicationContext ?: context) ?: true

        /** 探测 :guard 存活；返回 null 表示探测异常/读不到（未知）。 */
        @Synchronized
        private fun probeAlive(context: Context): Boolean? {
            val app = context.applicationContext ?: context
            return try {
                val aliveFile = File(app.filesDir, ALIVE_LOCK)
                var channel: FileChannel? = null
                try {
                    val ch = FileOutputStream(aliveFile, true).channel
                    channel = ch
                    val lock = try {
                        ch.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        return null
                    }
                    if (lock == null) {
                        true
                    } else {
                        runCatching { lock.release() }
                        false
                    }
                } finally {
                    runCatching { channel?.close() }
                }
            } catch (_: Throwable) {
                null
            }
        }

        /** 1.0.16 修正轮：已被回滚撤销的 ownership token 表（持久化，迟到建立据此拒绝）。 */
        private fun readRevokedOwners(context: Context): List<String>? = runCatching {
            val file = File(context.filesDir, REVOKED_OWNERS)
            try {
                java.nio.file.Files.readAllLines(file.toPath()).map { it.trim() }.filter { it.isNotEmpty() }
            } catch (_: java.nio.file.NoSuchFileException) {
                emptyList()
            }
        }.getOrNull()

        private fun writeOwnerFileAtomically(target: File, content: String) {
            val tmp = File.createTempFile(target.name + ".", ".tmp", target.parentFile)
            try {
                FileOutputStream(tmp).use { stream ->
                    stream.write(content.toByteArray(Charsets.UTF_8))
                    stream.fd.sync()
                }
                java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } finally {
                tmp.delete()
            }
        }

        /** 1.0.16 修正轮：记录回滚撤销的 token；写失败返回 false（调用方必须报告回滚失败）。 */
        @Synchronized
        fun markOwnerRevoked(context: Context, token: String): Boolean = runCatching {
            val file = File(context.filesDir, REVOKED_OWNERS)
            FileOutputStream(File(context.filesDir, REVOKED_OWNERS_LOCK), true).channel.use { channel ->
                val lock = channel.tryLock() ?: return false
                lock.use {
                    val existing = readRevokedOwners(context)?.filter { it != token } ?: return false
                    val updated = (existing + token).takeLast(REVOKED_OWNERS_MAX)
                    writeOwnerFileAtomically(file, updated.joinToString("\n") + "\n")
                }
            }
            true
        }.getOrDefault(false)

        fun readOwnerToken(context: Context): String? = runCatching {
            val file = File(context.filesDir, OWNER_MARKER)
            if (file.isFile) file.readText().trim().takeIf { it.isNotEmpty() } else null
        }.getOrNull()

        private fun clearOwnerMarkerIfOwned(context: Context, token: String) {
            runCatching {
                val file = File(context.filesDir, OWNER_MARKER)
                if (file.isFile && file.readText().trim() == token) file.delete()
            }
        }

        /**
         * 1.0.16 修正轮：按 ownership token 回滚本次接管启动的守卫。
         *
         * - 先把 token 写入持久化撤销表：回滚判定后才到达的同一 token ACTION_START（迟到建立）
         *   会在 onStartCommand/establishGuard 被拒绝并立即 shutdown，绝不留黑洞；
         * - 只有当前 owner marker == token 时才调用 stopInternal 停止守卫；此前已存在的守卫/
         *   别的轮次的守卫（owner 不同或没有 token）绝不被误杀；
         * - 撤销表写失败或停止未确认都返回 false（不吞），由调用方记 ERROR 并重试/保留 FAILED；
         * - 撤销表永久保留该 token，已停止的守卫不会被旧的迟到 ACTION_START 复活。
         */
        fun rollbackOwnedGuard(
            context: Context,
            ownershipToken: String,
            confirmTimeoutMs: Long = STOP_CONFIRM_TIMEOUT_MS,
            replacementTunConfirmed: Boolean = false,
        ): Boolean {
            val app = context.applicationContext ?: context
            val revocationRecorded = markOwnerRevoked(app, ownershipToken)
            if (!revocationRecorded) {
                PersistentLog.append(
                    "ERROR",
                    "[guard] rollback cannot persist owner revocation (token=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)}); " +
                        "late start cannot be blocked; still attempting to stop the owned guard, " +
                        "reporting failure so caller retries",
                )
            }
            val currentOwner = readOwnerToken(app)
            if (!GuardTakeoverOwnershipPolicy.ownsGuard(ownershipToken, currentOwner)) {
                // 不是本次接管的守卫：绝不停止它；仅取消同 token 尚未建立 TUN 的启动。
                cancelStartIfNotBlocking(app, ownerToken = ownershipToken)
                PersistentLog.append(
                    "INFO",
                        "[guard] rollback skipped stopping guard: not owned by this takeover " +
                        "(token=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)} currentOwner=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(currentOwner)}); " +
                        "revocation marker retained to block late start",
                )
                return revocationRecorded && probe(app).let { it.known && !it.blocking && !it.alive }
            }
            if (!revocationRecorded) return false
            val dispatched = runCatching {
                app.startService(Intent(app, GuardVpnService::class.java).setAction(ACTION_STOP_OWNED)
                    .putExtra(EXTRA_OWNER_TOKEN, ownershipToken)
                    .putExtra(EXTRA_REPLACEMENT_TUN_CONFIRMED, replacementTunConfirmed)) != null
            }.getOrDefault(false)
            if (!dispatched) return false
            val deadline = android.os.SystemClock.elapsedRealtime() + confirmTimeoutMs.coerceAtLeast(0L)
            do {
                if (probe(app).let { it.known && !it.blocking && !it.alive }) return true
                if (Looper.myLooper() == Looper.getMainLooper()) return false
                android.os.SystemClock.sleep(STOP_CONFIRM_POLL_MS)
            } while (android.os.SystemClock.elapsedRealtime() < deadline)
            return false
        }

        /** 26：marker 写失败后的明确 blocked 状态（给 UI/通知重试/停止入口用）。 */
        fun blockedReason(context: Context): String? = runCatching {
            val file = File(context.applicationContext?.filesDir ?: context.filesDir, BLOCKED_MARKER)
            if (file.isFile) file.readText().trim().ifEmpty { GuardRestorePolicy.BLOCKED_MARKER_WRITE_FAILED } else null
        }.getOrNull()

        /**
         * 用户主动停止代理时使用：强制停止守卫服务并确认 TUN 真消失（唯一允许恢复直连的路径之一）。
         * 返回 true = 已确认不再阻断（stopService 返回值已查 + isBlocking()==false + 守卫进程退出）。
         */
        fun stop(
            context: Context,
            recordUserStop: Boolean = true,
            confirmTimeoutMs: Long = STOP_CONFIRM_TIMEOUT_MS,
        ): Boolean {
            // 1.0.16 追加审计：用户停止必须写 restore-request disabled + 失效 generation + user-stop marker。
            // 1.0.16 第四轮追加审计：YuyVpnService 停止执行体里调用时传 recordUserStop=false——
            // 入口（onStartCommand ACTION_STOP / onRevoke）已同步写过 marker，这里重写会覆盖用户新 START
            // 刚清掉的 marker，把 stop→start 里的 START 误判成 user-stop 拒绝吞掉。
            if (recordUserStop) runCatching { ProcessRestart.recordUserStop(context) }
            val decision = GuardRestorePolicy.decideStop(
                GuardRestorePolicy.GuardStopReason.USER_STOP,
                generationValid = false,
                newTunEstablished = false,
            )
            if (decision != GuardRestorePolicy.GuardStopDecision.ALLOW) return false
            return stopInternal(
                context,
                "user-stop",
                confirmTimeoutMs = confirmTimeoutMs.coerceAtLeast(0L),
            ).confirmed
        }

        /**
         * 26：新引擎已建立 TUN 后停止守卫（必须带 generation 并确认新 TUN 已建立）。
         * 条件不满足时拒绝停止（保留守卫阻断，防止直连窗口）。
         */
        fun stopAfterNewTunEstablished(context: Context, generation: Long): StopResult =
            stopAfterSessionEstablished(context, generation, vpnMode = true, tunEstablished = true)

        /** 1.0.16 追加审计：会话成功建立后按模式停守卫；代理模式无 TUN 也必须停掉残留守卫防黑洞。 */
        fun stopAfterProxySessionStarted(context: Context, generation: Long): StopResult =
            stopAfterSessionEstablished(context, generation, vpnMode = false, tunEstablished = false)

        /**
         * 1.0.16 追加审计：代理模式切核前释放残留守卫。
         * 代理模式没有系统 TUN 会替换守卫；若把守卫留到进程重启，新代理内核连出站都会被黑洞丢弃。
         * 这不是用户停止，不写 user-stop marker / restore-request disabled。
         */
        fun stopForProxyModeSwitch(context: Context): Boolean {
            val decision = GuardRestorePolicy.decideStop(
                GuardRestorePolicy.GuardStopReason.PROXY_MODE_SWITCH,
                generationValid = true,
                newTunEstablished = false,
            )
            if (decision != GuardRestorePolicy.GuardStopDecision.ALLOW) {
                PersistentLog.append(
                    "ERROR",
                    "[guard] stop for proxy-mode switch denied by policy (reason=${GuardRestorePolicy.GuardStopReason.PROXY_MODE_SWITCH})",
                )
                return false
            }
            return stopInternal(context, "proxy-mode-switch").confirmed
        }

        fun stopAfterSessionEstablished(
            context: Context,
            generation: Long,
            vpnMode: Boolean,
            tunEstablished: Boolean,
        ): StopResult {
            val app = context.applicationContext ?: context
            val persisted = ProcessRestart.readSessionGeneration(context)
            val generationValid = GuardRestorePolicy.sessionGenerationValidForGuardStop(generation, persisted)
            val decision = GuardRestorePolicy.decideStopAfterSessionEstablished(
                vpnMode = vpnMode,
                generationValid = generationValid,
                newTunEstablished = tunEstablished,
            )
            if (decision != GuardRestorePolicy.GuardStopDecision.ALLOW) {
                val reason = GuardRestorePolicy.guardStopDeniedReason(
                    if (vpnMode) GuardRestorePolicy.GuardStopReason.NEW_TUN_ESTABLISHED
                    else GuardRestorePolicy.GuardStopReason.PROXY_SESSION_STARTED,
                    generationValid,
                    tunEstablished,
                )
                runCatching {
                    File((context.applicationContext ?: context).filesDir, BLOCKED_MARKER).writeText(reason)
                }
                PersistentLog.append(
                    "ERROR",
                    "[guard] stop after session established denied by policy (generation=$generation persisted=$persisted " +
                        "vpnMode=$vpnMode tun=$tunEstablished reason=$reason); guard keeps blocking",
                )
                // 策略拒绝也要实测守卫当前状态：可能系统已替换守卫（isBlocking=false / 进程已退出）。
                val blocking = runCatching { isBlocking(app) }.getOrDefault(true)
                val alive = runCatching { isGuardProcessAlive(app) }.getOrDefault(true)
                val markersDeleted = !guardMarkersPresent(app)
                if (!blocking && !alive) {
                    // 守卫实测已不存在：清掉刚写的 denied 原因，避免 UI 展示过期 blockedReason。
                    runCatching { File(app.filesDir, BLOCKED_MARKER).delete() }
                }
                return StopResult(
                    policyAllowed = false,
                    stopServiceReturned = false,
                    guardBlocking = blocking,
                    guardProcessAlive = alive,
                    markersDeleted = markersDeleted,
                )
            }
            return stopInternal(context, "session-established(vpnMode=$vpnMode,tun=$tunEstablished)")
        }

        /** 26：普通状态清理绝不允许停守卫（CLEANUP 永远 DENY），避免形成直连窗口。 */
        fun stopForCleanup(context: Context) {
            val decision = GuardRestorePolicy.decideStop(
                GuardRestorePolicy.GuardStopReason.CLEANUP,
                generationValid = false,
                newTunEstablished = false,
            )
            if (decision == GuardRestorePolicy.GuardStopDecision.ALLOW) {
                stopInternal(context, "cleanup")
            }
        }

        /**
         * 1.0.16 第七轮追加审计：onDestroy 排空 STOP 后的守卫停止确认（可能在主线程调用）。
         * stopService 是异步的：调用后立刻读 isBlocking/isGuardProcessAlive 往往仍为 true（旧实现恒报假 FAILED）。
         * 必须在有界时间内轮询到 :guard 进程/TUN 实测消失；返回最后一次实测的 (blocking, alive) 快照。
         */
        fun stopAndConfirmGoneForDestroy(
            context: Context,
            timeoutMs: Long = GuardStopConfirmPolicy.DESTROY_CONFIRM_TIMEOUT_MS,
            pollIntervalMs: Long = GuardStopConfirmPolicy.POLL_INTERVAL_MS,
        ): Pair<Boolean, Boolean> {
            val app = context.applicationContext ?: context
            var current = probe(app)
            var blocking = current.blocking
            var alive = current.alive
            if (GuardStopConfirmPolicy.confirmed(current)) return false to false
            // 1.0.16 第十轮：stop() 内部的退出确认轮询也要受总 timeoutMs 约束（不能先睡满 2s 再轮询）。
            val stopConfirmBudget = (timeoutMs.coerceAtLeast(0L) / 2L).coerceAtLeast(0L)
            runCatching {
                stop(app, recordUserStop = false, confirmTimeoutMs = stopConfirmBudget)
            }
            val remainingAfterStop = (timeoutMs - stopConfirmBudget).coerceAtLeast(0L)
            GuardStopConfirmPolicy.awaitConfirmed(
                timeoutMs = remainingAfterStop,
                pollIntervalMs = pollIntervalMs,
                nowMs = { System.currentTimeMillis() },
                sleepMs = { ms -> runCatching { Thread.sleep(ms) } },
                probe = {
                    current = probe(app)
                    blocking = current.blocking
                    alive = current.alive
                    GuardStopConfirmPolicy.confirmed(current)
                },
            )
            return blocking to alive
        }

        /**
         * 1.0.16 第八轮追加审计：普通销毁路径的守卫探测（只确认守卫是否仍存在，不主动停守卫——
         * 引擎/TUN 已停时停守卫会放行直连）。读不到状态按「仍存在」保守处理，不得据此报 STOPPED。
         */
        fun presenceForDestroy(context: Context): Pair<Boolean, Boolean> {
            val app = context.applicationContext ?: context
            // 1.0.16 第九轮：探测异常/读不到 → probe 已填保守值 true/true（仍存在/未确认）。
            return GuardStopConfirmPolicy.conservativePair(probe(app))
        }

        /**
         * 1.0.16 第二轮追加审计：停止守卫必须
         * 1) 查 context.stopService() 返回值（不得静默忽略）；
         * 2) 实测确认守卫 TUN 真消失：isBlocking()==false 且 guard-alive 锁已释放（守卫进程退出）；
         * 3) 只有确认后 confirmed 才为 true —— 调用方据此才允许把 UI 报成 STARTED。
         * 绝不提前删 marker：否则 isBlocking() 会立刻返回 false，把「marker 已删但 TUN 还在」误当已停止。
         */
        private fun stopInternal(
            context: Context,
            reason: String,
            confirmTimeoutMs: Long = STOP_CONFIRM_TIMEOUT_MS,
        ): StopResult {
            val app = context.applicationContext ?: context
            // 守卫本来就不在（无 marker 且无 guard-alive 锁）：实测确认不阻断，无需 stopService，也不记 WARN。
            val guardPresent = runCatching { isBlocking(app) || isGuardProcessAlive(app) }.getOrDefault(true)
            if (!guardPresent) {
                return StopResult(
                    policyAllowed = true,
                    stopServiceReturned = false,
                    guardBlocking = false,
                    guardProcessAlive = false,
                )
            }
            val stopReturned = runCatching {
                app.stopService(Intent(app, GuardVpnService::class.java))
            }.getOrDefault(false)
            val gone = awaitGuardGone(app, confirmTimeoutMs)
            val blocking = if (gone) false else runCatching { isBlocking(app) }.getOrDefault(true)
            val alive = if (gone) false else runCatching { isGuardProcessAlive(app) }.getOrDefault(true)
            // 1.0.16 第三轮追加审计：marker 删除与进程退出分别判定（不能只凭 marker 已删就返回成功）。
            val markersDeleted = !guardMarkersPresent(app)
            val result = StopResult(
                policyAllowed = true,
                stopServiceReturned = stopReturned,
                guardBlocking = blocking,
                guardProcessAlive = alive,
                markersDeleted = markersDeleted,
            )
            val onMainThread = Looper.myLooper() == Looper.getMainLooper()
            when {
                !result.confirmed && onMainThread -> PersistentLog.append(
                    "INFO",
                    "[guard] stop requested on main thread ($reason): stopService=$stopReturned blocking=$blocking " +
                        "alive=$alive markersDeleted=$markersDeleted; " +
                        "exit confirmation deferred (caller must verify before reporting STARTED/STOPPED)",
                )
                !result.confirmed -> PersistentLog.append(
                    "ERROR",
                    "[guard] stop not confirmed ($reason): stopService=$stopReturned blocking=$blocking " +
                        "alive=$alive markersDeleted=$markersDeleted; " +
                        "guard TUN may still block, MUST NOT report STARTED",
                )
                !stopReturned -> PersistentLog.append(
                    "WARN",
                    "[guard] stopService returned false but guard verified gone " +
                        "($reason: blocking=false alive=false markersDeleted=$markersDeleted)",
                )
                else -> PersistentLog.append(
                    "INFO",
                    "[guard] stop confirmed ($reason: blocking=false alive=false markersDeleted=$markersDeleted)",
                )
            }
            if (result.confirmed) runCatching { File(app.filesDir, BLOCKED_MARKER).delete() }
            return result
        }

        /** 等待守卫真消失（非主线程有限轮询；主线程绝不 sleep，防 ANR）。 */
        private fun awaitGuardGone(app: Context, timeoutMs: Long): Boolean {
            if (guardGoneOnce(app)) return true
            if (timeoutMs <= 0L || Looper.myLooper() == Looper.getMainLooper()) return false
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(STOP_CONFIRM_POLL_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return guardGoneOnce(app)
                }
                if (guardGoneOnce(app)) return true
            }
            return guardGoneOnce(app)
        }

        /**
         * 1.0.16 第三轮追加审计：守卫 marker 文件是否仍存在（与进程存活分别判定，不能只看 marker）。
         * 先调用 isBlocking()（无人持锁时会清理 stale marker）再读本函数。
         */
        private fun guardMarkersPresent(app: Context): Boolean = runCatching {
            File(app.filesDir, READY_MARKER).isFile || File(app.filesDir, BLOCKING_MARKER).isFile
        }.getOrDefault(true)

        private fun guardGoneOnce(app: Context): Boolean {
            val current = probe(app)
            val blocking = current.blocking
            val alive = current.alive
            val markersDeleted = !guardMarkersPresent(app)
            return GuardRestorePolicy.guardStopConfirmation(markersDeleted, blocking, alive) ==
                GuardRestorePolicy.GuardStopConfirmation.CONFIRMED
        }

        /** 1.0.16 第二轮追加审计：守卫停止结果（策略 + stopService 返回值 + 实测阻断/进程存活）。 */
        data class StopResult(
            val policyAllowed: Boolean,
            val stopServiceReturned: Boolean,
            val guardBlocking: Boolean,
            val guardProcessAlive: Boolean,
            /** 1.0.16 第三轮追加审计：marker 是否已删（与进程退出分开判定，单独为 true 不算确认）。 */
            val markersDeleted: Boolean = true,
        ) {
            val outcome: GuardRestorePolicy.GuardStopOutcome
                get() = GuardRestorePolicy.guardStopOutcome(
                    policyAllowed = policyAllowed,
                    stopServiceReturned = stopServiceReturned,
                    guardBlocking = guardBlocking,
                    guardProcessAlive = guardProcessAlive,
                    markersDeleted = markersDeleted,
                )

            val confirmation: GuardRestorePolicy.GuardStopConfirmation
                get() = GuardRestorePolicy.guardStopConfirmation(
                    markersDeleted = markersDeleted,
                    guardBlocking = guardBlocking,
                    guardProcessAlive = guardProcessAlive,
                )

            /** 只有确认守卫 TUN/进程真的消失才允许调用方把 UI 报成 STARTED。 */
            val confirmed: Boolean
                get() = GuardRestorePolicy.guardStopAllowsStarted(outcome) &&
                    GuardRestorePolicy.guardStopConfirmationAllowsStarted(confirmation)
        }

        /**
         * 取消尚未接管 TUN 的守卫启动。真正是否停止由 :guard 进程主线程串行判断：
         * 已建立 TUN（pfd != null）会忽略请求并继续阻断，避免检查/停止之间的竞态。
         */
        fun cancelStartIfNotBlocking(context: Context, ownerToken: String? = null) {
            val app = context.applicationContext ?: context
            if (isBlocking(app)) return
            runCatching {
                app.startService(
                    Intent(app, GuardVpnService::class.java)
                        .setAction(ACTION_STOP_IF_IDLE)
                        .apply { if (ownerToken != null) putExtra(EXTRA_OWNER_TOKEN, ownerToken) },
                )
            }.onFailure {
                PersistentLog.append("WARN", "[guard] cancel start request failed: ${it.javaClass.simpleName}")
            }
        }

        /**
         * 启动守卫 VPN 并等待其建立（阻塞，仅可在 IO 线程调用）。返回 true 表示黑洞 TUN 已生效。
         * 失败/超时不会触碰旧 VPN；调用方必须根据 false 保持旧连接或保留既有 TUN 阻断，不得直接放行。
         * 主线程调用时绝不 sleep（防 ANR）：只触发启动并立即按当前状态返回，后续守卫接管也仍是 fail-closed。
         */
        /** 确认本次 token 被守卫接受后的阻断，不接受其它轮次的遗留 marker。 */
        fun isOwnedBlockingConfirmed(context: Context, ownerToken: String?): Boolean {
            val app = context.applicationContext ?: context
            return GuardTakeoverOwnershipPolicy.startAllowed(ownerToken, readRevokedOwners(app)) &&
                (ownerToken == null || GuardTakeoverOwnershipPolicy.ownsGuard(ownerToken, readOwnerToken(app))) &&
                isBlockingConfirmed(app)
        }

        fun startAndWait(
            context: Context,
            timeoutMs: Long = 3000L,
            ownerToken: String? = null,
        ): Boolean {
            val app = context.applicationContext ?: context
            // 1.0.16 第二轮追加审计：用户已停止代理后，任何失败接管路径都不得再建守卫黑洞。
            if (GuardRestorePolicy.guardStartBlockedByUserStop(ProcessRestart.hasUserStopMarker(app))) {
                PersistentLog.append(
                    "WARN",
                    "[guard] startAndWait refused: user-stop marker present (no guard blackhole after user stop)",
                )
                return false
            }
            // 1.0.16 修正轮：已被回滚撤销的 token 不得再建守卫（迟到启动堵死）。
            if (!GuardTakeoverOwnershipPolicy.startAllowed(ownerToken, readRevokedOwners(app))) {
                PersistentLog.append(
                    "WARN",
                    "[guard] startAndWait refused: ownership token revoked (no guard blackhole after rollback)",
                )
                return false
            }
            // 1.0.16 第九轮：只有实测确认阻断才算接管成功（发起启动不算）。
            val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(0L)
            val dispatchHandler = Handler(Looper.getMainLooper())
            StartDispatchRetryDriver(schedule = { delayMs, retry ->
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    dispatchHandler.postDelayed({ retry() }, delayMs)
                } else {
                    // bounded 调用可能正在主线程 join；重试不能排回被 join 阻塞的主 Looper。
                    val remaining = (deadline - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                    try {
                        Thread.sleep(minOf(delayMs, remaining))
                        retry()
                        true
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        false
                    }
                }
            }).submit(
                dispatch = {
                    if (android.os.SystemClock.elapsedRealtime() > deadline ||
                        ProcessRestart.hasUserStopMarker(app) ||
                        !GuardTakeoverOwnershipPolicy.startAllowed(ownerToken, readRevokedOwners(app))
                    ) StartDispatchOutcome.STALE
                    else {
                        StartDispatchRetryDriver.serviceStart {
                            ContextCompat.startForegroundService(
                                app, Intent(app, GuardVpnService::class.java).setAction(ACTION_START)
                                    .apply { if (ownerToken != null) putExtra(EXTRA_OWNER_TOKEN, ownerToken) },
                            )
                        }
                    }
                },
                onExhausted = {
                    PersistentLog.append("ERROR", "[guard] START dispatch retries exhausted; takeover not confirmed")
                },
            )
            if (Looper.myLooper() == Looper.getMainLooper()) {
                PersistentLog.append("WARN", "[guard] startAndWait called on main thread; refusing to block (fail-closed)")
                return isOwnedBlockingConfirmed(app, ownerToken)
            }
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                if (isOwnedBlockingConfirmed(app, ownerToken)) return true
                try {
                    Thread.sleep(50L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return isOwnedBlockingConfirmed(app, ownerToken)
                }
            }
            return isOwnedBlockingConfirmed(app, ownerToken)
        }

        /**
         * 1.0.16 第九轮追加审计：有界等待守卫 TUN 真建立（可在主线程调用）。
         * 等待在独立工作线程完成（startAndWait 轮询实测 isBlockingConfirmed），调用方只做有界 join；
         * 返回 true 仅当实测确认守卫 TUN 已建立，绝不以「已发起启动」当作已接管。
         */
        fun startAndWaitBounded(
            context: Context,
            timeoutMs: Long = GuardTakeoverPolicy.CONFIRM_TIMEOUT_MS,
            ownerToken: String? = null,
        ): Boolean {
            val app = context.applicationContext ?: context
            if (GuardRestorePolicy.guardStartBlockedByUserStop(ProcessRestart.hasUserStopMarker(app))) {
                PersistentLog.append(
                    "WARN",
                    "[guard] startAndWaitBounded refused: user-stop marker present (no guard blackhole after user stop)",
                )
                return false
            }
            if (!GuardTakeoverOwnershipPolicy.startAllowed(ownerToken, readRevokedOwners(app))) {
                PersistentLog.append(
                    "WARN",
                    "[guard] startAndWaitBounded refused: ownership token revoked (no guard blackhole after rollback)",
                )
                return false
            }
            // 已阻断时不得早于撤销检查返回 true，否则已撤销/被拒绝的 token 仍会被门判为接管确认。
            val result = AtomicReference(false)
            val worker = Thread({
                result.set(startAndWait(app, timeoutMs, ownerToken))
            }, "yuybox-guard-start-wait")
            worker.isDaemon = true
            worker.start()
            val joined = runCatching {
                worker.join(timeoutMs.coerceAtLeast(0L) + GuardTakeoverPolicy.JOIN_GRACE_MS)
            }.isSuccess
            // join 超时/中断一律按未确认处理（fail-closed）。
            return joined && result.get() && isOwnedBlockingConfirmed(app, ownerToken)
        }
    }
}
