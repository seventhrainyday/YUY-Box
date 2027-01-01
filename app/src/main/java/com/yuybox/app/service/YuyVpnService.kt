package com.yuybox.app.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import com.yuybox.app.system.ForegroundRestoreGate
import com.yuybox.app.system.ForegroundRestoreSource
import com.yuybox.app.system.ProcessRestart
import com.yuybox.app.system.RestoreHandoffPolicy
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.yuybox.app.MainActivity
import com.yuybox.app.R
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.DefaultInterfaceListener
import com.yuybox.app.engine.Engine
import com.yuybox.app.logging.EngineTrace
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.engine.EngineEvent
import com.yuybox.app.engine.EngineHost
import com.yuybox.app.engine.EngineLogSeqGate
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.engine.EngineSession
import com.yuybox.app.engine.EngineTrafficTracker
import com.yuybox.app.engine.HostInterface
import com.yuybox.app.engine.HostInterfaceType
import com.yuybox.app.engine.HostNetwork
import com.yuybox.app.engine.LocalMixedPortPreflight
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.SocketOwner
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.util.ConfigFingerprint
import com.yuybox.app.util.ConfigHash
import com.yuybox.app.util.ProcFsSocketOwner
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.effectiveIpv6
import com.yuybox.app.system.EngineSwitchGuardPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference
import java.net.NetworkInterface as JavaNetworkInterface

/**
 * 代理前台服务：只负责 Android VpnService 生命周期/通知/前台状态、EngineHost 实现与会话编排。
 * 具体内核（libbox 等）由 EngineRegistry 按 active meta 选择，经 Engine 接口驱动；
 * 内核事件（日志/流量/分组/延迟/连接/TUN）由 handleEngineEvent 映射进 ServiceState，UI 不感知内核。
 */
class YuyVpnService : VpnService(), EngineHost {

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /**
     * 1.0.16 第十二轮追加审计：会话互斥锁改为进程级共享。
     * 旧服务实例的 onDestroy finalizer 持有该锁执行排空停止时，新实例无法同时接受/启动新会话
     * （检查后到 stopFlow 写状态之间不会被新会话插入）；新实例最终仍通过共享 generation/acceptSeq
     * 使旧 finalizer 的后续步骤 stale 跳过。
     */
    private val sessionMutex: Mutex = SessionGeneration.sharedSessionMutex()
    private val modeCycleMutex = Mutex()
    private val tunLock = Any()
    /**
     * 1.0.16 第十轮追加审计：TUN 归属与引擎身份的比较交换（与 currentEngine 替换共用 tunLock）。
     * 旧引擎线程先通过 isCurrent() 检查后被新引擎替换，也只能关闭自己拥有的 TUN，
     * 绝不可能关闭新引擎建立的 TUN。
     */
    private val tunOwnership = TunOwnershipGate(tunLock)
    /**
     * 1.0.16 第八轮追加审计 (a)：停止超时收尾与控制入口的代次判定/清 flag 必须原子。
     * onStartCommand(ACTION_STOP/onRevoke) 推进 generation 并置 stopInProgress=true 与
     * onStopWaitTimeout 判定「是否当前代次 + 清 flag」互斥，旧代次超时不可能清掉新停止的 flags。
     */
    /**
     * 1.0.16 第十二轮追加审计：控制状态锁改为进程级共享。
     * 旧服务实例的 onDestroy finalizer 与新实例的会话接受必须共用同一把锁，
     * 否则「isCurrent 校验 + 动作」之间仍可被新实例插入（generation/acceptSeq 已共享）。
     */
    private val controlStateLock: Any = SessionGeneration.sharedControlStateLock()

    /** 1.0.16 第四轮追加审计：所有控制命令（start/reload/stop/revoke）按到达顺序 FIFO 串行执行。 */
    private val controlQueue = SessionControlQueue()
    /**
     * 1.0.16 第十一轮追加审计：控制命令「acceptSeq 盖戳 + 入队」原子提交门。
     * 与 sessionAcceptSeq 递增共用 controlStateLock：盖戳与入队在同一个临界区内完成，
     * 命令自带的 acceptSeqAtSubmit（-1/调用方预置）一律被当前值覆盖，不允许绕过。
     */
    private val controlCommandStampGate: ControlCommandStampGate by lazy {
        ControlCommandStampGate(
            lock = controlStateLock,
            acceptSeq = { sessionAcceptSeq.get() },
            enqueue = { command -> controlQueue.submit(command) },
        )
    }
    /**
     * 1.0.16 第七/八/十轮追加审计：控制队列等待上限看门狗（出队超时的 START/RELOAD/CYCLE/STOP）。
     * 1.0.16 第九轮：启动改为原子单实例槽（并发 submit 不会启动双份看门狗）。
     * 1.0.16 第十轮：退出补查竞态修复（先释放槽再补查 pending，异常/取消路径同样补查），
     * 逻辑抽到可测的 [QueueDeadlineWatcher]。
     */
    private val queueDeadlineWatcher: QueueDeadlineWatcher by lazy {
        QueueDeadlineWatcher(
            scope = ioScope,
            queue = controlQueue,
            onExpired = { expired -> handleExpiredQueuedCommand(expired) },
            onError = { t ->
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "queue deadline watchdog failed: ${t.javaClass.simpleName}: ${t.message}",
                )
            },
        )
    }
    /**
     * 1.0.16 第八轮追加审计 (b)：停止超时后的延迟清理任务（真正停引擎/TUN/守卫，避免永久残留）。
     * 1.0.16 第九轮：调度改为原子单实例槽（同代次复用、旧代次取消替换、新会话接受时原子取消）。
     */
    private val stopTimeoutCleanupSlot = DelayedCleanupSlot()
    /**
     * 1.0.16 第十轮追加审计：stopFlow 失败后的自动重试单实例槽。
     * 同代次已有在途重试则复用（不重复调度）；旧代次替换；新会话接受/服务销毁时原子取消。
     */
    private val stopRetrySlot = DelayedCleanupSlot()
    /**
     * 1.0.16 第八轮追加审计 (a)(c)：新会话被接受的序号（在 [controlStateLock] 内递增）。
     * 看门狗线程上的超时收尾与消费者上的新 START 并发时，用序号判定「超时判定之后已有新会话被接受」，
     * 旧超时不得把新会话清 flag / 覆盖成 FAILED。
     */
    /**
     * 1.0.16 第十二轮追加审计：会话接受序号改为进程级共享，旧实例 finalizer 能感知新实例已接受会话。
     */
    private val sessionAcceptSeq: java.util.concurrent.atomic.AtomicLong =
        SessionGeneration.sharedAcceptSeq()
    /** 1.0.16 第十一轮：停止超时/队列拒绝的统一收尾（代次 + acceptSeq 复检、同会话不吞）。 */
    private val stopTimeoutFinalizer: StopTimeoutFinalizer by lazy {
        StopTimeoutFinalizer(object : StopTimeoutFinalizer.Host {
            override fun <T> withControlStateLock(block: () -> T): T = synchronized(controlStateLock, block)
            override fun currentGeneration(): Long = sessionGeneration.current()
            override fun currentAcceptSeq(): Long = sessionAcceptSeq.get()
            override fun advanceGeneration(): Long = advanceSessionGeneration()
            override fun currentStatus(): ConnectionStatus = ServiceState.status.value
            override fun setStatus(status: ConnectionStatus) { ServiceState.status.value = status }
            override fun setError(message: String) { ServiceState.error.value = LogRedactor.redact(message) }
            override fun setStopInProgress(value: Boolean) { stopInProgress = value }
            override fun setStopping(value: Boolean) { stopping = value }
            override fun log(level: Int, message: String) = serviceLog(level, message)
            override fun notifyStatus() { runCatching { notifyStatusNow() } }
            override fun stopCommandStaleReason(command: SessionControlCommand.Stop): String? =
                this@YuyVpnService.stopCommandStaleReason(command)
        })
    }
    /** 1.0.16 第十一轮：停止超时后的延迟清理驱动器（生产与测试共用）。 */
    private val stopTimeoutCleanupDriver: DelayedStopCleanupDriver by lazy {
        DelayedStopCleanupDriver(
            scope = ioScope,
            slot = stopTimeoutCleanupSlot,
            host = object : DelayedStopCleanupDriver.Host {
                override fun <T> withControlStateLock(block: () -> T): T = synchronized(controlStateLock, block)
                override fun currentGeneration(): Long = sessionGeneration.current()
                override fun currentAcceptSeq(): Long = sessionAcceptSeq.get()
                override fun currentStatus(): ConnectionStatus = ServiceState.status.value
                override fun isStopInProgress(): Boolean = stopInProgress
                override fun hasEngine(): Boolean = currentEngine != null
                override fun hasResidual(): Boolean {
                    // 探测异常/读不到按保守视为仍有残留（不得默认无残留）。
                    val guardBlocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true)
                    val guardAlive = runCatching { GuardVpnService.isGuardProcessAlive(applicationContext) }.getOrDefault(true)
                    return StopTimeoutRecoveryPolicy.hasResidual(
                        enginePresent = currentEngine != null,
                        tunPresent = tunPfd != null,
                        guardBlocking = guardBlocking,
                        guardAlive = guardAlive,
                    )
                }
                override suspend fun acquireSessionMutex(timeoutMs: Long): Boolean =
                    StopLockWaitPolicy.acquireWithin(sessionMutex, timeoutMs)
                override fun releaseSessionMutex() { sessionMutex.unlock() }
                override suspend fun runStopFlow(
                    stopGeneration: Long,
                    userStop: Boolean,
                    stopSelf: Boolean,
                    stopStartId: Int?,
                ): Boolean = stopFlow.run(
                    stopGeneration = stopGeneration,
                    userStop = StopIntentPolicy.effectiveUserStop(
                        userStop,
                        runCatching {
                            com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
                        }.getOrDefault(false),
                    ),
                    stopSelf = stopSelf,
                    stopStartId = stopStartId,
                )
                override fun setEngineStopConfirmed(confirmed: Boolean) {
                    ServiceState.engineStopConfirmed.value = confirmed
                }
                override fun setStatus(status: ConnectionStatus) { ServiceState.status.value = status }
                override fun setError(message: String) { ServiceState.error.value = LogRedactor.redact(message) }
                override fun log(level: Int, message: String) = serviceLog(level, message)
                override fun notifyStatus() { runCatching { notifyStatusNow() } }
                override fun attemptGuardTakeover(timeoutGeneration: Long, acceptSeqAtSchedule: Long): Boolean {
                    // 1.0.16 收尾轮：启动前/启动后都在锁内复检会话归属；启动后才发现被取代则立即停守卫回滚。
                    // 1.0.16 修正轮：接管期间系统替换旧 TUN 触发的 onRevoke 是本次接管的自推进，
                    // 必须用 matching takeover token 抑制它推进代次，否则启动后复检/旧停止会误判。

                    val outcome = guardTakeoverGate.takeover(
                            expectedGeneration = timeoutGeneration,
                            expectedAcceptSeq = acceptSeqAtSchedule,
                            startGuard = { ownershipToken ->
                                GuardVpnService.startAndWaitBounded(
                                    applicationContext,
                                    timeoutMs = GuardTakeoverPolicy.CONFIRM_TIMEOUT_MS,
                                    ownerToken = ownershipToken,
                                ) && GuardVpnService.isBlockingConfirmed(applicationContext)
                            },
                            rollbackGuard = { ownershipToken ->
                                rollbackGuardTakeover(ownershipToken, timeoutGeneration, acceptSeqAtSchedule)
                            },
                            log = { level, message -> serviceLog(level, message) },
                        )
                    return outcome == GuardTakeoverGate.Outcome.CONFIRMED
                }
            },
        )
    }
    /**
     * 1.0.16 收尾轮：守卫接管原子门（启动前锁内复检 → 启动守卫 → 启动后锁内复检 → 被取代则回滚停守卫）。
     * 延迟清理耗尽、onDestroy finalizer、引擎失败路径共用，避免「检查会话仍当前 → 启动守卫」之间
     * 被新会话取代后误建守卫黑洞新会话。
     */
    private val guardTakeoverGate: GuardTakeoverGate by lazy {
        GuardTakeoverGate(
            lock = controlStateLock,
            currentGeneration = { sessionGeneration.current() },
            currentAcceptSeq = { sessionAcceptSeq.get() },
            attemptStarted = { token, generation, acceptSeq ->
                registerGuardTakeover(token, generation, acceptSeq)
            },
            attemptFinished = { token -> guardTakeoverAttempts.finish(token) },
            confirmGuardOwnership = { token -> GuardVpnService.isOwnedBlockingConfirmed(applicationContext, token) },
        )
    }
    /** 最近一次 onStartCommand 的 startId（stopSelf(startId) 语义：新 START 送达后旧 stopSelf 不生效）。 */
    @Volatile
    private var lastStartCommandId: Int = 0
    /** 当前会话对应的 startId（onSessionFailure 收尾时用于判断是否已有更新的 START）。 */
    @Volatile
    private var sessionStartCommandId: Int = 0

    /** 引擎启动失败时服务层接管：先启动守卫 VPN，再清理/保留 TUN。 */
    @Volatile
    private var deferTunCloseForFailure: Boolean = false

    /** 正在由守卫 VPN 接管失败 TUN 时忽略 onRevoke 的 stopEverything，保留 FAILED/阻断状态。 */
    private val guardTakeoverAttempts = GuardTakeoverAttempts()
    /** pfd 身份变化才证明建立了替代 TUN；仅接受 START/保留旧 fd 不算。 */
    private val guardTakeoverTunAtStart = mutableMapOf<String, ParcelFileDescriptor?>()

    private fun registerGuardTakeover(token: String, generation: Long, acceptSeq: Long) {
        synchronized(controlStateLock) {
            guardTakeoverAttempts.begin(token, generation, acceptSeq)
            guardTakeoverTunAtStart.keys.removeAll {
                guardTakeoverAttempts.ownedAttempt(it, generation, acceptSeq) == null
            }
            guardTakeoverTunAtStart[token] = tunPfd
        }
    }

    /** 跳板直接启动 ACTION_START 自动恢复：等待服务给出终态后跳板才拉起 UI。 */
    private val trafficSplitTracker = TrafficSplitTracker()
    private val nodeTrafficAccumulator = NodeTrafficAccumulator()
    /** 当前引擎代次 token：服务在 start/reload/stop 时推进；旧代次 OutboundTraffic 一律丢弃。 */
    @Volatile
    private var currentEngineGeneration: Long = 0L

    /**
     * 1.0.16 第十一轮追加审计：pending restore 信号带 generation/target/requestToken，
     * 消费时必须校验归属（见 [com.yuybox.app.system.RestoreSignalPolicy]），无关失败不得误消费。
     */
    private val restoreSignalLock = Any()
    @Volatile
    private var pendingRestoreSignal: Boolean = false
    @Volatile
    private var pendingRestoreTarget: String? = null
    @Volatile
    private var pendingRestoreGeneration: Long = -1L
    @Volatile
    private var pendingRestoreRestartToken: String? = null
    @Volatile
    private var pendingRestoreStartId: Int = 0
    /** 正在处理中的 restore START 的 startId（0 表示当前没有 restore 控制命令在执行）。 */
    @Volatile
    private var restoreCommandInFlightStartId: Int = 0
    /**
     * 1.0.16 第十二轮：pending restore 执行期 TTL 看护。
     * 用主线程 Handler 而不是 ioScope（onDestroy 会 cancel ioScope），保证悬挂请求也能写终局。
     */
    private val restoreSignalHandler = Handler(Looper.getMainLooper())
    private val foregroundRestoreGate = ForegroundRestoreGate()
    private var pendingRestoreStartedAtMs: Long = 0L
    private var pendingRestoreTtlToken: Long = 0L

    @Volatile
    private var stopping = false
    /** 27：停止动作进行中（ACTION_STOP/stopEverything）：期间的 start/reload 必须返回明确拒绝结果并写终态。 */
    @Volatile
    private var stopInProgress = false
    /** 1.0.16 第十轮：服务正在销毁（onDestroy 已开始）——不再调度自动重试，收尾由 onDestroy 自己完成。 */
    @Volatile
    private var serviceDestroying = false
    /**
     * 1.0.16 第十三轮追加审计：onDestroy 后台收尾的绝对预算 deadline。
     * 预算耗尽后，引擎 host 线程迟到的 closeTun 回调也不得再关闭 TUN（fail-closed）。
     */
    @Volatile
    private var finalizeBudgetDeadlineMs: Long = Long.MAX_VALUE
    /** 22：会话状态迁移的单一 generation（停止先递增；start/reload 每阶段与提交前校验）。 */
    private val sessionGeneration: SessionGeneration by lazy {
        // 1.0.16 追加审计：新进程从持久化 generation 恢复（无记录时有效起始值 1），
        // 不能恒为 0（否则守卫 stopAfterNewTunEstablished 永远判 generation 无效）。
        // 1.0.16 第十二轮追加审计：进程级共享——同进程新服务实例推进后，旧实例 finalizer 也能感知。
        SessionGeneration.sharedFromPersisted(
            com.yuybox.app.system.ProcessRestart.readSessionGeneration(applicationContext),
        )
    }
    @Volatile
    private var foregroundStarted = false
    @Volatile
    private var currentConfig: String = ""
    @Volatile
    private var currentMeta: ActiveMeta = ActiveMeta.LEGACY
    @Volatile
    private var currentSettings: AppSettings = AppSettings()
    @Volatile
    private var currentEngine: Engine? = null
    /**
     * 1.0.16 第四轮追加审计 (c)：lanShare 通配监听未校验横幅的归属状态机。
     * 只接受当前引擎实例的 Warning（旧引擎事件不得设置新会话 banner），启动/重载成功后按当前引擎结果覆盖或清除。
     */
    private val lanShareBannerTracker = LanShareBannerTracker()
    @Volatile
    private var engineEventsJob: Job? = null
    /** 1.0.16 健康检查循环任务：绑定服务实例生命周期（onDestroy 取消，重建不双循环）。 */
    @Volatile
    private var nodeHealthLoopJob: Job? = null
    @Volatile
    private var tunPfd: ParcelFileDescriptor? = null
    @Volatile
    private var interfaceListener: DefaultInterfaceListener? = null
    @Volatile
    private var lastDefaultInterfaceKey: String = ""
    /** 通过 registerNetworkCallback(INTERNET & !VPN) 跟踪到的底层网络（按 Network hash 去重）。 */
    private val trackedNetworks = ConcurrentHashMap<Int, Network>()
    private val validatedNetworkKeys = ConcurrentHashMap.newKeySet<Int>()
    private val networkChangeListeners = CopyOnWriteArraySet<() -> Unit>()
    @Volatile
    private var currentConfigHash: String = ""
    @Volatile
    private var reloadDebounceJob: Job? = null
    @Volatile
    private var pendingReloadRequest: PendingReloadRequest? = null
    /** IPv6 AUTO 跟随：去抖计时任务（可被新回调取消）与串行重载请求队列（不被回调取消）。 */
    @Volatile
    private var ipv6AutoFollowDebounceJob: Job? = null
    private val ipv6AutoFollowPolicy = Ipv6AutoFollowPolicy()
    private val ipv6AutoFollowReloadRequests = Channel<Ipv6AutoFollowPolicy.Decision.Reload>(Channel.CONFLATED)
    @Volatile
    private var registeredInterfaceName: String = ""
    /** 跨内核切换/重载保持会话总流量连续（内核累计值回退时把旧值计入基线）。 */
    private val trafficTracker = EngineTrafficTracker()
    /** 内核日志 seq 高水位去重（重连重放不会产生重复行）。 */
    private val logSeqGate = EngineLogSeqGate()

    private val connectivity: ConnectivityManager by lazy {
        getSystemService(ConnectivityManager::class.java)
    }
    private val notificationManager: NotificationManager by lazy {
        getSystemService(NotificationManager::class.java)
    }
    private val powerManager: PowerManager by lazy {
        getSystemService(PowerManager::class.java)
    }
    /** 屏幕 ON/OFF 唤醒信号：让通知节奏循环立刻按新的屏幕状态重算间隔（不持 WakeLock）。 */
    private val screenStateWakeups = Channel<Unit>(Channel.CONFLATED)
    @Volatile
    private var screenStateRegistered = false
    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON, Intent.ACTION_SCREEN_OFF -> {
                    val screenOn = intent.action == Intent.ACTION_SCREEN_ON
                    serviceLog(
                        ServiceState.LEVEL_INFO,
                        "power: screen ${if (screenOn) "on" else "off"}; notification refresh cadence follows interactive state",
                    )
                    screenStateWakeups.trySend(Unit)
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            trackedNetworks[network.hashCode()] = network
            notifyNetworkChanged()
        }

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trackedNetworks[network.hashCode()] = network
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                validatedNetworkKeys += network.hashCode()
            } else {
                validatedNetworkKeys -= network.hashCode()
            }
            notifyNetworkChanged()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            // 全局 IPv6 地址的出现/消失可能只回调 LinkPropertiesChanged（地址变更不保证再次回调
            // onCapabilitiesChanged）；作为 AUTO 跟随的能力探测入口，单独触发评估。
            trackedNetworks[network.hashCode()] = network
            scheduleIpv6AutoFollowEvaluation()
        }

        override fun onLost(network: Network) {
            trackedNetworks.remove(network.hashCode())
            validatedNetworkKeys -= network.hashCode()
            notifyNetworkChanged()
        }
    }

    override fun onCreate() {
        super.onCreate()
        PersistentLog.append("INFO", "[vpn] onCreate pid=${android.os.Process.myPid()}")
        ProcessRestart.guardTakeovers.attach(
            this,
            begin = { token ->
                synchronized(controlStateLock) {
                    registerGuardTakeover(token, sessionGeneration.current(), sessionAcceptSeq.get())
                }
            },
            finish = { token -> guardTakeoverAttempts.finish(token) },
        )
        VpnSocketProtector.attach(this)
        YuyNotifications.createChannels(this)
        // 1.0.16 第四轮追加审计：控制命令单消费者（FIFO）。start/reload/stop/revoke 都从这里串行执行，
        // 不再各自 ioScope.launch 抢 sessionMutex（抢锁顺序不确定会造成 stop→start 交叉吞 START）。
        ioScope.launch {
            controlQueue.consumeWithAge { command, queuedAgeMs ->
                try {
                    handleControlCommand(command, queuedAgeMs)
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    serviceLog(
                        ServiceState.LEVEL_ERROR,
                        "control command failed (${command.source}): ${t.javaClass.simpleName}: ${t.message}",
                    )
                }
            }
        }
        // 屏幕 ON/OFF 广播：亮屏立即唤醒刷新循环恢复 1s 速度；不持 WakeLock，也不注册屏幕常亮。
        runCatching {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenStateReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenStateReceiver, screenFilter)
            }
            screenStateRegistered = true
        }.onFailure {
            Log.w(TAG, LogRedactor.redact("register screen state receiver failed: ${it.javaClass.simpleName}"))
        }
        // 直接监听非 VPN 的 INTERNET 底层网络（而不是默认网络——VPN 下默认网络是 tun 自身）。
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching { connectivity.registerNetworkCallback(request, networkCallback) }
        // IPv6 AUTO 跟随：串行执行网络能力变化后的重建与重载，不随下一次网络回调取消。
        ioScope.launch {
            for (request in ipv6AutoFollowReloadRequests) {
                runCatching { performIpv6AutoFollowReload(request) }
                    .onFailure {
                        ipv6AutoFollowPolicy.onReloadFailed()
                        val message = "IPv6 自动跟随重载失败：${it.javaClass.simpleName}: ${it.message.orEmpty()}；旧会话保持"
                        serviceLog(ServiceState.LEVEL_ERROR, message)
                        ServiceState.error.value = LogRedactor.redact(message)
                    }
            }
        }
        // 连接/重载进入 STARTED 后再评估一次：覆盖 STARTING 窗口内发生的网络能力变化。
        ioScope.launch {
            ServiceState.status.collect { status ->
                if (status == ConnectionStatus.STARTED) scheduleIpv6AutoFollowEvaluation()
            }
        }
        // 仅 STARTED 时周期刷新速度/总量通知：亮屏 1s，息屏 10s；其余状态挂起，不轮询。
        // 不持 WakeLock、不用 AlarmManager；息屏时不做 1s 级重建通知。屏幕 ON/OFF 广播会立刻
        // 唤醒本循环，因此亮屏后立即恢复 1s 实时速度。状态/节点/模式/错误变化由下方独立收集器立即刷新。
        ioScope.launch {
            val policy = NotificationRefreshPolicy(
                interactive = { runCatching { powerManager.isInteractive }.getOrDefault(true) },
            )
            NotificationRefreshDriver(policy).run(
                status = ServiceState.status,
                screenWakeups = screenStateWakeups,
                onIntervalChanged = { intervalMs ->
                    serviceLog(
                        ServiceState.LEVEL_INFO,
                        "power: notification refresh interval=${intervalMs}ms interactive=${policy.isInteractive()} (no wakelock)",
                    )
                },
                refresh = {
                    if (ServiceState.status.value == ConnectionStatus.STARTED) {
                        refreshTrafficSplit()
                        if (foregroundStarted && !stopping) {
                            runCatching {
                                notificationManager.notify(
                                    YuyNotifications.NOTIFICATION_ID,
                                    YuyNotifications.buildStatusNotification(this@YuyVpnService),
                                )
                            }
                        }
                    }
                },
            )
        }
        // 引擎/路由/绕过大陆/状态/节点/错误摘要变化时立即刷新通知（不等下一个速度 tick，息屏同样立即）。
        ioScope.launch {
            kotlinx.coroutines.flow.merge(
                ServiceState.status.map { Unit },
                ServiceState.connectedProfileName.map { Unit },
                ServiceState.connectedGroupName.map { Unit },
                ServiceState.engine.map { Unit },
                ServiceState.routeMode.map { Unit },
                ServiceState.bypassCn.map { Unit },
                ServiceState.error.map { Unit },
            ).conflate().collect {
                delay(100)
                refreshTrafficSplit()
                if (foregroundStarted && !stopping) {
                    runCatching {
                        notificationManager.notify(
                            YuyNotifications.NOTIFICATION_ID,
                            YuyNotifications.buildStatusNotification(this@YuyVpnService),
                        )
                    }
                }
            }
        }
        // 1.0.15 #1：单节点模式定时 URL 探活，连续失败自动切换同订阅/分组内延迟最低的可用节点。
        // 只在 STARTED 时工作；URL_TEST/CHAIN 组不接管；切换走现有 selectOutbound / build+reload 路径。
        // 1.0.16 健康循环绑服务生命周期：ensureNodeHealthLoop 保证同一服务实例只有一条循环（不双循环），
        // onDestroy 取消。
        ensureNodeHealthLoop()
        PersistentLog.append("INFO", "[vpn] onCreate complete pid=${android.os.Process.myPid()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_STOP && com.yuybox.app.root.RootRuntime.blocksVpn(this)) {
            startForegroundNow()
            val userInitiated = intent?.getBooleanExtra(ProcessRestart.EXTRA_USER_INITIATED, false) == true
            val rootCommandVersion = com.yuybox.app.root.RootRuntime.commands.version()
            ioScope.launch {
                val settings = (application as YuyBoxApp).settingsRepository.currentState().settings
                if (settings?.serviceMode?.isRoot == true && intent?.action in setOf(ACTION_START, ACTION_RELOAD) &&
                    (userInitiated || !ProcessRestart.hasUserStopMarker(this@YuyVpnService)) &&
                    rootCommandVersion == com.yuybox.app.root.RootRuntime.commands.version()) {
                    runCatching { com.yuybox.app.root.RootRuntime.dispatch(this@YuyVpnService, com.yuybox.app.root.RootTproxyService.START,
                        userInitiated) }
                }
                if (currentEngine == null && ServiceState.engineStopConfirmed.value &&
                    ServiceState.status.value == ConnectionStatus.STOPPED) stopSelf(startId)
            }
            PersistentLog.append("ERROR", "[ROOT] ROOT_ACTIVE_CONFLICT: VPN start/reload refused")
            return START_NOT_STICKY
        }
        // 1.0.16 第四轮追加审计：记录最新 startId（stopSelf(startId) 语义：之后再有新的 START 送达时，
        // 旧停止的 stopSelf 不再生效，排队 START 不会被 onDestroy 吞掉）。
        lastStartCommandId = startId
        val commandName = when (intent?.action) {
            ACTION_START -> "START"
            ACTION_STOP -> "STOP"
            ACTION_RELOAD -> "RELOAD"
            else -> "OTHER"
        }
        PersistentLog.append("INFO", "[vpn] onStartCommand pid=${android.os.Process.myPid()} action=$commandName startId=$startId flags=$flags restore=${intent?.getBooleanExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, false)}")
        when (intent?.action) {
            ACTION_STOP -> {
                // 22：停止先递增 session generation，使已入队的 start/reload 失效。
                val stopGeneration = synchronized(controlStateLock) {
                    stopInProgress = true
                    // 1.0.16 第三轮追加审计：停止请求携带发起时 generation；与 start/reload 走同一
                    // FIFO 控制队列串行，旧停止不会去杀新会话。
                    advanceSessionGeneration()
                }
                // 1.0.16 追加审计：用户停止写 restore-request disabled + 失效 generation + user-stop marker。
                val rootHandoff = intent.getBooleanExtra(EXTRA_ROOT_HANDOFF, false) &&
                    File(com.yuybox.app.root.RootRuntime.directory(this), "owned").exists()
                if (!rootHandoff) runCatching { com.yuybox.app.system.ProcessRestart.recordUserStop(applicationContext) }
                // 1.0.16 第十一轮：只终结「排在本次 STOP 之前」的恢复请求；STOP 之后才到达的新 START 由它自己写终态。
                signalRestoreFailedForStop("user-stop", startId)
                // 1.0.16 第四轮：走控制队列（FIFO），与随后到达的 ACTION_START 严格按到达顺序执行。
                submitStopCommand(
                    SessionControlCommand.Stop(
                        source = "ACTION_STOP",
                        stopGeneration = stopGeneration,
                        userStop = true,
                        stopStartId = startId,
                    ),
                )
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val requestGeneration = sessionGeneration.current()
                val restore = intent.getBooleanExtra(com.yuybox.app.system.ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, false)
                val userInitiated = intent.getBooleanExtra(
                    com.yuybox.app.system.ProcessRestart.EXTRA_USER_INITIATED,
                    false,
                )
                val userStopped = com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
                val restoreTarget = intent.getStringExtra(
                    com.yuybox.app.system.ProcessRestart.EXTRA_TARGET_ENGINE,
                )?.takeIf { it.isNotBlank() }
                val restoreRestartGeneration = intent.getStringExtra(
                    com.yuybox.app.system.ProcessRestart.EXTRA_RESTART_GENERATION,
                )?.takeIf { it.isNotBlank() }
                when (com.yuybox.app.system.GuardRestorePolicy.decideStartRequest(userStopped, userInitiated)) {
                    com.yuybox.app.system.GuardRestorePolicy.StartRequestGateDecision.REJECT_USER_STOP -> {
                        // 1.0.16 追加审计：跳板/看门狗/排队 START 在 user-stop 后不得复活连接。
                        // 只有显式用户发起（UI 连接/通知手动重试）才清除 user-stop 标记并继续。
                        rejectSessionRequestForUserStop("ACTION_START(restore=$restore)", requestGeneration)
                        return START_NOT_STICKY
                    }
                    com.yuybox.app.system.GuardRestorePolicy.StartRequestGateDecision.CLEAR_USER_STOP_AND_PROCEED -> {
                        // 1.0.16 第二轮追加审计：必须先清 user-stop 再处理 START（同一主线程顺序完成），
                        // 否则后面的 launchSession 复查 user-stop 会自我拒绝；且只有本次显式用户请求清除，
                        // 非用户发起的迟到 START 仍会被 decideStartRequest 拒绝，不会复活连接。
                        runCatching { com.yuybox.app.system.ProcessRestart.clearUserStopMarker(applicationContext) }
                        serviceLog(
                            ServiceState.LEVEL_INFO,
                            "user-initiated ACTION_START clears user-stop marker before processing START",
                        )
                    }
                    com.yuybox.app.system.GuardRestorePolicy.StartRequestGateDecision.PROCEED -> Unit
                }
                val origin = intent.getStringExtra(ProcessRestart.EXTRA_RESTORE_SOURCE)
                val foregroundSource = ForegroundRestoreSource.entries.firstOrNull { it.name == origin }
                if (restore) {
                    // 1.0.16 第十二/十三轮：跳板/看门狗携带的 restartToken 必须与磁盘当前令牌真实匹配，
                    // 且令牌带合法随机部分、未过期（TTL）。
                    // 显式用户发起的手动重试（通知「重试连接」）不带令牌，按新用户请求放行；
                    // 自动恢复拒绝空令牌、旧令牌或已取消请求，不能覆盖当前轮的状态。
                    if (!userInitiated) {
                        val recordedTrampolineGeneration =
                            com.yuybox.app.system.ProcessRestart.readTrampolineGeneration(applicationContext)
                        val request = RestoreHandoffPolicy.decodeRestoreRequest(
                            ProcessRestart.readRestoreRequestText(applicationContext),
                        )
                        val requestGenerationToken = request?.generation
                        val nowMs = System.currentTimeMillis()
                        if (request?.enabled != true || request.targetEngine != restoreTarget ||
                            !RestoreHandoffPolicy.restoreRestartTokenMatches(
                                recordedTrampolineGeneration,
                                requestGenerationToken,
                                restoreRestartGeneration,
                                nowMs,
                            )
                        ) {
                            val rejectReason =
                                if (com.yuybox.app.system.RestoreHandoffPolicy.isRestoreTokenExpired(
                                        restoreRestartGeneration,
                                        nowMs,
                                    )
                                ) {
                                    "expired-token"
                                } else {
                                    "stale-generation"
                                }
                            serviceLog(
                                ServiceState.LEVEL_WARN,
                                "auto-restore ACTION_START rejected: request disabled or target/token mismatch/expired " +
                                    "reason=$rejectReason " +
                                    "(incoming=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(restoreRestartGeneration)}, " +
                                    "recorded=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(recordedTrampolineGeneration)}, " +
                                    "request=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(requestGenerationToken)})",
                            )
                            // Rejection belongs to the incoming request, never the active round.
                            return START_NOT_STICKY
                        }
                        if (foregroundSource != null) {
                            val sentAt = intent.getLongExtra(ProcessRestart.EXTRA_RESTORE_SENT_AT, -1L)
                            val elapsed = if (sentAt >= 0) SystemClock.elapsedRealtime() - sentAt else -1L
                            val claimed = foregroundRestoreGate.claim(
                                restoreRestartGeneration.orEmpty(), ProcessRestart.readRestoreStatus(applicationContext),
                            )
                            serviceLog(
                                ServiceState.LEVEL_INFO,
                                "foreground restore source=$foregroundSource dispatchToServiceMs=$elapsed accepted=$claimed " +
                                    "token=${RestoreHandoffPolicy.tokenFingerprintForLog(restoreRestartGeneration)}",
                            )
                            if (!claimed) return START_NOT_STICKY
                        }
                    }
                    beginPendingRestore(
                        generation = requestGeneration,
                        target = restoreTarget,
                        restartToken = restoreRestartGeneration,
                        startId = startId,
                    )
                    if (restoreRestartGeneration != null) com.yuybox.app.system.ProcessRestart.writeRestoreStatus(
                        applicationContext,
                        com.yuybox.app.system.RestoreHandoffPolicy.STATUS_STARTING,
                        restoreRestartGeneration,
                    )
                    // 服务层先同步置 STARTING：UI 并发打开时不会把守卫阻断误报成 FAILED，也不会重复 startEngine。
                    if (ServiceState.status.value == ConnectionStatus.STOPPED || ServiceState.status.value == ConnectionStatus.FAILED) {
                        ServiceState.status.value = ConnectionStatus.STARTING
                        ServiceState.error.value = null
                    }
                    serviceLog(
                        ServiceState.LEVEL_INFO,
                        "auto-restore ACTION_START received target=${restoreTarget ?: "active"} " +
                            "generation=$requestGeneration restartToken=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(restoreRestartGeneration)}",
                    )
                }
                startForegroundNow()
                if (restore && foregroundSource != ForegroundRestoreSource.MAIN) {
                    // 主页自己补发时已经在前台，不再重复启动 Activity。
                    serviceLog(ServiceState.LEVEL_INFO, "auto-restore ack -> launching MainActivity immediately")
                    com.yuybox.app.system.ProcessRestart.launchMainActivity(this)
                }
                // 1.0.16 第四轮：进 FIFO 控制队列；与之前入队的 STOP 严格按到达顺序执行，
                // 不会因抢锁顺序把 START 吞掉或让 START 先跑后被 STOP 反杀。
                submitControlCommand(
                    SessionControlCommand.Start(
                        source = "ACTION_START",
                        requestGeneration = requestGeneration,
                        startId = startId,
                        userInitiated = userInitiated,
                        restore = restore,
                        restoreTarget = restoreTarget,
                        restartGeneration = restoreRestartGeneration,
                    ),
                )
            }
            ACTION_RELOAD -> {
                val requestGeneration = sessionGeneration.current()
                if (com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)) {
                    // 1.0.16 追加审计：断开后后台/排队 RELOAD 不得复活连接。
                    rejectSessionRequestForUserStop("ACTION_RELOAD", requestGeneration)
                    return START_NOT_STICKY
                }
                startForegroundNow()
                submitControlCommand(
                    SessionControlCommand.Reload(
                        source = "ACTION_RELOAD",
                        requestGeneration = requestGeneration,
                        startId = startId,
                    ),
                )
            }
            ACTION_CYCLE_MODE -> {
                startForegroundNow()
                // 1.0.16 第五轮追加审计：切模式不再 ioScope.launch 绕过控制队列，与 start/reload/stop 同队列串行。
                submitControlCommand(
                    SessionControlCommand.CycleMode(
                        source = "ACTION_CYCLE_MODE",
                        requestGeneration = sessionGeneration.current(),
                    ),
                )
            }
            null -> {
                // 系统重建服务（START_STICKY）：有上次配置则尝试恢复连接（已在运行则热重载）。
                val requestGeneration = sessionGeneration.current()
                if (com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)) {
                    rejectSessionRequestForUserStop("SYSTEM_RESTART", requestGeneration)
                    return START_NOT_STICKY
                }
                startForegroundNow()
                submitControlCommand(
                    SessionControlCommand.Start(
                        source = "SYSTEM_RESTART",
                        requestGeneration = requestGeneration,
                        startId = startId,
                        userInitiated = false,
                    ),
                )
            }
            else -> {
                // 未知 action 一律忽略，避免被外部/历史广播触发额外会话。
                serviceLog(ServiceState.LEVEL_WARN, "ignored unknown service action: ${intent?.action}")
                return START_STICKY
            }
        }
        return START_STICKY
    }

    /**
     * 1.0.16 第四轮追加审计：控制队列单消费者入口（服务侧控制流唯一串行点）。
     * 1.0.16 第七轮追加审计：[queuedAgeMs] 是命令在队列里的排队时长，STOP 的等锁预算要扣掉它。
     */
    private suspend fun handleControlCommand(command: SessionControlCommand, queuedAgeMs: Long = 0L) {
        // 1.0.16 第八轮追加审计 (d)：START/RELOAD/CYCLE/STOP 的排队等待都有上限（不只 STOP）。
        // 看门狗之外的兜底：消费者真正取到时若已超过上限，同样按排队超时出队处理，不再执行。
        if (queuedAgeMs >= StopLockWaitPolicy.MAX_WAIT_MS) {
            handleConsumedExpiredCommand(command, queuedAgeMs)
            return
        }
        when (command) {
            is SessionControlCommand.Start -> {
                sessionStartCommandId = command.startId
                if (command.restore) restoreCommandInFlightStartId = command.startId
                try {
                    launchSession(
                        source = command.source,
                        requestGeneration = command.requestGeneration,
                        acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                        restore = command.restore,
                        restoreTarget = command.restoreTarget,
                    )
                } catch (t: Throwable) {
                    // 任何未预期异常都必须写出 auto-restore 终态，不能让跳板/UI 永远等不到 started|failed。
                    serviceLog(
                        ServiceState.LEVEL_ERROR,
                        "${command.source} session failed: ${t.javaClass.simpleName}: ${t.message}",
                    )
                    // 1.0.16 第十一轮：只有 restore START 的异常才能消费本轮恢复信号。
                    if (command.restore) {
                        signalRestoreFailed(
                            "action-start-exception",
                            generation = command.requestGeneration,
                            target = command.restoreTarget,
                            startId = command.startId,
                            restartToken = command.restartGeneration,
                        )
                    }
                } finally {
                    // 1.0.16 第十一轮：任何提前 return/preserve 路径都在这里兜底写终态，pending 不悬挂。
                    try {
                        finalizeRestoreAfterStartCommand(command)
                    } finally {
                        if (command.restore && restoreCommandInFlightStartId == command.startId) {
                            restoreCommandInFlightStartId = 0
                        }
                    }
                }
            }
            is SessionControlCommand.Reload -> {
                if (command.requestGeneration != sessionGeneration.current()) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "reload command discarded: stale generation=${command.requestGeneration} " +
                            "current=${sessionGeneration.current()} source=${command.source}",
                    )
                    return
                }
                sessionStartCommandId = command.startId
                requestReload(source = command.source, requestGeneration = command.requestGeneration)
            }
            is SessionControlCommand.CycleMode -> {
                if (command.requestGeneration != sessionGeneration.current()) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "cycle-mode command discarded: stale generation=${command.requestGeneration} " +
                            "current=${sessionGeneration.current()} source=${command.source}",
                    )
                    return
                }
                cycleRouteMode(command.requestGeneration)
            }
            is SessionControlCommand.Stop -> {
                // 1.0.16 第七轮：STOP 总排队等待受 MAX_WAIT_MS 上限约束（排队时间 + 等锁时间）。
                executeStopCommand(
                    command,
                    stopSelf = true,
                    waitMs = StopLockWaitPolicy.remainingWaitMs(queuedAgeMs),
                )
            }
        }
    }

    /**
     * 1.0.16 第十一轮追加审计：restore START 控制命令的兜底终态。
     * launchSession 内部有大量提前 return/preserve 分支；命令处理结束时若 pending 仍属于本轮
     * 且没有任何路径写终态，则按当前状态补写 started/failed，绝不让跳板/看门狗等到死。
     */
    private fun finalizeRestoreAfterStartCommand(command: SessionControlCommand.Start) {
        if (!command.restore) return
        val pendingGeneration = synchronized(restoreSignalLock) {
            if (!pendingRestoreSignal) return
            pendingRestoreGeneration
        }
        val pendingStartId = synchronized(restoreSignalLock) { pendingRestoreStartId }
        if (pendingGeneration != command.requestGeneration || pendingStartId != command.startId) {
            // pending 已被更新一轮 restore 取代：本轮不得写终态覆盖新请求。
            return
        }
        if (com.yuybox.app.system.ProcessRestart.isRestartInFlight()) {
            // 服务层再次切内核触发进程重启交接：旧服务即将销毁，由 onDestroy/新进程写终态。
            serviceLog(
                ServiceState.LEVEL_WARN,
                "restore terminal deferred: process restart handoff in flight " +
                    "(generation=${command.requestGeneration}); destroy/new generation owns terminal",
            )
            return
        }
        val healthyStarted = ServiceState.status.value == ConnectionStatus.STARTED && currentEngine != null
        val status = com.yuybox.app.system.RestoreSignalPolicy.terminalStatusForEarlyReturn(healthyStarted)
        if (com.yuybox.app.system.RestoreHandoffPolicy.isFailedStatus(status)) {
            val reason = status.removePrefix(
                com.yuybox.app.system.RestoreHandoffPolicy.STATUS_FAILED + ":",
            )
            serviceLog(
                ServiceState.LEVEL_WARN,
                "restore START returned without terminal; writing failed ($reason) " +
                    "(generation=${command.requestGeneration})",
            )
            signalRestoreFailed(
                reason,
                generation = command.requestGeneration,
                target = command.restoreTarget,
                startId = command.startId,
                restartToken = command.restartGeneration,
            )
        } else {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "restore START returned with healthy STARTED session; writing started " +
                    "(generation=${command.requestGeneration})",
            )
            signalRestoreStarted(
                generation = command.requestGeneration,
                target = command.restoreTarget,
                startId = command.startId,
                restartToken = command.restartGeneration,
            )
        }
    }

    /**
     * 1.0.16 第五轮追加审计：停止命令统一执行入口（控制队列消费者与 onDestroy 排空共用）。
     * EngineEvent.StopRequested 在提交时捕获引擎身份 + 会话代次 + 引擎代次，执行前必须全部仍是当前值；
     * 旧代次/旧引擎/同引擎跨 reload 的迟到事件只记日志，绝不触碰新会话。
     * 1.0.16 第六轮：拿到 sessionMutex 后还会再校验一次（提交时校验到执行前之间仍可能换代/换引擎）。
     */
    private suspend fun executeStopCommand(
        command: SessionControlCommand.Stop,
        stopSelf: Boolean,
        waitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS,
        /** 1.0.16 第十一轮：本次停止可用的总预算（onDestroy finalizer 传入剩余预算）；默认不额外限制。 */
        budgetMs: Long = Long.MAX_VALUE,
        /**
         * 1.0.16 第十二轮追加审计：onDestroy finalizer 排空路径传 true。
         * 1) StopRequested（stopGeneration == null）固化当前代次、不推进代次，避免把 finalizer
         *    自己判成过期、进而吞掉守卫确认/引擎收尾/尾随 START 重派；
         * 2) 等锁超时不再走 StopTimeoutFinalizer 写状态（finalizer 自己的硬预算/守卫决定状态）。
         */
        finalizerDrain: Boolean = false,
    ): Boolean {
        // 1.0.16 第十三轮追加审计：本次停止可用的绝对预算 deadline（含等锁与 stopFlow），
        // 用于执行完成后的 postError 回写复检——预算耗尽后不得再写 error。
        val budgetDeadlineMs = ServiceDestroyPolicy.budgetDeadlineMs(budgetMs, SystemClock.elapsedRealtime())
        // finalizer 排空 StopRequested 时把 null 代次固化为 expectedGeneration/当前代次（不推进）。
        val effectiveCommand = if (finalizerDrain && command.stopGeneration == null) {
            command.copy(stopGeneration = command.expectedGeneration ?: sessionGeneration.current())
        } else {
            command
        }
        val staleReason = stopCommandStaleReason(effectiveCommand)
        if (staleReason != null) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "stale ${effectiveCommand.source} ignored: $staleReason " +
                    "(expectedGeneration=${effectiveCommand.expectedGeneration} current=${sessionGeneration.current()}, " +
                    "expectedEngineGeneration=${effectiveCommand.expectedEngineGeneration} " +
                    "currentEngineGeneration=${currentEngine?.generation})",
            )
            return false
        }
        val handled = stopEverything(
            command = effectiveCommand,
            stopSelf = stopSelf,
            waitMs = waitMs,
            budgetMs = budgetMs,
            finalizerDrain = finalizerDrain,
            insideLockStale = {
                stopCommandStaleReason(effectiveCommand)?.let { reason ->
                    "stale ${effectiveCommand.source} ignored inside sessionMutex: $reason " +
                        "(expectedGeneration=${effectiveCommand.expectedGeneration} current=${sessionGeneration.current()}, " +
                        "expectedEngineGeneration=${effectiveCommand.expectedEngineGeneration} " +
                        "currentEngineGeneration=${currentEngine?.generation})"
                }
            },
        )
        val postError = effectiveCommand.postErrorMessage
        // 1.0.16 第十一轮：写 postError 前复核命令所属会话仍为当前会话（旧停止不得污染新会话 error）。
        // 1.0.16 第十三轮：同时复核预算——等待/清理耗尽预算后不得再回写 error。
        if (handled && postError != null) {
            val remainingBudgetMs = if (budgetDeadlineMs == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                ServiceDestroyPolicy.remainingBudgetMs(budgetDeadlineMs, SystemClock.elapsedRealtime())
            }
            if (InnerSideEffectBudgetPolicy.shouldWritePostError(
                    handled = true,
                    hasPostError = true,
                    stillCurrent = stopCommandStillCurrent(effectiveCommand),
                    remainingBudgetMs = remainingBudgetMs,
                )
            ) {
                ServiceState.error.value = postError
            } else if (!InnerSideEffectBudgetPolicy.allows(remainingBudgetMs)) {
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    FinalizeDestroyPolicy.budgetExhaustedMessage("stopPostError"),
                )
            }
        }
        return handled
    }

    /**
     * 1.0.16 第十一轮追加审计：停止命令执行完成后是否仍属于当前会话。
     * 代次已前进（新停止/新会话）或同代次已有新会话被接受（acceptSeq 前进）→ false。
     */
    private fun stopCommandStillCurrent(command: SessionControlCommand.Stop): Boolean {
        val currentGeneration = sessionGeneration.current()
        val generationOk = command.stopGeneration?.let { it == currentGeneration }
            ?: (command.expectedGeneration == null || command.expectedGeneration == currentGeneration)
        val acceptOk = command.acceptSeqAtSubmit < 0L || command.acceptSeqAtSubmit == sessionAcceptSeq.get()
        return generationOk && acceptOk
    }

    /**
     * 1.0.16 第四/八轮追加审计：所有控制命令统一入队入口。
     * (e) 队列满时明确拒绝并写错误（不静默丢命令）；接受则启动排队等待上限看门狗。
     */
    private fun submitControlCommand(command: SessionControlCommand): Boolean {
        // 1.0.16 第八轮 (a) + 第十轮：所有控制命令（START/RELOAD/CYCLE/STOP）都记录提交时的
        // 新会话接受序号（同代次下新 START 不推进 generation，仅靠代次挡不住旧停止超时清
        // 新会话 flags/状态）；acceptSeq 与代次推进共用 controlStateLock，提交时在锁内捕获快照。
        // 1.0.16 第十一轮：盖戳 + 入队必须在同一把锁内原子完成，且预置 acceptSeq 一律被覆盖。
        val result = controlCommandStampGate.submit(command)
        if (result.accepted) {
            ensureQueueDeadlineWatch()
            return true
        }
        onControlQueueRejected(result.command)
        return false
    }

    private fun submitStopCommand(command: SessionControlCommand.Stop): Boolean = submitControlCommand(command)

    private fun onControlQueueRejected(command: SessionControlCommand) {
        val message = ControlQueuePolicy.rejectedMessage(command.source)
        serviceLog(ServiceState.LEVEL_ERROR, message)
        when (command) {
            is SessionControlCommand.Stop -> onStopRejected(command, message)
            is SessionControlCommand.Start -> {
                // 1.0.16 第九轮 + 第十轮：队列满拒绝的副作用必须先做代次 + acceptSeq + 健康复检；
                // restore/trampoline START 在入口已把状态写成 STARTING，被拒绝必须写明确终态 FAILED
                // （不能永远停在 STARTING）；其他来源且当前为 STARTED/STARTING 的会话保留不动。
                val applied = synchronized(controlStateLock) {
                    val action = QueueRejectionSideEffectPolicy.decideStartTerminal(
                        isRestoreStart = command.restore,
                        requestGeneration = command.requestGeneration,
                        currentGeneration = sessionGeneration.current(),
                        acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                        currentAcceptSeq = sessionAcceptSeq.get(),
                        status = ServiceState.status.value,
                    )
                    if (action != QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED) {
                        false
                    } else {
                        ServiceState.status.value = QueueRejectionSideEffectPolicy.startTerminalStatus()
                        ServiceState.error.value = LogRedactor.redact(message)
                        true
                    }
                }
                if (applied) {
                    // 1.0.16 第十一轮：只有 restore START 才能消费本轮恢复信号。
                    if (command.restore) {
                        signalRestoreFailed(
                            "control-queue-full",
                            generation = command.requestGeneration,
                            target = command.restoreTarget,
                            startId = command.startId,
                        )
                    }
                } else {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        QueueRejectionSideEffectPolicy.preservedMessage(
                            command.source,
                            ServiceState.status.value,
                            command.requestGeneration,
                            sessionGeneration.current(),
                        ),
                    )
                    // 1.0.16 第十一轮：队列拒绝但保留当前会话（健康 STARTED/在途 STARTING/旧代次）：
                    // restore START 同样必须写终态，不能留下 pending 悬挂。
                    if (command.restore) {
                        finalizePreservedRestore(
                            source = command.source,
                            generation = command.requestGeneration,
                            target = command.restoreTarget,
                            startId = command.startId,
                        )
                    }
                }
            }
            is SessionControlCommand.Reload, is SessionControlCommand.CycleMode -> {
                val requestGeneration = when (command) {
                    is SessionControlCommand.Reload -> command.requestGeneration
                    is SessionControlCommand.CycleMode -> command.requestGeneration
                    else -> 0L
                }
                val applied = synchronized(controlStateLock) {
                    if (!QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                            requestGeneration = requestGeneration,
                            currentGeneration = sessionGeneration.current(),
                            acceptSeqAtSubmit = command.acceptSeqAtSubmit,
                            currentAcceptSeq = sessionAcceptSeq.get(),
                            status = ServiceState.status.value,
                        )
                    ) {
                        false
                    } else {
                        ServiceState.error.value = LogRedactor.redact(message)
                        true
                    }
                }
                if (!applied) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        QueueRejectionSideEffectPolicy.preservedMessage(
                            command.source,
                            ServiceState.status.value,
                            requestGeneration,
                            sessionGeneration.current(),
                        ),
                    )
                }
            }
        }
        runCatching { notifyStatusNow() }
    }

    private fun onStopRejected(command: SessionControlCommand.Stop, message: String) {
        val applied = applyStopTimeout(command, message) ?: return
        scheduleStopTimeoutCleanup(command, applied.first, applied.second)
    }

    /**
     * 1.0.16 第九轮追加审计：停止队列满拒绝 / 等锁超时 / 排队超时的统一收尾。
     * - 代次 + acceptSeq 复检必须在 [controlStateLock] 内完成（StopRequested 的 stopGeneration==null
     *   先复检 expectedGeneration + acceptSeq 再推进 generation，旧超时不许自己变成当前代次）；
     * - 1.0.16 第十二轮：acceptSeq 已知且已前进的新会话由 decideTimeout 直接判 stale 丢弃（保留新会话），
     *   同会话（acceptSeq 相等）或无法判定（< 0）必须写 FAILED/error 并安排真正停引擎；
     * - 返回 (timeoutGeneration, acceptSeqAtTimeout) 供延迟清理比对；null 表示 stale。
     */
    private fun applyStopTimeout(
        command: SessionControlCommand.Stop,
        message: String,
    ): Pair<Long, Long>? = when (val outcome = stopTimeoutFinalizer.apply(command, message)) {
        is StopTimeoutFinalizer.Outcome.Applied -> outcome.timeoutGeneration to outcome.acceptSeqAtTimeout
        else -> null
    }

    /**
     * 1.0.16 第七/八轮追加审计：控制队列「排队等待上限」看门狗。
     * 单消费者被前一条命令（例如挂起的 reload/start）卡住时，排在后面的
     * STOP/START/RELOAD/CYCLE 不能永远留在队列里：超过 [StopLockWaitPolicy.MAX_WAIT_MS]
     * 仍未执行就出队并按各自的超时收尾，后续命令才能继续。
     * 1.0.16 第九轮：启动走原子单实例槽（并发 submit 不会启动双份看门狗）。
     */
    private fun ensureQueueDeadlineWatch() {
        queueDeadlineWatcher.ensure()
    }

    /**
     * 1.0.16 第八轮追加审计 (d)：消费者真正取到一条已超过排队上限的命令时，STOP 也要按「排队时间已耗尽」收尾
     * （与看门狗 [handleExpiredQueuedCommand] 同一语义），不能把 0ms 预算交给 stopEverything 后再走一遍等锁超时。
     */
    private fun handleConsumedExpiredCommand(command: SessionControlCommand, queuedAgeMs: Long) {
        handleExpiredQueuedCommand(SessionControlQueue.ExpiredCommand(command, queuedAgeMs))
    }

    /** 1.0.16 第八轮追加审计 (d)：排队超时的统一处理（START/RELOAD/CYCLE/STOP 共用看门狗）。 */
    private fun handleExpiredQueuedCommand(expired: SessionControlQueue.ExpiredCommand) {
        val command = expired.command
        val waitedMs = expired.waitedMs
        serviceLog(
            ServiceState.LEVEL_WARN,
            ControlQueuePolicy.queueWaitExpiredMessage(command.source, waitedMs),
        )
        // 1.0.16 第十一轮追加审计：单条过期命令的处理异常不得向外抛（否则会中断看门狗批次/
        // 消费者循环，丢掉同批其余命令或后续控制命令）；这里兜底记录后继续。
        try {
            when (command) {
                is SessionControlCommand.Stop -> onStopWaitTimeout(command, waitedMs)
                is SessionControlCommand.Start -> {
                    if (command.requestGeneration != sessionGeneration.current()) {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "queued START expired but generation already stale: request=${command.requestGeneration} " +
                                "current=${sessionGeneration.current()} source=${command.source}",
                        )
                        // 1.0.16 第十一轮：restore START 排队超时且代次已变也必须写 failed 终态。
                        if (command.restore) {
                            signalRestoreFailed(
                                "stale-generation",
                                generation = command.requestGeneration,
                                target = command.restoreTarget,
                                startId = command.startId,
                            )
                        }
                        return
                    }
                onStartWaitTimeout(
                    command.source,
                    waitedMs,
                    command.requestGeneration,
                    command.acceptSeqAtSubmit,
                    command.restore,
                    command.restoreTarget,
                    command.startId,
                )
                }
                is SessionControlCommand.Reload -> {
                    if (command.requestGeneration != sessionGeneration.current()) return
                    onNonStartCommandQueueTimeout(
                        command.source,
                        waitedMs,
                        command.requestGeneration,
                        command.acceptSeqAtSubmit,
                    )
                }
                is SessionControlCommand.CycleMode -> {
                    if (command.requestGeneration != sessionGeneration.current()) return
                    onNonStartCommandQueueTimeout(
                        command.source,
                        waitedMs,
                        command.requestGeneration,
                        command.acceptSeqAtSubmit,
                    )
                }
            }
        } catch (ce: kotlinx.coroutines.CancellationException) {
            throw ce
        } catch (t: Throwable) {
            serviceLog(
                ServiceState.LEVEL_ERROR,
                "expired control command handling failed: source=${command.source} " +
                    "${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    /**
     * 1.0.16 第八轮追加审计 (d)：RELOAD/CYCLE 排队超时的收尾。
     * 会话已是健康 STARTED 时不得用排队超时错误覆盖健康会话；否则写明确可重试错误。
     * 1.0.16 第九轮：写 error 前在 controlStateLock 内复检代次 + acceptSeq + 健康状态
     * （STARTED/STARTING 在途会话不得被覆盖，旧代次命令不得污染当前会话）。
     */
    private fun onNonStartCommandQueueTimeout(
        source: String,
        waitedMs: Long,
        requestGeneration: Long?,
        acceptSeqAtSubmit: Long = -1L,
    ) {
        if (isHealthyStartedNow()) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                StartLockWaitPolicy.preservedHealthySessionMessage(source, waitedMs),
            )
            return
        }
        val message = ControlQueuePolicy.queueWaitExpiredMessage(source, waitedMs)
        val applied = synchronized(controlStateLock) {
            if (!QueueRejectionSideEffectPolicy.shouldWriteStatusAndError(
                    requestGeneration = requestGeneration,
                    currentGeneration = sessionGeneration.current(),
                    acceptSeqAtSubmit = acceptSeqAtSubmit,
                    currentAcceptSeq = sessionAcceptSeq.get(),
                    status = ServiceState.status.value,
                )
            ) {
                false
            } else {
                ServiceState.error.value = LogRedactor.redact(message)
                true
            }
        }
        if (applied) {
            serviceLog(ServiceState.LEVEL_ERROR, message)
            runCatching { notifyStatusNow() }
        } else {
            serviceLog(
                ServiceState.LEVEL_WARN,
                QueueRejectionSideEffectPolicy.preservedMessage(
                    source,
                    ServiceState.status.value,
                    requestGeneration,
                    sessionGeneration.current(),
                ),
            )
        }
    }

    /**
     * 1.0.16 第七/八轮追加审计：停止等锁/排队超时的统一收尾。
     * (a) 只有当前代次+同 acceptSeq 才清 stopInProgress/stopping；同代次新会话已接受（acceptSeq 前进）
     *     时整条超时收尾判 stale 丢弃，同一会话（或无法判定）必须写 FAILED + error；
     * (b) 超时后安排延迟清理真正停引擎/TUN/守卫（见 [scheduleStopTimeoutCleanup]）。
     */
    private fun onStopWaitTimeout(command: SessionControlCommand.Stop, waitMs: Long) {
        val applied = applyStopTimeout(command, StopLockWaitPolicy.timeoutMessage(command.source, waitMs)) ?: return
        scheduleStopTimeoutCleanup(command, applied.first, applied.second)
    }

    /**
     * 1.0.16 第八轮追加审计 (b)：停止超时后的延迟清理。
     * 被超时打断的 STOP 并没有真正执行 stopFlow；这里在延迟后重试拿 sessionMutex 并真正执行停止，
     * 清理引擎/TUN/守卫。代次已前进或确认是新会话（acceptSeq 已前进）时才跳过（绝不停掉新会话）；
     * 同一会话（acceptSeq 相等）即使健康 STARTED 也必须真正停止（1.0.16 第十轮）。
     * 1.0.16 第九轮：
     * - [acceptSeqAtSchedule] 由调用方在 [controlStateLock] 内捕获并传入，调度本身走原子单实例槽；
     * - 清理执行时在 [controlStateLock] 内同时比对代次与 acceptSeq，绝不停掉调度后新接受的会话。
     */
    private fun scheduleStopTimeoutCleanup(
        command: SessionControlCommand.Stop,
        timeoutGeneration: Long,
        acceptSeqAtSchedule: Long,
    ) {
        // 1.0.16 第十一轮：延迟清理抽到 [DelayedStopCleanupDriver]（生产与测试共用同一实现），
        // 这里只注入服务的 Android 侧状态/锁/stopFlow。
        stopTimeoutCleanupDriver.schedule(command, timeoutGeneration, acceptSeqAtSchedule)
    }

    /**
     * 1.0.16 第十轮追加审计：stopFlow 失败后的自动重试（真正调度，不只是返回文案）。
     * - 有界次数/间隔（[StopFlowRetryPolicy.MAX_AUTO_RETRIES] / 递增退避）；
     * - 同代次 in-flight 去重：单实例槽已有同代次重试时返回 false，绝不并发重复重试；
     * - 每次重试前在 [controlStateLock] 内复核代次 + 新会话接受序号 + 残留状态，绝不重试到新会话；
     * - 成功后停止重试；PendingEngineStopRegistry 由 stopEngineInternal 在确认停止后移除，
     *   这里额外记录是否已清空（观测，不静默）。
     */
    private fun scheduleStopRetry(
        source: String,
        stopGeneration: Long,
        userStop: Boolean,
        stopStartId: Int?,
        firstAttempt: Int,
    ): Boolean {
        if (serviceDestroying) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "stop auto retry skipped: service is destroying (source=$source generation=$stopGeneration)",
            )
            return false
        }
        if (firstAttempt !in 1..StopFlowRetryPolicy.MAX_AUTO_RETRIES) return false
        val acceptSeqAtSchedule = synchronized(controlStateLock) { sessionAcceptSeq.get() }
        val launched = stopRetrySlot.launchIfNeeded(stopGeneration) { retryToken ->
            ioScope.launch {
                try {
                    var attempt = firstAttempt
                    while (isActive && attempt <= StopFlowRetryPolicy.MAX_AUTO_RETRIES) {
                        delay(StopFlowRetryPolicy.delayMsForAttempt(attempt))
                        if (!retryStillNeeded(source, stopGeneration, acceptSeqAtSchedule, attempt)) {
                            return@launch
                        }
                        if (!StopLockWaitPolicy.acquireWithin(
                                sessionMutex,
                                StopFlowRetryPolicy.RETRY_LOCK_WAIT_MS,
                            )
                        ) {
                            serviceLog(
                                ServiceState.LEVEL_WARN,
                                "stop auto retry could not acquire sessionMutex " +
                                    "(attempt=$attempt/${StopFlowRetryPolicy.MAX_AUTO_RETRIES}, " +
                                    "source=$source, generation=$stopGeneration)",
                            )
                            attempt++
                            continue
                        }
                        try {
                            if (!retryStillNeeded(source, stopGeneration, acceptSeqAtSchedule, attempt)) {
                                return@launch
                            }
                            val outcome = stopFlow.runDetailed(
                                stopGeneration = stopGeneration,
                                userStop = StopIntentPolicy.effectiveUserStop(
                                    userStop,
                                    runCatching {
                                        com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
                                    }.getOrDefault(false),
                                ),
                                stopSelf = true,
                                stopStartId = stopStartId,
                                retryAttempt = attempt,
                                autoScheduleRetry = false,
                            )
                            serviceLog(
                                if (!outcome.retryRequired) {
                                    ServiceState.LEVEL_INFO
                                } else {
                                    ServiceState.LEVEL_WARN
                                },
                                StopFlowRetryPolicy.retryAttemptMessage(
                                    source = source,
                                    attempt = attempt,
                                    engineStopOk = outcome.engineStopOk,
                                    guardConfirmed = outcome.guardConfirmed,
                                    pendingRegistrySize = PendingEngineStopRegistry.size(),
                                ),
                            )
                            if (!outcome.retryRequired) {
                                if (PendingEngineStopRegistry.size() == 0) {
                                    serviceLog(
                                        ServiceState.LEVEL_INFO,
                                        "stop auto retry succeeded: PendingEngineStopRegistry cleared " +
                                            "(generation=$stopGeneration)",
                                    )
                                }
                                return@launch
                            }
                            attempt++
                        } finally {
                            sessionMutex.unlock()
                        }
                    }
                    // 重试次数耗尽：明确失败 + 保留收尾入口（不覆盖新会话/在途会话）。
                    val message = StopFlowRetryPolicy.retryExhaustedMessage(
                        source,
                        StopFlowRetryPolicy.MAX_AUTO_RETRIES,
                    )
                    val applied = synchronized(controlStateLock) {
                        if (stopGeneration != sessionGeneration.current() ||
                            (acceptSeqAtSchedule >= 0L && acceptSeqAtSchedule != sessionAcceptSeq.get()) ||
                            StopTimeoutPolicy.mustPreserveActiveSessionStatus(ServiceState.status.value)
                        ) {
                            false
                        } else {
                            ServiceState.engineStopConfirmed.value = false
                            if (ServiceState.status.value == ConnectionStatus.STOPPED) {
                                ServiceState.status.value = ConnectionStatus.FAILED
                            }
                            ServiceState.error.value = LogRedactor.redact(message)
                            true
                        }
                    }
                    if (applied) {
                        serviceLog(ServiceState.LEVEL_ERROR, message)
                        runCatching { notifyStatusNow() }
                    } else {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "stop auto retry exhausted but session changed/new session owns state; " +
                                "not overwriting status (generation=$stopGeneration)",
                        )
                    }
                } finally {
                    stopRetrySlot.clear(retryToken)
                }
            }
        }
        if (!launched) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                StopFlowRetryPolicy.retryDedupedMessage(source, stopGeneration),
            )
        }
        return launched
    }

    /** 自动重试前复核：仍为当前代次 + 同 acceptSeq + 确实仍有引擎/守卫残留。 */
    private fun retryStillNeeded(
        source: String,
        stopGeneration: Long,
        acceptSeqAtSchedule: Long,
        attempt: Int,
    ): Boolean {
        val probe = runCatching { GuardVpnService.probe(applicationContext) }.getOrNull()
        val guardResidualMaybe = probe?.residualMaybe ?: true
        val engineStopConfirmed = ServiceState.engineStopConfirmed.value
        val shouldRetry = synchronized(controlStateLock) {
            StopFlowRetryPolicy.shouldAttemptRetry(
                stopGeneration = stopGeneration,
                currentGeneration = sessionGeneration.current(),
                acceptSeqAtSchedule = acceptSeqAtSchedule,
                currentAcceptSeq = sessionAcceptSeq.get(),
                engineStopConfirmed = engineStopConfirmed,
                guardResidualMaybe = guardResidualMaybe,
            )
        }
        if (!shouldRetry) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                StopFlowRetryPolicy.retrySkippedMessage(
                    source = source,
                    attempt = attempt,
                    stopGeneration = stopGeneration,
                    currentGeneration = sessionGeneration.current(),
                    engineStopConfirmed = engineStopConfirmed,
                    guardResidualMaybe = guardResidualMaybe,
                ),
            )
        }
        return shouldRetry
    }

    /** 当前会话是否健康 STARTED（START 等锁/排队超时不得误写 FAILED）。 */
    private fun isHealthyStartedNow(): Boolean = StartLockWaitPolicy.isHealthyStarted(
        status = ServiceState.status.value,
        hasEngine = currentEngine != null,
        serviceMode = currentSettings.serviceMode,
        tunEstablished = tunPfd != null,
        guardBlocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true),
    )

    /**
     * 1.0.16 第八轮追加审计 (c)：START 等锁/排队超时的统一收尾。
     * 健康 STARTED 会话保留原状（不写 FAILED、不设错误）；确实未启动才 FAILED + 可重试错误。
     * 1.0.16 第九轮：写 FAILED/error 前在 [controlStateLock] 内复检代次 + acceptSeq + 健康状态
     * （STARTED/STARTING 在途会话不得被覆盖，旧代次命令不得污染当前会话）。
     * 1.0.16 第十轮：restore/trampoline START 在入口已写 STARTING，被超时拒绝必须写 FAILED 终态。
     */
    private fun onStartWaitTimeout(
        source: String,
        waitMs: Long,
        requestGeneration: Long? = null,
        acceptSeqAtSubmit: Long = -1L,
        restore: Boolean = false,
        restoreTarget: String? = null,
        startId: Int? = null,
    ) {
        if (isHealthyStartedNow()) {
            serviceLog(ServiceState.LEVEL_WARN, StartLockWaitPolicy.preservedMessage(source, waitMs))
            // 1.0.16 第十一轮：健康 STARTED 已达成恢复目标，restore 信号写 started 而非悬挂。
            if (restore) {
                signalRestoreStarted(
                    generation = requestGeneration,
                    target = restoreTarget,
                    startId = startId,
                )
            }
            return
        }
        val message = StopLockWaitPolicy.startLockTimeoutMessage(source, waitMs)
        val applied = synchronized(controlStateLock) {
            val action = QueueRejectionSideEffectPolicy.decideStartTerminal(
                isRestoreStart = restore,
                requestGeneration = requestGeneration,
                currentGeneration = sessionGeneration.current(),
                acceptSeqAtSubmit = acceptSeqAtSubmit,
                currentAcceptSeq = sessionAcceptSeq.get(),
                status = ServiceState.status.value,
            )
            if (action != QueueRejectionSideEffectPolicy.StartTerminalAction.WRITE_FAILED) {
                false
            } else {
                ServiceState.status.value = QueueRejectionSideEffectPolicy.startTerminalStatus()
                ServiceState.error.value = LogRedactor.redact(message)
                true
            }
        }
        if (applied) {
            serviceLog(ServiceState.LEVEL_ERROR, message)
            if (restore) {
                signalRestoreFailed(
                    "start-lock-timeout",
                    generation = requestGeneration,
                    target = restoreTarget,
                    startId = startId,
                )
            }
            runCatching { notifyStatusNow() }
        } else {
            serviceLog(
                ServiceState.LEVEL_WARN,
                QueueRejectionSideEffectPolicy.preservedMessage(
                    source,
                    ServiceState.status.value,
                    requestGeneration,
                    sessionGeneration.current(),
                ),
            )
            // 1.0.16 第十一轮：preserve 分支（在途 STARTING/旧代次）也必须为 restore 写终态。
            if (restore) {
                finalizePreservedRestore(
                    source = source,
                    generation = requestGeneration,
                    target = restoreTarget,
                    startId = startId,
                )
            }
        }
    }

    /** 停止命令的引擎身份/会话代次/引擎代次校验；null 表示仍是当前目标。 */
    private fun stopCommandStaleReason(command: SessionControlCommand.Stop): String? =
        StopRequestPolicy.staleEventReason(
            expectedEngine = command.expectedEngine,
            currentEngine = currentEngine,
            expectedGeneration = command.expectedGeneration,
            currentGeneration = sessionGeneration.current(),
            expectedEngineGeneration = command.expectedEngineGeneration,
            currentEngineGeneration = currentEngine?.generation,
        ) ?: StopRequestPolicy.staleAcceptSeqReason(command.acceptSeqAtSubmit, sessionAcceptSeq.get())

    /**
     * 1.0.16 第四轮追加审计：stopSelf 竞态。
     * 用「发起停止/会话的 startId」调 stopSelf(startId)：若期间又有新的 ACTION_START 送达
     * （lastStartCommandId 前进），该 stopSelf 不生效 → 排队 START 不会被 onDestroy 取消吞掉。
     */
    private fun stopSelfIfNoNewerStart(stopStartId: Int?) {
        val id = stopStartId ?: lastStartCommandId
        if (id > 0 && !StopSelfPolicy.shouldHonorStopSelf(id, lastStartCommandId)) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "stopSelf skipped: newer start command arrived (stopStartId=$id latest=$lastStartCommandId); " +
                    "queued START must run",
            )
            return
        }
        runCatching { if (id > 0) stopSelf(id) else stopSelf() }
    }

    private fun startForegroundNow() {
        if (foregroundStarted) return
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(
                this,
                YuyNotifications.NOTIFICATION_ID,
                YuyNotifications.buildStatusNotification(this),
                type,
            )
            foregroundStarted = true
        }.onFailure {
            Log.e(TAG, "startForeground failed: ${LogRedactor.redact(it.message ?: it.javaClass.simpleName)}")
        }
    }

    /** 把关键生命周期事件写入 ServiceState（日志页/导出日志可见），不只写 logcat。 */
    private fun serviceLog(level: Int, message: String) {
        val redacted = LogRedactor.redact(message)
        Log.println(levelToLogcat(level), TAG, redacted)
        ServiceState.appendLogs(
            listOf(
                LogLine(
                    time = System.currentTimeMillis(),
                    level = level,
                    levelName = ServiceState.levelName(level),
                    message = redacted,
                ),
            ),
            // 生命周期日志强制保留，不随内核日志级别阈值被过滤。
            force = true,
        )
    }

    private fun levelToLogcat(level: Int): Int = when (level) {
        ServiceState.LEVEL_ERROR, ServiceState.LEVEL_FATAL, ServiceState.LEVEL_PANIC -> android.util.Log.ERROR
        ServiceState.LEVEL_WARN -> android.util.Log.WARN
        ServiceState.LEVEL_DEBUG, ServiceState.LEVEL_TRACE -> android.util.Log.DEBUG
        else -> android.util.Log.INFO
    }

    // ===================== 会话编排 =====================

    private fun activeStore(): ActiveSessionStore = ActiveSessionStore(File(filesDir, ACTIVE_DIR), (application as YuyBoxApp).cipher)

    /**
     * 会话入口（ACTION_START / SYSTEM_RESTART）。
     * 服务已在运行（currentEngine != null）时，即使 ACTION_START 也走热重载：
     * 同引擎调用 engine.reload 保留旧 TUN/旧会话、失败恢复旧配置；只有内核变化才拆建，
     * 且拆建失败回滚旧引擎会话。服务未运行才冷启动。同 hash 幂等由锁内 reload/start 判断。
     */
    private suspend fun launchSession(
        source: String,
        requestGeneration: Long = sessionGeneration.current(),
        acceptSeqAtSubmit: Long = -1L,
        restore: Boolean = false,
        restoreTarget: String? = null,
    ) {
        // 1.0.16 第七轮追加审计：START 等 sessionMutex 同样有上限——停止等锁超时后若 reload 仍挂着，
        // 下一次 START 不能无限等待（等同楔死）：超时给明确可重试错误并写 FAILED。
        // 1.0.16 第八轮追加审计 (c)：只有确实未启动成功才写 FAILED，健康 STARTED 会话绝不能被误写 FAILED。
        if (!StopLockWaitPolicy.acquireWithin(sessionMutex, StopLockWaitPolicy.START_LOCK_WAIT_MS)) {
            onStartWaitTimeout(
                source,
                StopLockWaitPolicy.START_LOCK_WAIT_MS,
                requestGeneration,
                acceptSeqAtSubmit,
                restore,
                restoreTarget,
            )
            return
        }
        try {
            launchSessionLocked(source, requestGeneration, restore, restoreTarget)
        } finally {
            sessionMutex.unlock()
        }
    }

    /** 已持有 sessionMutex 的会话入口（见 [launchSession]）。 */
    private suspend fun launchSessionLocked(
        source: String,
        requestGeneration: Long,
        restore: Boolean = false,
        restoreTarget: String? = null,
    ) {
        // 22/27：并发 ACTION_START/RELOAD 统一进 sessionMutex 后再读 settings/active；
        // 停止进行中/旧 generation 的请求必须给出明确结果并写终态，不静默 return。
        when (SessionGatePolicy.decideStart(stopInProgress, requestGeneration, sessionGeneration.current())) {
            is SessionRequestResult.RejectedStopping -> {
                rejectSessionRequestWhileStopping(source, requestGeneration, restore)
                return
            }
            is SessionRequestResult.DiscardedOldGeneration -> {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "session start discarded: stale generation=$requestGeneration current=${sessionGeneration.current()} source=$source",
                )
                // 1.0.16 第四轮追加审计：START 被新代次取代必须明确写终态，不能让 UI 停在 STARTING
                // （仅在没有任何已提交会话时写；已有 STARTED 会话保持不动）。
                if (ServiceState.status.value == ConnectionStatus.STARTING) {
                    ServiceState.status.value = ConnectionStatus.STOPPED
                    ServiceState.error.value = null
                    runCatching { notifyStatusNow() }
                }
                // 1.0.16 第十一轮：代次已变的 restore START 必须写 failed，不能悬挂。
                if (restore) {
                    signalRestoreFailed(
                        "stale-generation",
                        generation = requestGeneration,
                        target = restoreTarget,
                    )
                }
                return
            }
            is SessionRequestResult.Accepted -> Unit
        }
        // 1.0.16 追加审计：排队 START 执行前再查 user-stop（停止后已排队的请求不得复活连接）。
        if (com.yuybox.app.system.RestoreHandoffPolicy.shouldRejectForUserStop(
                com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext),
            )
        ) {
            rejectSessionRequestForUserStop(source, requestGeneration)
            return
        }
        // 1.0.16 第十轮追加审计：新会话启动前必须确认 PendingEngineStopRegistry 为空。
        // 旧引擎未确认停止时先有界重试停止；仍未停完则明确拒绝，绝不并行启动新内核占用端口/TUN。
        if (!ensureNoPendingEngineStops(source, phase = "launch", restore, requestGeneration)) return
        // 1.0.16 第八轮追加审计 (b)：新会话真正被接受 → 取消失效的停止超时延迟清理，避免停掉新会话。
        // 1.0.16 第九轮：取消走原子单实例槽（与调度互斥，旧任务 finally 不会清掉新任务引用）。
        stopTimeoutCleanupSlot.cancel()
        // 1.0.16 第十轮：同样取消旧代次的停止失败自动重试，避免重试误停刚接受的新会话。
        stopRetrySlot.cancel()
        val app = application as YuyBoxApp
        val settings = try {
            app.settingsRepository.currentState().requireConnectionSettings()
        } catch (e: com.yuybox.app.data.SettingsUnavailableException) {
            handleActiveUnavailable(e.message.orEmpty(), restore, requestGeneration)
            return
        }
        if (settings.serviceMode.isRoot) {
            if (requestGeneration == sessionGeneration.current() && !ProcessRestart.hasUserStopMarker(app)) {
                com.yuybox.app.root.RootRuntime.dispatch(app, com.yuybox.app.root.RootTproxyService.START,
                    userInitiated = false, automaticRestore = true)
            }
            return
        }
        ServiceState.configureLogs(settings.logMaxLines, ServiceState.thresholdFor(settings.logLevel))
        ServiceState.serviceMode.value = settings.serviceMode
        // 25：routeMode/bypassCn 只在会话成功提交后才更新（见 commitSessionSettings）。
        // 1.0.16 第八轮 (a)(c)：清 flags 与新会话接受序号必须与超时收尾互斥（超时判定后已有新会话接受 → 旧超时作废）。
        synchronized(controlStateLock) {
            stopping = false
            stopInProgress = false
            sessionAcceptSeq.incrementAndGet()
        }
        // 新会话（用户重连/系统重建）从干净的跟随状态开始，不复用上一次失败尝试的标记。
        ipv6AutoFollowPolicy.reset()
        when (val load = activeStore().load()) {
            is ActiveLoadResult.Unavailable -> handleActiveUnavailable(load.message, restore, requestGeneration)
            is ActiveLoadResult.Ready -> {
                val target = restoreTarget
                // 即便等待期间 pending 已过期或被替换，也不能加载与本次命令目标不符的内核。
                if (restore && !RestoreHandoffPolicy.targetMatches(target, load.meta.engine.wire)) {
                    val msg = "自动恢复目标内核(${target ?: "?"})与 active 配置(${load.meta.engine.wire})不一致，拒绝启动（fail-closed）"
                    serviceLog(ServiceState.LEVEL_ERROR, msg)
                    signalRestoreFailed(
                        "target-mismatch",
                        generation = requestGeneration,
                        target = target,
                    )
                    if (currentEngine == null) {
                        ServiceState.status.value = ConnectionStatus.FAILED
                        postFailureNotification(msg)
                    }
                    ServiceState.error.value = LogRedactor.redact(msg)
                    return
                }
                ServiceState.connectedProfileName.value = load.meta.profileName
                ServiceState.connectedGroupName.value = load.meta.groupName
                when (SessionEntryPolicy.mode(currentEngine != null)) {
                    SessionEntryPolicy.Mode.HOT_RELOAD ->
                        reloadSessionLocked(load.config, settings, load.meta, source, restore)
                    SessionEntryPolicy.Mode.COLD_START ->
                        startSessionLocked(load.config, settings, load.meta, source, restore)
                }
            }
        }
    }

    /**
     * 27：stopping=true 时 start/reload 的明确结果：写终态（保留 TUN 的阻断态保持 FAILED）
     * 并记录日志/恢复失败状态，绝不静默 return 让 UI 永远停在 STARTING。
     */
    private fun rejectSessionRequestWhileStopping(
        source: String,
        generation: Long,
        restore: Boolean = false,
    ) {
        serviceLog(ServiceState.LEVEL_WARN, SessionGatePolicy.stoppingReason(source, generation))
        // 1.0.16 第十一轮：只有 restore START 的拒绝才能消费本轮恢复信号。
        if (restore) {
            signalRestoreFailed("service-stopping", generation = generation)
        }
        val blockedByExistingTun = tunPfd != null || deferTunCloseForFailure
        if (blockedByExistingTun) {
            ServiceState.status.value = ConnectionStatus.FAILED
            if (ServiceState.error.value.isNullOrBlank()) {
                ServiceState.error.value = "服务正在停止/阻断中，未启动新的会话；请稍后重试或手动停止代理"
            }
        } else {
            ServiceState.status.value = SessionGatePolicy.stoppingTerminalStatus()
        }
        runCatching { notifyStatusNow() }
    }

    /** 1.0.16 追加审计：user-stop 后拒绝排队 START/RELOAD/内部重载，写终态与恢复失败状态，绝不复活连接。 */
    private fun rejectSessionRequestForUserStop(source: String, generation: Long) {
        val reason = "会话请求被拒绝：用户已停止代理（source=$source, generation=$generation），未启动/重载任何引擎"
        serviceLog(ServiceState.LEVEL_WARN, reason)
        // 1.0.16 第十一轮：用户停止是全局终态，无论 pending generation 都必须终结恢复信号。
        signalRestoreFailed("user-stop", force = true)
        runCatching {
            com.yuybox.app.system.ProcessRestart.writeRestoreStatus(
                applicationContext,
                com.yuybox.app.system.RestoreHandoffPolicy.failedStatus("user-stop"),
                com.yuybox.app.system.ProcessRestart.readTrampolineGeneration(applicationContext),
            )
        }
        // 1.0.16 第四轮追加审计：USER_STOPPED 分支不能只写状态就返回——若仍有引擎/TUN 在跑，
        // 派发一次真实的停止收尾（FIFO 队尾，不阻塞当前控制任务；复用 SessionStopFlow 的引擎/TUN/守卫收尾）。
        val runtimePresent = currentEngine != null || tunPfd != null || deferTunCloseForFailure
        if (runtimePresent) {
            // 1.0.16 第九轮追加审计：代次推进 + stopInProgress 置位必须与 ACTION_STOP 一样在
            // controlStateLock 内原子完成，避免与停止超时收尾/新会话接受的代次判定竞态。
            val stopGeneration = synchronized(controlStateLock) {
                stopInProgress = true
                advanceSessionGeneration()
            }
            submitStopCommand(
                SessionControlCommand.Stop(
                    source = "user-stop-reject($source)",
                    stopGeneration = stopGeneration,
                    userStop = true,
                    stopStartId = lastStartCommandId,
                ),
            )
        }
        val blocked = runtimePresent ||
            runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true)
        if (blocked) {
            ServiceState.status.value = ConnectionStatus.FAILED
            ServiceState.error.value = "已停止代理但仍有阻断态 TUN/守卫 VPN，请重试连接或手动停止代理"
        } else {
            ServiceState.status.value = ConnectionStatus.STOPPED
            ServiceState.error.value = null
        }
        runCatching { notifyStatusNow() }
    }

    /**
     * 1.0.16 第十轮追加审计：新会话 start/reload 前的 PendingEngineStopRegistry 门禁。
     * - 有待停引擎时先做一次有界停止重试（stopEnginesBounded，总等待有上限）；
     * - 重试后仍有未确认停止的引擎 → 明确拒绝本次 start/reload（写 FAILED + 原因），
     *   绝不并行创建/启动新内核占用本地端口/TUN。
     */
    private suspend fun ensureNoPendingEngineStops(
        source: String,
        phase: String,
        restore: Boolean = false,
        generation: Long? = null,
    ): Boolean {
        val initialCount = PendingEngineStopRegistry.size()
        if (initialCount == 0) return true
        serviceLog(
            ServiceState.LEVEL_WARN,
            "pending engine stop detected before $phase: count=$initialCount source=$source; retrying bounded stop",
        )
        val retriedOk = try {
            retryPendingEngineStops("pre-$phase")
        } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            serviceLog(
                ServiceState.LEVEL_ERROR,
                "pending engine stop retry before $phase failed: ${t.javaClass.simpleName}: ${t.message}",
            )
            false
        }
        val remainingCount = PendingEngineStopRegistry.size()
        if (retriedOk && remainingCount == 0) return true
        val message = PendingEngineStartPolicy.rejectedMessage(
            source = source,
            phase = phase,
            pendingCount = remainingCount.coerceAtLeast(1),
        )
        serviceLog(ServiceState.LEVEL_ERROR, message)
        rejectSessionRequestForPendingEngineStop(source, phase, message, restore, generation)
        return false
    }

    /** 只重试 PendingEngineStopRegistry 中登记的待停引擎（不触碰当前运行引擎），有界等待。 */
    private suspend fun retryPendingEngineStops(label: String): Boolean {
        val pending = PendingEngineStopRegistry.engines()
        if (pending.isEmpty()) return true
        val results = try {
            stopEnginesBounded(pending, label = label)
        } catch (c: kotlinx.coroutines.CancellationException) {
            // 取消/超时：工作线程可能仍持有引擎，先登记待停再向上抛，绝不丢失引用。
            pending.forEach { PendingEngineStopRegistry.retain(it) }
            throw c
        }
        var allStopped = true
        results.forEach { (engine, outcome) ->
            if (SessionDestroyEngineStopPolicy.stopConfirmed(outcome)) {
                PendingEngineStopRegistry.remove(engine)
            } else {
                allStopped = false
                PendingEngineStopRegistry.retain(engine)
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "pending engine stop retry not confirmed: engine=${engine.id.wire} outcome=$outcome ($label)",
                )
            }
        }
        return allStopped && PendingEngineStopRegistry.size() == 0
    }

    private fun rejectSessionRequestForPendingEngineStop(
        source: String,
        phase: String,
        message: String,
        restore: Boolean = false,
        generation: Long? = null,
    ) {
        // 1.0.16 第十一轮：只有 restore START 才能消费本轮恢复信号。
        if (restore) {
            signalRestoreFailed("pending-engine-stop", generation = generation)
        }
        // 仍有未确认停止的旧引擎：收尾入口必须保留（ConnectionManager 需继续派发 ACTION_STOP 重试）。
        ServiceState.engineStopConfirmed.value = false
        // 已有健康 STARTED 会话时不得覆盖成 FAILED：本次只是拒绝新的 start/reload，旧会话仍在运行。
        if (ServiceState.status.value == ConnectionStatus.STARTED && currentEngine != null) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "$message（已有健康 STARTED 会话，保留连接状态；source=$source, phase=$phase）",
            )
            return
        }
        ServiceState.status.value = ConnectionStatus.FAILED
        ServiceState.error.value = LogRedactor.redact(message)
        runCatching { notifyStatusNow() }
    }

    /** 25：会话成功提交后才同步当前生效的 routeMode/bypassCn（界面与运行一致，失败不提前改显示）。 */
    private fun commitSessionSettings(settings: AppSettings, fingerprint: ConfigFingerprint) {
        ServiceState.commitRouting(settings, currentMeta)
        ServiceState.routeMode.value = settings.routeMode
        ServiceState.bypassCn.value = settings.bypassCn
        serviceLog(ServiceState.LEVEL_INFO, fingerprint.applied(ServiceState.appliedGeneration.value))
    }

    /** 1.0.16 追加审计：停止/撤销递增 generation 后立即持久化，新进程从该值继续。 */
    private fun advanceSessionGeneration(): Long {
        val next = sessionGeneration.next()
        com.yuybox.app.system.ProcessRestart.writeSessionGeneration(applicationContext, next)
        return next
    }

    /**
     * 1.0.16 收尾轮：守卫接管启动后复检发现会话已被取代时的回滚。
     * 1.0.16 修正轮：回滚带 ownership token，只停本次接管启动的守卫（不误杀此前已存在的
     * 守卫/别的轮次守卫）；token 先写入持久化撤销表，迟到建立被 onStartCommand/establishGuard
     * 拒绝。回滚失败不吞，返回 false（守卫门记 ERROR/重试/保留撤销标记）。
     * 是否回滚由 GuardTakeoverGate 只按 acceptSeq（新会话被接受）判定；onRevoke 在接管期间的
     * 代次自推进不算取代，且 onRevoke 本身在接管期间不再推进代次。
     */
    private fun rollbackGuardTakeover(
        ownershipToken: String,
        expectedGeneration: Long,
        expectedAcceptSeq: Long,
    ): GuardTakeoverRollbackResult {
        val currentGeneration: Long
        val currentAcceptSeq: Long
        val replacementTunConfirmed: Boolean
        synchronized(controlStateLock) {
            currentGeneration = sessionGeneration.current()
            currentAcceptSeq = sessionAcceptSeq.get()
            replacementTunConfirmed = guardTakeoverTunAtStart.containsKey(ownershipToken) &&
                GuardTakeoverPolicy.replacementTunConfirmed(guardTakeoverTunAtStart[ownershipToken], tunPfd)
        }
        val userStopMarker = runCatching {
            com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
        }.getOrDefault(false)
        val action = GuardTakeoverPolicy.rollbackAction(
            expectedGeneration = expectedGeneration,
            currentGeneration = currentGeneration,
            expectedAcceptSeq = expectedAcceptSeq,
            currentAcceptSeq = currentAcceptSeq,
            userStopMarker = userStopMarker,
        )
        // Accepting a START or advancing a generation does not establish a replacement TUN.
        // The successful start path performs its own confirmed guard stop after establish.
        if (!userStopMarker && !replacementTunConfirmed) {
            if (!GuardVpnService.markOwnerRevoked(applicationContext, ownershipToken)) {
                return GuardTakeoverRollbackResult.FAILED
            }
            serviceLog(
                ServiceState.LEVEL_WARN,
                "guard takeover rollback kept guard: no confirmed replacement TUN " +
                    "(expectedGeneration=$expectedGeneration " +
                    "currentGeneration=$currentGeneration expectedAcceptSeq=$expectedAcceptSeq " +
                    "currentAcceptSeq=$currentAcceptSeq)",
            )
            return GuardTakeoverRollbackResult.KEPT_BLOCKING
        }
        // 1.0.16 修正轮：回滚只停本次接管启动的守卫（ownership token），
        // 不误杀此前已存在的守卫/别的轮次守卫；token 先持久化撤销，
        // 迟到建立会被 onStartCommand/establishGuard 拒绝。失败不吞，返回 false 由门记录并重试。
        val rolledBack = try {
            GuardVpnService.rollbackOwnedGuard(
                applicationContext, ownershipToken, replacementTunConfirmed = replacementTunConfirmed,
            )
        } catch (t: Throwable) {
            serviceLog(
                ServiceState.LEVEL_ERROR,
                "guard takeover rollback threw (ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)} action=$action): " +
                    "${t.javaClass.simpleName}",
            )
            false
        }
        if (rolledBack) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "guard takeover rollback stopped owned guard " +
                    "(ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)} action=$action currentGeneration=$currentGeneration)",
            )
        } else {
            serviceLog(
                ServiceState.LEVEL_ERROR,
                "guard takeover rollback NOT confirmed (ownershipToken=${GuardTakeoverOwnershipPolicy.tokenFingerprintForLog(ownershipToken)} action=$action " +
                    "expectedGeneration=$expectedGeneration currentGeneration=$currentGeneration " +
                    "expectedAcceptSeq=$expectedAcceptSeq currentAcceptSeq=$currentAcceptSeq); " +
                    "revocation marker retained, retry/FAILED kept",
            )
        }
        return if (rolledBack) GuardTakeoverRollbackResult.STOPPED else GuardTakeoverRollbackResult.FAILED
    }

    /**
     * 1.0.16 追加审计 + 第二轮：会话成功建立后停守卫并确认 TUN 真消失（禁止静默忽略）。
     * 返回 false 表示守卫仍在阻断网络/守卫进程仍存活，调用方不得把状态报成 STARTED
     * （本函数已写 FAILED/错误与恢复失败）；必须在设置 STARTED 之前调用。
     */
    private suspend fun stopGuardAfterSessionEstablished(
        token: Long,
        settings: AppSettings,
        source: String,
        restore: Boolean = false,
    ): Boolean {
        val vpnMode = settings.serviceMode == ServiceMode.VPN
        val tunEstablished = tunPfd != null
        val result = GuardVpnService.stopAfterSessionEstablished(
            applicationContext,
            token,
            vpnMode = vpnMode,
            tunEstablished = tunEstablished,
        )
        val outcome = result.outcome
        // 1.0.16 第三轮追加审计：守卫停止可能轮询；返回后必须复查会话代次与 user-stop。
        // 停止/启动竞态下用户可能已在轮询期间停止：绝不允许再把 UI 写成 STARTED（假已连接）。
        val commitDecision = SessionStartCommitPolicy.decideAfterGuardStop(
            sessionStillCurrent = sessionStillCurrent(token),
            userStopMarker = com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext),
        )
        if (!SessionStartCommitPolicy.allowsStarted(commitDecision)) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "guard stop poll returned but session not committable ($commitDecision): outcome=$outcome, " +
                    "stopServiceReturned=${result.stopServiceReturned}, blocking=${result.guardBlocking}, " +
                    "alive=${result.guardProcessAlive}, markersDeleted=${result.markersDeleted}, " +
                    "token=$token current=${sessionGeneration.current()}, " +
                    "stopInProgress=$stopInProgress stopping=$stopping, source=$source; STARTED not reported",
            )
            // 1.0.16 第四轮追加审计：USER_STOPPED / SUPERSEDED 分支不能只写状态/只 return——
            // 引擎与 TUN 此时仍在运行，必须真正停引擎并关闭 TUN（不因 defer 留下黑洞 TUN）。
            val stopOk = stopSupersededRuntime(phase = "guard-stop($commitDecision)")
            val guardStillPresent = result.guardBlocking || result.guardProcessAlive
            val current = ServiceState.status.value
            ServiceState.status.value = when {
                !stopOk || guardStillPresent -> ConnectionStatus.FAILED
                current == ConnectionStatus.FAILED -> ConnectionStatus.FAILED
                else -> ConnectionStatus.STOPPED
            }
            if (ServiceState.status.value == ConnectionStatus.STOPPED) {
                ServiceState.error.value = null
            } else if (guardStillPresent) {
                ServiceState.error.value = "守卫 VPN 仍在阻断（会话被停止/取代后的收尾未能确认守卫已停）；" +
                    "已停止引擎并关闭 TUN，请重试连接或手动停止代理"
            }
            runCatching { notifyStatusNow() }
            // 1.0.16 第十一轮：restore START 的守卫停止未通过提交门禁，必须写 failed 终态。
            if (restore) {
                signalRestoreFailed("guard-stop-not-committable", generation = token)
            }
            return false
        }
        if (com.yuybox.app.system.GuardRestorePolicy.guardStopAllowsStarted(outcome)) {
            if (outcome == com.yuybox.app.system.GuardRestorePolicy.GuardStopOutcome.DENIED_BUT_GONE) {
                // 策略拒绝但实测守卫已消失，或 stopService 返回 false 但实测已消失：只记警告，不误标 FAILED。
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "guard stop verified gone with non-ideal outcome=$outcome (source=$source, generation=$token, " +
                        "policyAllowed=${result.policyAllowed}, stopServiceReturned=${result.stopServiceReturned}); " +
                        "guard no longer blocks network, STARTED allowed",
                )
            }
            return true
        }
        val reason = GuardVpnService.blockedReason(applicationContext) ?: "guard-still-blocking"
        val message = "会话已建立但守卫 VPN 停止未确认（source=$source, generation=$token, vpnMode=$vpnMode, " +
            "tun=$tunEstablished, outcome=$outcome, stopServiceReturned=${result.stopServiceReturned}, " +
            "blocking=${result.guardBlocking}, alive=${result.guardProcessAlive}, " +
            "markersDeleted=${result.markersDeleted}, reason=$reason）；" +
            "守卫仍在阻断网络，未报已连接；请重试连接或手动停止代理"
        serviceLog(ServiceState.LEVEL_ERROR, message)
        ServiceState.status.value = ConnectionStatus.FAILED
        ServiceState.error.value = LogRedactor.redact(message)
        if (restore) {
            signalRestoreFailed("guard-stop-failed", generation = token)
        }
        runCatching { notifyStatusNow() }
        return false
    }

    /** 1.0.16 第二轮追加审计：恢复/回滚分支报 STARTED 前确认会话代次仍有效（未被停止/新代次取代）。 */
    private fun sessionStillCurrent(token: Long): Boolean =
        !stopInProgress && !stopping && sessionGeneration.current() == token

    /** 22：会话阶段/提交前 generation 校验（任一阶段发现被停止取代即丢弃本次迁移）。 */
    private fun ensureSessionGeneration(token: Long, phase: String, source: String) {
        if (stopInProgress || stopping || sessionGeneration.current() != token) {
            throw SessionSupersededException(
                "session superseded at $phase: token=$token current=${sessionGeneration.current()} source=$source",
            )
        }
    }

    /**
     * 22/27 + 1.0.16 审计 #4：SessionSupersededException 的统一收尾。
     * 提交前被停止/新代次取代时，引擎可能已经启动或重载完成（startEngine/engine.reload 成功但未提交），
     * 这里必须先真正停掉引擎并关闭会话（不是只改 UI 状态——「引擎在跑而 UI 显示已停止」是假状态），
     * 再按 [SessionSupersededPolicy] 写终态；停止/守卫阻断态不得被覆盖成 STOPPED。
     */
    private suspend fun settleSupersededSession(t: SessionSupersededException, phase: String) {
        serviceLog(ServiceState.LEVEL_WARN, t.message ?: "$phase superseded before commit")
        val stopOk = stopSupersededRuntime(phase)
        ServiceState.status.value = SessionSupersededPolicy.terminalStatus(
            ServiceState.status.value,
            engineStillRunning = !stopOk,
        )
        runCatching { notifyStatusNow() }
    }

    /**
     * 1.0.16 第四轮追加审计：被停止/取代/用户停止拒绝的会话收尾。
     * 不能只写状态/只 return：只要引擎或 TUN 还在，就必须真正停引擎并关闭 TUN
     * （强制复位 deferTunCloseForFailure，不留下「引擎在跑/TUN 在阻断而 UI 说已停止」的假状态）。
     * 返回 true 表示引擎已确认停止（没有引擎或 engine.stop() 成功）。
     */
    private suspend fun stopSupersededRuntime(phase: String): Boolean {
        deferTunCloseForFailure = false
        val hadEngine = SessionSupersededPolicy.requiresEngineStop(currentEngine != null)
        var stopOk = true
        if (hadEngine) {
            stopOk = stopEngineInternal(closeTun = true)
            if (!stopOk) {
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "superseded cleanup: engine stop failed ($phase); engine may still be running (FAILED)",
                )
            }
        }
        // 1.0.16 第八轮追加审计：引擎未确认停止时保留 TUN（除非守卫 VPN 已确认接管阻断），不得关 TUN 放行直连。
        // 1.0.16 第九轮：探测异常/读不到不算「已确认阻断」，必须保留 TUN。
        if (stopOk || GuardVpnService.isBlockingConfirmed(applicationContext)) {
            closeTunInternal()
        } else {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "superseded cleanup: engine stop not confirmed and guard not blocking; keeping TUN " +
                    "(no direct-connection window)",
            )
        }
        currentConfigHash = ""
        ServiceState.appliedConfigHash.value = ""
        ServiceState.appliedGeneration.value = 0L
        return stopOk
    }

    /**
     * active meta/config 缺失或损坏：明确报错并拒绝启动，绝不静默回退到旧 profile_name / 默认配置。
     * 已在运行时只报错并保持现有连接不动（status 维持 STARTED，避免拆掉可用会话）。
     */
    private suspend fun handleActiveUnavailable(
        message: String,
        restore: Boolean = false,
        generation: Long? = null,
    ) {
        serviceLog(ServiceState.LEVEL_ERROR, message)
        if (currentEngine != null) {
            ServiceState.error.value = LogRedactor.redact(message)
            if (restore) signalRestoreStarted(generation = generation)
        } else if (hasDeferredTunBlocking()) {
            // 保留现有 TUN 的阻断态下（例如 active 文件损坏）不能走 onSessionFailure 关闭唯一 TUN。
            enterExistingTunBlocked(
                message + "；为防止直连，已保留现有 TUN 阻断网络；请重试连接或手动停止代理",
                restore,
                generation,
            )
        } else {
            onSessionFailure(message, restore, generation)
        }
    }

    /** 当前是否处于「VPN 模式、唯一 TUN 必须保留」的阻断态。 */
    private fun hasDeferredTunBlocking(): Boolean =
        tunPfd != null &&
            currentSettings.serviceMode == ServiceMode.VPN &&
            deferTunCloseForFailure

    /** 300ms 合并的 reload 入口：同一时间窗口内只执行最后一次请求（active 文件已在请求前写盘）。 */
    /** 通知栏「切换模式」：GLOBAL→RULE→DIRECT→GLOBAL，走与 UI 相同的 build/persist/requestReload 路径。 */
    private suspend fun cycleRouteMode(requestGeneration: Long = sessionGeneration.current()) {
        modeCycleMutex.withLock {
            if (com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "notification cycle mode skipped: user-stop marker present (no resurrection after disconnect)",
                )
                return@withLock
            }
            val app = application as YuyBoxApp
            val snapshot = try {
                app.settingsRepository.current()
            } catch (e: com.yuybox.app.data.SettingsUnavailableException) {
                handleActiveUnavailable(e.message.orEmpty())
                return@withLock
            }
            val next = when (snapshot.routeMode) {
                com.yuybox.core.model.RouteMode.GLOBAL -> com.yuybox.core.model.RouteMode.RULE
                com.yuybox.core.model.RouteMode.RULE -> com.yuybox.core.model.RouteMode.DIRECT
                com.yuybox.core.model.RouteMode.DIRECT -> com.yuybox.core.model.RouteMode.GLOBAL
            }
            // 24：transform 在 DataStore edit 内执行，返回 (before, after)；只按返回的 before 条件回滚。
            val updated = runCatching { app.settingsRepository.update { cur -> cur.copy(routeMode = next) } }
                .onFailure {
                    ServiceState.error.value = "切换模式失败：无法保存设置（${it.javaClass.simpleName}）"
                    runCatching { notifyStatusNow() }
                }
            if (updated.isFailure) return@withLock
            val before = updated.getOrThrow().first
            val written = updated.getOrThrow().second
            serviceLog(ServiceState.LEVEL_INFO, "notification cycle route mode: ${before.routeMode} -> ${written.routeMode}")
            when (val outcome = ConnectionManager.build(app)) {
                is ConnectionManager.BuildOutcome.Failure -> {
                    val reason = outcome.errors.joinToString("；") { it.message }.ifBlank { "配置校验失败" }
                    ServiceState.error.value = "切换模式失败（${next.name.lowercase()}）：$reason"
                    serviceLog(ServiceState.LEVEL_WARN, "notification cycle mode failed: $reason")
                    // 25：切模式构建失败只条件回滚本次 routeMode 字段（不覆盖并发写入）；ServiceState
                    // 的 routeMode 只在成功提交后更新，这里没有提前改显示，当前连接不变。
                    runCatching {
                        app.settingsRepository.update { cur ->
                            com.yuybox.app.data.SettingsRollback.routeMode(cur, written.routeMode, before.routeMode)
                        }
                    }
                    runCatching { notifyStatusNow() }
                }
                is ConnectionManager.BuildOutcome.Success -> {
                    ServiceState.error.value = null
                    // 1.0.16 第五轮追加审计：提交点（写 active + 发 reload）进 sessionMutex，与 stopFlow/reload 串行。
                    val committed = sessionMutex.withLock {
                        if (sessionGeneration.current() != requestGeneration || stopInProgress || stopping ||
                            com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
                        ) {
                            false
                        } else {
                            ConnectionManager.persistActive(app, outcome)
                            true
                        }
                    }
                    if (!committed) {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "notification cycle mode discarded: session changed during build " +
                                "(generation=$requestGeneration current=${sessionGeneration.current()})",
                        )
                        runCatching {
                            app.settingsRepository.update { cur ->
                                com.yuybox.app.data.SettingsRollback.routeMode(cur, written.routeMode, before.routeMode)
                            }
                        }
                        return@withLock
                    }
                    requestReload(source = "NOTIFICATION_CYCLE_MODE", requestGeneration = requestGeneration)
                }
            }
        }
    }

    private suspend fun requestReload(source: String, requestGeneration: Long = sessionGeneration.current()) {
        // 27：debounce 请求携带 generation 与 source 集合；合并保留全部终态回调来源。
        val generation = requestGeneration
        if (com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)) {
            // 1.0.16 追加审计：user-stop 后任何 reload 请求都不得复活连接。
            rejectSessionRequestForUserStop(source, generation)
            return
        }
        val merged = ReloadRequestMerger.merge(pendingReloadRequest, generation, source)
        pendingReloadRequest = merged
        serviceLog(
            ServiceState.LEVEL_INFO,
            "reload requested: sources=${merged.sources.joinToString(",")} generation=${merged.generation}",
        )
        reloadDebounceJob?.cancel()
        reloadDebounceJob = ioScope.launch {
            delay(RELOAD_DEBOUNCE_MS)
            val request = pendingReloadRequest ?: return@launch
            pendingReloadRequest = null
            if (ReloadRequestMerger.isStale(request, sessionGeneration.current())) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "reload debounce dropped: stale generation=${request.generation} current=${sessionGeneration.current()} sources=${request.sources.joinToString(",")}",
                )
                return@launch
            }
            val src = request.sources.joinToString("+")
            val app = application as YuyBoxApp
            // 22/27：进锁后再读 active/settings，旧 generation 丢弃；stop 进行中明确拒绝并写终态。
            sessionMutex.withLock {
                when (SessionGatePolicy.decideStart(stopInProgress || stopping, request.generation, sessionGeneration.current())) {
                    is SessionRequestResult.RejectedStopping -> {
                        rejectSessionRequestWhileStopping(src, request.generation)
                        return@withLock
                    }
                    is SessionRequestResult.DiscardedOldGeneration -> {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "reload discarded: stale generation=${request.generation} current=${sessionGeneration.current()} sources=${request.sources.joinToString(",")}",
                        )
                        return@withLock
                    }
                    is SessionRequestResult.Accepted -> Unit
                }
                if (com.yuybox.app.system.RestoreHandoffPolicy.shouldRejectForUserStop(
                        com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext),
                    )
                ) {
                    rejectSessionRequestForUserStop(src, request.generation)
                    return@withLock
                }
                val settings = try {
                    app.settingsRepository.currentState().requireConnectionSettings()
                } catch (e: com.yuybox.app.data.SettingsUnavailableException) {
                    handleActiveUnavailable(e.message.orEmpty())
                    return@withLock
                }
                if (settings.serviceMode.isRoot) {
                    if (request.generation == sessionGeneration.current() && !ProcessRestart.hasUserStopMarker(app)) {
                        com.yuybox.app.root.RootRuntime.dispatch(app, com.yuybox.app.root.RootTproxyService.START,
                            userInitiated = false, automaticRestore = true)
                    }
                    return@withLock
                }
                when (val load = activeStore().load()) {
                    is ActiveLoadResult.Unavailable -> handleActiveUnavailable(load.message)
                    is ActiveLoadResult.Ready -> {
                        ServiceState.connectedProfileName.value = load.meta.profileName
                        ServiceState.connectedGroupName.value = load.meta.groupName
                        when (SessionEntryPolicy.mode(currentEngine != null)) {
                            SessionEntryPolicy.Mode.HOT_RELOAD -> reloadSessionLocked(load.config, settings, load.meta, source = src)
                            SessionEntryPolicy.Mode.COLD_START -> startSessionLocked(load.config, settings, load.meta, source = src)
                        }
                    }
                }
            }
        }
    }

    private fun nodeTrafficMapping(meta: ActiveMeta): Map<String, String> {
        val map = LinkedHashMap(meta.tagProfiles)
        for ((groupId, tags) in meta.chainHopTags) {
            val profiles = meta.chainHopProfiles[groupId] ?: continue
            tags.zip(profiles).forEach { (tag, profileId) -> if (profileId.isNotBlank()) map[tag] = profileId }
        }
        return map
    }

    private fun bindNodeTraffic(
        meta: ActiveMeta,
        resetBaseline: Boolean,
        generation: Long,
    ) {
        nodeTrafficAccumulator.bind(nodeTrafficMapping(meta), resetBaseline, generation)
    }

    /**
     * 推进引擎代次并把 token 同步给流量拆分/节点累计：
     * 新引擎/切内核 resetBaseline=true（清 per-tag 基线）；同引擎 reload false（保留连续累计基线）。
     */
    private fun beginEngineGeneration(engine: Engine, resetBaseline: Boolean): Long {
        val generation = engine.advanceGeneration()
        currentEngineGeneration = generation
        if (resetBaseline) {
            trafficSplitTracker.resetBaseline(generation)
        } else {
            trafficSplitTracker.beginGeneration(generation)
        }
        nodeTrafficAccumulator.beginGeneration(generation)
        return generation
    }

    /** 通知栏切换模式失败：routeMode/bypassCn 也在回滚快照内，不能设置/通知显示新模式而旧模式在跑。 */
    private suspend fun rollbackNotificationModeSettings(
        source: String,
        rollback: SessionRollbackSnapshot,
        written: AppSettings,
    ) {
        val old = rollback.settings
        // 25：reload/切内核失败：按快照回滚本次尝试修改的内核/TUN 设置字段（条件回滚，不覆盖并发修改）。
        if (written != old) {
            val app = application as YuyBoxApp
            runCatching {
                app.settingsRepository.update { current ->
                    com.yuybox.app.data.SettingsRollback.kernelFields(current, attempted = written, previous = old)
                }
            }.onFailure {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "reload settings rollback failed (source=$source): ${it.javaClass.simpleName}",
                )
            }
        }
        // 27：source 可能是多个合并来源（"A+B"），按包含判断，不能把终态回调吞掉。
        if (!source.contains("NOTIFICATION_CYCLE_MODE")) return
        val app = application as YuyBoxApp
        runCatching {
            app.settingsRepository.update { current ->
                // 24/25：只回滚本次仍等于写入值的字段（通知切模式写入的是 routeMode/bypassCn）。
                com.yuybox.app.data.SettingsRollback.notificationMode(
                    current = current,
                    writtenRouteMode = written.routeMode,
                    previousRouteMode = old.routeMode,
                    writtenBypassCn = written.bypassCn,
                    previousBypassCn = old.bypassCn,
                )
            }
        }.onFailure {
            serviceLog(ServiceState.LEVEL_WARN, "notification mode rollback update settings failed: ${it.javaClass.simpleName}")
        }
        // 25：ServiceState.routeMode/bypassCn 只在成功提交后更新；失败时保持上一次已提交值。
        serviceLog(ServiceState.LEVEL_INFO, "notification mode switch rolled back routeMode=${old.routeMode} bypassCn=${old.bypassCn}")
    }

    private suspend fun startSession(
        config: String,
        settings: AppSettings,
        meta: ActiveMeta,
        source: String,
        restore: Boolean = false,
    ) {
        sessionMutex.withLock {
            startSessionLocked(config, settings, meta, source, restore)
        }
    }

    /** 已持有 sessionMutex 时调用，避免 reloadSession 在锁内重入 startSession 造成死锁。 */
    private suspend fun startSessionLocked(
        config: String,
        settings: AppSettings,
        meta: ActiveMeta,
        source: String,
        restore: Boolean = false,
    ) {
        if (stopInProgress || stopping) {
            // 27：stopping=true 必须返回明确结果并写终态，不许静默 return。
            rejectSessionRequestWhileStopping(source, sessionGeneration.current(), restore)
            return
        }
        // 22：入口捕获 generation；提交前/各阶段校验，旧 token 丢弃。
        val token = sessionGeneration.current()
        if (com.yuybox.app.system.RestoreHandoffPolicy.shouldRejectForUserStop(
                com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext),
            )
        ) {
            rejectSessionRequestForUserStop(source, token)
            return
        }
        // 1.0.16 第十轮追加审计：冷启动/热重载前同样查待停引擎，旧引擎未停完不许并行启动新内核。
        if (!ensureNoPendingEngineStops(source, phase = "start", restore, token)) return
        if (currentEngine != null) {
            // 锁内兜底：已有运行引擎时绝不冷启动拆 TUN/旧会话，转热重载（已持锁，调用 Locked 版本不重入）。
            reloadSessionLocked(config, settings, meta, source, restore)
            return
        }
        // ACTION_START 幂等检查必须在 sessionMutex 锁内复查，避免并发 start/reload 竞态；hash 含 engine+format。
        if (currentConfigHash.isNotEmpty() && sessionFingerprint(config, settings, meta).hash == currentConfigHash) {
            val skipState = ReloadSkipState(
                hashMatches = true,
                status = ServiceState.status.value,
                hasEngine = currentEngine != null,
                serviceMode = settings.serviceMode,
                tunEstablished = tunPfd != null,
                guardBlocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true),
            )
            if (ReloadSkipPolicy.decide(skipState) == ReloadSkipPolicy.Decision.SKIP_HEALTHY) {
                // 23：同 hash 跳过仍然提交新 meta（节点名/分组名/标签），不能只记 debug 日志。
                if (ReloadSkipPolicy.COMMIT_META_ON_SKIP) {
                    currentMeta = meta
                    ServiceState.commitRouting(settings, meta)
                    SessionRollback.applyMetaToState(meta)
                }
                if (source.contains(SOURCE_IPV6_AUTO_FOLLOW)) ipv6AutoFollowPolicy.onReloadSucceeded()
                serviceLog(ServiceState.LEVEL_DEBUG, "start ignored: healthy STARTED with same config hash; meta committed (source=$source)")
                if (restore) signalRestoreStarted(generation = token)
                return
            }
            serviceLog(ServiceState.LEVEL_WARN, "start same-hash skip denied by health gate (status=${skipState.status}, tun=${skipState.tunEstablished}, guardBlocking=${skipState.guardBlocking}); rebuilding session")
        }
        if (EngineRegistry.requiresProcessRestart(meta.engine)) {
            // 服务层兜底：本进程已加载其它内核时，不能同进程加载第二内核；走守卫+进程重启。
            serviceLog(ServiceState.LEVEL_WARN, "engine switch from service layer requires process restart (loaded=${EngineRegistry.loadedEngine()?.wire} target=${meta.engine.wire})")
            com.yuybox.app.system.ProcessRestart.restartForEngineSwitch(
                applicationContext,
                wasConnected = true,
                vpnMode = settings.serviceMode == com.yuybox.core.model.ServiceMode.VPN,
                targetEngine = meta.engine.wire,
                    onFailure = { msg ->
                        // 未重启时新引擎也未启动：明确进入 FAILED（UI 据此清 busy），若仍有延迟关闭的 TUN 则保持阻断。
                        ioScope.launch {
                            sessionMutex.withLock {
                                val blockedMessage = "切内核失败：$msg"
                                if (hasDeferredTunBlocking()) {
                                    enterExistingTunBlocked(
                                        blockedMessage + "；已保留现有 TUN 阻断网络；请重试连接或手动停止代理",
                                        restore,
                                        token,
                                    )
                                } else {
                                    onSessionFailure(blockedMessage, restore, token)
                                }
                            }
                        }
                },
            )
            return
        }
        trafficSplitTracker.reset()
        ServiceState.trafficSplit.value = TrafficSplit()
        ServiceState.status.value = ConnectionStatus.STARTING
        ServiceState.error.value = null
        currentConfig = config
        currentSettings = settings
        try {
            ensureSessionGeneration(token, "start-before-engine", source)
            val fingerprint = startEngine(config, settings, meta, source)
            // 1.0.10 C2：VPN 模式引擎已起来但没建立 TUN，绝不能报 STARTED/已连接：
            // 置 FAILED+通知；守卫保持阻断（onEngineFailure 根据现有守卫/TUN 决定接管方式）。
            if (settings.serviceMode == ServiceMode.VPN && tunPfd == null) {
                onEngineFailure(
                    "引擎已启动但未建立 VPN TUN，无法提供代理；已保持守卫/阻断并显示失败通知",
                    restore,
                    token,
                )
                return
            }
            // 22：提交前 generation 校验（停止先递增 generation → 旧 token 不得复活会话）。
            when (SessionGatePolicy.decideCommit(stopInProgress || stopping, token, sessionGeneration.current())) {
                SessionGatePolicy.CommitDecision.COMMIT -> Unit
                SessionGatePolicy.CommitDecision.DISCARD_STOPPING ->
                    throw SessionSupersededException("start commit discarded: service stopping (source=$source, generation=$token)")
                SessionGatePolicy.CommitDecision.DISCARD_SUPERSEDED ->
                    throw SessionSupersededException("start commit discarded: stale generation=$token current=${sessionGeneration.current()} (source=$source)")
            }
            currentConfigHash = fingerprint.hash
            // 23：只有服务确认启动成功才回写 applied hash/generation（VM 只认这个值）。
            ServiceState.appliedConfigHash.value = fingerprint.hash
            ServiceState.appliedGeneration.value = token
            commitSessionSettings(settings, fingerprint)
            // 引擎启动成功后才提交会话元数据（engine/version/tags/profileName）。
            SessionRollback.applyMetaToState(meta)
            // 新引擎 VPN 已建立：清理切换期间的守卫 VPN（系统替换后通常已 onRevoke，这里兜底停止进程/通知）。
            // VPN 模式下若没有本服务的 TUN（异常），不能停掉守卫，否则会直接放行。
            // 1.0.16 第二轮追加审计：先停守卫并确认 TUN 真消失（isBlocking()==false / 进程退出），
            // 之后才允许把状态报成 STARTED。
            if (settings.serviceMode != ServiceMode.VPN || tunPfd != null) {
                // 26 + 1.0.16 追加审计：停守卫必须带原因/generation、检查返回值并处理失败；
                // 代理模式无 TUN 也必须停掉残留守卫（不得留黑洞）。
                if (!stopGuardAfterSessionEstablished(token, settings, source, restore)) return
            } else {
                serviceLog(ServiceState.LEVEL_WARN, "VPN engine started without tun; keeping guard VPN active (fail-closed)")
                if (restore) signalRestoreFailed("no-tun", generation = token)
                return
            }
            ServiceState.status.value = ConnectionStatus.STARTED
            ServiceState.startedAt.value = System.currentTimeMillis()
            ServiceState.error.value = null
            publishLanShareBannerAfterSuccess()
            foregroundStarted = true
            notifyStatusNow()
            serviceLog(ServiceState.LEVEL_INFO, "tunnel started: tun=${tunnelNameNow()}, ${ServiceState.engineTag()}")
            if (restore) signalRestoreStarted(generation = token)
        } catch (t: Throwable) {
            if (t is SessionSupersededException) {
                // 1.0.16 #4：已启动的引擎必须先停掉/关闭，不能只写 STOPPED 让引擎继续跑。
                settleSupersededSession(t, phase = "start")
                return
            }
            Log.e(TAG, "start session failed: ${t.javaClass.simpleName}: ${LogRedactor.redact(t.message ?: "")}")
            onEngineFailure(humanizeError(t), restore, token)
        }
    }

    /**
     * 把 active meta 中固化的有效 IPv6 模式（AUTO 解析结果）同步给引擎/TUN 构建，避免配置与 TUN 不一致；
     * 按应用直连由内核按路由顺序执行，不改写 VpnService 名单。
     */
    private fun resolveSessionSettings(settings: AppSettings, meta: ActiveMeta): AppSettings {
        var resolved = settings
        meta.effectiveIpv6Mode?.let { raw ->
            runCatching { com.yuybox.core.model.Ipv6Mode.valueOf(raw) }.getOrNull()?.let { effective ->
                resolved = resolved.copy(ipv6Mode = effective)
            }
        }
        return resolved
    }

    private fun sessionFingerprint(config: String, settings: AppSettings, meta: ActiveMeta) = ConfigFingerprint(
        meta.engine, meta.format, config,
        com.yuybox.app.engine.TunFingerprint.of(meta.engine, resolveSessionSettings(settings, meta)),
        com.yuybox.app.util.ConfigDataFingerprint.of(filesDir),
    )

    private fun logSessionSettings(settings: AppSettings, meta: ActiveMeta) {
        val configured = meta.configuredIpv6Mode?.let { runCatching { com.yuybox.core.model.Ipv6Mode.valueOf(it) }.getOrNull() }
            ?: settings.ipv6Mode
        val effective = meta.effectiveIpv6Mode?.let { runCatching { com.yuybox.core.model.Ipv6Mode.valueOf(it) }.getOrNull() }
            ?: settings.ipv6Mode
        serviceLog(ServiceState.LEVEL_INFO, com.yuybox.app.logging.SessionSettingsLog.describe(resolveSessionSettings(settings, meta), configured, effective))
    }

    private fun buildEngineSession(config: String, settings: AppSettings, meta: ActiveMeta): EngineSession =
        meta.toEngineSession(config, resolveSessionSettings(settings, meta), filesDir, File(filesDir, ACTIVE_DIR))

    /**
     * 锁内启动（新）引擎：先停旧引擎并关 TUN（Builder.establish 同时只能有一个），再创建新引擎并附加事件收集。
     * 冷启动恢复（系统重建服务/BootReceiver）也必须先 ensureInitialized：此前只依赖 UI/预览触发初始化，
     * 直接冷启动会报「内核尚未初始化」。
     */
    private suspend fun startEngine(config: String, settings: AppSettings, meta: ActiveMeta, source: String): ConfigFingerprint {
        val engineTrace = "service"
        val vpnMode = settings.serviceMode == ServiceMode.VPN
        // 关键：必须在停止旧引擎/创建新引擎之前就设置延迟关闭 TUN。
        // 旧引擎 stop() 或新引擎 start() 失败都可能回调 closeTun；提前设置保证唯一 TUN 不会被提前关闭。
        deferTunCloseForFailure = EngineSwitchGuardPolicy.deferTunCloseForEngineStart(vpnMode)
        EngineTrace.step(engineTrace, "startEngine begin", "engine=${meta.engine.wire} source=$source status=${ServiceState.status.value}")
        val oldEngineStopOk = stopEngineInternal(closeTun = false)
        // 1.0.16 第十轮追加审计：旧引擎（当前 + PendingEngineStopRegistry 待停）未确认停止时，
        // 绝不允许继续创建/启动新内核——否则两个内核并行占用本地入站端口/TUN。
        val pendingBeforeStart = PendingEngineStopRegistry.size()
        if (!oldEngineStopOk || !PendingEngineStartPolicy.canStartNewEngine(pendingBeforeStart)) {
            val message = PendingEngineStartPolicy.rejectedMessage(
                source = source,
                phase = "startEngine",
                pendingCount = pendingBeforeStart.coerceAtLeast(1),
            )
            serviceLog(ServiceState.LEVEL_ERROR, message)
            throw IllegalStateException(message)
        }
        // 1.0.12：旧引擎已停、新内核未起时预检本地混合入站端口。Mihomo 的 mixed 监听绑定失败
        // 只写内核日志不返回错误，必须在启动前明确报错；端口是否真正释放由 mihomo-jni 停机校验兜底。
        LocalMixedPortPreflight.failureMessage(settings)?.let { message ->
            EngineTrace.error(engineTrace, "local mixed port preflight failed", "reason=$message")
            serviceLog(ServiceState.LEVEL_WARN, "start blocked: $message")
            throw IllegalStateException(message)
        }
        if (meta.engine == com.yuybox.core.model.KernelEngine.MIHOMO || meta.engine == com.yuybox.core.model.KernelEngine.XRAY) {
            // 1.0.15 首装兜底：只有当前配置真的引用 geosite/geoip 时才强制 ensure/下载；
            // 不引用时允许离线启动（不会因为没下载 27MB geodata 而卡死 Mihomo/Xray）。
            // 配置引用 geo 数据却没有数据时仍由 ensure 明确失败（fail-closed，不回退直连）。
            if (com.yuybox.app.system.GeoDataProvisioner.configRequiresGeoData(config)) {
                EngineTrace.step(engineTrace, "geodata required by config; ensure before", "engine=${meta.engine.wire}")
                try {
                    val includeGfw = com.yuybox.app.system.GeoDataProvisioner.configRequiresGfw(config)
                    com.yuybox.app.system.GeoDataProvisioner.ensure(applicationContext, includeGfw) {
                        (application as YuyBoxApp).geoDataUpdater.updateBlocking(includeGfw, settings.geoDataMode, settings.geoDataMirror)
                    }
                    EngineTrace.step(engineTrace, "geodata ensure ok", "engine=${meta.engine.wire}")
                } catch (t: Throwable) {
                    EngineTrace.error(engineTrace, "geodata ensure failed", "reason=${t.message ?: t.javaClass.name}")
                    throw t
                }
            } else {
                EngineTrace.step(engineTrace, "geodata not referenced by config; skip ensure", "engine=${meta.engine.wire}")
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "[geodata] 配置未引用 geosite/geoip，跳过 geodata 强制下载（允许离线启动）",
                )
            }
        }
        EngineTrace.step(engineTrace, "ensureInitialized before create", "engine=${meta.engine.wire}")
        try {
            com.yuybox.app.engine.EngineStartup.ensureForStart(meta.engine, this)
        } catch (t: Throwable) {
            EngineTrace.error(engineTrace, "engine init failed", "engine=${meta.engine.wire} error=${t.message ?: t.javaClass.name}")
            throw t
        }
        // Provisioning can install or repair Geo files. Capture their identity after provisioning
        // and before the engine reads them, never from a later self-check or pending active file.
        val fingerprint = sessionFingerprint(config, settings, meta)
        EngineTrace.step(engineTrace, "create engine", "engine=${meta.engine.wire}")
        val engine = com.yuybox.app.engine.EngineStartup.createForStart(meta.engine, this)
        // 与 tunLock 同步：EngineScopedHost 的 openTun/closeTun/protectSocket 在同一把锁内
        // 原子比较 currentEngine 与 TUN 归属，消除「检查通过后被替换」竞态。
        synchronized(tunLock) { currentEngine = engine }
        // 1.0.16 第四轮追加审计：引擎已创建 → 不再能确认「没有运行中的引擎」。
        ServiceState.engineStopConfirmed.value = false
        // 1.0.16 第四轮 (c)：新引擎绑定即清空旧引擎遗留的 lanShare banner（新会话不继承旧结果）。
        lanShareBannerTracker.bindEngine(engine)
        ServiceState.lanShareWildcardBanner.value = null
        currentMeta = meta
        currentSettings = settings
        val generation = beginEngineGeneration(engine, resetBaseline = true)
        bindNodeTraffic(meta, resetBaseline = true, generation = generation)
        // 新引擎/切内核：本代出站计数器从 0 开始。按当前路由模式/finalTag 标记可信的
        // 零值数据源（direct 出站固定存在；非直连模式的代理边由 finalTag 确认），
        // 只补 known 标记、不重置 per-tag 基线或会话累计；后续事件仍按正增量累加。
        trafficSplitTracker.markKnownSources(settings.routeMode, meta.finalTag)
        ServiceState.engine.value = meta.engine
        ServiceState.engineVersion.value = engine.version
        EngineCommands.engine = engine
        attachEventCollector(engine)
        serviceLog(ServiceState.LEVEL_INFO, "${EngineRegistry.displayName(meta.engine)} started: source=$source")
        EngineTrace.step(engineTrace, "engine.start before", "engine=${meta.engine.wire} version=${engine.version} mode=${settings.serviceMode}")
        try {
            // 1.0.16 第九轮：引擎实例绑定按身份隔离的 host——旧引擎迟到的 stop/在途调用
            // 不得关闭新 TUN 或写新会话状态。
            // 1.0.16 第十轮：protectSocket 同样按引擎身份拦截；TUN 操作走服务侧 tunLock 内的
            // 原子比较交换（currentEngine + tunOwner），旧引擎不能关闭/替换新 TUN。
            val engineHost = EngineScopedHost(
                delegate = this@YuyVpnService,
                engineToken = engine,
                isCurrent = { currentEngine === engine },
                onStaleCall = { message -> serviceLog(ServiceState.LEVEL_WARN, message) },
                openTunScoped = { token, request -> openTunForEngine(token, request) },
                closeTunScoped = { token -> closeTunForEngine(token) },
                registerTunScoped = { token, name -> registerTunInterfaceForEngine(token, name) },
                protectScoped = { token, fd -> protectSocketForEngine(token, fd) },
            )
            engine.start(buildEngineSession(config, settings, meta), engineHost)
            deferTunCloseForFailure = false
            EngineTrace.step(engineTrace, "engine.start ok", "engine=${meta.engine.wire}")
            logSessionSettings(settings, meta)
            return fingerprint
        } catch (t: Throwable) {
            EngineTrace.error(engineTrace, "engine.start failed", "engine=${meta.engine.wire} reason=${t.message ?: t.javaClass.name}")
            throw t
        }
    }

    private fun attachEventCollector(engine: Engine) {
        engineEventsJob?.cancel()
        ServiceEventMapper.flushLogSamples(logSeqGate)
        logSeqGate.reset()
        // 新内核实例的连接 ID 可能复用旧值：落盘侧重放去重表也随新会话重置；
        // 同一内核的 command client 重连重放不会走这里，仍保持去重。
        PersistentLog.resetReplayDedup()
        engineEventsJob = ioScope.launch {
            engine.events
                .catch { t -> serviceLog(ServiceState.LEVEL_WARN, "engine event stream failed: ${t.javaClass.simpleName}") }
                .collect { event -> handleEngineEvent(engine, event) }
        }
    }

    private suspend fun reloadSession(
        newConfig: String,
        settings: AppSettings,
        meta: ActiveMeta,
        source: String,
        restore: Boolean = false,
    ) {
        sessionMutex.withLock {
            reloadSessionLocked(newConfig, settings, meta, source, restore)
        }
    }

    /**
     * 已持有 sessionMutex 时的热重载/切内核入口。
     * 进入前快照旧会话（ServiceState 元数据 + 内存配置 + hash），成功才提交；
     * 失败时回滚磁盘 active（旧 meta/config）+ ServiceState + 运行配置，并尽力恢复旧引擎会话。
     */
    private suspend fun reloadSessionLocked(
        newConfig: String,
        settings: AppSettings,
        meta: ActiveMeta,
        source: String,
        restore: Boolean = false,
    ) {
        if (stopInProgress || stopping) {
            // 27：stopping=true 必须返回明确结果并写终态，不许静默 return。
            rejectSessionRequestWhileStopping(source, sessionGeneration.current(), restore)
            return
        }
        // 22：入口捕获 generation；提交前校验，停止后旧 token 不得复活会话。
        val token = sessionGeneration.current()
        if (com.yuybox.app.system.RestoreHandoffPolicy.shouldRejectForUserStop(
                com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext),
            )
        ) {
            rejectSessionRequestForUserStop(source, token)
            return
        }
        // 1.0.16 第十轮追加审计：reload/切内核/TUN 重建前查待停引擎；未停完先有界重试，仍失败明确拒绝。
        if (!ensureNoPendingEngineStops(source, phase = "reload", restore, token)) return
        val engine = currentEngine
        if (engine == null) {
            // 已在锁内：直接调用 Locked 版本，绝不能重入 startSession（会死锁）。
            startSessionLocked(newConfig, settings, meta, source, restore)
            return
        }
        val oldConfig = currentConfig
        val oldMeta = currentMeta
        val oldSettings = currentSettings
        val fingerprint = sessionFingerprint(newConfig, settings, meta)
        val hash = fingerprint.hash
        // 同 hash 幂等：hash 含 TUN 参数指纹，per-app/allowBypass/MTU/IPv6 变化会改变 hash，
        // 不会被这里静默跳过；随后引擎指纹校验会明确拒绝并要求断开重连。
        // currentConfigHash 只在成功启动/重载后记录、失败/清理时清空。
        // A restore may recreate the very same endpoint and config. Advance the actual engine
        // generation so that an in-flight result cannot be assigned to the new row.
        if (hash == currentConfigHash && oldMeta.network?.latencyTargets == meta.network?.latencyTargets) {
            val skipState = ReloadSkipState(
                hashMatches = true,
                status = ServiceState.status.value,
                hasEngine = currentEngine != null,
                serviceMode = settings.serviceMode,
                tunEstablished = tunPfd != null,
                guardBlocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true),
            )
            if (ReloadSkipPolicy.decide(skipState) == ReloadSkipPolicy.Decision.SKIP_HEALTHY) {
                // 23：同 hash 跳过仍提交新 meta（节点名/分组名/标签）；健康门控保证不会把守卫黑洞报成已连接。
                if (ReloadSkipPolicy.COMMIT_META_ON_SKIP) {
                    currentMeta = meta
                    ServiceState.commitRouting(settings, meta)
                    SessionRollback.applyMetaToState(meta)
                }
                if (source.contains(SOURCE_IPV6_AUTO_FOLLOW)) ipv6AutoFollowPolicy.onReloadSucceeded()
                serviceLog(ServiceState.LEVEL_DEBUG, "reload skipped: healthy STARTED, config hash unchanged; meta committed (source=$source)")
                if (restore) signalRestoreStarted(generation = token)
                return
            }
            serviceLog(
                ServiceState.LEVEL_WARN,
                "reload same-hash skip denied by health gate (status=${skipState.status}, tun=${skipState.tunEstablished}, guardBlocking=${skipState.guardBlocking}); rebuilding session (source=$source)",
            )
        }
        // 失败回滚快照：必须在任何状态变更之前捕获（ServiceState 元数据 / 内存配置 / 旧 hash）。
        val rollback = SessionRollbackSnapshot(
            meta = oldMeta,
            config = oldConfig,
            settings = oldSettings,
            configHash = currentConfigHash,
            state = SessionStateSnapshot.capture(),
            routeMode = oldSettings.routeMode,
            bypassCn = oldSettings.bypassCn,
            appliedConfigHash = ServiceState.appliedConfigHash.value,
            appliedGeneration = ServiceState.appliedGeneration.value,
        )
        fun restoreActiveDisk(): String? {
            if (source != SOURCE_HEALTH_FAILOVER) return SessionRollback.restoreDisk(activeStore(), rollback)
            // The outer health transaction also compensates disk state. Inner reload failures must
            // respect the same publication ownership instead of overwriting a queued user reload.
            return runCatching {
                activeStore().rollback(ActiveSessionStore.Publication(
                    ActiveLoadResult.Ready(rollback.meta, rollback.config),
                    ActiveLoadResult.Ready(meta, newConfig),
                ))
            }.exceptionOrNull()?.let { "回滚 active 元数据失败：${it.message ?: it.javaClass.simpleName}" }
        }
        // 1.0.13/1.0.14：reload 增量预检本地入站端口。旧引擎此时仍在运行，只探测与旧监听不重叠的新监听
        // （改端口 / 关闭->开启 localMixed）；同端口地址范围重叠（含仅切换 lanShare false↔true）跳过，
        // 避免把旧引擎自身监听误报为占用。新端口被其它程序占用仍在此拒绝。
        // 失败必须在设置 STARTING、停止旧引擎、调用 engine.reload 之前拒绝，保持旧配置继续运行。
        LocalMixedPortPreflight.reloadFailureMessage(oldSettings, settings)?.let { message ->
            EngineTrace.error("service", "reload local mixed port preflight failed", "reason=$message source=$source")
            // ConnectionManager 已把新配置写盘；拒绝后回滚 active 到旧会话，避免进程重建/自动恢复再次指向失败配置。
            val diskError = restoreActiveDisk()
            val rejected = buildString {
                append("新配置本地入站端口预检失败，已拒绝重载，旧配置继续运行：$message")
                if (diskError != null) append("（$diskError）")
            }
            rollbackNotificationModeSettings(source, rollback, settings)
            serviceLog(ServiceState.LEVEL_ERROR, "reload rejected: source=$source, $rejected")
            // 旧引擎/旧会话仍在运行：不能停留在 STARTING/FAILED，UI 应显示 STARTED + 明确错误。
            // 1.0.16 第三轮追加审计：但若期间用户已停止/会话已换代，绝不能写 STARTED（假已连接）。
            if (!sessionStillCurrent(token) ||
                com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
            ) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "reload rejected (preflight) not reported STARTED: session no longer current " +
                        "(token=$token current=${sessionGeneration.current()}, stopInProgress=$stopInProgress, " +
                        "stopping=$stopping, source=$source)",
                )
                // 1.0.16 第四轮追加审计：只 return 不够——旧引擎/旧 TUN 仍在，按被取代收尾（停引擎+关 TUN）。
                settleSupersededSession(
                    SessionSupersededException(
                        "reload preflight rejected, session superseded (source=$source, token=$token, " +
                            "current=${sessionGeneration.current()})",
                    ),
                    phase = "reload-preflight",
                )
                return
            }
            ServiceState.status.value = ConnectionStatus.STARTED
            ServiceState.error.value = LogRedactor.redact(rejected)
            runCatching { notifyStatusNow() }
            if (restore) signalRestoreStarted(generation = token)
            return
        }
        ServiceState.status.value = ConnectionStatus.STARTING
        currentSettings = settings
        val engineChanged = oldMeta.engine != meta.engine
        // IPv6 AUTO 自动跟随会改变 TUN 的 IPv6 分配/路由参数，内核 reload 会拒绝复用旧 TUN；
        // 1.0.16 起所有 TUN 参数变化（per-app / allowBypass / MTU / IPv6）统一由服务层重建 TUN
        // （停旧引擎→新引擎建立新 TUN，旧 TUN 保持到替换完成防直连窗口），不再「改了开关没效果」。
        val oldResolvedSettings = resolveSessionSettings(oldSettings, oldMeta)
        val newResolvedSettings = resolveSessionSettings(settings, meta)
        val oldTunWithNewIpv6 = com.yuybox.app.engine.TunFingerprint.of(
            oldMeta.engine,
            oldResolvedSettings.copy(ipv6Mode = newResolvedSettings.ipv6Mode),
        )
        val newTunFingerprint = com.yuybox.app.engine.TunFingerprint.of(meta.engine, newResolvedSettings)
        // 除 AUTO_FOLLOW 来源外，若旧/新会话都配置为 AUTO 且「只有生效 IPv6 模式变化」（网络能力
        // 变化的本质特征，其它 TUN 参数完全一致），同样允许自动重建；避免并发请求覆盖 source 时退回手动重连。
        val autoIpv6EffectiveChanged = !engineChanged &&
            oldMeta.configuredIpv6Mode == Ipv6Mode.AUTO.name &&
            meta.configuredIpv6Mode == Ipv6Mode.AUTO.name &&
            oldResolvedSettings.ipv6Mode != newResolvedSettings.ipv6Mode &&
            oldTunWithNewIpv6 == newTunFingerprint
        // 服务层 TUN 重建式重启（A 线）：MTU / IPv6 / allowBypass / per-app 等任何 TUN 参数变化
        // 都会改变 TUN 指纹，同引擎 reload 无法复用旧 TUN。这里统一走「延迟关旧 TUN → 停旧引擎 →
        // 起新引擎建新 TUN」的重建路径（旧 TUN 保持到新 TUN 建立，避免直连窗口；失败由
        // onEngineFailure 交守卫 VPN 兜底），不再让引擎 reload 拒绝后用户感知"改了没效果"。
        // 变量名沿用 ipv6AutoTunRebuild 以保持后续日志/恢复分支最小改动；语义已覆盖所有 TUN 参数。
        val tunParamsChanged = !engineChanged &&
            com.yuybox.app.engine.TunFingerprint.of(oldMeta.engine, oldResolvedSettings) != newTunFingerprint
        val ipv6AutoTunRebuild = !engineChanged && tunParamsChanged &&
            (source.contains(SOURCE_IPV6_AUTO_FOLLOW) || autoIpv6EffectiveChanged || tunParamsChanged)
        if (engineChanged || ipv6AutoTunRebuild) {
            if (engineChanged) {
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "engine switch: ${oldMeta.engine.wire} -> ${meta.engine.wire}: source=$source",
                )
                if (EngineRegistry.requiresProcessRestart(meta.engine)) {
                    serviceLog(ServiceState.LEVEL_WARN, "engine switch from service layer requires process restart; handing off to guard VPN")
                    com.yuybox.app.system.ProcessRestart.restartForEngineSwitch(
                        applicationContext,
                        wasConnected = true,
                        vpnMode = settings.serviceMode == com.yuybox.core.model.ServiceMode.VPN,
                        targetEngine = meta.engine.wire,
                        onFailure = { msg ->
                            // 未执行进程重启：旧引擎仍在运行。回滚内存/磁盘旧会话并恢复 STARTED，
                            // 绝不能让 ServiceState 卡在 STARTING（UI 会一直 busy）。
                            ioScope.launch {
                                sessionMutex.withLock {
                                    if (!sessionStillCurrent(token)) {
                                        serviceLog(
                                            ServiceState.LEVEL_WARN,
                                            "engine switch rollback skipped: session no longer current (token=$token " +
                                                "current=${sessionGeneration.current()} stopInProgress=$stopInProgress stopping=$stopping)",
                                        )
                                        // 1.0.16 第四轮追加审计：只 return 不够——旧引擎仍在运行，按被取代收尾。
                                        settleSupersededSession(
                                            SessionSupersededException(
                                                "engine switch rollback superseded (source=$source, token=$token, " +
                                                    "current=${sessionGeneration.current()})",
                                            ),
                                            phase = "engine-switch-rollback",
                                        )
                                        return@withLock
                                    }
                                    rollbackNotificationModeSettings(source, rollback, settings)
                                    currentSettings = oldSettings
                                    currentConfig = oldConfig
                                    currentMeta = oldMeta
                                    currentConfigHash = rollback.configHash
                                    val diskError = restoreActiveDisk()
                                    SessionRollback.restoreState(rollback)
                                    // 1.0.16 第二轮追加审计：确认守卫 TUN 真消失后才允许把状态报回 STARTED。
                                        if (stopGuardAfterSessionEstablished(token, oldSettings, source, restore)) {
                                        ServiceState.status.value = ConnectionStatus.STARTED
                                        ServiceState.error.value = buildString {
                                            append("切内核失败：$msg；已保留当前连接")
                                            if (diskError != null) append("（$diskError）")
                                        }
                                        runCatching { notifyStatusNow() }
                                        if (restore) signalRestoreStarted(generation = token)
                                    }
                                }
                            }
                        },
                    )
                    return
                }
            } else {
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "TUN parameters changed (per-app/allowBypass/MTU/IPv6); rebuild session/TUN automatically (no manual reconnect): source=$source",
                )
            }
            EngineTrace.step(
                "service",
                if (engineChanged) "engine switch begin" else "ipv6 auto-follow rebuild begin",
                "${oldMeta.engine.wire} -> ${meta.engine.wire} source=$source",
            )
            try {
                // 运行中切内核：VPN 相关模式下先延迟 closeTun，再停旧引擎；旧 TUN 保持到新引擎 openTun
                // 原子替换（或失败时由 onEngineFailure 交给守卫/保留现有 TUN），避免切换窗口直连。
                ensureSessionGeneration(token, "switch-before-stop", source)
                val keepDeferred = tunPfd != null ||
                    settings.serviceMode == ServiceMode.VPN ||
                    oldSettings.serviceMode == ServiceMode.VPN
                deferTunCloseForFailure = EngineSwitchGuardPolicy.deferTunCloseForEngineStart(keepDeferred)
                stopEngineInternal(closeTun = false)
                EngineSwitchPolicy.prepareEngineSwitch(logSeqGate)
                val started = startEngine(newConfig, settings, meta, source)
                if (settings.serviceMode == ServiceMode.VPN && tunPfd == null) {
                    throw IllegalStateException("新引擎已启动但未建立 VPN TUN")
                }
                // 新引擎已成功：非 VPN 模式清掉切换前可能保留的旧 TUN；VPN 模式由 openTun 替换。
                deferTunCloseForFailure = false
                if (settings.serviceMode != ServiceMode.VPN) closeTunInternal()
                // 22：提交前 generation 校验（停止先递增 generation → 旧 token 不得提交/复活会话）。
                when (SessionGatePolicy.decideCommit(stopInProgress || stopping, token, sessionGeneration.current())) {
                    SessionGatePolicy.CommitDecision.COMMIT -> Unit
                    SessionGatePolicy.CommitDecision.DISCARD_STOPPING ->
                        throw SessionSupersededException("reload commit discarded: service stopping (source=$source, generation=$token)")
                    SessionGatePolicy.CommitDecision.DISCARD_SUPERSEDED ->
                        throw SessionSupersededException("reload commit discarded: stale generation=$token current=${sessionGeneration.current()} (source=$source)")
                }
                SessionRollback.applyMetaToState(meta)
                currentConfig = newConfig
                currentMeta = meta
                currentSettings = settings
                currentConfigHash = started.hash
                // 23：服务确认 applied hash/generation；VM 只认这个回写值。
                ServiceState.appliedConfigHash.value = started.hash
                ServiceState.appliedGeneration.value = token
                commitSessionSettings(settings, started)
                // 1.0.16 第二轮追加审计：reload/切内核路径同样先停守卫并确认 TUN 真消失（代理模式也不得留黑洞），
                // 确认后才允许把状态报成 STARTED。
                if (!stopGuardAfterSessionEstablished(token, settings, source, restore)) return
                ServiceState.status.value = ConnectionStatus.STARTED
                ServiceState.startedAt.value = System.currentTimeMillis()
                ServiceState.error.value = null
                publishLanShareBannerAfterSuccess()
                notifyStatusNow()
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "${EngineRegistry.displayName(meta.engine)} reload finished: source=$source, tunnel=(${tunnelNameNow()})",
                )
                if (ipv6AutoTunRebuild) {
                    serviceLog(
                        ServiceState.LEVEL_INFO,
                        "ipv6 auto-follow reload result: success (effective=" +
                            "${resolveSessionSettings(settings, meta).ipv6Mode.name.lowercase()}, source=$source)",
                    )
                }
                if (source.contains(SOURCE_IPV6_AUTO_FOLLOW)) ipv6AutoFollowPolicy.onReloadSucceeded()
                if (restore) signalRestoreStarted(generation = token)
            } catch (t: Throwable) {
                if (t is SessionSupersededException) {
                    // 1.0.16 #4：切内核/TUN 重建路径上引擎已启动（或旧引擎仍在）：先停引擎再写终态。
                    settleSupersededSession(
                        t,
                        phase = if (ipv6AutoTunRebuild) "ipv6 auto-follow rebuild" else "engine switch",
                    )
                    return
                }
                val rebuildLabel = if (ipv6AutoTunRebuild) "ipv6 auto-follow rebuild" else "engine switch"
                Log.e(TAG, "$rebuildLabel failed: ${LogRedactor.redact(t.message ?: t.javaClass.simpleName)}")
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "$rebuildLabel failed: source=$source, reason=${t.javaClass.simpleName}",
                )
                val message = humanizeError(t)
                // 1) 磁盘 active 回滚到旧 meta/config（进程重建/重试仍指向旧会话/旧内核）。
                val diskError = restoreActiveDisk()
                // 2) 旧引擎已被停：重建旧引擎会话（新引擎若启动到一半先停掉并关 TUN）。
                var restoreError: String? = null
                val restored = oldConfig.isNotBlank() && runCatching {
                    // 恢复期间继续保持 defer（stop 失败引擎/旧引擎时不得提前关闭仍有效的 TUN）。
                    deferTunCloseForFailure = tunPfd != null || oldSettings.serviceMode == ServiceMode.VPN
                    stopEngineInternal(closeTun = false)
                    startEngine(oldConfig, oldSettings, oldMeta, source = "restore")
                    // 恢复旧引擎同样必须在 VPN 模式下确认 TUN 已建立：无 TUN 只能报失败，
                    // 绝不能恢复 STARTED/已连接；defer 保持 true 交由 onEngineFailure 接管守卫/阻断。
                    if (!RestoredSessionTunPolicy.restoreEstablished(oldSettings.serviceMode, tunPfd != null)) {
                        throw IllegalStateException("恢复旧引擎后未建立 VPN TUN")
                    }
                    if (oldSettings.serviceMode != ServiceMode.VPN) {
                        deferTunCloseForFailure = false
                        closeTunInternal()
                    }
                }.onFailure { restoreError = humanizeError(it) }.isSuccess
                if (restored) {
                    rollbackNotificationModeSettings(source, rollback, settings)
                    deferTunCloseForFailure = false
                    SessionRollback.restoreState(rollback)
                    currentConfig = oldConfig
                    currentMeta = oldMeta
                    currentSettings = oldSettings
                    currentConfigHash = rollback.configHash
                    if (!sessionStillCurrent(token)) {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "restored session not reported STARTED: session no longer current (token=$token " +
                                "current=${sessionGeneration.current()} stopInProgress=$stopInProgress stopping=$stopping)",
                        )
                        // 1.0.16 第四轮追加审计：只 return 不够——恢复出来的旧引擎/旧 TUN 仍在，按被取代收尾。
                        settleSupersededSession(
                            SessionSupersededException(
                                "restored session superseded (source=$source, token=$token, " +
                                    "current=${sessionGeneration.current()})",
                            ),
                            phase = "restored-session",
                        )
                        return
                    }
                    // 1.0.16 第二轮追加审计：恢复旧会话后也要确认守卫 TUN 真消失才报 STARTED。
                    if (!stopGuardAfterSessionEstablished(token, oldSettings, source, restore)) return
                    ServiceState.status.value = ConnectionStatus.STARTED
                    publishLanShareBannerAfterSuccess()
                    ServiceState.error.value = buildString {
                        append(
                            if (ipv6AutoTunRebuild) {
                                "IPv6 自动跟随重建失败，已恢复上一个会话与配置：$message"
                            } else {
                                "新内核启动失败，已恢复上一个内核与配置：$message"
                            },
                        )
                        if (diskError != null) append("（$diskError）")
                    }
                    if (ipv6AutoTunRebuild) {
                        serviceLog(
                            ServiceState.LEVEL_ERROR,
                            "ipv6 auto-follow reload result: failed, old session restored (source=$source)",
                        )
                    }
                    notifyStatusNow()
                    if (restore) signalRestoreStarted(generation = token)
                } else {
                    rollbackNotificationModeSettings(source, rollback, settings)
                    // 无法恢复：明确失败并清理，不留半状态；磁盘已回滚到旧会话。
                    // 按旧会话模式评估防护（仍在运行的旧/新 TUN 不能被当普通失败关闭）。
                    currentSettings = oldSettings
                    currentConfig = oldConfig
                    currentMeta = oldMeta
                    onEngineFailure(
                        (if (ipv6AutoTunRebuild) {
                            "IPv6 自动跟随重建失败，且旧配置无法恢复：$message"
                        } else {
                            "新内核/配置启动失败，且旧配置无法恢复：$message"
                        }) +
                            (restoreError?.let { "（恢复旧配置失败：$it）" } ?: "") +
                            (diskError?.let { "（$it）" } ?: ""),
                        restore,
                        token,
                    )
                }
            }
        } else {
            serviceLog(ServiceState.LEVEL_INFO, "${EngineRegistry.displayName(meta.engine)} reload: source=$source")
            val oldSession = buildEngineSession(oldConfig, oldSettings, oldMeta)
            val newSession = buildEngineSession(newConfig, settings, meta)
            // 同引擎 reload 也可能在失败/回滚中调用 closeTun（Mihomo restore 失败等），
            // VPN 相关模式必须在 reload 前设置 defer，恢复成功后复位，恢复失败留给 onEngineFailure。
            val reloadDefer = tunPfd != null ||
                settings.serviceMode == ServiceMode.VPN ||
                oldSettings.serviceMode == ServiceMode.VPN
            deferTunCloseForFailure = EngineSwitchGuardPolicy.deferTunCloseForReload(reloadDefer)
            // 同引擎 reload 开启新代次：旧代次（含 reload 前缓冲/在途）的 OutboundTraffic 一律丢弃；
            // per-tag 基线不清，兼容 sing-box/Mihomo 累计值连续、Xray 归零两种行为。
            val generation = beginEngineGeneration(engine, resetBaseline = false)
            try {
                ensureSessionGeneration(token, "reload-before-engine", source)
                engine.reload(newSession)
                deferTunCloseForFailure = false
                if (settings.serviceMode != ServiceMode.VPN) closeTunInternal()
                if (settings.serviceMode == ServiceMode.VPN && tunPfd == null) {
                    throw IllegalStateException("重载后未建立 VPN TUN")
                }
                logSessionSettings(settings, meta)
                bindNodeTraffic(meta, resetBaseline = false, generation = generation)
                // 同引擎 reload 时出站累计值可能连续（sing-box/Mihomo）或归零（Xray）：
                // TrafficSplitTracker 会按 per-tag 计数回退识别新代次，这里不能强制 resetBaseline，
                // 否则连续累计会被当成新代次重复计入。
                // 只补 known 标记（同样不动 per-tag 基线），保证改模式后折叠仍有代理/直连两行。
                trafficSplitTracker.markKnownSources(settings.routeMode, meta.finalTag)
                // 22：提交前 generation 校验（停止先递增 generation → 旧 token 不得提交/复活会话）。
                when (SessionGatePolicy.decideCommit(stopInProgress || stopping, token, sessionGeneration.current())) {
                    SessionGatePolicy.CommitDecision.COMMIT -> Unit
                    SessionGatePolicy.CommitDecision.DISCARD_STOPPING ->
                        throw SessionSupersededException("reload commit discarded: service stopping (source=$source, generation=$token)")
                    SessionGatePolicy.CommitDecision.DISCARD_SUPERSEDED ->
                        throw SessionSupersededException("reload commit discarded: stale generation=$token current=${sessionGeneration.current()} (source=$source)")
                }
                SessionRollback.applyMetaToState(meta)
                currentConfig = newConfig
                currentMeta = meta
                currentSettings = settings
                currentConfigHash = hash
                // 23：服务确认 applied hash/generation；VM 只认这个回写值。
                ServiceState.appliedConfigHash.value = hash
                ServiceState.appliedGeneration.value = token
                commitSessionSettings(settings, fingerprint)
                // 1.0.16 第二轮追加审计：先停守卫并确认 TUN 真消失，确认后才允许把状态报成 STARTED。
                if (!stopGuardAfterSessionEstablished(token, settings, source, restore)) return
                ServiceState.status.value = ConnectionStatus.STARTED
                ServiceState.startedAt.value = System.currentTimeMillis()
                ServiceState.error.value = null
                publishLanShareBannerAfterSuccess()
                notifyStatusNow()
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "${EngineRegistry.displayName(meta.engine)} reload finished: source=$source, tunnel=(${tunnelNameNow()})",
                )
                if (source.contains(SOURCE_IPV6_AUTO_FOLLOW)) ipv6AutoFollowPolicy.onReloadSucceeded()
                if (restore) signalRestoreStarted(generation = token)
            } catch (t: Throwable) {
                if (t is SessionSupersededException) {
                    // 1.0.16 #4：同引擎 reload 已成功但提交被取代：先停引擎（关闭已重载的会话）再写终态。
                    settleSupersededSession(t, phase = "reload")
                    return
                }
                Log.e(TAG, "reload failed: ${LogRedactor.redact(t.message ?: t.javaClass.simpleName)}")
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "${EngineRegistry.displayName(meta.engine)} reload failed: source=$source, reason=${t.javaClass.simpleName}",
                )
                val message = humanizeError(t)
                // 1) 磁盘 active 回滚到旧 meta/config。
                val diskError = restoreActiveDisk()
                // 2) 新配置失败时恢复旧配置，避免丢失已有连接（引擎保留旧 TUN/会话）。
                //    若引擎已明确告知旧配置仍在运行（如 TUN 参数变化被拒绝），绝不再做第二轮 reload（避免双重黑洞）。
                val alreadyRestored = (t as? com.yuybox.app.engine.EngineReloadException)?.oldConfigRestored == true
                var restoreError: String? = null
                val rawRestored = if (alreadyRestored) {
                    true
                } else if (oldConfig.isNotBlank()) {
                    // 服务层二次 reload 恢复旧配置同样开启新代次，避免失败新会话的在途事件串入恢复后的会话。
                    beginEngineGeneration(engine, resetBaseline = false)
                    runCatching { engine.reload(oldSession) }
                        .onFailure { restoreError = humanizeError(it) }.isSuccess
                } else {
                    false
                }
                // 恢复旧配置后 VPN 模式必须确实有 TUN；否则不恢复 STARTED/已连接，
                // 保持 defer 交由 onEngineFailure 决定守卫/现有 TUN 阻断并显示失败通知。
                val missingTunAfterRestore = rawRestored &&
                    !RestoredSessionTunPolicy.restoreEstablished(oldSettings.serviceMode, tunPfd != null)
                val restored = rawRestored && !missingTunAfterRestore
                // 恢复成功（含 oldConfigRestored）必须复位 defer；恢复失败时 VPN 模式保留 defer，
                // 由 onEngineFailure 走守卫/现有 TUN 阻断（NORMAL_FAILURE/BLOCKED_BY_GUARD 会再复位）。
                deferTunCloseForFailure = EngineSwitchGuardPolicy.deferredTunCloseAfterReload(reloadDefer, restored)
                if (restored) {
                    rollbackNotificationModeSettings(source, rollback, settings)
                    if (alreadyRestored) {
                        serviceLog(ServiceState.LEVEL_INFO, "${EngineRegistry.displayName(meta.engine)} reload rejected without second reload (old session kept)")
                    }
                    if (oldSettings.serviceMode != ServiceMode.VPN) closeTunInternal()
                    SessionRollback.restoreState(rollback)
                    currentConfig = oldConfig
                    currentMeta = oldMeta
                    currentSettings = oldSettings
                    currentConfigHash = rollback.configHash
                    if (!sessionStillCurrent(token)) {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "restored session not reported STARTED: session no longer current (token=$token " +
                                "current=${sessionGeneration.current()} stopInProgress=$stopInProgress stopping=$stopping)",
                        )
                        // 1.0.16 第四轮追加审计：只 return 不够——恢复出来的旧引擎/旧 TUN 仍在，按被取代收尾。
                        settleSupersededSession(
                            SessionSupersededException(
                                "restored session superseded (source=$source, token=$token, " +
                                    "current=${sessionGeneration.current()})",
                            ),
                            phase = "restored-session",
                        )
                        return
                    }
                    // 1.0.16 第二轮追加审计：恢复旧会话后也要确认守卫 TUN 真消失才报 STARTED。
                    if (!stopGuardAfterSessionEstablished(token, oldSettings, source, restore)) return
                    ServiceState.status.value = ConnectionStatus.STARTED
                    publishLanShareBannerAfterSuccess()
                    ServiceState.error.value = buildString {
                        append(
                            if (source.contains(SOURCE_IPV6_AUTO_FOLLOW)) {
                                "IPv6 自动跟随重载失败，已恢复上一个配置：$message"
                            } else {
                                "新配置启动失败，已恢复上一个配置：$message"
                            },
                        )
                        if (diskError != null) append("（$diskError）")
                    }
                    notifyStatusNow()
                    if (restore) signalRestoreStarted(generation = token)
                } else {
                    rollbackNotificationModeSettings(source, rollback, settings)
                    // 失败时清空 hash，确保修复后同样的新配置可以重试；无法恢复则明确失败并清理。
                    currentConfigHash = ""
                    ServiceState.appliedConfigHash.value = ""
                    ServiceState.appliedGeneration.value = 0L
                    // 磁盘已回滚旧会话：按旧会话模式评估防护，避免把旧 VPN TUN 当普通失败关闭。
                    currentSettings = oldSettings
                    currentConfig = oldConfig
                    currentMeta = oldMeta
                    val failurePrefix = if (source.contains(SOURCE_IPV6_AUTO_FOLLOW)) "IPv6 自动跟随重载失败" else "新配置启动失败"
                    val failureHead = if (missingTunAfterRestore) {
                        "$failurePrefix，旧配置已恢复但未建立 VPN TUN：$message"
                    } else {
                        "$failurePrefix，且旧配置无法恢复：$message" +
                            (restoreError?.let { "（恢复旧配置失败：$it）" } ?: "")
                    }
                    onEngineFailure(
                        failureHead + (diskError?.let { "（$it）" } ?: ""),
                        restore,
                        token,
                    )
                }
            }
        }
    }

    /** 当前 TUN 接口名（来自 TUN 注册事件/registerTunInterface），用于验收日志。 */
    private fun tunnelNameNow(): String = registeredInterfaceName.ifBlank { "unknown" }

    /**
     * 停掉当前引擎并关闭 TUN；幂等。只在 sessionMutex 内或销毁时调用。返回引擎是否确认停止。
     *
     * 1.0.16 第九轮追加审计：
     * - engine.stop 在工作线程执行并有界等待（超时/异常明确按未确认停止处理），不占满 sessionMutex；
     * - 未确认停止的引擎登记到 PendingEngineStopRegistry，下次断开/销毁继续重试；
     * - 迟到完成的结果只有「当前无引擎 + 会话代次未变」才写服务状态；旧引擎的 host 调用由
     *   EngineScopedHost 拦截，不会关闭新 TUN。
     */
    private suspend fun stopEngineInternal(
        closeTun: Boolean = true,
        /** 1.0.16 第十一轮：engine.stop 有界等待预算（stopFlow/finalizer 剩余总预算）。 */
        budgetMs: Long = Long.MAX_VALUE,
    ): Boolean {
        val stopSessionGeneration = sessionGeneration.current()
        // 1.0.16 第十三轮追加审计：本次 cleanup 的绝对预算 deadline。
        // engine.stop 等待耗尽预算后，内层的 engineStopConfirmed 写入与 closeTun 一律不得执行。
        val budgetDeadlineMs = ServiceDestroyPolicy.budgetDeadlineMs(budgetMs, SystemClock.elapsedRealtime())
        fun remainingBudgetMs(): Long = if (budgetDeadlineMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            ServiceDestroyPolicy.remainingBudgetMs(budgetDeadlineMs, SystemClock.elapsedRealtime())
        }
        EngineTrace.step("service", "stopEngine begin", "engine=${currentEngine?.id?.wire ?: "none"} closeTun=$closeTun")
        engineEventsJob?.cancel()
        engineEventsJob = null
        val primary = currentEngine
        synchronized(tunLock) { currentEngine = null }
        // 1.0.16 第四轮 (c)：旧引擎解绑，其遗留/在途 Warning 不再能写新会话 banner。
        lanShareBannerTracker.bindEngine(null)
        ServiceState.lanShareWildcardBanner.value = null
        if (primary != null && EngineCommands.engine === primary) EngineCommands.engine = null
        // 当前引擎 + 上次未确认停止的待停引擎（含已销毁服务实例遗留的）一起重试。
        val enginesToStop = mutableListOf<Engine>()
        if (primary != null) enginesToStop += primary
        PendingEngineStopRegistry.engines().forEach { pending ->
            if (enginesToStop.none { it === pending }) enginesToStop += pending
        }
        var stopOk = true
        if (enginesToStop.isNotEmpty()) {
            for (engine in enginesToStop) {
                // 先推进旧引擎代次：停止过程中/停止前已进入事件流的旧累计值不得再被当作当前代处理。
                val stoppedGeneration = engine.advanceGeneration()
                if (engine === primary) {
                    currentEngineGeneration = stoppedGeneration
                    trafficSplitTracker.beginGeneration(stoppedGeneration)
                    nodeTrafficAccumulator.beginGeneration(stoppedGeneration)
                }
            }
            val results = try {
                stopEnginesBounded(enginesToStop, label = "cleanup", budgetMs = budgetMs)
            } catch (c: kotlinx.coroutines.CancellationException) {
                // 停止被取消/超时：工作线程可能仍持有引擎，先把全部引擎登记为待停再向上抛，
                // 绝不让未确认停止的引擎引用随取消丢失（下次断开继续有界重试）。
                enginesToStop.forEach { PendingEngineStopRegistry.retain(it) }
                throw c
            }
            results.forEach { (engine, outcome) ->
                if (SessionDestroyEngineStopPolicy.stopConfirmed(outcome)) {
                    PendingEngineStopRegistry.remove(engine)
                } else {
                    stopOk = false
                    PendingEngineStopRegistry.retain(engine)
                    serviceLog(
                        ServiceState.LEVEL_ERROR,
                        EngineStopBoundPolicy.engineStopTimeoutMessage(
                            label = if (outcome == SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT) {
                                "engine=${engine.id.wire}"
                            } else {
                                "engine=${engine.id.wire} 异常"
                            },
                        ),
                    )
                    EngineTrace.error(
                        "service",
                        "engine.stop failed/timeout",
                        "engine=${engine.id.wire} outcome=$outcome",
                    )
                }
            }
            if (stopOk) {
                EngineTrace.step("service", "engine.stop ok", "count=${enginesToStop.size}")
            }
        }
        // 1.0.16 第四轮追加审计：记录「引擎是否确认已停」（ConnectionManager.stopService 判断是否仍需派发 ACTION_STOP）。
        // 1.0.16 第九轮：迟到完成（已有新引擎实例/会话代次已前进）不得写新会话状态。
        val stoppedReference: Any? = primary ?: enginesToStop.lastOrNull()
        val applyStopResult = if (enginesToStop.isEmpty()) {
            stopSessionGeneration == sessionGeneration.current() && currentEngine == null
        } else {
            EngineStopBoundPolicy.shouldApplyStopResult(
                stoppedEngine = stoppedReference,
                currentEngine = currentEngine,
                stopSessionGeneration = stopSessionGeneration,
                currentSessionGeneration = sessionGeneration.current(),
            )
        }
        if (!InnerSideEffectBudgetPolicy.allows(remainingBudgetMs())) {
            // 1.0.16 第十三轮：预算耗尽后不得再写 engineStopConfirmed 等共享状态。
            serviceLog(
                ServiceState.LEVEL_ERROR,
                FinalizeDestroyPolicy.budgetExhaustedMessage("engineStopResult"),
            )
        } else if (applyStopResult) {
            ServiceState.engineStopConfirmed.value = stopOk && currentEngine == null
        } else {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "late engine stop result ignored: new engine/session owns state " +
                    "(stopGeneration=$stopSessionGeneration current=${sessionGeneration.current()}, " +
                    "engine=${stoppedReference?.let { (it as? Engine)?.id?.wire ?: it.javaClass.simpleName }})",
            )
        }
        if (closeTun) {
            if (!InnerSideEffectBudgetPolicy.allows(remainingBudgetMs())) {
                // 1.0.16 第十三轮：预算耗尽后不得 closeTun（保留 TUN，fail-closed）。
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    FinalizeDestroyPolicy.budgetExhaustedMessage("closeTun"),
                )
            } else if (deferTunCloseForFailure) {
                serviceLog(ServiceState.LEVEL_WARN, "closeTun deferred: engine failure handoff to guard VPN / existing TUN")
            } else if (stopOk) {
                closeTunInternal()
            } else {
                // 1.0.16 第八轮追加审计：engine.stop 失败/超时未确认停止时不得关闭 TUN——没有引擎接管路由时
                // 关 TUN = 直连窗口；除非守卫 VPN 已确认接管阻断（系统路由在守卫黑洞内）才允许关闭旧 TUN。
                // 1.0.16 第九轮：探测异常/读不到不算「已确认阻断」（isBlockingConfirmed）。
                val guardBlocking = GuardVpnService.isBlockingConfirmed(applicationContext)
                if (InnerSideEffectBudgetPolicy.allowsCloseTun(
                        remainingBudgetMs = remainingBudgetMs(),
                        policyAllows = SessionDestroyEngineStopPolicy.shouldCloseTun(
                            engineStopOk = false,
                            guardBlocking = guardBlocking,
                        ),
                    )
                ) {
                    closeTunInternal()
                } else {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        if (!InnerSideEffectBudgetPolicy.allows(remainingBudgetMs())) {
                            FinalizeDestroyPolicy.budgetExhaustedMessage("closeTun")
                        } else {
                            "closeTun skipped: engine stop not confirmed and guard blocking not confirmed; " +
                                "keeping TUN (no direct-connection window)"
                        },
                    )
                }
            }
        }
        EngineTrace.step("service", "stopEngine end", "engine=${primary?.id?.wire ?: "none"}")
        // 停止/重载/失败清理引擎时把批量日志缓冲同步落盘，避免关键生命周期日志留在内存里丢失。
        PersistentLog.flush()
        return stopOk
    }

    /**
     * 1.0.16 第十轮追加审计：引擎停止工作线程句柄。
     * [waitTimedOut] 标记有界 join 已放弃等待；工作线程完成时据此识别「迟到完成」并记录观测，
     * 迟到结果绝不静默丢弃。
     */
    private class EngineStopWorker(
        val engine: Engine,
        val thread: Thread,
        val outcome: AtomicReference<SessionDestroyEngineStopPolicy.EngineStopOutcome?>,
        val stopSessionGeneration: Long,
        /** 1.0.16 第十一轮：捕获启动时的 acceptSeq；迟到完成不得写同代次新会话的 engineStopConfirmed。 */
        val stopAcceptSeq: Long,
        /**
         * 1.0.16 修正轮：本次停止的预算 deadline（Long.MAX_VALUE = 无额外限制）。
         * 有界等待超时后迟到完成时，若 deadline 已过（预算耗尽）不得再写 engineStopConfirmed。
         */
        val budgetDeadlineMs: Long = Long.MAX_VALUE,
        val waitTimedOut: java.util.concurrent.atomic.AtomicBoolean =
            java.util.concurrent.atomic.AtomicBoolean(false),
        val lateReported: java.util.concurrent.atomic.AtomicBoolean =
            java.util.concurrent.atomic.AtomicBoolean(false),
    )

    /**
     * 1.0.16 第九/十轮：启动引擎停止工作线程。engine.stop() 可能阻塞在非协作 native 调用上，
     * 必须放到独立线程 + 有界 join，绝不能在 sessionMutex/主线程上无限阻塞。
     * 第十轮：有界等待超时后若工作线程迟到完成，必须记录观测（日志/状态/待停登记清理）。
     */
    private fun startEngineStopWorker(
        engine: Engine,
        threadName: String,
        /** 1.0.16 修正轮：本次 engine.stop 有界等待的绝对预算 deadline（迟到完成写入门禁用）。 */
        budgetDeadlineMs: Long = Long.MAX_VALUE,
    ): EngineStopWorker {
        val outcome = AtomicReference<SessionDestroyEngineStopPolicy.EngineStopOutcome?>(null)
        val stopSessionGeneration = sessionGeneration.current()
        val stopAcceptSeq = sessionAcceptSeq.get()
        val handleRef = AtomicReference<EngineStopWorker?>(null)
        val worker = Thread({
            val result = runCatching {
                runBlocking(Dispatchers.IO) {
                    SessionDestroyEngineStopPolicy.stopWithTimeout(
                        onFailure = { t ->
                            serviceLog(
                                ServiceState.LEVEL_ERROR,
                                "$threadName engine.stop failed: ${t.javaClass.simpleName}: ${t.message}",
                            )
                        },
                    ) { engine.stop() }
                }
            }.getOrElse { t ->
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "$threadName engine.stop runner failed: ${t.javaClass.simpleName}: ${t.message}",
                )
                SessionDestroyEngineStopPolicy.EngineStopOutcome.FAILED
            }
            outcome.set(result)
            // 有界等待已超时返回之后才完成 → 迟到完成必须可观测，不静默。
            handleRef.get()?.let { handle ->
                if (handle.waitTimedOut.get()) {
                    reportLateEngineStopCompletion(handle, result)
                }
            }
        }, threadName)
        val handle = EngineStopWorker(
            engine = engine,
            thread = worker,
            outcome = outcome,
            stopSessionGeneration = stopSessionGeneration,
            stopAcceptSeq = stopAcceptSeq,
            budgetDeadlineMs = budgetDeadlineMs,
        )
        handleRef.set(handle)
        worker.isDaemon = true
        worker.start()
        return handle
    }

    /**
     * 1.0.16 第十轮：旧引擎 stop 迟到完成的统一观测与收尾。
     * - 始终记录日志/EngineTrace（不静默）；
     * - 确认停止：从 PendingEngineStopRegistry 移除；只有「当前无引擎 + 会话代次未变」才写
     *   ServiceState.engineStopConfirmed，绝不覆盖新会话；
     * - 未确认：重新登记待停引擎，供下次断开/销毁继续有界重试。
     */
    private fun reportLateEngineStopCompletion(
        worker: EngineStopWorker,
        outcome: SessionDestroyEngineStopPolicy.EngineStopOutcome,
    ) {
        if (!worker.lateReported.compareAndSet(false, true)) return
        val confirmed = SessionDestroyEngineStopPolicy.stopConfirmed(outcome)
        serviceLog(
            if (confirmed) ServiceState.LEVEL_WARN else ServiceState.LEVEL_ERROR,
            EngineStopBoundPolicy.lateCompletionMessage(worker.engine.id.wire, outcome) +
                " confirmed=$confirmed",
        )
        EngineTrace.step(
            "service",
            "late engine.stop completion",
            "engine=${worker.engine.id.wire} outcome=$outcome confirmed=$confirmed",
        )
        if (confirmed) {
            PendingEngineStopRegistry.remove(worker.engine)
            synchronized(controlStateLock) {
                val remainingBudgetMs = if (worker.budgetDeadlineMs == Long.MAX_VALUE) {
                    Long.MAX_VALUE
                } else {
                    ServiceDestroyPolicy.remainingBudgetMs(
                        worker.budgetDeadlineMs,
                        SystemClock.elapsedRealtime(),
                    )
                }
                // 1.0.16 修正轮：迟到完成不得在预算耗尽后写 engineStopConfirmed（不写 true，
                // 也不写 false 覆盖既有结论）；会话代次/acceptSeq 已被取代时同样不写。
                if (EngineStopBoundPolicy.shouldApplyLateStopConfirmed(
                        stoppedEngine = worker.engine,
                        currentEngine = currentEngine,
                        stopSessionGeneration = worker.stopSessionGeneration,
                        currentSessionGeneration = sessionGeneration.current(),
                        stopAcceptSeq = worker.stopAcceptSeq,
                        currentAcceptSeq = sessionAcceptSeq.get(),
                        remainingBudgetMs = remainingBudgetMs,
                    )
                ) {
                    ServiceState.engineStopConfirmed.value = true
                } else {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "late engine.stop confirmed result not applied to engineStopConfirmed: " +
                            "budgetOrSessionChanged (engine=${worker.engine.id.wire}, " +
                            "remainingBudgetMs=$remainingBudgetMs, " +
                            "stopGeneration=${worker.stopSessionGeneration} current=${sessionGeneration.current()})",
                    )
                }
            }
        } else {
            PendingEngineStopRegistry.retain(worker.engine)
        }
    }

    /**
     * 有界 join 多个引擎停止工作线程，返回每个引擎的停止结果（join 超时按 TIMED_OUT）。
     * 1.0.16 第十轮：join 超时后标记 waitTimedOut 并立即复核 outcome（处理「刚好完成」的竞态），
     * 迟到完成由工作线程或这里报告一次（lateReported 去重）。
     */
    private fun joinEngineStopWorkers(
        workers: List<EngineStopWorker>,
        timeoutMs: Long = SessionDestroyEngineStopPolicy.ENGINE_STOP_TIMEOUT_MS,
        joinGraceMs: Long = SessionDestroyEngineStopPolicy.ENGINE_STOP_JOIN_GRACE_MS,
        /** 1.0.16 第十一轮：外部总预算 deadline（onDestroy finalizer 硬上限）；null = 不额外限制。 */
        absoluteDeadlineMs: Long? = null,
    ): List<SessionDestroyEngineStopPolicy.EngineStopOutcome> {
        val computedDeadline = SystemClock.elapsedRealtime() +
            timeoutMs.coerceAtLeast(0L) +
            joinGraceMs.coerceAtLeast(0L)
        val deadline = if (absoluteDeadlineMs != null) {
            minOf(computedDeadline, absoluteDeadlineMs)
        } else {
            computedDeadline
        }
        for (worker in workers) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            // 预算已耗尽：绝不再 join(1ms)（会突破总预算），直接按超时处理。
            if (remaining > 0L) runCatching { worker.thread.join(remaining) }
        }
        return workers.map { worker ->
            val immediate = worker.outcome.get()
            if (immediate != null) {
                immediate
            } else {
                worker.waitTimedOut.set(true)
                val after = worker.outcome.get()
                if (after != null) {
                    reportLateEngineStopCompletion(worker, after)
                    after
                } else {
                    SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT
                }
            }
        }
    }

    /**
     * 1.0.16 第九轮：cleanupSession/stopFlow 内的引擎停止有界化。
     * 所有工作线程并行启动，总等待上限为 ENGINE_STOP_TIMEOUT_MS + JOIN_GRACE；
     * 超时返回 TIMED_OUT（调用方按未确认停止保留引擎引用与收尾入口）。
     */
    private suspend fun stopEnginesBounded(
        engines: List<Engine>,
        label: String,
        /** 1.0.16 第十一轮：本次 engine.stop 有界等待预算（stopFlow/finalizer 剩余总预算）；默认 2s+grace。 */
        budgetMs: Long = Long.MAX_VALUE,
    ): List<Pair<Engine, SessionDestroyEngineStopPolicy.EngineStopOutcome>> {
        if (engines.isEmpty()) return emptyList()
        // 1.0.16 修正轮：每个 worker 带上本次停止的绝对预算 deadline，迟到完成不得在预算耗尽后写状态。
        val deadlineMs = ServiceDestroyPolicy.budgetDeadlineMs(budgetMs, SystemClock.elapsedRealtime())
        val workers = engines.map { engine ->
            startEngineStopWorker(engine, "yuybox-$label-engine-stop", budgetDeadlineMs = deadlineMs)
        }
        val outcomes = withContext(Dispatchers.IO) {
            if (budgetMs >= Long.MAX_VALUE / 2) {
                joinEngineStopWorkers(workers)
            } else {
                val totalBudget = budgetMs.coerceAtLeast(0L)
                val stopBudget = minOf(
                    SessionDestroyEngineStopPolicy.ENGINE_STOP_TIMEOUT_MS,
                    totalBudget,
                )
                val graceBudget = minOf(
                    SessionDestroyEngineStopPolicy.ENGINE_STOP_JOIN_GRACE_MS,
                    (totalBudget - stopBudget).coerceAtLeast(0L),
                )
                joinEngineStopWorkers(
                    workers,
                    timeoutMs = stopBudget,
                    joinGraceMs = graceBudget,
                )
            }
        }
        return engines.zip(outcomes)
    }

    /**
     * 服务侧关闭 TUN。[expectedOwner] 非空时只在 TUN 仍归该引擎所有时才关闭
     * （旧引擎迟到线程绝不能关闭新引擎 TUN）。
     */
    private fun closeTunInternal(expectedOwner: Any? = null) {
        synchronized(tunLock) {
            if (expectedOwner != null && !tunOwnership.isOwnedBy(expectedOwner)) return
            tunOwnership.clear()
            runCatching { tunPfd?.close() }
            tunPfd = null
            ServiceState.warnings.value = emptyList()
        }
    }

    private suspend fun cleanupSession(budgetMs: Long = Long.MAX_VALUE): Boolean {
        // 1.0.16 第十三轮追加审计：cleanup 的剩余预算贯穿 engine.stop 与后续状态重置；
        // 预算耗尽后不得再写 ServiceState（resetSession/resetSessionMetadata）或关闭 TUN。
        val budgetDeadlineMs = ServiceDestroyPolicy.budgetDeadlineMs(budgetMs, SystemClock.elapsedRealtime())
        fun remainingBudgetMs(): Long = if (budgetDeadlineMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            ServiceDestroyPolicy.remainingBudgetMs(budgetDeadlineMs, SystemClock.elapsedRealtime())
        }
        trafficSplitTracker.reset()
        ServiceState.trafficSplit.value = TrafficSplit()
        ipv6AutoFollowDebounceJob?.cancel()
        ipv6AutoFollowDebounceJob = null
        ipv6AutoFollowPolicy.reset()
        reloadDebounceJob?.cancel()
        reloadDebounceJob = null
        pendingReloadRequest = null
        val engineStopOk = stopEngineInternal(budgetMs = remainingBudgetMs())
        if (!InnerSideEffectBudgetPolicy.allows(remainingBudgetMs())) {
            serviceLog(
                ServiceState.LEVEL_ERROR,
                FinalizeDestroyPolicy.budgetExhaustedMessage("cleanupSession"),
            )
            return engineStopOk
        }
        currentConfigHash = ""
        currentMeta = ActiveMeta.LEGACY
        trafficTracker.reset()
        ServiceEventMapper.flushLogSamples(logSeqGate)
        logSeqGate.reset()
        ServiceState.resetSession()
        // 连接失败/停止后不留半状态：会话元数据清空，下一次成功启动再提交。
        ServiceState.resetSessionMetadata()
        return engineStopOk
    }

    /**
     * 引擎启动/运行失败状态机（A 项）：
     * - 若失败时 TUN 仍在（VPN 模式），先启动守卫 VPN 接管黑洞 TUN，再清理失败引擎；
     *   守卫也失败时保留现有 TUN 黑洞和服务，绝不直接关闭唯一 TUN 造成静默直连。
     * - 无 TUN/非 VPN 模式才走普通失败清理。
     */
    /**
     * 1.0.16 第十一轮追加审计：登记本轮自动恢复的 pending 信号（带 generation/target/requestToken）。
     * 同一时间只有一个 pending；新恢复请求取代旧请求时记录日志（旧请求由新请求接管终态）。
     */
    private fun beginPendingRestore(
        generation: Long,
        target: String?,
        restartToken: String?,
        startId: Int,
    ) {
        val ttlToken: Long
        synchronized(restoreSignalLock) {
            if (pendingRestoreSignal) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "auto-restore signal superseded: old generation=$pendingRestoreGeneration " +
                        "target=${pendingRestoreTarget ?: "active"} -> new generation=$generation " +
                        "target=${target ?: "active"}",
                )
            }
            pendingRestoreSignal = true
            pendingRestoreGeneration = generation
            pendingRestoreTarget = target
            pendingRestoreRestartToken = restartToken
            pendingRestoreStartId = startId
            pendingRestoreStartedAtMs = SystemClock.elapsedRealtime()
            pendingRestoreTtlToken += 1L
            ttlToken = pendingRestoreTtlToken
        }
        // 1.0.16 第十二轮：执行期等待超过 TTL 仍未写终局时，由 TTL 看护写 failed(timeout)。
        restoreSignalHandler.postDelayed(
            { onPendingRestoreTtlExpired(ttlToken) },
            com.yuybox.app.system.RestoreSignalPolicy.RESTORE_EXECUTION_TTL_MS,
        )
    }

    private fun pendingRestoreSnapshotLocked(): com.yuybox.app.system.RestoreSignalPolicy.Pending? {
        if (!pendingRestoreSignal) return null
        return com.yuybox.app.system.RestoreSignalPolicy.Pending(
            generation = pendingRestoreGeneration,
            target = pendingRestoreTarget,
            restartToken = pendingRestoreRestartToken,
            startId = pendingRestoreStartId,
        )
    }

    private fun clearPendingRestoreLocked() {
        pendingRestoreSignal = false
        pendingRestoreTarget = null
        pendingRestoreGeneration = -1L
        pendingRestoreRestartToken = null
        pendingRestoreStartId = 0
        pendingRestoreStartedAtMs = 0L
    }

    /**
     * 1.0.16 第十二轮：销毁是全局终局。必须在 restoreSignalLock 内与 pending START 重派判定
     * 一起完成，防止另一处同时写终局/重复派发 START。
     */
    private fun consumePendingRestoreForDestroyLocked(): Boolean {
        if (!pendingRestoreSignal) return false
        clearPendingRestoreLocked()
        return true
    }

    /**
     * 1.0.16 第十二轮：pending restore 执行期 TTL 到期兜底终局。
     * 只终结仍属于该 ttlToken 的 pending；若其他路径（新进程/跳板/服务）已写出终态则不覆盖。
     */
    private fun onPendingRestoreTtlExpired(ttlToken: Long) {
        var expiredRestartToken: String? = null
        val expired = synchronized(restoreSignalLock) {
            if (!pendingRestoreSignal || pendingRestoreTtlToken != ttlToken) return
            val now = SystemClock.elapsedRealtime()
            if (!com.yuybox.app.system.RestoreSignalPolicy.isExecutionTtlExpired(
                    pendingRestoreStartedAtMs,
                    now,
                )
            ) {
                return
            }
            expiredRestartToken = pendingRestoreRestartToken
            clearPendingRestoreLocked()
            true
        }
        if (!expired) return
        // 终态已由新进程/跳板写出时不得覆盖（跨进程竞态的保守处理）。
        val currentStatus = com.yuybox.app.system.ProcessRestart.readRestoreStatus(applicationContext)
        val currentGeneration = com.yuybox.app.system.ProcessRestart.readTrampolineGeneration(applicationContext)
        if (!com.yuybox.app.system.RestoreHandoffPolicy.generationOwnedBy(currentGeneration, expiredRestartToken)) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "auto-restore TTL expired but this round no longer owns generation " +
                    "(status=${currentStatus ?: "none"}, current=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(currentGeneration)}, " +
                    "expired=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(expiredRestartToken)}); keep existing state",
            )
            return
        }
        val outcome = com.yuybox.app.system.ProcessRestart.writeFailedTerminalIfNotTerminal(
            applicationContext,
            com.yuybox.app.system.RestoreSignalPolicy.timeoutStatus(),
            expiredRestartToken,
        )
        if (outcome != ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "auto-restore TTL expired but terminal update skipped (outcome=$outcome status=${currentStatus ?: "none"}); keep existing state",
            )
            return
        }
        serviceLog(
            ServiceState.LEVEL_WARN,
            "auto-restore status=failed (timeout): pending restore exceeded TTL " +
                "${com.yuybox.app.system.RestoreSignalPolicy.RESTORE_EXECUTION_TTL_MS}ms",
        )
    }

    /**
     * 1.0.16 第十一轮追加审计：只有匹配 pending 归属的 started 事件才消费信号；
     * 无关/旧代次/旧目标的成功不得把本轮恢复标成 started。返回 true 表示本次写出终态。
     */
    private fun signalRestoreStarted(
        generation: Long? = null,
        target: String? = null,
        startId: Int? = null,
        restartToken: String? = null,
    ): Boolean {
        var consumedRestartToken: String? = null
        val consumed = synchronized(restoreSignalLock) {
            val pending = pendingRestoreSnapshotLocked() ?: return false
            // 1.0.16 第十二轮：restart-in-flight 不假成功——切内核交接中不写 started，等真正服务确认或 TTL/销毁写失败。
            val serviceConfirmed =
                ServiceState.status.value == ConnectionStatus.STARTED && currentEngine != null
            val restartInFlight = com.yuybox.app.system.ProcessRestart.isRestartInFlight()
            if (!com.yuybox.app.system.RestoreSignalPolicy.startedAllowed(
                    restartInFlight = restartInFlight,
                    serviceConfirmed = serviceConfirmed,
                )
            ) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "auto-restore started signal deferred: restartInFlight=$restartInFlight " +
                        "serviceConfirmed=$serviceConfirmed (generation=$generation); " +
                        "waiting for real service confirmation or TTL failure",
                )
                return false
            }
            val inFlight = restoreCommandInFlightStartId
            if (com.yuybox.app.system.RestoreSignalPolicy.shouldRejectInFlightSignal(
                    pendingStartId = pending.startId,
                    inFlightStartId = inFlight,
                    eventStartId = startId,
                )
            ) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "auto-restore started signal ignored: command in flight startId=$inFlight " +
                        "but pending startId=${pending.startId} (newer restore request owns terminal)",
                )
                return false
            }
            val event = com.yuybox.app.system.RestoreSignalPolicy.Event(
                generation = generation,
                target = target,
                startId = startId,
                restartToken = restartToken ?: pending.restartToken,
            )
            if (!com.yuybox.app.system.RestoreSignalPolicy.matches(pending, event)) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "auto-restore started signal ignored (mismatched): event generation=$generation " +
                        "target=${target ?: "-"} pending generation=${pending.generation} " +
                        "target=${pending.target ?: "-"}",
                )
                return false
            }
            consumedRestartToken = pending.restartToken
            clearPendingRestoreLocked()
            true
        }
        if (!consumed) return false
        val outcome = com.yuybox.app.system.ProcessRestart.writeRestoreStatus(
            applicationContext,
            com.yuybox.app.system.RestoreHandoffPolicy.STATUS_STARTED,
            consumedRestartToken,
        )
        if (outcome != ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "auto-restore started terminal skipped (outcome=$outcome generation=$generation " +
                    "token=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(consumedRestartToken)}): " +
                    "terminal/newer round owns restore-status",
            )
            return false
        }
        serviceLog(ServiceState.LEVEL_INFO, "auto-restore status=started (generation=$generation)")
        return true
    }

    /**
     * 1.0.16 第十一轮追加审计：只有匹配 pending 归属的 failed 事件才消费信号。
     * 用户停止/服务销毁等全局事件用 force=true；其余失败必须带 generation（必要时 target）。
     */
    private fun signalRestoreFailed(
        reason: String,
        generation: Long? = null,
        target: String? = null,
        force: Boolean = false,
        startId: Int? = null,
        restartToken: String? = null,
    ): Boolean {
        var consumedRestartToken: String? = null
        val consumed = synchronized(restoreSignalLock) {
            val pending = pendingRestoreSnapshotLocked() ?: return false
            val inFlight = restoreCommandInFlightStartId
            if (!force && com.yuybox.app.system.RestoreSignalPolicy.shouldRejectInFlightSignal(
                    pendingStartId = pending.startId,
                    inFlightStartId = inFlight,
                    eventStartId = startId,
                )
            ) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "auto-restore failed signal ignored: command in flight startId=$inFlight " +
                        "but pending startId=${pending.startId} (reason=${reason.take(60)})",
                )
                return false
            }
            val event = com.yuybox.app.system.RestoreSignalPolicy.Event(
                generation = generation,
                target = target,
                force = force,
                startId = startId,
                restartToken = restartToken ?: pending.restartToken,
            )
            if (!com.yuybox.app.system.RestoreSignalPolicy.matches(pending, event)) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "auto-restore failed signal ignored (mismatched): reason=${reason.take(60)} " +
                        "event generation=$generation target=${target ?: "-"} force=$force " +
                        "pending generation=${pending.generation} target=${pending.target ?: "-"}",
                )
                return false
            }
            consumedRestartToken = pending.restartToken
            clearPendingRestoreLocked()
            true
        }
        if (!consumed) return false
        val outcome = com.yuybox.app.system.ProcessRestart.writeFailedTerminalIfNotTerminal(
            applicationContext,
            com.yuybox.app.system.RestoreHandoffPolicy.failedStatus(reason),
            consumedRestartToken,
        )
        if (outcome != ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "auto-restore failed terminal skipped (outcome=$outcome reason=${reason.take(60)} " +
                    "token=${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(consumedRestartToken)}): " +
                    "terminal/newer round owns restore-status",
            )
            return false
        }
        serviceLog(ServiceState.LEVEL_WARN, "auto-restore status=failed (${reason.take(80)})")
        return true
    }

    /**
     * 1.0.16 第十一轮追加审计：停止类事件只终结「排在停止之前」的 restore 请求。
     * 队列里 STOP 之后才到达的新 restore START（startId 更大）不能被旧停止误消费，
     * 否则用户停止后显式重试/新恢复会明明启动成功却永远没有 started 终态。
     */
    private fun signalRestoreFailedForStop(reason: String, stopStartId: Int?): Boolean {
        val pendingStartId = synchronized(restoreSignalLock) {
            if (!pendingRestoreSignal) return false
            pendingRestoreStartId
        }
        if (!com.yuybox.app.system.RestoreSignalPolicy.stopShouldTerminatePending(
                pendingStartId = pendingStartId,
                stopStartId = stopStartId,
            )
        ) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "stop will not consume newer pending restore (reason=$reason " +
                    "pendingStartId=$pendingStartId stopStartId=$stopStartId)",
            )
            return false
        }
        return signalRestoreFailed(reason, force = true)
    }

    /**
     * 1.0.16 第十一轮追加审计：restore START 提前返回（preserve/代次变化等）的统一终态收尾。
     * 健康 STARTED 记 started；否则按代次是否已变化写明确 failed，绝不让 pending 悬挂。
     */
    private fun finalizePreservedRestore(
        source: String,
        generation: Long?,
        target: String?,
        startId: Int? = null,
    ) {
        if (generation == null) return
        val healthyStarted = ServiceState.status.value == ConnectionStatus.STARTED && currentEngine != null
        val generationStale = sessionGeneration.current() != generation
        val status = com.yuybox.app.system.RestoreSignalPolicy.terminalStatusForPreserved(
            generationStale = generationStale,
            healthyStarted = healthyStarted,
        )
        serviceLog(
            ServiceState.LEVEL_WARN,
            "restore START preserved/early-return (source=$source generation=$generation " +
                "currentGeneration=${sessionGeneration.current()} healthyStarted=$healthyStarted); " +
                "writing terminal=$status",
        )
        if (com.yuybox.app.system.RestoreHandoffPolicy.isFailedStatus(status)) {
            val reason = status.removePrefix(
                com.yuybox.app.system.RestoreHandoffPolicy.STATUS_FAILED + ":",
            )
            signalRestoreFailed(
                reason,
                generation = generation,
                target = target,
                startId = startId,
            )
        } else {
            signalRestoreStarted(
                generation = generation,
                target = target,
                startId = startId,
            )
        }
    }

    private suspend fun onEngineFailure(
        message: String,
        restore: Boolean = false,
        generation: Long? = null,
    ) {
        val tunActive = tunPfd != null
        val vpnMode = currentSettings.serviceMode == ServiceMode.VPN
        // 1.0.16 收尾轮：在入口捕获失败会话的 (generation, acceptSeq)，守卫接管前/后都在锁内复检。
        val failureGeneration: Long
        val failureAcceptSeq: Long
        synchronized(controlStateLock) {
            failureGeneration = generation ?: sessionGeneration.current()
            failureAcceptSeq = sessionAcceptSeq.get()
        }
        // 1.0.16 第九轮：只有实测确认守卫阻断才算已接管（探测异常/读不到不能当作已阻断）。
        val guardAlreadyBlocking = vpnMode && GuardVpnService.isBlockingConfirmed(applicationContext)
        val guardReady = runCatching {
            if (vpnMode && (tunActive || guardAlreadyBlocking)) {

                val outcome = guardTakeoverGate.takeover(
                    expectedGeneration = failureGeneration,
                    expectedAcceptSeq = failureAcceptSeq,
                    startGuard = { ownershipToken ->
                        GuardVpnService.startAndWait(applicationContext, ownerToken = ownershipToken)
                    },
                    rollbackGuard = { ownershipToken ->
                        rollbackGuardTakeover(ownershipToken, failureGeneration, failureAcceptSeq)
                    },
                    log = { level, logMessage -> serviceLog(level, logMessage) },
                )
                outcome == GuardTakeoverGate.Outcome.CONFIRMED
            } else false
        }.getOrDefault(false)

        val decision = EngineSwitchGuardPolicy.evaluateEngineFailure(vpnMode, tunActive, guardReady)
        // NORMAL_FAILURE / BLOCKED_BY_GUARD 复位 false；BLOCKED_BY_EXISTING_TUN 保持 true。
        // 必须在任何 engine.stop()/cleanupSession() 之前设置，否则 stop 会关闭唯一 TUN。
        deferTunCloseForFailure = EngineSwitchGuardPolicy.failureKeepsDeferredTunClose(decision)
        when (decision) {
            EngineSwitchGuardPolicy.FailureOutcome.NORMAL_FAILURE -> {
                onSessionFailure(message, restore, generation)
            }
            EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_GUARD -> {
                // 守卫已接管 VPN：先停止失败引擎/关闭旧 TUN（已被守卫替换），再进入 FAILED/阻断。
                deferTunCloseForFailure = false
                onSessionFailure(
                    message + "；内核启动失败，已启用守卫 VPN 阻断网络以防直连；请重试连接或手动停止代理",
                    restore,
                    generation,
                )
            }
            EngineSwitchGuardPolicy.FailureOutcome.BLOCKED_BY_EXISTING_TUN -> {
                // 守卫未就绪：保留现有 TUN（无内核读取，黑洞阻断）与服务，禁止关闭唯一 VPN。
                enterExistingTunBlocked(
                    message + "；内核启动失败且守卫 VPN 未能启动，已保留 TUN 阻断网络；请重试连接或手动停止代理",
                    restore,
                    generation,
                )
            }
        }
    }

    /**
     * 进入「保留现有 TUN 黑洞」终态（不 stopSelf、不 closeTun）。
     * 调用前/内必须确保 deferTunCloseForFailure = true 早于任何 engine.stop()。
     */
    private suspend fun enterExistingTunBlocked(
        message: String,
        restore: Boolean = false,
        generation: Long? = null,
    ) {
        deferTunCloseForFailure = true

        // 保留 tunPfd 与服务存活；stopping 阻止后续事件/重试自动关闭，用户手动停止会走 stopEverything。
        stopping = true
        reloadDebounceJob?.cancel()
        reloadDebounceJob = null
        stopEngineInternal(closeTun = false)
        currentConfigHash = ""
        ServiceState.status.value = ConnectionStatus.FAILED
        // 1.0.16 第三轮：内核/引擎错误原文写 UI 前统一脱敏。
        ServiceState.error.value = LogRedactor.redact(message)
        ServiceState.resetSessionMetadata()
        if (restore) signalRestoreFailed("blocked-existing-tun", generation = generation)
        runCatching { notifyStatusNow() }
        postFailureNotification(message)
    }

    private suspend fun onSessionFailure(
        message: String,
        restore: Boolean = false,
        generation: Long? = null,
    ) {
        if (restore) signalRestoreFailed(message, generation = generation)
        deferTunCloseForFailure = false

        // 先置 stopping，避免 cleanup 里的 closeService 回调把状态覆盖成 STOPPED 或触发重连。
        stopping = true
        ServiceState.status.value = ConnectionStatus.FAILED
        ServiceState.error.value = LogRedactor.redact(message)
        cleanupSession()
        postFailureNotification(message)
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        foregroundStarted = false
        // 1.0.16 第四轮追加审计：用当前会话的 startId 调 stopSelf(id)——期间若有更新的 ACTION_START 送达
        // （lastStartCommandId 前进），stopSelf 不生效，排队 START 不被 onDestroy 吞掉。
        stopSelfIfNoNewerStart(sessionStartCommandId.takeIf { it > 0 })
    }

    /**
     * 1.0.16 第三轮追加审计：停止请求携带发起时 generation（[stopGeneration]）。
     * 若执行时当前 generation 已前进（新的停止/onRevoke 已接管），旧停止只清理对应旧代次残留，
     * 绝不触碰新会话（不写 STOPPED、不停新引擎/TUN/守卫）。返回 true 表示本次停止实际处理了会话清理。
     */
    private suspend fun stopEverything(
        command: SessionControlCommand.Stop,
        stopSelf: Boolean,
        waitMs: Long = StopLockWaitPolicy.MAX_WAIT_MS,
        budgetMs: Long = Long.MAX_VALUE,
        /**
         * 1.0.16 第十二轮追加审计：true = onDestroy finalizer 排空路径。
         * StopRequested（stopGeneration == null）不推进代次；等锁超时也不写状态/不安排重试。
         */
        finalizerDrain: Boolean = false,
        insideLockStale: (() -> String?)? = null,
    ): Boolean {
        val startedAtMs = SystemClock.elapsedRealtime()
        // 1.0.16 第五轮追加审计：停止体与 reload/切内核/IPv6 跟随/引擎失败/守卫接管共用同一 sessionMutex。
        // 若 reload 正在 sessionMutex 内挂起（如 engine.reload 等待），STOP 必须等它结束才能停引擎/关 TUN，
        // 不允许绕过锁并发执行（reload 恢复后会先校验代次并按被取代收尾，绝不写 STARTED）。
        // 1.0.16 第六/八轮：等锁有上限（reload 挂起时不能无限等待）；拿到锁后再做一次代次/身份校验；
        // 超时收尾带代次校验并安排延迟清理真正停引擎/TUN/守卫（见 onStopWaitTimeout）。
        if (waitMs <= 0L || !StopLockWaitPolicy.acquireWithin(sessionMutex, waitMs)) {
            // 等锁/排队超时：推进 generation、写 FAILED + 可重试错误，并清掉停止卡死标志
            // （见 onStopWaitTimeout），下一次 START/STOP 才能进入。
            if (finalizerDrain) {
                // 1.0.16 第十二轮：finalizer 排空路径等锁超时后由 finalizer 的硬预算/守卫决定
                // 状态与是否保留收尾入口，不得在这里写状态或推进代次。
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "onDestroy pending ${command.source} wait timeout (waitMs=$waitMs): " +
                        "finalizer owns state/budget; no generation advance or state write",
                )
            } else {
                onStopWaitTimeout(command, waitMs)
            }
            return false
        }
        try {
            // 1.0.16 第六轮：代次/引擎身份校验进锁内复检（提交时通过到执行前仍可能被新停止/新会话/换引擎取代）。
            val staleReason = insideLockStale?.invoke()
            if (staleReason != null) {
                serviceLog(ServiceState.LEVEL_WARN, staleReason)
                return false
            }
            // 1.0.16 第九轮追加审计：StopRequested（stopGeneration == null）在锁内复检会话代次 +
            // 新会话接受序号，并在 controlStateLock 内推进 generation；旧事件不得停掉新会话。
            // 1.0.16 第十一轮追加审计：正常 Stop（stopGeneration != null）同样在锁内复检 acceptSeq：
            // 代次相同但新会话已被接受（acceptSeq 前进）时旧 Stop 不得停掉新会话。
            val resolvedStopGeneration = synchronized(controlStateLock) {
                val currentAcceptSeq = sessionAcceptSeq.get()
                val acceptSeqStale = StopRequestPolicy.staleAcceptSeqReason(
                    command.acceptSeqAtSubmit,
                    currentAcceptSeq,
                )
                if (acceptSeqStale != null) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "stale ${command.source} ignored inside sessionMutex: $acceptSeqStale",
                    )
                    return false
                }
                if (command.stopGeneration == null) {
                    val currentGeneration = sessionGeneration.current()
                    val expectedGeneration = command.expectedGeneration
                    if (expectedGeneration != null && expectedGeneration != currentGeneration) {
                        serviceLog(
                            ServiceState.LEVEL_WARN,
                            "stale ${command.source} ignored inside sessionMutex: expectedGeneration=" +
                                "$expectedGeneration current=$currentGeneration",
                        )
                        return false
                    }
                    if (!finalizerDrain) {
                        advanceSessionGeneration()
                    } else {
                        // 1.0.16 第十二轮：finalizer 排空 StopRequested 不推进代次（不自我判 stale）。
                        val resolved = FinalizeDestroyPolicy.drainedStopGeneration(
                            expectedGeneration = expectedGeneration,
                            currentGeneration = currentGeneration,
                        )
                        if (resolved == null) {
                            serviceLog(
                                ServiceState.LEVEL_WARN,
                                "stale ${command.source} ignored inside sessionMutex: " +
                                    "expectedGeneration=$expectedGeneration current=$currentGeneration",
                            )
                            return false
                        }
                        resolved
                    }
                } else {
                    command.stopGeneration
                }
            }
            // 1.0.16 第十一轮：等锁已消耗的预算要从 stopFlow 预算里扣掉（总预算硬上限，不重复给一份）。
            val remainingBudgetMs = if (budgetMs >= Long.MAX_VALUE / 2) {
                Long.MAX_VALUE
            } else {
                (budgetMs - (SystemClock.elapsedRealtime() - startedAtMs)).coerceAtLeast(0L)
            }
            // 1.0.16 第十一轮：真正执行的停止终结排在它之前的 pending 恢复信号（不误消费 STOP 之后的新 START）。
            // 1.0.16 第十三轮：预算已耗尽时不得再产生恢复信号等内层副作用（保留收尾入口）。
            if (remainingBudgetMs > 0L) {
                signalRestoreFailedForStop("session-stop", command.stopStartId)
            }
            return stopFlow.run(
                stopGeneration = resolvedStopGeneration,
                userStop = command.userStop,
                stopSelf = stopSelf,
                stopStartId = command.stopStartId,
                budgetMs = remainingBudgetMs,
            )
        } finally {
            sessionMutex.unlock()
        }
    }

    /** 1.0.16 第四轮追加审计：停止执行体（SessionStopFlow）的 Android 侧动作。 */
    private val stopFlow: SessionStopFlow by lazy {
        SessionStopFlow(
            generation = sessionGeneration,
            effects = ServiceStopEffects(),
            nowMs = { SystemClock.elapsedRealtime() },
        )
    }

    private inner class ServiceStopEffects : SessionStopFlow.Effects {
        override fun isStopInProgress(): Boolean = stopInProgress
        override fun setStopInProgress(value: Boolean) { stopInProgress = value }
        override fun isStopping(): Boolean = stopping
        override fun setStopping(value: Boolean) { stopping = value }
        override fun hasUserStopMarker(): Boolean =
            com.yuybox.app.system.ProcessRestart.hasUserStopMarker(applicationContext)
        override fun persistGeneration(token: Long) {
            com.yuybox.app.system.ProcessRestart.writeSessionGeneration(applicationContext, token)
        }
        override fun beginStop() {
            pendingReloadRequest = null
            deferTunCloseForFailure = false

            trafficSplitTracker.reset()
            ServiceState.trafficSplit.value = TrafficSplit()
            ServiceState.status.value = ConnectionStatus.STOPPING
        }
        override suspend fun cleanupEngineAndSession(budgetMs: Long): Boolean = cleanupSession(budgetMs)
        override fun commitStopped() {
            ServiceState.status.value = ConnectionStatus.STOPPED
            ServiceState.error.value = null
            ServiceState.connectedProfileName.value = ""
            ServiceState.connectedGroupName.value = ""
        }
        override fun commitEngineStopFailed() {
            // 1.0.16 第九轮：超时/异常都必须明确写「未确认 + 超时/重试」，不能只报模糊异常。
            val message = "停止请求已执行，但引擎停止未确认（engine.stop 异常或超时）；" +
                "已保留 TUN 阻断与收尾入口，请重试断开或手动结束服务"
            serviceLog(ServiceState.LEVEL_ERROR, message)
            ServiceState.status.value = ConnectionStatus.FAILED
            ServiceState.error.value = LogRedactor.redact(message)
            runCatching { notifyStatusNow() }
        }
        override fun stopForeground() {
            runCatching { ServiceCompat.stopForeground(this@YuyVpnService, ServiceCompat.STOP_FOREGROUND_REMOVE) }
            foregroundStarted = false
        }
        override suspend fun stopGuard(timeoutMs: Long): GuardStopEvidence {
            // 1.0.16 第四轮追加审计：不在这里重写 user-stop marker（入口已写）——重写会覆盖
            // 用户新 START 刚清掉的 marker，把 stop→start 里的 START 误判成 user-stop 拒绝吞掉。
            // 1.0.16 第十一轮：确认等待按调用方传入的剩余总预算截断（onDestroy finalizer 硬上限）。
            val stopConfirmed = runCatching {
                GuardVpnService.stop(
                    applicationContext,
                    recordUserStop = false,
                    confirmTimeoutMs = timeoutMs,
                )
            }.getOrDefault(false)
            val blocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true)
            val alive = runCatching { GuardVpnService.isGuardProcessAlive(applicationContext) }.getOrDefault(true)
            return GuardStopEvidence(
                stopConfirmed = stopConfirmed && !blocking && !alive,
                blocking = blocking,
                alive = alive,
            )
        }
        override fun commitGuardStillBlocking(evidence: GuardStopEvidence) {
            val message = com.yuybox.app.system.GuardRestorePolicy
                .userStopStillBlockingMessage(evidence.blocking, evidence.alive)
            serviceLog(ServiceState.LEVEL_ERROR, message)
            ServiceState.status.value = ConnectionStatus.FAILED
            ServiceState.error.value = LogRedactor.redact(message)
            runCatching { notifyStatusNow() }
        }
        override fun stopSelf(stopStartId: Int?) = stopSelfIfNoNewerStart(stopStartId)
        override suspend fun cleanupStale(stopGeneration: Long, effectiveUserStop: Boolean) =
            cleanupStaleStopArtifacts(stopGeneration, effectiveUserStop)
        override fun log(level: Int, message: String) = serviceLog(level, message)
        override fun scheduleStopRetry(
            stopGeneration: Long,
            userStop: Boolean,
            stopStartId: Int?,
            nextAttempt: Int,
        ): Boolean = this@YuyVpnService.scheduleStopRetry(
            source = "stopFlow",
            stopGeneration = stopGeneration,
            userStop = userStop,
            stopStartId = stopStartId,
            firstAttempt = nextAttempt,
        )
    }

    /**
     * 1.0.16 第三轮追加审计：旧 stopEverything 的 generation 已被新停止/新会话取代。
     * 只清理与旧代次绑定的残留（旧 pending reload），绝不触碰新会话/新引擎/TUN/状态。
     * 1.0.16 第四轮追加审计：用户停止时仍要确认守卫黑洞真消失（stop 后实测复核，仍阻断写 FAILED），
     * 且绝不清掉进行中/新停止的 stopInProgress 标记或守卫确认。
     */
    private suspend fun cleanupStaleStopArtifacts(stopGeneration: Long, effectiveUserStop: Boolean) {
        serviceLog(
            ServiceState.LEVEL_WARN,
            "stale stopEverything ignored: stopGeneration=$stopGeneration current=${sessionGeneration.current()} " +
                "userStop=$effectiveUserStop (newer stop/session owns state; not touching engine/TUN/status)",
        )
        val pending = pendingReloadRequest
        if (pending != null &&
            StopRequestPolicy.canClearPendingReload(stopGeneration, pending.generation, sessionGeneration.current())
        ) {
            pendingReloadRequest = null
            reloadDebounceJob?.cancel()
            reloadDebounceJob = null
        }
        if (effectiveUserStop && currentEngine == null &&
            ServiceState.status.value != ConnectionStatus.STARTED &&
            ServiceState.status.value != ConnectionStatus.STARTING
        ) {
            val blocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true)
            val alive = runCatching { GuardVpnService.isGuardProcessAlive(applicationContext) }.getOrDefault(true)
            if (com.yuybox.app.system.GuardRestorePolicy.userStopUiOutcome(blocking, alive) ==
                com.yuybox.app.system.GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT
            ) {
                runCatching { GuardVpnService.stop(applicationContext, recordUserStop = false) }
                // 1.0.16 第四轮：stale 用户停止同样要复核守卫真消失，不能调完就丢弃结果。
                val blockingAfter = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true)
                val aliveAfter = runCatching { GuardVpnService.isGuardProcessAlive(applicationContext) }.getOrDefault(true)
                if (com.yuybox.app.system.GuardRestorePolicy.userStopUiOutcome(blockingAfter, aliveAfter) ==
                    com.yuybox.app.system.GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT
                ) {
                    val message = com.yuybox.app.system.GuardRestorePolicy
                        .userStopStillBlockingMessage(blockingAfter, aliveAfter)
                    serviceLog(ServiceState.LEVEL_ERROR, message)
                    ServiceState.status.value = ConnectionStatus.FAILED
                    ServiceState.error.value = LogRedactor.redact(message)
                    runCatching { notifyStatusNow() }
                }
            }
        }
    }

    // ===================== 引擎事件 → ServiceState =====================

    private fun handleEngineEvent(engine: Engine, event: EngineEvent) {
        // 1.0.16 第九轮追加审计：只有当前引擎实例的事件才能写服务状态。
        // 旧引擎 stop 迟到完成/在途遥测（Traffic/Groups/Delays/Connections/TunRegistered）一律丢弃，
        // 不得覆盖新会话状态（TUN 关闭由 EngineScopedHost 另行拦截）。
        if (currentEngine !== engine) return
        if (event is EngineEvent.Delays && (event.generation <= 0L ||
                event.generation != currentEngineGeneration || event.generation != engine.generation)) return
        if (event is EngineEvent.OutboundTraffic) {
            // 服务层按当前代次丢弃旧事件：reload/stop/切内核前缓冲或在途的旧累计值不得串入新会话。
            // 引擎侧已在取数前捕获代次快照、emit 前复检同代（1.0.15 #1-B），这里再按当前代次复核：
            // 事件代次必须同时等于服务当前代次与该引擎当前代次，否则一律丢弃。
            if (event.generation != currentEngineGeneration || event.generation != engine.generation) return
            trafficSplitTracker.onOutbound(event.tag, event.uplinkTotal, event.downloadTotal, event.generation)
            val nodeDeltas = nodeTrafficAccumulator.onCumulative(
                event.tag,
                event.uplinkTotal,
                event.downloadTotal,
                event.generation,
            )
            if (nodeDeltas.isNotEmpty()) {
                (application as YuyBoxApp).nodeTrafficStore.addDeltas(nodeDeltas)
            }
        }
        if (ServiceEventMapper.applyTelemetry(event, logSeqGate, trafficTracker)) return
        when (event) {
            is EngineEvent.TunRegistered -> {
                // 1.0.16 第九轮：旧引擎迟到事件不得写新会话状态。
                // 1.0.16 第十轮：身份复核与写入必须在 tunLock 内原子完成（与 currentEngine 替换互斥），
                // 避免旧引擎事件通过检查后被新引擎替换、再把旧接口名写进新会话状态。
                val name = event.name
                var accepted = false
                var changed = false
                synchronized(tunLock) {
                    if (currentEngine === engine) {
                        accepted = true
                        if (registeredInterfaceName != name) {
                            registeredInterfaceName = name
                            changed = true
                        }
                    }
                }
                if (!accepted) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "stale EngineEvent.TunRegistered ignored: engine no longer current",
                    )
                } else if (changed) {
                    serviceLog(ServiceState.LEVEL_INFO, "tun interface registered: $name")
                }
            }
            is EngineEvent.Failed -> {
                serviceLog(ServiceState.LEVEL_ERROR, "engine failed: ${LogRedactor.redact(event.message)}")
                // 22：onEngineFailure 走同一 sessionMutex 队列，和 start/reload/stop 串行。
                // 1.0.16 第五轮追加审计：捕获事件时的引擎与代次，锁内复核；旧引擎/旧代次的 fatal 事件
                // 不得把已经换代的新会话打成 FAILED（在途事件不能停/杀新会话）。
                if (event.fatal) {
                    val eventEngine = engine
                    val eventGeneration = sessionGeneration.current()
                    ioScope.launch {
                        sessionMutex.withLock {
                            if (currentEngine !== eventEngine || sessionGeneration.current() != eventGeneration) {
                                serviceLog(
                                    ServiceState.LEVEL_WARN,
                                    "stale EngineEvent.Failed ignored: engine/session no longer current " +
                                        "(eventGeneration=$eventGeneration current=${sessionGeneration.current()})",
                                )
                                return@withLock
                            }
                            onEngineFailure(event.message)
                        }
                    }
                }
            }
            is EngineEvent.Warning -> {
                // 1.0.16 第三轮：引擎非致命提示（如 lanShare 通配监听未校验）必须进 UI 横幅，不能只留日志 WARN。
                // 1.0.16 第四轮追加审计 (c)：旧引擎（非当前引擎实例）遗留的在途 Warning 不得设置新会话 banner；
                // 只有当前引擎的 Warning 才更新横幅，且只有固定「通配监听未校验」文案才写成 banner。
                val raw = event.message?.takeIf { it.isNotBlank() }
                if (!lanShareBannerTracker.onWarning(engine, raw)) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "stale EngineEvent.Warning ignored: engine no longer current",
                    )
                } else {
                    ServiceState.lanShareWildcardBanner.value =
                        LanShareBannerTracker.bannerFor(lanShareBannerTracker.lastUnverifiedResult)
                    if (raw != null) serviceLog(ServiceState.LEVEL_WARN, raw)
                }
            }
            is EngineEvent.StopRequested -> {
                if (!stopping && currentEngine === engine) {
                    // 1.0.16 第四轮追加审计：走同一 FIFO 控制队列（与 ACTION_STOP/ACTION_START 严格按到达顺序）。
                    // 1.0.16 第五轮追加审计：除引擎身份外还必须验代次——提交时捕获会话代次与引擎代次，
                    // 执行时任一已前进即丢弃（旧代次/旧引擎/同引擎跨 reload 的迟到事件不得停掉新会话）。
                    // 1.0.16 第六轮：引擎代次取事件在 emit 时盖的戳（event.generation），不在接收时现读 engine.generation。
                    // stopStartId 取提交时的最新 startId：若之后有新的 ACTION_START 送达，stopSelf 不生效。
                    submitStopCommand(
                        SessionControlCommand.Stop(
                            source = "EngineEvent.StopRequested",
                            stopGeneration = null,
                            userStop = false,
                            stopStartId = lastStartCommandId,
                            expectedEngine = engine,
                            expectedGeneration = sessionGeneration.current(),
                            expectedEngineGeneration = event.generation,
                        ),
                    )
                }
            }
            EngineEvent.ReloadRequested -> {
                if (!stopping && currentEngine === engine) {
                    // 1.0.16 第五轮追加审计：引擎请求重载也进控制队列（不再 ioScope.launch 绕过队列），
                    // 捕获提交时代次，排队期间被停止/换代则按旧代次丢弃。
                    submitControlCommand(
                        SessionControlCommand.Reload(
                            source = "serviceReload",
                            requestGeneration = sessionGeneration.current(),
                            startId = lastStartCommandId,
                        ),
                    )
                }
            }
            else -> Unit
        }
    }

    // ===================== 通知/错误文案 =====================

    /**
     * 1.0.16 第四轮追加审计 (c)：启动/重载成功后按当前引擎本次校验结果覆盖或清除 lanShare 横幅。
     * 引擎在 start/reload 内同步做过本地入站后验并发出 Warning；服务在成功提交点重放该结果，
     * 避免旧引擎遗留的 wildcardUnverified banner 残留，也避免误报。
     */
    private fun publishLanShareBannerAfterSuccess() {
        ServiceState.lanShareWildcardBanner.value = lanShareBannerTracker.bannerAfterSuccess()
    }

    private fun postFailureNotification(message: String) {
        // 1.0.16 投递前查权限 + 渠道：通知不可达时明确写 WARN（不静默丢失），也不误报已投递。
        if (!YuyNotifications.notificationsEnabled(this)) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "failure notification not shown (notifications disabled/channel blocked): " +
                    LogRedactor.redact(message).take(160),
            )
            return
        }
        runCatching {
            val contentIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val retryIntent = PendingIntent.getForegroundService(
                this,
                91,
                Intent(this, YuyVpnService::class.java)
                    .setAction(ACTION_START)
                    // 1.0.16 追加审计：用户主动点「重试连接」，允许清除 user-stop 后新开会话。
                    .putExtra(com.yuybox.app.system.ProcessRestart.EXTRA_USER_INITIATED, true),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val isChinese = java.util.Locale.getDefault().language.startsWith("zh")
            // 1.0.16 失败通知文案统一由 YuyNotifications 生成（本地化标题/按钮/脱敏文案，可单测）。
            val content = YuyNotifications.buildFailureNotificationContent(message, isChinese)
            val publicNotification = NotificationCompat.Builder(this, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle("YUY-Box")
                .setContentText(content.publicText)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .build()
            val notification = NotificationCompat.Builder(this, YuyNotifications.CHANNEL_MISC)
                .setSmallIcon(R.drawable.ic_stat_yuy)
                .setContentTitle(content.title)
                .setContentText(content.text.take(180))
                .setStyle(NotificationCompat.BigTextStyle().bigText(content.text))
                .setAutoCancel(true)
                .setContentIntent(contentIntent)
                .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicNotification)
                .addAction(0, content.retryLabel, retryIntent)
                .build()
            notificationManager.notify(FAILURE_NOTIFICATION_ID, notification)
        }
    }

    // ===================== 节点健康检查 / 自动故障转移（1.0.15 #1） =====================

    /** 1.0.16 一次探活的结果：outcome + 结构化错误码（归因不只看文案）。 */
    private data class HealthProbeResult(
        val outcome: HealthProbeOutcome,
        val code: HealthProbeErrorCode? = null,
    )

    /** Distinguish a stale finalizer from a failed platform dispatch; callers must not treat both as abort. */

    /** 1.0.16 一次切换尝试的终态（成功/回滚/失败/放弃）。 */
    private data class HealthSwitchAttempt(
        val switched: Boolean,
        val error: String? = null,
        val rollbackUnavailable: Boolean = false,
        val reloadOutcome: NodeHealthPolicy.FailoverReloadOutcome? = null,
        val aborted: Boolean = false,
    )

    /** 1.0.16 锁外预先准备的切换计划（build/规则集下载都在锁外完成）。 */
    private sealed interface HealthSwitchPlan {
        data class Selector(
            val group: ProxyGroup,
            val groupTag: String,
            val candidateTag: String,
            val previousTag: String?,
            /** selectOutbound 失败/落盘失败时回退 reload 的预构建结果（锁外已构建）。 */
            val reloadFallback: ConnectionManager.BuildOutcome.Success? = null,
        ) : HealthSwitchPlan

        data class Reload(
            val outcome: ConnectionManager.BuildOutcome.Success,
            val selector: ProxyGroup? = null,
        ) : HealthSwitchPlan

        data class Rejected(val error: String) : HealthSwitchPlan
    }

    private sealed interface CandidateBuild {
        data class Ready(val outcome: ConnectionManager.BuildOutcome.Success) : CandidateBuild
        data class Failed(val error: String) : CandidateBuild
    }

    /** 1.0.16 健康检查循环的跨轮状态（每次服务实例只建一份）。 */
    private class NodeHealthLoopState {
        val tracker = NodeHealthTracker()
        val guard = NodeHealthFailoverGuard()
        val failedProfiles = FailedProfileRegistry()
        val skipBreaker = HealthSkipBreaker()
        val bindingAlerts = HealthMonitorAlertGate(::monotonicNowMs)
        var lastCurrentId: String? = null
        var lastScopeNote: String = ""

        fun resetCurrent() {
            tracker.reset()
            failedProfiles.clear()
            skipBreaker.reset()
            lastCurrentId = null
            bindingAlerts.reset()
        }
    }

    /** 1.0.16 健康循环绑服务生命周期：同一服务实例只跑一条循环（重建不双循环）。 */
    private fun ensureNodeHealthLoop() {
        if (nodeHealthLoopJob?.isActive == true) return
        nodeHealthLoopJob = ioScope.launch { runNodeHealthLoop() }
    }

    /**
     * 单节点周期 URL 探活循环。仅在服务 STARTED 时工作；关闭开关后挂起等待重新开启（不轮询）。
     * 每轮重新读取设置（间隔可调、息屏拉长）与节点/分组快照；连续失败 3 次触发一次故障转移。
     * 1.0.16：每轮整体 try/catch（异常不让循环永久退出），状态/冷却/失败节点过期由 [NodeHealthLoopState] 持有。
     */
    private suspend fun runNodeHealthLoop() {
        val app = application as YuyBoxApp
        val state = NodeHealthLoopState()
        while (currentCoroutineContext().isActive) {
            try {
                runNodeHealthRound(app, state)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                // 单轮异常（读设置/快照/探活抛错）只记 WARN，不终止整个健康循环。
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "health: round failed: ${t.javaClass.simpleName}: ${LogRedactor.redact(t.message.orEmpty()).take(160)}",
                )
                state.tracker.reset()
                delay(HEALTH_IDLE_POLL_MS)
            }
        }
    }

    /** 1.0.16 健康检查单轮（结束时 delay 到下一轮；未连接/开关关闭时挂起等待）。 */
    private suspend fun runNodeHealthRound(app: YuyBoxApp, state: NodeHealthLoopState) {
        val tracker = state.tracker
        val failoverGuard = state.guard
        val failedProfiles = state.failedProfiles
        failedProfiles.expire()
        if (ServiceState.status.value != ConnectionStatus.STARTED) {
            tracker.reset()
            // reload 会短暂进入 STARTING：保持冷却，避免自动切换后立刻被 A/B 振荡绕过。
            if (ServiceState.status.value != ConnectionStatus.STARTING) failoverGuard.reset()
            failedProfiles.clear()
            state.lastCurrentId = null
            state.bindingAlerts.reset()
            // 未连接时挂起等待，不做周期唤醒。
            ServiceState.status.first { it == ConnectionStatus.STARTED }
            return
        }
        if (currentEngine == null) {
            // 状态与引擎换代瞬间不一致：短暂退避，避免紧循环。
            state.resetCurrent()
            failoverGuard.reset()
            delay(HEALTH_IDLE_POLL_MS)
            return
        }
        val switchSession = healthSwitchSessionGuard()
        val settings = runCatching { app.settingsRepository.current() }.getOrNull()
        if (settings == null) {
            delay(HEALTH_IDLE_POLL_MS)
            return
        }
        if (!settings.nodeHealthCheckEnabled) {
            state.resetCurrent()
            failoverGuard.reset()
            // 开关关闭期间挂起，重新开启后恢复（不轮询、不通知）。
            app.settingsRepository.settings.first { it.nodeHealthCheckEnabled }
            return
        }
        state.bindingAlerts.beginSession(currentEngineGeneration)
        val interactive = runCatching { powerManager.isInteractive }.getOrDefault(true)
        val intervalMs = NodeHealthPolicy.probeIntervalMs(settings.nodeHealthCheckIntervalSeconds, interactive)
        val profiles = runCatching { app.repository.snapshotProfiles() }.getOrElse { emptyList() }
        val groups = runCatching { app.repository.snapshotGroups() }.getOrElse { emptyList() }
        if (!NodeHealthPolicy.isEnabled(true, settings.selectedProfileId, profiles, groups, settings.routeMode)) {
            // CHAIN / URL_TEST 组与 detour 链由内核自动挑选节点（或链专门管理），不重复接管。
            state.resetCurrent()
            failoverGuard.reset()
            delay(intervalMs)
            return
        }
        val current = NodeHealthPolicy.currentProfile(
            selectedId = settings.selectedProfileId,
            profiles = profiles,
            groups = groups,
            groupTags = ServiceState.groupTags.value,
            groupStates = ServiceState.groups.value,
            tagProfiles = ServiceState.tagProfiles.value,
        )
        val session = ServiceState.activeUrlSession()
        val probeTag = current?.let { session?.tagFor(it) }
        val isChinese = java.util.Locale.getDefault().language.startsWith("zh")
        if (current == null || session == null || probeTag == null) {
            val gap = checkNotNull(HealthMonitorGap.identify(current != null, session != null, probeTag != null))
            tracker.reset()
            state.lastCurrentId = null
            if (state.bindingAlerts.shouldNotify(gap, settings.selectedProfileId)) {
                val notice = gap.notice(isChinese)
                serviceLog(ServiceState.LEVEL_WARN, "health: monitoring paused (${gap.name.lowercase()}): $notice")
                postHealthAlertWithRetry(isChinese, notice)
            }
            val tripped = state.skipBreaker.onSkipped()
            delay(if (tripped) intervalMs * NodeHealthPolicy.SKIP_BREAKER_MULTIPLIER else intervalMs)
            return
        }
        if (state.bindingAlerts.recovered()) {
            state.skipBreaker.reset()
            val notice = HealthMonitorGap.recoveredNotice(isChinese)
            serviceLog(ServiceState.LEVEL_INFO, "health: $notice")
            postHealthAlertWithRetry(isChinese, notice)
        }
        if (current.id != state.lastCurrentId) {
            tracker.reset()
            state.lastCurrentId = current.id
        }
        val engine = ServiceState.engine.value
        // 1.0.16 监控范围明示：范围变化时写一次 INFO 日志（设置页有同样说明）。
        val group = current.groupId?.let { gid -> groups.firstOrNull { it.id == gid } }
        val monitorOnly = NodeHealthPolicy.monitorOnly(engine, group, current)
        val scopeNote = NodeHealthPolicy.monitorScopeDescription(isChinese, engine, settings.routeMode, group?.type, monitorOnly)
        if (scopeNote != state.lastScopeNote) {
            state.lastScopeNote = scopeNote
            serviceLog(ServiceState.LEVEL_INFO, "health: $scopeNote")
        }
        val underlying = runCatching { pickUnderlyingNetwork() }.getOrNull()
        val hasUnderlyingNetwork = underlying != null
        val underlyingValidated = underlying != null && runCatching {
            connectivity.getNetworkCapabilities(underlying)
                ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        }.getOrDefault(false)
        val skipAttribution = NodeHealthPolicy.probePrecheck(
            serviceStarted = ServiceState.status.value == ConnectionStatus.STARTED,
            vpnMode = settings.serviceMode == ServiceMode.VPN,
            vpnTunActive = tunPfd != null,
            hasUnderlyingNetwork = hasUnderlyingNetwork,
            engine = engine,
            privateListenerAvailable = ServiceState.activeRouting()?.routeProbe != null,
            probeTag = probeTag,
            underlyingNetworkValidated = underlyingValidated,
        )
        if (skipAttribution != null) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "health: probe skipped (${skipAttribution.name.lowercase()}) node='${current.name}', not counted as node failure",
            )
            // 1.0.16 对照探活熔断：连续环境跳过 → 放大间隔，避免无网/未 VALIDATED 环境每轮刷探活与日志。
            val tripped = state.skipBreaker.onSkipped()
            delay(if (tripped) intervalMs * NodeHealthPolicy.SKIP_BREAKER_MULTIPLIER else intervalMs)
            return
        }
        val probe = probeNodeHealth(settings, probeTag)
        if (probe.outcome != HealthProbeOutcome.SKIPPED) state.skipBreaker.onProbed()
        if (!switchSession.isCurrent() || ServiceState.activeUrlSession() !== session ||
            currentEngine == null || app.repository.tcpTarget(current) == null
        ) {
            // 探测期间连接已停止/重载：本轮结果作废，不累计失败。
            tracker.reset()
            delay(intervalMs)
            return
        }
        when (val decision = tracker.onProbe(probe.outcome)) {
            is NodeHealthDecision.Healthy -> {
                failedProfiles.clear()
                failoverGuard.resetNoCandidate()
            }
            is NodeHealthDecision.FailureCounted -> serviceLog(
                ServiceState.LEVEL_WARN,
                "health: node '${current.name}' URL probe failed (${decision.consecutiveFailures}/$HEALTH_FAILURE_THRESHOLD)" +
                    (probe.code?.takeIf { it != HealthProbeErrorCode.UNKNOWN }?.let { " code=${it.name}" } ?: ""),
            )
            is NodeHealthDecision.Skipped -> serviceLog(
                ServiceState.LEVEL_INFO,
                "health: node '${current.name}' probe skipped, failure count unchanged" +
                    (probe.code?.let { " (code=${it.name})" } ?: ""),
            )
            is NodeHealthDecision.Failover -> {
                if (monitorOnly) {
                    // Reloading another selectedProfileId would keep the explicit default.
                    // Never mark a candidate failed or spend its cooldown on that no-op.
                    if (failoverGuard.shouldNotifyNoCandidate()) {
                        failoverGuard.onNoCandidateNotified()
                        val notice = NodeHealthPolicy.fixedSelectorNotice(isChinese, decision.consecutiveFailures)
                        serviceLog(ServiceState.LEVEL_WARN, "health: $notice")
                        postHealthAlertWithRetry(isChinese, notice)
                    }
                    delay(intervalMs)
                    return
                }
                failedProfiles.mark(current.id)
                val remainingMs = failoverGuard.cooldownRemainingMs(settings.nodeHealthCheckCooldownSeconds)
                if (remainingMs > 0L) {
                    // 1.0.15 #6 冷却熔断：刚切换过，冷却期内不再切换，防 A/B 振荡与通知刷屏。
                    val remainingSec = ((remainingMs + 999) / 1000).toInt()
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "health: failover suppressed by cooldown (${remainingSec}s remaining, configured ${settings.nodeHealthCheckCooldownSeconds}s)",
                    )
                    // 1.0.15 #4：冷却抑制不能再静默；限频通知用户当前冷却与剩余时间。
                    if (failoverGuard.shouldNotifyCooldown()) {
                        failoverGuard.onCooldownNotified()
                        val notice = NodeHealthPolicy.cooldownNotice(
                            isChinese,
                            current.name,
                            decision.consecutiveFailures,
                            remainingSec,
                            NodeHealthPolicy.normalizeCooldownSeconds(settings.nodeHealthCheckCooldownSeconds),
                        )
                        postHealthAlertWithRetry(isChinese, notice)
                    }
                } else {
                    failoverNodeHealth(
                        app, settings, profiles, groups, current, failedProfiles,
                        decision.consecutiveFailures, failoverGuard, switchSession,
                    )
                }
            }
        }
        delay(intervalMs)
    }

    /** 三核均返回本次请求的最终结果。延迟历史可能同秒同值，不能据此确认或否定本次探活。 */
    private suspend fun probeNodeHealth(settings: AppSettings, probeTag: String): HealthProbeResult {
        val (requestToken, triggerError) = EngineCommands.urlTestForHealth(
            probeTag,
            url = settings.testUrl,
            timeoutMs = settings.testTimeoutMs,
        )
        if (EngineCommands.latestUrlTestRequest(probeTag) != requestToken) {
            return HealthProbeResult(HealthProbeOutcome.SKIPPED, HealthProbeErrorCode.PROBE_REQUEST_SUPERSEDED)
        }
        if (triggerError != null) {
            val skipAttribution = NodeHealthPolicy.skippedAttributionForTriggerError(triggerError)
            val code = HealthProbeErrorCode.parse(triggerError) ?: HealthProbeErrorCode.UNKNOWN
            serviceLog(
                if (skipAttribution == null) ServiceState.LEVEL_WARN else ServiceState.LEVEL_INFO,
                "health: URL probe did not succeed (${skipAttribution?.name?.lowercase() ?: "node_failure"}, code=${code.name}): " +
                    LogRedactor.redact(triggerError).take(160),
            )
            return if (skipAttribution == null) {
                HealthProbeResult(HealthProbeOutcome.FAILURE, code)
            } else {
                HealthProbeResult(HealthProbeOutcome.SKIPPED, code)
            }
        }
        return HealthProbeResult(HealthProbeOutcome.SUCCESS)
    }

    /** 1.0.16 切换后立即验证：对新节点触发一次 URL 探活并等待结果（在 sessionMutex 锁外执行）。 */
    private suspend fun verifySwitchedCandidate(
        app: YuyBoxApp,
        settings: AppSettings,
        candidate: ProxyProfile,
    ): HealthProbeOutcome {
        val session = ServiceState.activeUrlSession() ?: return HealthProbeOutcome.SKIPPED
        val candidateTag = session.tagFor(candidate) ?: return HealthProbeOutcome.SKIPPED
        val result = probeNodeHealth(settings, candidateTag).outcome
        return if (ServiceState.activeUrlSession() === session && app.repository.tcpTarget(candidate) != null) result
        else HealthProbeOutcome.SKIPPED
    }

    /**
     * 连续失败达到阈值：按延迟升序取 top-N 候选依次尝试（top-N 复测依次试）；每次切换后立即复测；
     * 只有拿到 reload/select 的终态（成功 / 已回滚旧节点 / 失败）之后才通知与进冷却。
     * 1.0.16：sessionMutex 锁内只做提交点——build/规则集下载/延迟等待/通知都在锁外。
     */
    private suspend fun failoverNodeHealth(
        app: YuyBoxApp,
        settings: AppSettings,
        profiles: List<ProxyProfile>,
        groups: List<ProxyGroup>,
        current: ProxyProfile,
        failedProfiles: FailedProfileRegistry,
        failures: Int,
        failoverGuard: NodeHealthFailoverGuard,
        switchSession: HealthSwitchSessionGuard,
    ) {
        val isChinese = java.util.Locale.getDefault().language.startsWith("zh")
        val failedIds = failedProfiles.snapshot()
        val candidates = NodeHealthPolicy.candidates(profiles, current, groups, failedIds)
        // 1.0.15 #6 异内核候选默认不自动切内核：只保留与当前运行内核一致的候选。
        val sameEngineCandidates = NodeHealthPolicy.engineCompatibleCandidates(
            candidates = candidates,
            settings = settings,
            currentEngine = ServiceState.engine.value,
        )
        val engineSkipped = candidates.size - sameEngineCandidates.size
        if (engineSkipped > 0) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "health: skip $engineSkipped candidate(s) requiring a different kernel (current=${ServiceState.engine.value.wire})",
            )
        }
        val known = healthCandidateLatencies(app, sameEngineCandidates)
        val latencies = if (sameEngineCandidates.isNotEmpty()) {
            refreshCandidateLatencies(app, settings, sameEngineCandidates, known)
        } else {
            known
        }
        // 1.0.16 top-N 复测依次试：只取延迟升序前 MAX_FAILOVER_ATTEMPTS 个候选，失败依次试下一个。
        val order = NodeHealthPolicy.failoverAttemptOrder(sameEngineCandidates, latencies)
        if (order.isEmpty()) {
            val message = NodeHealthPolicy.noCandidateNotice(isChinese, current.name, failures, engineSkipped)
            // 1.0.15 #6 连续无候选通知限频：首次立即通知，之后按间隔最多一次，不刷屏。
            if (failoverGuard.shouldNotifyNoCandidate()) {
                failoverGuard.onNoCandidateNotified()
                serviceLog(ServiceState.LEVEL_WARN, "health: $message")
                postHealthAlertWithRetry(isChinese, message)
            } else {
                serviceLog(ServiceState.LEVEL_INFO, "health: $message (no-candidate notification rate-limited)")
            }
            return
        }
        // 1.0.16 冷却不可绕过：进入切换前原子检查并占位（冷却期内不切换、不通知）。
        val cooldownSeconds = NodeHealthPolicy.normalizeCooldownSeconds(settings.nodeHealthCheckCooldownSeconds)
        if (!failoverGuard.tryBeginSwitch(cooldownSeconds)) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "health: failover skipped, cooldown still active (${failoverGuard.cooldownRemainingMs(cooldownSeconds)}ms remaining)",
            )
            return
        }
        failoverGuard.resetNoCandidate()

        var attempted = 0
        var success = false
        var verified = false
        var successName = ""
        var lastError: String? = null
        var lastTargetName = order.first().name
        var lastReloadOutcome: NodeHealthPolicy.FailoverReloadOutcome? = null
        var lastRollbackUnavailable = false
        var postVerifyFailed: String? = null
        // top-N 依次试期间当前节点/选中设置会随每次成功切换变化：提交点按最新期望值重验。
        var expectedSelected = settings.selectedProfileId
        var expectedCurrentId = current.id

        for (candidate in order) {
            if (attempted >= NodeHealthPolicy.MAX_FAILOVER_ATTEMPTS) break
            attempted += 1
            lastTargetName = candidate.name
            // 1) 锁外准备：构建候选配置（可能触发规则集下载/内核校验，耗时操作不得持 sessionMutex）。
            val plan = prepareHealthSwitch(app, settings, candidate)
            if (plan is HealthSwitchPlan.Rejected) {
                lastError = plan.error
                failedProfiles.mark(candidate.id)
                continue
            }
            // 2) 锁内只做提交点：重验状态/设置/当前节点未变 → selectOutbound/落盘/reload 终态确认。
            val attempt = sessionMutex.withLock {
                switchSession.commit(
                    changed = { healthSessionChanged() },
                    applied = { it.switched },
                ) { stillCurrent ->
                    commitHealthSwitch(app, expectedCurrentId, candidate, plan, expectedSelected, stillCurrent)
                }
            }
            lastReloadOutcome = attempt.reloadOutcome
            lastRollbackUnavailable = attempt.rollbackUnavailable
            if (attempt.aborted) {
                lastError = attempt.error ?: "已放弃切换"
                serviceLog(ServiceState.LEVEL_WARN, "health: failover aborted: $lastError")
                break
            }
            if (!attempt.switched) {
                lastError = attempt.error
                failedProfiles.mark(candidate.id)
                if (lastReloadOutcome == NodeHealthPolicy.FailoverReloadOutcome.ROLLED_BACK ||
                    lastReloadOutcome == NodeHealthPolicy.FailoverReloadOutcome.FAILED
                ) {
                    // reload 未生效（已回滚或失败）：不再试其它候选，直接按终态通知。
                    break
                }
                continue
            }
            if (attempt.error != null) {
                // 已切到新节点但落盘/回滚异常：按 1.0.15 语义作为“已切换 + 异常”终态。
                success = true
                successName = candidate.name
                lastError = attempt.error
                break
            }
            // 3) 切换后立即验证（锁外，包含等待延迟事件）。
            val verification = NodeHealthPolicy.verificationFor(verifySwitchedCandidate(app, settings, candidate))
            expectedSelected = candidate.id
            expectedCurrentId = candidate.id
            when (verification) {
                NodeHealthPolicy.FailoverVerification.VERIFIED -> {
                    success = true
                    verified = true
                    successName = candidate.name
                    lastError = null
                    postVerifyFailed = null
                }
                NodeHealthPolicy.FailoverVerification.UNVERIFIED -> {
                    success = true
                    verified = false
                    successName = candidate.name
                }
                NodeHealthPolicy.FailoverVerification.FAILED -> {
                    postVerifyFailed = "新节点「${candidate.name}」切换后立即探活失败"
                    lastError = postVerifyFailed
                    lastReloadOutcome = NodeHealthPolicy.FailoverReloadOutcome.APPLIED
                    failedProfiles.mark(candidate.id)
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "health: candidate '${candidate.name}' failed immediate verification after switch",
                    )
                    if (NodeHealthPolicy.shouldTryNextCandidate(verification, attempted)) continue
                    // top-N 用尽：新节点已生效但未通过复测，按失败终态通知。
                    break
                }
            }
            break
        }

        // 4) 终态确认后才进冷却与通知（成功/回滚/失败都必须先有终态）。
        failoverGuard.onSwitched()
        if (success) failoverGuard.resetNoCandidate()
        val message: String = when {
            success && successName.isNotEmpty() && lastError == null ->
                (if (verified) {
                    NodeHealthPolicy.switchVerifiedNotice(isChinese, current.name, successName, failures)
                } else {
                    NodeHealthPolicy.switchNotice(isChinese, current.name, successName, failures)
                }) + " " + NodeHealthPolicy.longLivedConnectionsNote(isChinese)
            success && successName.isNotEmpty() && lastRollbackUnavailable ->
                NodeHealthPolicy.switchRollbackUnavailableNotice(
                    isChinese, current.name, successName, failures, lastError.orEmpty(),
                )
            success && successName.isNotEmpty() -> if (isChinese) {
                "当前节点「${current.name}」连续 $failures 次 URL 探活失败；已切换组内节点「$successName」，" +
                    "但保存选中节点失败且回滚失败（${lastError.orEmpty()}）：内核当前实际使用新节点，重启/重载后可能回退。"
            } else {
                "Current node \"${current.name}\" failed $failures health checks; switched to \"$successName\" in the group, " +
                    "but persisting the selection failed and rollback also failed (${lastError.orEmpty()}); the kernel now uses the new node while settings may revert after restart."
            }
            lastReloadOutcome == NodeHealthPolicy.FailoverReloadOutcome.ROLLED_BACK ->
                NodeHealthPolicy.switchReloadRolledBackNotice(
                    isChinese, current.name, lastTargetName, failures, lastError.orEmpty(),
                )
            lastReloadOutcome == NodeHealthPolicy.FailoverReloadOutcome.FAILED ->
                NodeHealthPolicy.switchReloadFailedNotice(
                    isChinese, current.name, lastTargetName, failures, lastError.orEmpty(),
                )
            !postVerifyFailed.isNullOrBlank() ->
                NodeHealthPolicy.switchPostVerifyFailedNotice(
                    isChinese, current.name, lastTargetName, failures, postVerifyFailed.orEmpty(),
                )
            else -> NodeHealthPolicy.switchFailedNotice(
                isChinese, current.name, lastTargetName, failures, lastError.orEmpty(),
            )
        }
        serviceLog(
            if (success && lastError == null) ServiceState.LEVEL_INFO else ServiceState.LEVEL_WARN,
            "health: $message",
        )
        postHealthAlertWithRetry(isChinese, message)
    }

    private fun healthAlertTitle(isChinese: Boolean): String =
        if (isChinese) "节点健康检查（自动切换）" else "Node health check (auto failover)"

    /**
     * 1.0.15 #6 健康提示通知投递不静默：postHealthAlert 返回 false（通知服务缺失/notify 异常）时
     * 延迟重试一次；仍失败记录 WARN（含脱敏后的正文摘要），成功重试记录 INFO。
     * 1.0.16 #34：系统通知权限关闭/渠道禁用时不再徒劳重试，也不误报「已投递」——
     * 改为写入 [ServiceState.healthAlertBanner]（主页应用内横幅）并记 WARN。
     */
    private suspend fun postHealthAlertWithRetry(isChinese: Boolean, message: String) {
        val title = healthAlertTitle(isChinese)
        val delivery = YuyNotifications.deliverHealthAlert(
            post = { YuyNotifications.postHealthAlert(this@YuyVpnService, title, message) },
            notificationsEnabled = { YuyNotifications.notificationsEnabled(this@YuyVpnService) },
        )
        when {
            !delivery.posted -> {
                // 替代提示：应用内横幅（哪怕通知权限在重试期间被关掉，也绝不静默丢失）。
                ServiceState.healthAlertBanner.value = YuyNotifications.healthAlertBannerText(title, message, isChinese)
                val reason = if (delivery.fallback == YuyNotifications.HealthAlertFallback.IN_APP_BANNER) {
                    "notifications disabled (fallback=in-app banner)"
                } else {
                    "not delivered after ${delivery.attempts} attempt(s) (fallback=in-app banner)"
                }
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "health: alert $reason: " + LogRedactor.redact(message).take(160),
                )
            }
            else -> {
                // 通知已送达：清掉此前因通知权限关闭留下的应用内横幅（避免过期提示）。
                ServiceState.healthAlertBanner.value = null
                if (delivery.attempts > 1) serviceLog(
                    ServiceState.LEVEL_INFO,
                    "health: alert notification delivered on retry attempt ${delivery.attempts}",
                )
            }
        }
    }

    /**
     * 候选延迟：优先取内核最新 URL 延迟（运行中事件）；live 明确失败（<=0）时**不回退**旧正延迟。
     * 没有 live 记录时才用持久化 URL 延迟，且必须在 [NodeHealthPolicy.CANDIDATE_LATENCY_FRESHNESS_SECONDS] 新鲜度窗口内。
     */
    private suspend fun healthCandidateLatencies(
        app: YuyBoxApp,
        candidates: List<ProxyProfile>,
    ): Map<String, Int> {
        if (candidates.isEmpty()) return emptyMap()
        val session = ServiceState.activeUrlSession() ?: return emptyMap()
        val persisted = runCatching { app.repository.snapshotLatencies() }.getOrElse { emptyMap() }
        val live = ServiceState.outboundDelays.value
        val now = System.currentTimeMillis()
        val result = LinkedHashMap<String, Int>()
        for (profile in candidates) {
            val record = persisted[profile.id]
            val liveDelay = session.tagFor(profile)?.let { tag -> live[tag] }
                ?.takeIf { it.generation == session.generation }
                ?.takeIf { it.delayMs <= 0 || record?.acceptsLiveDelay(it.timeSeconds) != false }?.delayMs
            val storedAgeMs = record?.testedAt?.takeIf { it > 0 }?.let { (now - it).coerceAtLeast(0L) }
            val delay = NodeHealthPolicy.candidateLatencyMs(
                liveDelayMs = liveDelay,
                storedDelayMs = record?.urlMs,
                storedAgeMs = storedAgeMs,
            )
            if (delay != null) result[profile.id] = delay
        }
        return result
    }

    /**
     * 对尚无已知延迟的候选触发一次现有 URL 测速（仅 sing-box/Mihomo 支持测单个节点；Xray 只能测当前链路）。
     * 有上限、有超时，结果写回事件后再次挑选；不会影响当前连接。
     */
    private suspend fun refreshCandidateLatencies(
        app: YuyBoxApp,
        settings: AppSettings,
        candidates: List<ProxyProfile>,
        known: Map<String, Int>,
    ): Map<String, Int> {
        val session = ServiceState.activeUrlSession() ?: return emptyMap()
        if (session.engine == KernelEngine.XRAY) return known
        val missing = candidates
            .filter { known[it.id] == null }
            .mapNotNull { profile -> session.tagFor(profile)?.let { tag -> profile to tag } }
            .take(HEALTH_MAX_CANDIDATE_TESTS)
        if (missing.isEmpty()) return known
        val baseline = missing.associate { (_, tag) -> tag to ServiceState.outboundDelays.value[tag] }
        for ((profile, tag) in missing) {
            if (app.repository.tcpTarget(profile) == null || ServiceState.activeUrlSession() !== session) return emptyMap()
            EngineCommands.urlTest(tag, url = settings.testUrl, timeoutMs = settings.testTimeoutMs)
        }
        withTimeoutOrNull(settings.testTimeoutMs.coerceIn(500, 30_000).toLong() + HEALTH_PROBE_GRACE_MS) {
            ServiceState.outboundDelays.first { delays ->
                missing.all { (_, tag) ->
                    val current = delays[tag]
                    if (current == null) {
                        false
                    } else {
                        val old = baseline[tag]
                        old == null || current.timeSeconds != old.timeSeconds || current.delayMs != old.delayMs
                    }
                }
            }
        }
        // A timeout can leave a pre-failure sample in the engine. Apply the same freshness
        // check again, including failures recorded while the URL probes were in flight.
        return if (ServiceState.activeUrlSession() === session) healthCandidateLatencies(app, candidates) else emptyMap()
    }

    /**
     * 1.0.16 锁外准备一次候选切换计划（只读快照 + 可能的 build/规则集下载，绝不持 sessionMutex）。
     * SELECTOR 组且内核一致：优先 selectOutbound（同步）；同时锁外预构建 reload 结果做失败回退。
     * 其余（未分组/文件夹/组内切换失败回退）：走 ConnectionManager.build 预构建 + reload 终态确认。
     * 1.0.15 #6：异内核候选默认不自动切内核，在此直接拒绝。
     */
    private suspend fun prepareHealthSwitch(
        app: YuyBoxApp,
        settings: AppSettings,
        candidate: ProxyProfile,
    ): HealthSwitchPlan {
        val activeEngine = ServiceState.engine.value
        val candidateEngine = EngineSelection.forProfile(candidate, settings)
        if (candidateEngine != activeEngine) {
            return HealthSwitchPlan.Rejected(
                "候选需要切换内核（${activeEngine.wire} → ${candidateEngine.wire}），默认不自动切换内核",
            )
        }
        // Previous candidates may have committed a new default before failing verification.
        val groups = app.repository.snapshotGroups()
        val group = candidate.groupId?.let { gid -> groups.firstOrNull { it.id == gid } }
        // Xray without an explicit default follows selectedProfileId; do not create a fixed default.
        val selector = group?.takeIf { it.type == GroupType.SELECTOR && activeEngine != KernelEngine.XRAY }
        if (selector != null && activeEngine != KernelEngine.XRAY) {
            val groupTag = ServiceState.groupTags.value[selector.id]
            val candidateTag = ServiceState.activeUrlSession()?.tagFor(candidate)
            if (groupTag != null && candidateTag != null) {
                val previousTag = ServiceState.groups.value[groupTag]?.selectedTag?.takeIf { it.isNotBlank() }
                    ?: settings.selectedProfileId?.let { ServiceState.profileTags.value[it] }
                val fallback = (buildCandidateConfig(app, candidate, selector) as? CandidateBuild.Ready)?.outcome
                return HealthSwitchPlan.Selector(
                    group = selector,
                    groupTag = groupTag,
                    candidateTag = candidateTag,
                    previousTag = previousTag,
                    reloadFallback = fallback,
                )
            }
        }
        return when (val build = buildCandidateConfig(app, candidate, selector)) {
            is CandidateBuild.Ready -> HealthSwitchPlan.Reload(build.outcome, selector)
            is CandidateBuild.Failed -> HealthSwitchPlan.Rejected(build.error)
        }
    }

    /** 1.0.16 按候选节点在锁外预构建配置（不改写用户设置：selectedProfileIdOverride）。 */
    private suspend fun buildCandidateConfig(
        app: YuyBoxApp,
        candidate: ProxyProfile,
        selector: ProxyGroup?,
    ): CandidateBuild =
        when (val outcome = ConnectionManager.build(
            app, selectedProfileIdOverride = candidate.id, healthSelector = selector,
        )) {
            is ConnectionManager.BuildOutcome.Success -> if (outcome.engine == KernelEngine.XRAY &&
                outcome.finalTag != outcome.profileTags[candidate.id]
            ) {
                CandidateBuild.Failed("Xray 组的实际出站与候选节点不一致，请检查组默认成员")
            } else CandidateBuild.Ready(outcome)
            is ConnectionManager.BuildOutcome.Failure -> CandidateBuild.Failed(
                outcome.errors.joinToString("；") { it.message }.ifBlank { "配置校验失败" },
            )
        }

    /**
     * 1.0.16 锁内提交点：只做重验（设置/当前节点未变）→ selectOutbound/落盘/reload 终态确认。
     * 任何 build/下载/等待/通知都在锁外；这里绝不 delay 或做重 IO。
     */
    private suspend fun commitHealthSwitch(
        app: YuyBoxApp,
        expectedCurrentId: String,
        candidate: ProxyProfile,
        plan: HealthSwitchPlan,
        expectedSelectedId: String?,
        stillCurrent: () -> Boolean,
    ): HealthSwitchAttempt {
        if (ServiceState.status.value != ConnectionStatus.STARTED || currentEngine == null) {
            return HealthSwitchAttempt(false, "连接状态已变化，已放弃切换", aborted = true)
        }
        // 探活/选候选/构建期间用户可能已手动切节点：锁内重新核对，绝不覆盖用户的更新选择。
        val latestSettings = runCatching { app.settingsRepository.current() }.getOrNull()
            ?: return HealthSwitchAttempt(false, "读取设置失败，已放弃切换", aborted = true)
        if (!latestSettings.nodeHealthCheckEnabled) {
            serviceLog(ServiceState.LEVEL_INFO, "health: disabled during probe, skip failover")
            return HealthSwitchAttempt(false, "健康检查已关闭，已放弃切换", aborted = true)
        }
        if (latestSettings.selectedProfileId != expectedSelectedId) {
            return HealthSwitchAttempt(false, "节点或选中设置已变化，已放弃切换", aborted = true)
        }
        val latestProfiles = runCatching { app.repository.snapshotProfiles() }.getOrElse { emptyList() }
        val latestGroups = runCatching { app.repository.snapshotGroups() }.getOrElse { emptyList() }
        val latestCurrent = NodeHealthPolicy.currentProfile(
            selectedId = latestSettings.selectedProfileId,
            profiles = latestProfiles,
            groups = latestGroups,
            groupTags = ServiceState.groupTags.value,
            groupStates = ServiceState.groups.value,
            tagProfiles = ServiceState.tagProfiles.value,
        )
        val latestCandidate = latestProfiles.firstOrNull { it.id == candidate.id && it.usable }
        if (latestCandidate == null || latestCurrent?.id != expectedCurrentId ||
            latestCandidate != candidate ||
            !NodeHealthPolicy.isEnabled(
                true, latestSettings.selectedProfileId, latestProfiles, latestGroups, latestSettings.routeMode,
            )
        ) {
            return HealthSwitchAttempt(false, "节点或选中设置已变化，已放弃切换", aborted = true)
        }
        val expectedSelector = when (plan) {
            is HealthSwitchPlan.Selector -> plan.group
            is HealthSwitchPlan.Reload -> plan.selector
            is HealthSwitchPlan.Rejected -> null
        }
        if (expectedSelector != null && latestGroups.firstOrNull { it.id == expectedSelector.id } != expectedSelector) {
            return HealthSwitchAttempt(false, "选择组已变化，已放弃切换", aborted = true)
        }
        // Settings/Room reads suspend. A newly accepted user command invalidates this plan
        // even if it keeps the same selected node and has not acquired sessionMutex yet.
        if (!stillCurrent()) return healthSessionChanged()
        return when (plan) {
            is HealthSwitchPlan.Selector -> commitSelectorSwitch(app, latestSettings, plan, latestCandidate)
            is HealthSwitchPlan.Reload -> commitReloadSwitch(app, latestSettings, plan.outcome, latestCandidate.id, plan.selector)
            is HealthSwitchPlan.Rejected -> HealthSwitchAttempt(false, plan.error)
        }
    }

    private fun healthSessionChanged() =
        HealthSwitchAttempt(false, "运行会话已变化，已放弃旧健康切换计划", aborted = true)

    private fun healthSwitchSessionGuard() = HealthSwitchSessionGuard {
        val engine = currentEngine
        val routing = ServiceState.activeRouting()
        if (engine == null || routing == null || controlQueue.hasPending()) null else HealthSwitchSessionGuard.Snapshot(
            engine, engine.generation, routing, controlQueue.submittedSequence(),
        )
    }

    private fun healthSelectionPersistence(app: YuyBoxApp) = HealthSelectionPersistence(
        setDefault = app.repository::compareAndSetSelectorDefault,
        setSelected = { expected, replacement ->
            val (before, _) = app.settingsRepository.update { current ->
                if (current.selectedProfileId == expected) current.copy(selectedProfileId = replacement) else current
            }
            before.selectedProfileId == expected
        },
    )

    /** 1.0.16 SELECTOR 组内切换：selectOutbound 同步成功后落盘 selectedProfileId 并同步标题/active meta。 */
    private suspend fun commitSelectorSwitch(
        app: YuyBoxApp,
        settings: AppSettings,
        plan: HealthSwitchPlan.Selector,
        candidate: ProxyProfile,
    ): HealthSwitchAttempt {
        val error = EngineCommands.selectOutbound(plan.groupTag, plan.candidateTag)
        if (error == null) {
            // 1.0.15 #6：引擎 selectOutbound 切组内节点后同步落盘 selectedProfileId，
            // 避免 UI/重启仍回旧值；保存失败则把内核组内选择回滚到切换前的节点。
            val saved = runCatching {
                healthSelectionPersistence(app).save(settings.selectedProfileId, candidate.id, plan.group)
            }
            if (saved.isSuccess) {
                syncSelectorMetaAfterSwitch(app, plan, candidate)
                return HealthSwitchAttempt(switched = true, reloadOutcome = NodeHealthPolicy.FailoverReloadOutcome.APPLIED)
            }
            val saveError = LogRedactor.redact(saved.exceptionOrNull()?.message ?: "保存选中节点失败")
            var rollbackError: String? = null
            if (plan.previousTag != null && plan.previousTag != plan.candidateTag) {
                rollbackError = EngineCommands.selectOutbound(plan.groupTag, plan.previousTag)?.let {
                    LogRedactor.redact(it).take(160)
                }
                if (rollbackError == null) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "health: persist selectedProfileId failed, rolled back selectOutbound to previous group selection",
                    )
                } else {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "health: persist selectedProfileId failed and selectOutbound rollback failed: $rollbackError",
                    )
                }
            } else if (plan.previousTag == null) {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    "health: persist selectedProfileId failed and no previous selected tag to roll back; " +
                        "kernel now selects candidate '${candidate.name}'",
                )
            }
            val detail = NodeHealthPolicy.persistSelectionFailedDetail(
                saveError = saveError,
                rollbackError = rollbackError,
                hasPreviousTag = plan.previousTag != null,
            )
            if (rollbackError != null) {
                // 1.0.15 #4：回滚失败时内核实际已切到候选节点；通知必须按真实状态报告，不能谎称“保持旧连接”。
                syncSelectorMetaAfterSwitch(app, plan, candidate)
                return HealthSwitchAttempt(
                    switched = true,
                    error = detail,
                    reloadOutcome = NodeHealthPolicy.FailoverReloadOutcome.APPLIED,
                )
            }
            if (plan.previousTag == null) {
                // 1.0.15 #6：无旧选中 tag 无法回滚；内核已选新节点但设置未保存，detail 已如实说明，按已切换报告。
                syncSelectorMetaAfterSwitch(app, plan, candidate)
                return HealthSwitchAttempt(
                    switched = true,
                    error = detail,
                    rollbackUnavailable = true,
                    reloadOutcome = NodeHealthPolicy.FailoverReloadOutcome.APPLIED,
                )
            }
            return HealthSwitchAttempt(false, detail)
        }
        val selectorError = LogRedactor.redact(error).take(160)
        serviceLog(ServiceState.LEVEL_WARN, "health: selectOutbound failed, falling back to reload: $selectorError")
        val fallback = plan.reloadFallback
            ?: return HealthSwitchAttempt(false, "切换组内节点失败：$selectorError")
        val reloadAttempt = commitReloadSwitch(app, settings, fallback, candidate.id, plan.group)
        return if (reloadAttempt.error != null) {
            reloadAttempt.copy(error = listOfNotNull(selectorError, reloadAttempt.error).joinToString("；"))
        } else {
            reloadAttempt
        }
    }

    /**
     * 1.0.16 SELECTOR 切换成功后同步通知标题/active meta：
     * 更新磁盘 active meta 的 profileName/groupName（finalTag/profileTags 不变）并同步 ServiceState，
     * 避免通知标题仍显示旧节点。
     */
    private fun syncSelectorMetaAfterSwitch(
        app: YuyBoxApp,
        plan: HealthSwitchPlan.Selector,
        candidate: ProxyProfile,
    ) {
        val group = plan.group
        // 1) ServiceState.groups.selectedTag / connectedProfileName / connectedGroupName +
        //    active meta 的 selectedMemberTag（与 UI 手动组内切换同一路径）。
        ConnectionManager.syncGroupSelection(
            app = app,
            groupId = group.id,
            groupName = group.name,
            profileName = candidate.name,
            groupTag = plan.groupTag,
            profileTag = plan.candidateTag,
        )
        // 2) active meta 的 profileName/groupName 同步为新选中节点（只改 meta，不动配置/generation）。
        val updated = runCatching {
            activeStore().rewriteMeta { meta -> NodeHealthPolicy.selectorSwitchedMeta(meta, candidate.name, group.name) }
        }.getOrNull()
        currentMeta = NodeHealthPolicy.selectorSwitchedMeta(currentMeta, candidate.name, group.name)
        if (updated == null) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "health: rewrite selector active meta failed (meta missing/corrupt)",
            )
        }
        runCatching { notifyStatusNow() }
    }

    /**
     * 1.0.16 reload 路径切换：直接走服务内 reloadSessionLocked（已持 sessionMutex）并等终态，
     * 不再用 ACTION_RELOAD 异步发 Intent——成功 / 已回滚旧节点 / 失败都要确认后才通知与进冷却。
     */
    private suspend fun commitReloadSwitch(
        app: YuyBoxApp,
        settings: AppSettings,
        outcome: ConnectionManager.BuildOutcome.Success,
        candidateId: String,
        selector: ProxyGroup? = null,
    ): HealthSwitchAttempt {
        val active = activeStore()
        val previous = active.load()
        if (previous !is ActiveLoadResult.Ready || previous.meta.generation != currentMeta.generation ||
            previous.meta.engine != currentMeta.engine || previous.config != currentConfig
        ) {
            return HealthSwitchAttempt(false, "活动配置与当前运行会话不一致，已放弃健康切换", aborted = true)
        }
        try {
            return HealthReloadTransaction(healthSelectionPersistence(app), active).run(
                previousSelected = settings.selectedProfileId,
                candidateId = candidateId,
                selector = selector,
                previousActive = previous,
                publish = {
                    ConnectionManager.persistActive(
                        app, outcome.copy(settings = outcome.settings.copy(selectedProfileId = candidateId)),
                    )
                },
                reload = { load ->
                    val expectedHash = ConfigHash.of(
                        load.meta.engine, load.meta.format, load.config,
                        com.yuybox.app.engine.TunFingerprint.of(load.meta.engine, resolveSessionSettings(settings, load.meta)),
                        com.yuybox.app.util.ConfigDataFingerprint.of(filesDir),
                    )
                    reloadSessionLocked(load.config, settings, load.meta, source = SOURCE_HEALTH_FAILOVER)
                    val started = ServiceState.status.value == ConnectionStatus.STARTED
                    val applied = started && currentConfigHash == expectedHash
                    val reloadOutcome = NodeHealthPolicy.classifyFailoverReload(started, applied)
                    if (reloadOutcome == NodeHealthPolicy.FailoverReloadOutcome.APPLIED) {
                        HealthSwitchAttempt(switched = true, reloadOutcome = reloadOutcome)
                    } else {
                        val detail = ServiceState.error.value?.takeIf { it.isNotBlank() } ?: "重载未生效"
                        HealthSwitchAttempt(false, error = detail, reloadOutcome = reloadOutcome)
                    }
                },
                applied = { it.switched },
            )
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            if (cancelled.suppressed.isNotEmpty()) {
                serviceLog(ServiceState.LEVEL_ERROR, "health: cancelled reload switch could not fully restore active files/selection")
            }
            throw cancelled
        } catch (failure: Throwable) {
            val detail = LogRedactor.redact(failure.message ?: failure.javaClass.simpleName).take(240)
            serviceLog(ServiceState.LEVEL_WARN, "health: reload switch failed: $detail")
            return HealthSwitchAttempt(false, detail, reloadOutcome = NodeHealthPolicy.FailoverReloadOutcome.FAILED)
        }
    }

    private fun refreshTrafficSplit() {
        val split = trafficSplitTracker.snapshot(
            ServiceState.traffic.value,
            android.os.SystemClock.elapsedRealtime(),
        )
        ServiceState.trafficSplit.value = split
        // 规则模式直连上报自检降级：限频 WARN（文案/节流由 tracker 生成），只影响通知拆分显示。
        split.selfCheckWarning?.let { serviceLog(ServiceState.LEVEL_WARN, it) }
        // 自检诊断：窗口内总增量/direct 增量/采样数/窗口起点（限定频，供真机核对）。
        split.selfCheckDiagnostic?.let { serviceLog(ServiceState.LEVEL_INFO, it) }
    }

    private fun notifyStatusNow() {
        if (!foregroundStarted) return
        if (ServiceState.status.value == ConnectionStatus.STOPPED) return
        runCatching {
            notificationManager.notify(
                YuyNotifications.NOTIFICATION_ID,
                YuyNotifications.buildStatusNotification(this),
            )
        }
    }

    private fun humanizeError(t: Throwable): String {
        val raw = LogRedactor.redact(t.message ?: t.javaClass.simpleName)
        val lower = raw.lowercase()
        return when {
            lower.contains("establish") || lower.contains("missing vpn permission") || lower.contains("prepare") ->
                "无法建立 VPN 隧道：未授予 VPN 权限或 VPN 已被撤销。请回到 YUY-Box 重新点击连接并允许 VPN 请求。（$raw）"
            lower.contains("no such file") && lower.contains("config") ->
                "配置文件缺失或不可读。（$raw）"
            lower.contains("permission") ->
                "权限不足：$raw"
            else -> raw
        }
    }

    override fun onRevoke() {
        // 22：onRevoke 与 start/reload/stop 走同一 sessionMutex 队列；先递增 generation 使旧请求失效。
        // 1.0.16 第三轮追加审计：回调用本次推进的 generation 作为停止请求代次，本次停止不得杀新会话。
        // 守卫接管期间系统会用守卫 VPN 替换本服务的 TUN 并触发本回调；这不是权限撤销，
        // 必须由 token + generation + acceptSeq 共同证明是本次接管，迟到回调不得豁免新会话。
        // 1.0.16 第九轮：探测异常/读不到按保守视为守卫仍在（不得当作普通撤销直接放行）。
        val guardBlocking = runCatching { GuardVpnService.isBlocking(applicationContext) }.getOrDefault(true)
        val guardProcessAlive = runCatching { GuardVpnService.isGuardProcessAlive(applicationContext) }.getOrDefault(true)
        val ownerToken = GuardVpnService.readOwnerToken(applicationContext)
        var takeoverInProgressForRevoke = false
        // 所有权、会话归属与代次推进在同一锁内判定，迟到 revoke 不豁免新会话。
        val (outcome, revokeGeneration, revokeAcceptSeqAtEntry) = synchronized(controlStateLock) {
            val attempt = guardTakeoverAttempts.ownedAttempt(
                ownerToken, sessionGeneration.current(), sessionAcceptSeq.get(),
            )
            takeoverInProgressForRevoke = attempt?.inProgress == true
            val result = if (attempt != null) {
                EngineSwitchGuardPolicy.onRevokeDuringGuard(guardBlocking, guardProcessAlive)
            } else {
                EngineSwitchGuardPolicy.RevokeOutcome.NORMAL_REVOKE
            }
            if (result == EngineSwitchGuardPolicy.RevokeOutcome.NORMAL_REVOKE) {
                stopInProgress = true
                advanceSessionGeneration()
            }
            Triple(result, sessionGeneration.current(), sessionAcceptSeq.get())
        }
        if (outcome != com.yuybox.app.system.EngineSwitchGuardPolicy.RevokeOutcome.NORMAL_REVOKE) {
            serviceLog(ServiceState.LEVEL_WARN, "onRevoke observed during guard VPN takeover (outcome=$outcome); UI must show FAILED/blocked, not connected")
            // 守卫接管或守卫进程存活（即使 ready marker 写失败）时，旧 VPN 已被替换/撤销：
            // 绝不能继续显示 STARTED；标记 FAILED 并保留守卫 TUN 阻断（由用户重试/手动停止）。
            val baseMessage = when (outcome) {
                com.yuybox.app.system.EngineSwitchGuardPolicy.RevokeOutcome.KEEP_BLOCKED ->
                    "内核切换中：旧连接已被守卫 VPN 接管，网络暂时阻断以防直连；请重试连接或手动停止代理"
                else ->
                    "守卫 VPN 已接管但状态确认失败（可能 marker 写入失败），网络保持阻断以防直连；请在应用中重试连接或手动停止代理"
            }
            val blockedReason = runCatching { GuardVpnService.blockedReason(applicationContext) }.getOrNull()
            synchronized(controlStateLock) {
                if (!GuardTakeoverPolicy.isSessionCurrent(
                        revokeGeneration, sessionGeneration.current(), revokeAcceptSeqAtEntry, sessionAcceptSeq.get(),
                    )) return
                ServiceState.status.value = ConnectionStatus.FAILED
                ServiceState.error.value = baseMessage +
                    blockedReason?.takeIf { it.isNotBlank() }?.let { "（原因：$it）" }.orEmpty()
            }
            if (!takeoverInProgressForRevoke) {
                // 1.0.16 第五轮追加审计：守卫接管分支的 stopEngineInternal 仍在 sessionMutex 内串行，
                // 且必须复核代次/引擎身份——若期间已有新会话（代次前进/引擎更换），旧 revoke 不得停新引擎。
                val takeoverEngine = currentEngine
                ioScope.launch {
                    sessionMutex.withLock {
                        if (sessionGeneration.current() != revokeGeneration ||
                            sessionAcceptSeq.get() != revokeAcceptSeqAtEntry ||
                            currentEngine !== takeoverEngine
                        ) {
                            serviceLog(
                                ServiceState.LEVEL_WARN,
                                "guard-takeover stopEngine skipped: session superseded " +
                                    "(revokeGeneration=$revokeGeneration current=${sessionGeneration.current()}, " +
                                    "revokeAcceptSeq=$revokeAcceptSeqAtEntry currentAcceptSeq=${sessionAcceptSeq.get()})",
                            )
                            return@withLock
                        }
                        runCatching { stopEngineInternal(closeTun = false) }
                    }
                }
            }
            return
        }
        Log.w(TAG, LogRedactor.redact("VPN permission revoked by system"))
        // 1.0.16 追加审计：权限撤销导致断开同样写 restore-request disabled + 失效 generation，
        // 防止跳板/看门狗/后台 reload 在断开后复活连接。
        runCatching { com.yuybox.app.system.ProcessRestart.recordUserStop(applicationContext) }
        // 1.0.16 第四轮追加审计：走 FIFO 控制队列；userStop 传 false，但入口刚写的 user-stop marker
        // 让 StopIntentPolicy.effectiveUserStop=true → 守卫停止确认与再并发的 ACTION_STOP 都不会吞掉。
        submitStopCommand(
            SessionControlCommand.Stop(
                source = "onRevoke",
                stopGeneration = revokeGeneration,
                userStop = false,
                stopStartId = lastStartCommandId,
                postErrorMessage = "VPN 权限已被系统或其他应用撤销",
            ),
        )
    }

    /**
     * 1.0.16 第七轮追加审计：onDestroy 排空 STOP 后守卫停止确认。
     * stopService 是异步的：调用后立刻读 isBlocking/isGuardProcessAlive 往往仍为 true（旧实现恒报假 FAILED）；
     * 这里在有界时间内轮询（GuardStopConfirmPolicy）等 :guard 进程/TUN 真退出后再判定。
     */
    private fun confirmGuardGoneForDestroy(
        timeoutMs: Long = GuardStopConfirmPolicy.DESTROY_CONFIRM_TIMEOUT_MS,
    ): Pair<Boolean, Boolean> {
        return GuardVpnService.stopAndConfirmGoneForDestroy(
            applicationContext,
            timeoutMs = timeoutMs.coerceAtLeast(0L),
            pollIntervalMs = GuardStopConfirmPolicy.POLL_INTERVAL_MS,
        )
    }

    /**
     * 1.0.16 第八/九轮追加审计：普通销毁（无 drained STOP）的 engine.stop 必须移出主线程且有上限。
     * 在独立工作线程里并行执行带超时的 stop，主线程只做有界 join；超时/异常都按「引擎未确认停止」处理，
     * onDestroy 绝不被内核停不下来无限阻塞。当前引擎 + 上次未确认停止的待停引擎一起重试。
     */
    private fun stopEnginesForDestroyBounded(
        engines: List<Engine>,
        timeoutMs: Long = SessionDestroyEngineStopPolicy.ENGINE_STOP_TIMEOUT_MS,
        joinGraceMs: Long = SessionDestroyEngineStopPolicy.ENGINE_STOP_JOIN_GRACE_MS,
        /** 1.0.16 第十一轮：finalizer 总预算 deadline（硬上限，含 worker 启动开销）。 */
        absoluteDeadlineMs: Long? = null,
    ): List<Pair<Engine, SessionDestroyEngineStopPolicy.EngineStopOutcome>> {
        if (engines.isEmpty()) return emptyList()
        // 1.0.16 修正轮：worker 携带绝对 deadline——finalizer 总预算耗尽后迟到完成不得写 engineStopConfirmed。
        val workerDeadlineMs = absoluteDeadlineMs ?: ServiceDestroyPolicy.budgetDeadlineMs(
            timeoutMs.coerceAtLeast(0L) + joinGraceMs.coerceAtLeast(0L),
            SystemClock.elapsedRealtime(),
        )
        val workers = engines.map { engine ->
            startEngineStopWorker(
                engine,
                "yuybox-destroy-engine-stop",
                budgetDeadlineMs = workerDeadlineMs,
            )
        }
        val outcomes = joinEngineStopWorkers(
            workers,
            timeoutMs = timeoutMs,
            joinGraceMs = joinGraceMs,
            absoluteDeadlineMs = absoluteDeadlineMs,
        )
        return engines.zip(outcomes)
    }

    override fun onDestroy() {
        ProcessRestart.guardTakeovers.detach(this)
        VpnSocketProtector.detach(this)
        // 1.0.16 第十一轮追加审计：在 onDestroy 入口就捕获 finalizer 所属会话的 (generation, acceptSeq)。
        // 之后任何新会话被接受（acceptSeq 前进）或新停止/新代次推进 generation，都会使该 finalizer 过期。
        val finalizeGeneration: Long
        val finalizeAcceptSeq: Long
        synchronized(controlStateLock) {
            finalizeGeneration = sessionGeneration.current()
            finalizeAcceptSeq = sessionAcceptSeq.get()
        }
        // 1.0.16 第十一轮/第十二轮：销毁是全局终态。
        // 终局判定 + 控制队列排空 + pending START 是否可重派必须在同一把 restoreSignalLock 内完成，
        // 防止另一处同时写终局或重复派发 START。
        // 1.0.16 第五轮追加审计：先按 FIFO 顺序排空控制队列。旧实现 drainPendingStarts 只取 START 并清空队列，
        // 排队 [START, STOP] 里的 STOP 会随服务销毁静默丢失（停止意图/守卫收尾/错误回写都没执行）。
        // 现在：最后一个 STOP 之前的 START 已被 STOP 取代（绝不重派，避免销毁后复活连接），STOP 先执行；
        // 只有排在最后一个 STOP 之后的 START 才在销毁后重新派发（那才是用户停止之后的新连接请求）。
        val drainPlan: List<SessionDestroyDrainAction>
        val restoreTerminalWritten: Boolean
        val restoreTerminalToken: String?
        val pendingStops: List<SessionControlCommand.Stop>
        val pendingStarts: List<SessionControlCommand.Start>
        val droppedRestoreStarts = mutableListOf<SessionControlCommand.Start>()
        synchronized(restoreSignalLock) {
            drainPlan = SessionDestroyDrainPolicy.plan(controlQueue.drainPending())
            restoreTerminalToken = pendingRestoreRestartToken
            restoreTerminalWritten = consumePendingRestoreForDestroyLocked()
            pendingStops = drainPlan
                .filterIsInstance<SessionDestroyDrainAction.ExecuteStop>()
                .map { it.command }
            val allStarts = drainPlan
                .filterIsInstance<SessionDestroyDrainAction.RedispatchStart>()
                .map { it.command }
            pendingStarts = allStarts.filter { start ->
                val allowed = com.yuybox.app.system.RestoreSignalPolicy.shouldRedispatchAfterTerminal(
                    startRestore = start.restore,
                    terminalWritten = restoreTerminalWritten,
                ) && SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(
                    start = start,
                    restoreTerminalWritten = restoreTerminalWritten,
                )
                if (!allowed) droppedRestoreStarts += start
                allowed
            }
        }
        if (restoreTerminalWritten) {
            // 跨进程竞态保守处理：新进程/跳板可能已写出终局，已有终局时不覆盖。
            val currentRestoreStatus =
                com.yuybox.app.system.ProcessRestart.readRestoreStatus(applicationContext)
            val destroyOutcome = com.yuybox.app.system.ProcessRestart.writeFailedTerminalIfNotTerminal(
                applicationContext,
                com.yuybox.app.system.RestoreHandoffPolicy.failedStatus("service-destroyed"),
                restoreTerminalToken,
            )
            if (destroyOutcome == ProcessRestart.RestoreStatusWriteOutcome.WRITTEN) {
                serviceLog(ServiceState.LEVEL_WARN, "auto-restore status=failed (service-destroyed)")
            } else if (com.yuybox.app.system.RestoreHandoffPolicy.isTerminalStatus(currentRestoreStatus) ||
                destroyOutcome == ProcessRestart.RestoreStatusWriteOutcome.SKIPPED_TERMINAL
            ) {
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "auto-restore destroy terminal skipped: terminal already written ($currentRestoreStatus)",
                )
            } else {
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "auto-restore destroy terminal skipped (outcome=$destroyOutcome " +
                        "status=${currentRestoreStatus ?: "none"} token=" +
                        "${com.yuybox.app.system.RestoreHandoffPolicy.tokenFingerprintForLog(restoreTerminalToken)}); " +
                        "newer round owns restore-status",
                )
            }
        }
        restoreSignalHandler.removeCallbacksAndMessages(null)
        droppedRestoreStarts.forEach { start ->
            serviceLog(
                ServiceState.LEVEL_WARN,
                "onDestroy dropped pending restore START (startId=${start.startId}, source=${start.source}): " +
                    "destroy already wrote FAILED terminal; automatic restore must be re-requested " +
                    "with a new generation by guard watchdog/trampoline",
            )
        }
        serviceDestroying = true
        // 1.0.16 第十轮追加审计：onDestroy 主线程阻塞有界（≤ ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS，远低于 ANR 5s）。
        // 下面这些动作都可能长时间阻塞，全部移到后台收尾线程执行：
        //  - 排空 STOP：等 sessionMutex（锁等待）+ stopFlow（engine.stop 有界 join + 守卫停止轮询）；
        //  - 排空 STOP 后守卫确认轮询（GuardStopConfirmPolicy）；
        //  - engine.stop 有界 join；
        //  - 守卫接管确认（GuardTakeoverPolicy）。
        // 主线程只做「有界等待后台收尾完成」；预算耗尽立即转异步收尾并保留收尾入口（engineStopConfirmed=false）。
        ioScope.cancel()
        stopRetrySlot.cancel()
        stopTimeoutCleanupSlot.cancel()
        stopping = true
        deferTunCloseForFailure = false

        runCatching { connectivity.unregisterNetworkCallback(networkCallback) }
        if (screenStateRegistered) runCatching { unregisterReceiver(screenStateReceiver) }
        engineEventsJob?.cancel()
        engineEventsJob = null
        nodeHealthLoopJob?.cancel()
        nodeHealthLoopJob = null
        val engine = currentEngine
        synchronized(tunLock) { currentEngine = null }
        if (engine != null && EngineCommands.engine === engine) EngineCommands.engine = null
        // 1.0.16 第九轮：当前引擎 + 上次未确认停止的待停引擎（含之前服务实例遗留）一起有界重试。
        val destroyEngines = mutableListOf<Engine>()
        if (engine != null) destroyEngines += engine
        PendingEngineStopRegistry.engines().forEach { pending ->
            if (destroyEngines.none { it === pending }) destroyEngines += pending
        }
        // 1.0.16 第十轮：先登记待停再交给后台收尾——排空 STOP 的 cleanupSession 通过 registry 找到
        // 已从 currentEngine 解绑的引擎；确认停止后由 stopEngineInternal 移除。
        destroyEngines.forEach { PendingEngineStopRegistry.retain(it) }
        networkChangeListeners.clear()
        interfaceListener = null

        // 1.0.16 第十三轮追加审计：后台 finalizer 与异常 catch 共用同一绝对 deadline（总预算硬上限）。
        val finalizeDeadlineMs = SystemClock.elapsedRealtime() + ServiceDestroyPolicy.FINALIZE_BUDGET_MS
        finalizeBudgetDeadlineMs = finalizeDeadlineMs
        val finalizeDone = java.util.concurrent.CountDownLatch(1)
        val finalizer = Thread({
            try {
                finalizeDestroy(
                    pendingStops = pendingStops,
                    pendingStarts = pendingStarts,
                    destroyEngines = destroyEngines,
                    finalizeGeneration = finalizeGeneration,
                    finalizeAcceptSeq = finalizeAcceptSeq,
                    restoreTerminalWritten = restoreTerminalWritten,
                    finalizeDeadlineMs = finalizeDeadlineMs,
                )
            } catch (t: Throwable) {
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "onDestroy finalize failed: ${t.javaClass.simpleName}: ${t.message}",
                )
                // 1.0.16 第十一轮：过期 finalizer 的异常收尾也不得覆盖新会话状态。
                // 1.0.16 第十三轮：异常 catch 写 FAILED 也必须经过预算复检——预算耗尽后不得写状态/error。
                val applied = synchronized(controlStateLock) {
                    val remainingBudgetMs = ServiceDestroyPolicy.remainingBudgetMs(
                        finalizeDeadlineMs,
                        SystemClock.elapsedRealtime(),
                    )
                    if (!InnerSideEffectBudgetPolicy.shouldWriteFailureOnException(
                            finalizeGeneration = finalizeGeneration,
                            currentGeneration = sessionGeneration.current(),
                            finalizeAcceptSeq = finalizeAcceptSeq,
                            currentAcceptSeq = sessionAcceptSeq.get(),
                            remainingBudgetMs = remainingBudgetMs,
                        )
                    ) {
                        false
                    } else {
                        ServiceState.engineStopConfirmed.value = false
                        ServiceState.status.value = ConnectionStatus.FAILED
                        ServiceState.error.value = LogRedactor.redact(
                            "服务销毁收尾异常：${t.javaClass.simpleName}: ${t.message.orEmpty()}；" +
                                "已保留收尾入口，请重新打开应用再断开/连接以重试清理",
                        )
                        true
                    }
                }
                if (!applied) {
                    val decision = FinalizeDestroyPolicy.decideStep(
                        finalizeGeneration = finalizeGeneration,
                        currentGeneration = sessionGeneration.current(),
                        finalizeAcceptSeq = finalizeAcceptSeq,
                        currentAcceptSeq = sessionAcceptSeq.get(),
                        remainingBudgetMs = ServiceDestroyPolicy.remainingBudgetMs(
                            finalizeDeadlineMs,
                            SystemClock.elapsedRealtime(),
                        ),
                    )
                    when (decision) {
                        FinalizeDestroyPolicy.Decision.STALE_IGNORE -> serviceLog(
                            ServiceState.LEVEL_WARN,
                            FinalizeDestroyPolicy.staleSkipMessage(
                                "finalizeException",
                                finalizeGeneration,
                                sessionGeneration.current(),
                                finalizeAcceptSeq,
                                sessionAcceptSeq.get(),
                            ),
                        )
                        FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED -> serviceLog(
                            ServiceState.LEVEL_ERROR,
                            FinalizeDestroyPolicy.budgetExhaustedMessage("finalizeException"),
                        )
                        FinalizeDestroyPolicy.Decision.PROCEED -> Unit
                    }
                }
            } finally {
                // 先释放主线程等待，再在后台 flush 批量日志缓冲（不把日志 IO 计入主线程预算）。
                finalizeDone.countDown()
                PersistentLog.flush()
            }
        }, "yuybox-destroy-finalize")
        finalizer.isDaemon = true
        finalizer.start()
        val finishedInBudget = runCatching {
            finalizeDone.await(
                ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS,
                java.util.concurrent.TimeUnit.MILLISECONDS,
            )
        }.getOrDefault(false)
        if (!finishedInBudget) {
            val message = ServiceDestroyPolicy.asyncFinalizeMessage(
                budgetMs = ServiceDestroyPolicy.MAIN_THREAD_BUDGET_MS,
                pendingStops = pendingStops.size,
                pendingStarts = pendingStarts.size,
                engines = destroyEngines.size,
            )
            serviceLog(ServiceState.LEVEL_WARN, message)
            // 主线程预算耗尽：不阻塞主线程（防 ANR）。后台收尾继续完成；保留收尾入口供下次断开重试。
            // 1.0.16 第十一轮：只有仍为 finalizer 所属会话时才写状态（新会话已接管时不得覆盖）。
            val applied = synchronized(controlStateLock) {
                if (!FinalizeDestroyPolicy.isCurrent(
                        finalizeGeneration,
                        sessionGeneration.current(),
                        finalizeAcceptSeq,
                        sessionAcceptSeq.get(),
                    )
                ) {
                    false
                } else {
                    ServiceState.engineStopConfirmed.value = false
                    if (ServiceState.status.value == ConnectionStatus.STOPPED ||
                        ServiceState.status.value == ConnectionStatus.STOPPING
                    ) {
                        ServiceState.status.value = ConnectionStatus.FAILED
                    }
                    ServiceState.error.value = LogRedactor.redact(message)
                    true
                }
            }
            if (applied) {
                runCatching { notifyStatusNow() }
            } else {
                serviceLog(
                    ServiceState.LEVEL_WARN,
                    FinalizeDestroyPolicy.staleSkipMessage(
                        "asyncFinalizeBudget",
                        finalizeGeneration,
                        sessionGeneration.current(),
                        finalizeAcceptSeq,
                        sessionAcceptSeq.get(),
                    ),
                )
            }
        }
        super.onDestroy()
    }

    /**
     * 1.0.16 第十轮追加审计：onDestroy 的后台收尾线程体（可能阻塞的步骤都在这里）。
     * 预算 [ServiceDestroyPolicy.FINALIZE_BUDGET_MS] 内尽量完成；每一步都用剩余预算截断有界等待，
     * 预算耗尽按未确认处理并保留收尾入口（不谎报 STOPPED、不关闭 TUN 形成直连窗口）。
     */
    private fun finalizeDestroy(
        pendingStops: List<SessionControlCommand.Stop>,
        pendingStarts: List<SessionControlCommand.Start>,
        destroyEngines: List<Engine>,
        finalizeGeneration: Long,
        finalizeAcceptSeq: Long,
        restoreTerminalWritten: Boolean = false,
        /** 1.0.16 第十三轮：onDestroy 入口捕获的总预算 deadline（与异常 catch 共用）。 */
        finalizeDeadlineMs: Long = SystemClock.elapsedRealtime() + ServiceDestroyPolicy.FINALIZE_BUDGET_MS,
    ) {
        // 1.0.16 第十一轮追加审计：总预算硬上限 + 会话归属守卫（generation + acceptSeq）。
        // 所有步骤共享同一 deadline；任何等待都按剩余总预算截断；过期 finalizer 不写 ServiceState、
        // 不执行旧 Stop、不重派 pending START、不清 user-stop marker。
        val guard = FinalizeDestroyGuard(
            finalizeGeneration = finalizeGeneration,
            finalizeAcceptSeq = finalizeAcceptSeq,
            currentGeneration = { sessionGeneration.current() },
            currentAcceptSeq = { sessionAcceptSeq.get() },
            nowMs = { SystemClock.elapsedRealtime() },
            budgetMs = ServiceDestroyPolicy.FINALIZE_BUDGET_MS,
            sharedDeadlineMs = finalizeDeadlineMs,
        )

        fun logStepSkip(stage: String, decision: FinalizeDestroyPolicy.Decision) {
            when (decision) {
                FinalizeDestroyPolicy.Decision.STALE_IGNORE ->
                    serviceLog(ServiceState.LEVEL_WARN, guard.staleSkipMessage(stage))
                FinalizeDestroyPolicy.Decision.BUDGET_EXHAUSTED ->
                    serviceLog(ServiceState.LEVEL_ERROR, guard.budgetExhaustedMessage(stage))
                FinalizeDestroyPolicy.Decision.PROCEED -> Unit
            }
        }

        var pendingStartsDispatched = false
        fun dispatchPendingStarts() {
            if (pendingStartsDispatched) return
            pendingStartsDispatched = true
            val dispatchableStarts = pendingStarts.filter { start ->
                val allowed = com.yuybox.app.system.RestoreSignalPolicy.shouldRedispatchAfterTerminal(
                    startRestore = start.restore,
                    terminalWritten = restoreTerminalWritten,
                ) && SessionDestroyDrainPolicy.shouldRedispatchStartAfterDestroy(start, restoreTerminalWritten)
                if (!allowed) serviceLog(
                    ServiceState.LEVEL_WARN,
                    "onDestroy dropped pending restore START (startId=${start.startId}): terminal already written",
                )
                allowed
            }
            val retryHandler = android.os.Handler(android.os.Looper.getMainLooper())
            val retryDriver = StartDispatchRetryDriver(schedule = { delayMs, retry ->
                retryHandler.postDelayed({ retry() }, delayMs)
            })
            for (start in dispatchableStarts) {
                retryDriver.submit(
                    dispatch = {
                        synchronized(controlStateLock) {
                            when (FinalizeDestroyPolicy.redispatchDecision(
                                finalizeGeneration, sessionGeneration.current(), finalizeAcceptSeq, sessionAcceptSeq.get(),
                            )) {
                                FinalizeDestroyPolicy.RedispatchDecision.STALE_IGNORE -> StartDispatchOutcome.STALE
                                FinalizeDestroyPolicy.RedispatchDecision.ALLOW -> {
                                    val delivered = runCatching {
                                        val intent = Intent(this, YuyVpnService::class.java)
                                            .setAction(ACTION_START)
                                            .putExtra(ProcessRestart.EXTRA_USER_INITIATED, start.userInitiated)
                                            .putExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, start.restore)
                                            .putExtra(ProcessRestart.EXTRA_TARGET_ENGINE, start.restoreTarget.orEmpty())
                                            .putExtra(ProcessRestart.EXTRA_RESTART_GENERATION, start.restartGeneration.orEmpty())
                                        StartDispatchRetryDriver.serviceStart {
                                            androidx.core.content.ContextCompat.startForegroundService(applicationContext, intent)
                                        } == StartDispatchOutcome.DISPATCHED
                                    }.getOrElse {
                                        serviceLog(ServiceState.LEVEL_ERROR,
                                            "re-dispatch pending START failed: " + it.javaClass.simpleName + "; request retained for bounded retry")
                                        false
                                    }
                                    if (delivered) StartDispatchOutcome.DISPATCHED else StartDispatchOutcome.FAILED
                                }
                            }
                        }
                    },
                    onExhausted = {
                        synchronized(controlStateLock) {
                            if (FinalizeDestroyPolicy.redispatchDecision(
                                    finalizeGeneration, sessionGeneration.current(), finalizeAcceptSeq, sessionAcceptSeq.get(),
                                ) == FinalizeDestroyPolicy.RedispatchDecision.ALLOW) {
                                ServiceState.status.value = ConnectionStatus.FAILED
                                ServiceState.error.value = "连接请求派发失败，自动重试已用尽；请在应用中重试连接"
                                serviceLog(ServiceState.LEVEL_ERROR, "pending START dispatch retries exhausted; explicit retry required")
                                runCatching { notifyStatusNow() }
                            }
                        }
                    },
                )
            }

        }

        /**
         * 1.0.16 第十二轮追加审计：过期或总预算耗尽则记日志并返回 true
         * （调用方必须放弃本步骤及后续步骤；预算耗尽后不得再 closeTun/写状态/重派 START）。
         */
        fun stepAbort(stage: String): Boolean {
            val decision = guard.decideStep()
            if (decision == FinalizeDestroyPolicy.Decision.PROCEED) return false
            logStepSkip(stage, decision)
            // queued START dispatch is ownership-gated, not budget-gated; do not swallow it on abort.
            dispatchPendingStarts()
            return true
        }

        /**
         * 1.0.16 第十二轮追加审计：会话归属（generation + acceptSeq）与总预算校验、以及动作
         * 必须在同一把控制状态锁内原子完成，检查通过后到动作前不能被新会话接受/新代次插入。
         * 返回 false 表示已 stale 或预算耗尽、本次动作被丢弃。
         */
        fun runStepIfCurrentAndInBudget(stage: String, block: () -> Unit): Boolean {
            var decision = FinalizeDestroyPolicy.Decision.PROCEED
            val applied = synchronized(controlStateLock) {
                decision = FinalizeDestroyPolicy.decideStep(
                    finalizeGeneration = finalizeGeneration,
                    currentGeneration = sessionGeneration.current(),
                    finalizeAcceptSeq = finalizeAcceptSeq,
                    currentAcceptSeq = sessionAcceptSeq.get(),
                    remainingBudgetMs = guard.remainingBudgetMs(),
                )
                if (decision != FinalizeDestroyPolicy.Decision.PROCEED) {
                    false
                } else {
                    block()
                    true
                }
            }
            if (!applied) logStepSkip(stage, decision)
            return applied
        }

        /** ServiceState 写入：与 isCurrent/预算校验同锁原子（见 [runStepIfCurrentAndInBudget]）。 */
        fun writeStateIfCurrent(stage: String, write: () -> Unit): Boolean =
            runStepIfCurrentAndInBudget(stage, write)

        try {
        if (pendingStops.isNotEmpty()) {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "onDestroy with ${pendingStops.size} pending STOP command(s); executing before teardown (FIFO preserved)",
            )
            var drainedStopExecutedOk = true
            if (stepAbort("pendingStops")) {
                drainedStopExecutedOk = false
            } else runCatching {
                // 1.0.16 第七轮：排空 STOP 放到 IO 线程执行——主线程上 GuardVpnService.stop 不做退出轮询
                // （防 ANR），会立刻读到 alive/blocking=true 恒报假 FAILED；IO 线程才能有限轮询等守卫真退出。
                runBlocking(Dispatchers.IO) {
                    for (command in pendingStops) {
                        // 每个排空 STOP 执行前重新校验：期间新会话/新代次已接管则绝不停旧会话。
                        if (stepAbort("pendingStop:${command.source}")) {
                            drainedStopExecutedOk = false
                            break
                        }
                        val budget = guard.remainingBudgetMs()
                        if (budget <= 0L) {
                            drainedStopExecutedOk = false
                            serviceLog(ServiceState.LEVEL_ERROR, guard.budgetExhaustedMessage("pendingStops"))
                            break
                        }
                        // 等锁 + stopFlow（cleanup engine.stop + 守卫确认）共用同一剩余预算，按剩余量截断。
                        if (!executeStopCommand(
                                command,
                                stopSelf = true,
                                waitMs = FinalizeDestroyPolicy.boundedWaitMs(
                                    StopLockWaitPolicy.DESTROY_WAIT_MS,
                                    budget,
                                ),
                                budgetMs = budget,
                                // 1.0.16 第十二轮：finalizer 内排空 StopRequested 不推进代次，
                                // 否则会把自己判成 stale 并吞掉后续守卫确认/引擎收尾/尾随 START。
                                finalizerDrain = true,
                            )
                        ) {
                            drainedStopExecutedOk = false
                        }
                    }
                }
            }.onFailure {
                drainedStopExecutedOk = false
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "onDestroy pending STOP execution failed: ${it.javaClass.simpleName}: ${it.message}",
                )
            }
            // 1.0.16 第六轮：排空执行的 STOP 必须确认守卫 VPN 真消失。守卫仍阻断/存活时先尝试停止再复核；
            // 读不到状态按「不能确认」处理（保守）。确认不了不报 STOPPED，写 FAILED + 错误。
            // 1.0.16 第七轮：确认必须等异步退出完成——有界轮询到 :guard 进程/TUN 实测消失（见 confirmGuardGoneForDestroy）。
            // 1.0.16 第十轮：轮询超时用剩余预算截断。
            // 1.0.16 第十一轮：确认前/写状态前都必须复核 finalizer 仍属于当前会话。
            if (!stepAbort("drainedStopGuardConfirm")) {
                val guardCheckBudget = minOf(
                    GuardStopConfirmPolicy.DESTROY_CONFIRM_TIMEOUT_MS,
                    guard.remainingBudgetMs(),
                )
                val guardCheck = if (guardCheckBudget <= 0L) {
                    serviceLog(ServiceState.LEVEL_ERROR, guard.budgetExhaustedMessage("guardConfirm"))
                    true to true
                } else {
                    runCatching { confirmGuardGoneForDestroy(guardCheckBudget) }.getOrDefault(true to true)
                }
                val guardConfirmed = GuardStopConfirmPolicy.confirmed(guardCheck.first, guardCheck.second)
                if (!SessionDestroyStopPolicy.canReportStopped(drainedStopExecutedOk, guardConfirmed)) {
                    val message = SessionDestroyStopPolicy.unconfirmedMessage(
                        drainedStopExecutedOk = drainedStopExecutedOk,
                        guardBlocking = guardCheck.first,
                        guardAlive = guardCheck.second,
                    )
                    serviceLog(ServiceState.LEVEL_ERROR, message)
                    val applied = writeStateIfCurrent("drainedStopUnconfirmed") {
                        ServiceState.status.value = ConnectionStatus.FAILED
                        ServiceState.error.value = LogRedactor.redact(message)
                    }
                    if (applied) runCatching { notifyStatusNow() }
                } else if (SessionDestroyStopPolicy.canRestoreStoppedAfterGuardConfirmed(
                        drainedStopExecutedOk = drainedStopExecutedOk,
                        guardConfirmed = guardConfirmed,
                        engineStopConfirmed = ServiceState.engineStopConfirmed.value,
                    )
                ) {
                    // 1.0.16 第七轮：守卫异步退出已在有界轮询内确认消失 → 写回 STOPPED（清掉等待期间可能写的临时 FAILED）。
                    val applied = writeStateIfCurrent("drainedStopRestoredStopped") {
                        if (ServiceState.status.value != ConnectionStatus.STOPPED) {
                            ServiceState.status.value = ConnectionStatus.STOPPED
                            ServiceState.error.value = null
                        }
                    }
                    if (applied) runCatching { notifyStatusNow() }
                }
            }
        }

        // 排空 STOP 可能已经停掉部分/全部引擎（stopEngineInternal 确认后从 registry 移除）：
        // 这里只继续处理仍在 registry 里的引擎，避免重复 stop 已确认停止的引擎。
        // 1.0.16 第十一轮：过期 finalizer 不得再停引擎/改登记/写状态。
        if (stepAbort("engineStop")) return
        val enginesToStop = destroyEngines.filter { pending ->
            PendingEngineStopRegistry.engines().any { it === pending }
        }
        var destroyEngineStopOutcome = SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED
        if (enginesToStop.isNotEmpty()) {
            // 1.0.16 第八/九/十轮：engine.stop 带超时并在工作线程执行；等待用剩余预算截断。
            val stopBudget = minOf(
                SessionDestroyEngineStopPolicy.ENGINE_STOP_TIMEOUT_MS,
                guard.remainingBudgetMs(),
            )
            if (stopBudget <= 0L) {
                destroyEngineStopOutcome = SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT
                serviceLog(ServiceState.LEVEL_ERROR, guard.budgetExhaustedMessage("engineStop"))
            } else {
                val graceBudget = minOf(
                    SessionDestroyEngineStopPolicy.ENGINE_STOP_JOIN_GRACE_MS,
                    (guard.remainingBudgetMs() - stopBudget).coerceAtLeast(0L),
                )
                val results = stopEnginesForDestroyBounded(
                    enginesToStop,
                    timeoutMs = stopBudget,
                    joinGraceMs = graceBudget,
                    absoluteDeadlineMs = guard.deadlineMs,
                )
                // 1.0.16 第十二轮：登记表变更与 isCurrent/预算校验同锁原子（预算耗尽后不改登记）。
                val registryDecision = synchronized(controlStateLock) {
                    val decision = FinalizeDestroyPolicy.decideStep(
                        finalizeGeneration = finalizeGeneration,
                        currentGeneration = sessionGeneration.current(),
                        finalizeAcceptSeq = finalizeAcceptSeq,
                        currentAcceptSeq = sessionAcceptSeq.get(),
                        remainingBudgetMs = guard.remainingBudgetMs(),
                    )
                    if (decision != FinalizeDestroyPolicy.Decision.PROCEED) {
                        decision
                    } else {
                        results.forEach { (stoppedEngine, outcome) ->
                            if (SessionDestroyEngineStopPolicy.stopConfirmed(outcome)) {
                                PendingEngineStopRegistry.remove(stoppedEngine)
                            } else {
                                PendingEngineStopRegistry.retain(stoppedEngine)
                            }
                        }
                        FinalizeDestroyPolicy.Decision.PROCEED
                    }
                }
                if (registryDecision != FinalizeDestroyPolicy.Decision.PROCEED) {
                    logStepSkip("engineStopRegistry", registryDecision)
                    return
                }
                destroyEngineStopOutcome = SessionDestroyEngineStopPolicy.combineOutcomes(results.map { it.second })
            }
            if (destroyEngineStopOutcome != SessionDestroyEngineStopPolicy.EngineStopOutcome.STOPPED) {
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "onDestroy engine.stop not confirmed (outcome=$destroyEngineStopOutcome, " +
                        "engines=${enginesToStop.size}); engine may still be running (retained for next retry)",
                )
            }
        }
        // 没有当前/待停引擎时（例如排空 STOP 的 cleanupSession 已停过引擎）必须沿用此前记录的确认结果：
        // 排空 STOP 里 engine.stop 失败写下的 engineStopConfirmed=false 不能被这里覆盖成 true。
        if (stepAbort("engineStopState")) return
        val destroyEngineStopOk = if (enginesToStop.isNotEmpty()) {
            SessionDestroyEngineStopPolicy.stopConfirmed(destroyEngineStopOutcome)
        } else {
            ServiceState.engineStopConfirmed.value
        }
        // 1.0.16 第四轮追加审计：记录引擎是否确认已停（ConnectionManager.stopService 判断收尾派发）。
        // 1.0.16 第十一轮：写入前在控制锁内复核会话归属。
        if (!writeStateIfCurrent("engineStopConfirmed") {
                ServiceState.engineStopConfirmed.value = destroyEngineStopOk
            }
        ) {
            return
        }
        // 1.0.16 第八轮追加审计：守卫 VPN 已接管阻断时系统路由在守卫黑洞内，关掉本服务旧 TUN 不产生直连窗口；
        // 否则只有引擎确认停止才允许关闭 TUN，engine.stop 失败/超时分支必须保留 TUN（不关）。
        // 1.0.16 第九轮：探测异常/读不到不算「已确认阻断」（isBlockingConfirmed），不得据此关 TUN。
        if (stepAbort("closeTun")) return
        val destroyGuardBlockingBeforeClose = GuardVpnService.isBlockingConfirmed(applicationContext)
        if (SessionDestroyEngineStopPolicy.shouldCloseTun(destroyEngineStopOk, destroyGuardBlockingBeforeClose)) {
            // 1.0.16 第十二轮：closeTun 与 isCurrent/预算校验在同一把控制状态锁 + tunLock 内原子完成，
            // 检查通过后到关闭前不可能插入新会话接受/新 TUN 建立。
            val closeDecision = synchronized(controlStateLock) {
                val decision = FinalizeDestroyPolicy.decideStep(
                    finalizeGeneration = finalizeGeneration,
                    currentGeneration = sessionGeneration.current(),
                    finalizeAcceptSeq = finalizeAcceptSeq,
                    currentAcceptSeq = sessionAcceptSeq.get(),
                    remainingBudgetMs = guard.remainingBudgetMs(),
                )
                if (decision != FinalizeDestroyPolicy.Decision.PROCEED) {
                    decision
                } else {
                    synchronized(tunLock) {
                        val lockedDecision = FinalizeDestroyPolicy.decideStep(
                            finalizeGeneration = finalizeGeneration,
                            currentGeneration = sessionGeneration.current(),
                            finalizeAcceptSeq = finalizeAcceptSeq,
                            currentAcceptSeq = sessionAcceptSeq.get(),
                            remainingBudgetMs = guard.remainingBudgetMs(),
                        )
                        if (lockedDecision != FinalizeDestroyPolicy.Decision.PROCEED) {
                            lockedDecision
                        } else {
                            closeTunInternal()
                            FinalizeDestroyPolicy.Decision.PROCEED
                        }
                    }
                }
            }
            if (closeDecision != FinalizeDestroyPolicy.Decision.PROCEED) {
                logStepSkip("closeTun", closeDecision)
                return
            }
        } else {
            serviceLog(
                ServiceState.LEVEL_WARN,
                "onDestroy: engine stop not confirmed (outcome=$destroyEngineStopOutcome, " +
                    "guardBlocking=$destroyGuardBlockingBeforeClose); keeping TUN open (no direct-connection window)",
            )
        }
        // 引擎未确认停止时尝试守卫 VPN 接管阻断（VPN 模式、TUN 仍在、守卫尚未阻断；
        // user-stop marker 存在时 GuardVpnService.startAndWait 会拒绝建黑洞）。
        // 1.0.16 第九轮：接管必须有界等待确认守卫 TUN 真建立（startAndWaitBounded），
        // 「已发起启动」不算接管成功。
        if (stepAbort("guardTakeover")) return
        if (SessionDestroyEngineStopPolicy.shouldAttemptGuardTakeover(
                engineStopOk = destroyEngineStopOk,
                vpnMode = currentSettings.serviceMode == ServiceMode.VPN,
                tunStillOpen = tunPfd != null,
                guardBlocking = destroyGuardBlockingBeforeClose,
            )
        ) {
            val takeoverBudget = minOf(GuardTakeoverPolicy.CONFIRM_TIMEOUT_MS, guard.remainingBudgetMs())
            val guardReady = if (takeoverBudget <= 0L) {
                serviceLog(ServiceState.LEVEL_ERROR, guard.budgetExhaustedMessage("guardTakeover"))
                false
            } else {
                // 1.0.16 收尾轮：启动前/后都在锁内复检 finalizer 所属会话；启动后才发现被取代则立即停守卫回滚。
                // 1.0.16 修正轮：接管期间 onRevoke 是守卫替换旧 TUN 的自推进，抑制其推进代次。

                guardTakeoverGate.takeover(
                        expectedGeneration = finalizeGeneration,
                        expectedAcceptSeq = finalizeAcceptSeq,
                        startGuard = { ownershipToken ->
                            GuardVpnService.startAndWaitBounded(
                                applicationContext,
                                timeoutMs = takeoverBudget,
                                ownerToken = ownershipToken,
                            )
                        },
                        rollbackGuard = { ownershipToken ->
                            rollbackGuardTakeover(ownershipToken, finalizeGeneration, finalizeAcceptSeq)
                        },
                        log = { level, logMessage -> serviceLog(level, logMessage) },
                    ) == GuardTakeoverGate.Outcome.CONFIRMED
            }
            serviceLog(
                if (guardReady) ServiceState.LEVEL_WARN else ServiceState.LEVEL_ERROR,
                "onDestroy: engine stop not confirmed; guard VPN takeover confirmed=$guardReady " +
                    "(bounded wait; only confirmed TUN counts as takeover, fail-closed)",
            )
        }
        // 1.0.16 第七/八轮追加审计：只有「守卫实测消失 + 引擎确认停止」才允许报 STOPPED；
        // 否则 FAILED + 错误并保留收尾入口（ConnectionManager.stopService 会再派发 ACTION_STOP 清理重试）。
        if (stepAbort("finalStatus")) return
        val destroyGuardCheck = runCatching {
            GuardVpnService.presenceForDestroy(applicationContext)
        }.getOrDefault(true to true)
        val destroyGuardConfirmed =
            GuardStopConfirmPolicy.confirmed(destroyGuardCheck.first, destroyGuardCheck.second)
        if (SessionDestroyEngineStopPolicy.keepsFinalizeEntry(destroyEngineStopOk, destroyGuardConfirmed)) {
            val message = if (!destroyEngineStopOk) {
                SessionDestroyEngineStopPolicy.engineStopFailedMessage(
                    if (destroyEngineStopOutcome == SessionDestroyEngineStopPolicy.EngineStopOutcome.TIMED_OUT) {
                        SessionDestroyEngineStopPolicy.engineStopTimeoutReason()
                    } else {
                        "engine.stop 异常"
                    },
                )
            } else {
                SessionDestroyEngineStopPolicy.guardStillPresentMessage(
                    guardBlocking = destroyGuardCheck.first,
                    guardAlive = destroyGuardCheck.second,
                )
            }
            serviceLog(ServiceState.LEVEL_ERROR, message)
            val applied = writeStateIfCurrent("finalizeEntryKept") {
                ServiceState.status.value = SessionDestroyEngineStopPolicy.terminalStatus(
                    ServiceState.status.value,
                    engineStopOk = destroyEngineStopOk,
                    guardConfirmed = destroyGuardConfirmed,
                )
                ServiceState.error.value = LogRedactor.redact(message)
            }
            if (applied) {
                // 1.0.16 第十二轮：restore 终局已在 onDestroy 入口的 restoreSignalLock 内统一写出，
                // 这里不再二次写（避免两处同时写终局/与重派判定竞态）。
                runCatching { notifyStatusNow() }
            }
        } else {
            writeStateIfCurrent("finalStopped") {
                if (ServiceState.status.value != ConnectionStatus.FAILED) {
                    ServiceState.status.value = SessionDestroyEngineStopPolicy.terminalStatus(
                        ServiceState.status.value,
                        engineStopOk = true,
                        guardConfirmed = true,
                    )
                }
            }
        }
        } finally {
            // 等待中耗尽预算、阶段内部提前返回或抛错时，仍处理所有归属有效的排队 START。
            dispatchPendingStarts()
        }
    }

    // ===================== EngineHost =====================

    override fun openTun(request: TunRequest): Int {
        check(!com.yuybox.app.root.RootRuntime.blocksVpn(this)) {
            com.yuybox.core.config.root.RootError.ROOT_ACTIVE_CONFLICT.description
        }
        val engine = currentEngine
            ?: throw IllegalStateException("stale engine openTun refused: no current engine")
        return openTunForEngine(engine, request)
    }

    /**
     * 1.0.16 第十轮追加审计：按引擎身份原子建立 TUN。
     * 整个 establish / 旧 TUN 替换 / 归属绑定都在 tunLock 内完成，并在锁内复核 currentEngine：
     * 旧引擎线程即使先通过了外层 isCurrent() 检查，也不能替换/关闭新引擎的 TUN。
     */
    private fun openTunForEngine(engine: Any, request: TunRequest): Int {
        // openTun / closeTun 必须用同一把锁串行：避免 closeTunInternal 在 establish() 之后、
        // 赋值之前/之后把刚建立的 fd 误关，导致内核拿到已关闭的 fd。
        synchronized(tunLock) {
        if (currentEngine !== engine) {
            throw IllegalStateException("stale engine openTun refused: engine is no longer current")
        }
        VpnTunPolicy.requireExcludeSupport(Build.VERSION.SDK_INT, request)
        val builder = Builder()
            .setSession(request.sessionName)
            .setMtu(request.mtu.coerceIn(1280, 65535))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(request.metered)
        }
        if (request.allowBypass) {
            builder.allowBypass()
        }
        // 已知坑：TUN 地址必须原样加入 VpnService.Builder，内核的 MyInterfaceAddress()
        // 取自这些地址；否则进程查找会认为源地址不是本机而跳过，按应用规则永远不命中。
        request.ipv4Addresses.forEach { builder.addAddress(it.address, it.prefix) }
        request.ipv6Addresses.forEach { builder.addAddress(it.address, it.prefix) }
        if (request.autoRoute) {
            VpnTunPolicy.applyDnsServers(request.addDnsServers, request.dnsServers) { server ->
                runCatching { builder.addDnsServer(server) }.onFailure {
                    Log.w(TAG, LogRedactor.redact("addDnsServer($server) failed: ${it.javaClass.simpleName}"))
                }.isSuccess
            }
            if (request.ipv4Routes.isNotEmpty()) {
                request.ipv4Routes.forEach { builder.addRoute(it.address, it.prefix) }
            } else if (request.ipv4Addresses.isNotEmpty()) {
                builder.addRoute("0.0.0.0", 0)
            }
            if (request.ipv6Routes.isNotEmpty()) {
                request.ipv6Routes.forEach { builder.addRoute(it.address, it.prefix) }
            } else if (request.ipv6Addresses.isNotEmpty()) {
                builder.addRoute("::", 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                request.ipv4ExcludeRoutes.forEach { builder.excludeRoute(it.toIpPrefix()) }
                request.ipv6ExcludeRoutes.forEach { builder.excludeRoute(it.toIpPrefix()) }
            }
        }
        // 分应用与自身排除与 autoRoute 解耦：autoRoute=false 时也不能静默忽略用户配置。
        val selfPolicy = VpnTunPolicy.selfPolicy(request.perApp, request.excludeSelf)
        val denylistWarning = applyPerAppPolicy(builder, request.perApp, selfPolicy)
        // ALLOWLIST 下 allowed/disallowed 不能混用：自身不加入 allowed 即被排除，不能再调用 disallowed。
        // 显式 disallow 失败必须中止 TUN 建立并记录错误，不能吞掉造成 Mihomo/Xray 出站回环。
        VpnTunPolicy.applyExplicitDisallow(selfPolicy, packageName) { pkg ->
            try {
                builder.addDisallowedApplication(pkg)
            } catch (t: Throwable) {
                Log.e(TAG, "addDisallowedApplication(self) failed; aborting TUN setup: ${LogRedactor.redact(t.message ?: t.javaClass.simpleName)}")
                throw t
            }
        }
        check(!com.yuybox.app.root.RootRuntime.blocksVpn(this)) {
            com.yuybox.core.config.root.RootError.ROOT_ACTIVE_CONFLICT.description
        }
        val pfd = builder.establish()
            ?: throw IllegalStateException(
                "android: the application is not prepared or is revoked (VpnService.Builder.establish returned null)",
            )
        runCatching { tunPfd?.close() }
        tunPfd = pfd
        // 原子绑定 TUN 归属：只有引擎仍是当前引擎才允许（旧引擎迟到 openTun 不得接管新 TUN）。
        if (!tunOwnership.bindIfCurrent(engine) { currentEngine }) {
            runCatching { pfd.close() }
            tunPfd = null
            ServiceState.warnings.value = emptyList()
            throw IllegalStateException("stale engine openTun refused: engine changed during establish")
        }
        // 跟随已绑定的 TUN，而非启动成功时会被清空的 error；建立失败不覆盖旧 TUN 的警告。
        ServiceState.warnings.value = listOfNotNull(denylistWarning)
        // 告诉系统本 VPN 的底层网络（优先 VALIDATED），帮助系统路由/计量判断。
        val underlying = runCatching { underlyingNetworks() }.getOrDefault(emptyList())
        runCatching {
            @Suppress("DEPRECATION")
            setUnderlyingNetworks(if (underlying.isEmpty()) null else underlying.toTypedArray())
        }.onFailure { Log.w(TAG, LogRedactor.redact("setUnderlyingNetworks failed: ${it.javaClass.simpleName}")) }
        return pfd.fd
        }
    }

    /** 1.0.16 第十三轮：销毁收尾预算已耗尽时，引擎 host 迟到的 closeTun 也不得执行。 */
    private fun destroyBudgetExhausted(): Boolean =
        serviceDestroying &&
            !ServiceDestroyPolicy.hasBudgetLeft(finalizeBudgetDeadlineMs, SystemClock.elapsedRealtime())

    override fun closeTun() {
        if (destroyBudgetExhausted()) {
            serviceLog(
                ServiceState.LEVEL_ERROR,
                FinalizeDestroyPolicy.budgetExhaustedMessage("engineHost.closeTun"),
            )
            return
        }
        if (deferTunCloseForFailure) {
            serviceLog(ServiceState.LEVEL_WARN, "closeTun deferred: engine start failure handoff to guard VPN")
            return
        }
        val engine = currentEngine
        if (engine != null) {
            closeTunForEngine(engine)
        } else {
            closeTunInternal()
        }
    }

    /**
     * 1.0.16 第十轮追加审计：引擎作用域的 closeTun。
     * 在 tunLock 内原子比较 currentEngine + TUN 归属；旧引擎迟到的 close 返回 false，
     * 绝不可能关闭新引擎已经建立/替换的 TUN。
     */
    private fun closeTunForEngine(engine: Any): Boolean {
        synchronized(tunLock) {
            if (currentEngine !== engine) return false
            if (destroyBudgetExhausted()) {
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    FinalizeDestroyPolicy.budgetExhaustedMessage("engineHost.closeTun"),
                )
                return false
            }
            if (deferTunCloseForFailure) {
                serviceLog(ServiceState.LEVEL_WARN, "closeTun deferred: engine start failure handoff to guard VPN")
                return false
            }
            if (!tunOwnership.releaseIfCurrentOwned(engine) { currentEngine }) return false
            runCatching { tunPfd?.close() }
            tunPfd = null
            ServiceState.warnings.value = emptyList()
            return true
        }
    }

    /**
     * 1.0.16 第十轮追加审计：旧引擎迟到的 protect 不得作用于新会话的 socket/fd。
     * 在 tunLock 内复核引擎仍是当前引擎后才调用系统 protect。
     */
    private fun protectSocketForEngine(engine: Any, fd: Int): Boolean {
        synchronized(tunLock) {
            if (currentEngine !== engine) return false
            return protect(fd)
        }
    }

    override fun isInteractive(): Boolean = runCatching { powerManager.isInteractive }.getOrDefault(false)

    override fun protectSocket(fd: Int): Boolean = protect(fd)

    // Bound diagnostics to one warning per reason per service, without retaining socket tuples or UIDs.
    private val reportedOwnerFailures = ConcurrentHashMap.newKeySet<String>()

    private fun reportOwnerFailure(reason: String) {
        if (currentMeta.appRouteUids.isNotEmpty() && reportedOwnerFailures.add(reason)) {
            serviceLog(ServiceState.LEVEL_WARN, "[app-route] socket owner unavailable reason=$reason")
        }
    }

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): SocketOwner? {
        if (ipProtocol != 6 && ipProtocol != 17 || sourcePort !in 1..65535 || destinationPort !in 1..65535) return null
        // 只接收嗅探前的 IP 字面量。这里解析域名会改变原始对端，还可能递归触发 DNS 请求。
        if (!isSocketAddressLiteral(sourceAddress) || !isSocketAddressLiteral(destinationAddress)) return null
        val uid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Android 10+ 只允许当前 VPN 查询自身覆盖的连接。拒绝授权、归属未知都不能绕回 procfs。
            runCatching {
                connectivity.getConnectionOwnerUid(
                    ipProtocol,
                    InetSocketAddress(sourceAddress, sourcePort),
                    InetSocketAddress(destinationAddress, destinationPort),
                )
            }.getOrNull()?.takeIf { it > 0 } ?: run {
                reportOwnerFailure("SYSTEM_UID")
                return null
            }
        } else {
            ProcFsSocketOwner.findUid(
                ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort,
                onFailure = { reportOwnerFailure(it.name) },
            )
        } ?: return null
        return ownerForUid(uid) ?: run {
            reportOwnerFailure("PACKAGE_BINDING")
            null
        }
    }

    override fun ownerForUid(uid: Int): SocketOwner? {
        if (uid <= 0) return null
        val packages = runCatching { packageManager.getPackagesForUid(uid)?.toList().orEmpty() }.getOrDefault(emptyList())
        return AppRouteHost.owner(uid, packages, currentMeta.appRouteUids)
    }

    private fun isSocketAddressLiteral(address: String): Boolean =
        address.isNotEmpty() && if (':' in address) {
            address.all { it in "0123456789abcdefABCDEF:." }
        } else {
            address.split('.').let { parts -> parts.size == 4 && parts.all { (it.toIntOrNull() ?: -1) in 0..255 } }
        }

    override fun interfaces(): List<HostInterface> {
        val result = ArrayList<HostInterface>()
        val javaInterfaces: List<JavaNetworkInterface> = runCatching {
            Collections.list(JavaNetworkInterface.getNetworkInterfaces())
        }.getOrDefault(emptyList())
        val networkInterfaces: Array<Network> = runCatching { connectivity.allNetworks }.getOrDefault(emptyArray())
        for (network in networkInterfaces) {
            val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: continue
            val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: continue
            // 不把自己建立的 VPN(TUN) 当作底层网络接口返回给内核，否则 auto_detect_interface
            // 可能把出站套接字绑定回 TUN，造成流量回环、开启直连/代理后无网。
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val name = link.interfaceName ?: continue
            val javaInterface = javaInterfaces.firstOrNull { it.name == name } ?: continue
            var flags = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                flags = flags or OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            }
            if (javaInterface.isLoopback) flags = flags or OsConstants.IFF_LOOPBACK
            if (javaInterface.isPointToPoint) flags = flags or OsConstants.IFF_POINTOPOINT
            if (runCatching { javaInterface.supportsMulticast() }.getOrDefault(false)) {
                flags = flags or OsConstants.IFF_MULTICAST
            }
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> HostInterfaceType.WIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> HostInterfaceType.CELLULAR
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> HostInterfaceType.ETHERNET
                else -> HostInterfaceType.OTHER
            }
            result += HostInterface(
                index = javaInterface.index,
                name = name,
                mtu = runCatching { javaInterface.mtu }.getOrDefault(0),
                addresses = javaInterface.interfaceAddresses.mapNotNull { addr ->
                    val host = addr.address?.hostAddress?.substringBefore('%') ?: return@mapNotNull null
                    "$host/${addr.networkPrefixLength}"
                },
                dnsServers = link.dnsServers.mapNotNull { it.hostAddress },
                gateways = link.routes.mapNotNull { route ->
                    route.gateway?.takeUnless { it.isAnyLocalAddress }?.hostAddress
                },
                flags = flags,
                type = type,
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            )
        }
        return result
    }

    override fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener) {
        interfaceListener = listener
        lastDefaultInterfaceKey = ""
        notifyBestDefaultInterface()
    }

    override fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener) {
        if (interfaceListener === listener) {
            interfaceListener = null
        }
    }

    override fun registerTunInterface(name: String) {
        if (name.isBlank()) return
        val engine = currentEngine
        if (engine != null) {
            registerTunInterfaceForEngine(engine, name)
            return
        }
        synchronized(tunLock) { registeredInterfaceName = name }
        serviceLog(ServiceState.LEVEL_INFO, "tun interface registered: $name")
    }

    /**
     * 1.0.16 第十轮追加审计：按引擎身份原子登记接口名。
     * 在 tunLock 内复核 currentEngine，旧引擎迟到事件/调用不得把旧接口名写进新会话状态。
     */
    private fun registerTunInterfaceForEngine(engine: Any, name: String): Boolean {
        if (name.isBlank()) return false
        synchronized(tunLock) {
            if (currentEngine !== engine) return false
            registeredInterfaceName = name
            serviceLog(ServiceState.LEVEL_INFO, "tun interface registered: $name")
            return true
        }
    }

    override fun underlyingNetwork(): HostNetwork? {
        val network = pickUnderlyingNetwork() ?: return null
        val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return null
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return null
        val name = link.interfaceName ?: return null
        val index = runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        return HostNetwork(
            name = name,
            index = index,
            expensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            constrained = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
        )
    }

    override fun addUnderlyingNetworkListener(listener: () -> Unit): AutoCloseable {
        networkChangeListeners += listener
        return AutoCloseable { networkChangeListeners -= listener }
    }

    private fun applyPerAppPolicy(builder: Builder, perApp: PerAppPolicy?, selfPolicy: SelfVpnPolicy): String? {
        if (perApp == null) return null
        val packages = VpnTunPolicy.checkedPackages(perApp, packageName)
        val failed = ArrayList<String>()
        when (perApp.mode) {
            PerAppVpnMode.ALLOWLIST -> {
                // 仅允许列表中的应用进入 VPN。sing-box（自保护 protect）下自身也加入 allowed 以做出口检测；
                // Mihomo/Xray（无 protect 回调）下自身不加入 allowed 即被排除，且不得再 mix disallowed。
                val includeSelf = selfPolicy == SelfVpnPolicy.INCLUDED
                (if (includeSelf) packages + packageName else packages).distinct().forEach { pkg ->
                    try {
                        builder.addAllowedApplication(pkg)
                    } catch (t: Throwable) {
                        failed += pkg
                        Log.w(TAG, LogRedactor.redact("addAllowedApplication($pkg) failed: ${t.javaClass.simpleName}"))
                    }
                }
                // ALLOWLIST 任一失败必须明确报错中止并通知（不能吞掉后建立不完整的白名单 VPN）。
                if (failed.isNotEmpty()) {
                    val message = "分应用白名单建立失败：以下应用无法加入 VPN（可能已卸载或包名无效）：" +
                        failed.joinToString("、") + "；已中止建立 TUN"
                    serviceLog(ServiceState.LEVEL_ERROR, message)
                    ServiceState.error.value = LogRedactor.redact(message)
                    throw IllegalStateException(message)
                }
            }
            PerAppVpnMode.DENYLIST -> {
                // 列表中的应用绕过 VPN；自身归属由 openTun 中的 selfPolicy 统一处理（显式 disallow 失败即中止）。
                packages.forEach { pkg ->
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (t: Throwable) {
                        failed += pkg
                        Log.w(TAG, LogRedactor.redact("addDisallowedApplication($pkg) failed: ${t.javaClass.simpleName}"))
                    }
                }
                // DENYLIST 失败（常见：应用已卸载）：不中止隧道，但必须明确通知/标记，不能静默。
                VpnTunPolicy.denylistWarning(failed)?.let { message ->
                    serviceLog(ServiceState.LEVEL_WARN, message)
                    return LogRedactor.redact(message)
                }
            }
        }
        return null
    }

    /** 当前跟踪到的底层网络：VALIDATED 优先，其次以太网/Wi-Fi/蜂窝。 */
    private fun underlyingNetworks(): List<Network> {
        val all = trackedNetworks.values.toList()
        if (all.isEmpty()) {
            return runCatching { connectivity.allNetworks.toList() }.getOrDefault(emptyList())
                .filter { isUnderlyingNetwork(it) }
        }
        fun isWifi(n: Network) = connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        fun isCell(n: Network) = connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        fun isEth(n: Network) = connectivity.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
        val validated = all.filter { it.hashCode() in validatedNetworkKeys }
        val list = if (validated.isNotEmpty()) validated else all
        return list.sortedWith(
            compareByDescending<Network> { isEth(it) }.thenByDescending { isWifi(it) }.thenByDescending { isCell(it) },
        )
    }

    /** 是否为可承载真实流量的底层（非 VPN）网络。 */
    private fun isUnderlyingNetwork(network: Network?): Boolean {
        if (network == null) return false
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return false
        return !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * VPN 运行期间系统默认网络会变成 VPN 自身（tun0）。如果直接把 activeNetwork 交给内核，
     * auto_detect_interface 会把出站绑定到自己的 TUN，流量回环导致「连上就没网」。
     * 因此始终优先选择非 VPN 的 Wi-Fi/蜂窝/以太网底层网络。
     */
    private fun notifyBestDefaultInterface() {
        val listener = interfaceListener ?: return
        val network = pickUnderlyingNetwork()
        if (network == null) {
            lastDefaultInterfaceKey = ""
            runCatching { listener.onNoDefaultInterface() }
            return
        }
        val link = runCatching { connectivity.getLinkProperties(network) }.getOrNull() ?: return
        val caps = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull() ?: return
        val name = link.interfaceName ?: return
        val index = runCatching { JavaNetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
        val key = "$name:$index"
        if (key == lastDefaultInterfaceKey) return
        lastDefaultInterfaceKey = key
        val expensive = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val constrained = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        runCatching {
            listener.onDefaultInterfaceChanged(
                HostNetwork(
                    name = name,
                    index = index,
                    expensive = expensive,
                    constrained = constrained,
                ),
            )
        }
    }

    private fun notifyNetworkChanged() {
        notifyBestDefaultInterface()
        for (listener in networkChangeListeners) {
            runCatching { listener() }
        }
        scheduleIpv6AutoFollowEvaluation()
    }

    /**
     * 网络能力变化入口（网络回调线程）：只重置去抖计时任务，不在这里做 build/reload。
     * 评估循环会在去抖窗口结束后产出唯一一次重载请求，放进串行队列执行。
     */
    private fun scheduleIpv6AutoFollowEvaluation() {
        if (stopping || currentEngine == null) return
        ipv6AutoFollowDebounceJob?.cancel()
        ipv6AutoFollowDebounceJob = ioScope.launch {
            while (isActive) {
                when (val decision = evaluateIpv6AutoFollow()) {
                    Ipv6AutoFollowPolicy.Decision.None -> return@launch
                    is Ipv6AutoFollowPolicy.Decision.Wait -> delay(decision.waitMs.coerceAtLeast(1L))
                    is Ipv6AutoFollowPolicy.Decision.Reload -> {
                        ipv6AutoFollowReloadRequests.trySend(decision)
                        return@launch
                    }
                }
            }
        }
    }

    /**
     * 评估当前会话是否需要跟随 IPv6 能力变化。只读 active meta 固化的生效模式与新探测的
     * 底层网络能力；策略本身负责 AUTO 门控、去抖与同目标不重复触发。
     */
    private suspend fun evaluateIpv6AutoFollow(): Ipv6AutoFollowPolicy.Decision {
        if (stopping || currentEngine == null || ServiceState.status.value != ConnectionStatus.STARTED) {
            return Ipv6AutoFollowPolicy.Decision.None
        }
        val app = application as YuyBoxApp
        val settings = app.settingsRepository.currentState().settings ?: return Ipv6AutoFollowPolicy.Decision.None
        val meta = currentMeta
        // 以用户当前设置为准：只有当前设置为 AUTO 才跟随；DISABLED/ENABLED/PROXY_ONLY 一律不跟随。
        // 这样从 ENABLED/DISABLED 切到 AUTO（即使旧会话 hash 相同被跳过、meta 尚未刷新）也能接管跟随。
        val configured = settings.ipv6Mode
        val available = ConnectionManager.hasGlobalIpv6(app)
        val decision = ipv6AutoFollowPolicy.evaluate(
            Ipv6AutoFollowPolicy.State(
                configuredMode = configured,
                effectiveMode = meta.effectiveIpv6Mode.parseIpv6Mode(),
                ipv6Available = available,
            ),
        )
        if (decision is Ipv6AutoFollowPolicy.Decision.Reload) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "ipv6 auto-follow: capability changed old=${decision.from.name.lowercase()} " +
                    "new=${decision.to.name.lowercase()} ipv6Available=$available; reload session",
            )
        }
        return decision
    }

    /**
     * 执行 IPv6 AUTO 自动跟随重载：ConnectionManager.build → persistActive → requestReload。
     * - 构建失败：不写盘、不触碰旧会话，ServiceState.error 明确写入失败原因并记录日志；
     * - 网络在构建期间再次变化：丢弃本次计划，重新评估，避免把过期能力写进 active；
     * - 成功：交给现有 reload 路径；TUN IPv6 参数变化会在 reloadSessionLocked 中自动重建 TUN，
     *   重建失败由现有回滚逻辑恢复旧会话并把错误写入 ServiceState.error。
     */
    private suspend fun performIpv6AutoFollowReload(decision: Ipv6AutoFollowPolicy.Decision.Reload) {
        if (stopping || currentEngine == null || ServiceState.status.value != ConnectionStatus.STARTED) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "ipv6 auto-follow skipped: session not active old=${decision.from.name.lowercase()} " +
                    "new=${decision.to.name.lowercase()}",
            )
            // 由 STARTING/STOPPED 等瞬时状态跳过时清掉派发标记；回到 STARTED 后由状态收集器重新评估。
            ipv6AutoFollowPolicy.reset()
            return
        }
        val app = application as YuyBoxApp
        val settings = app.settingsRepository.currentState().settings ?: run {
            ipv6AutoFollowPolicy.reset()
            return
        }
        if (settings.ipv6Mode != Ipv6Mode.AUTO) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "ipv6 auto-follow skipped: ipv6Mode changed to ${settings.ipv6Mode.name.lowercase()}",
            )
            ipv6AutoFollowPolicy.reset()
            return
        }
        if (currentMeta.effectiveIpv6Mode.parseIpv6Mode() == decision.to) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "ipv6 auto-follow skipped: session already effective=${decision.to.name.lowercase()}",
            )
            ipv6AutoFollowPolicy.onReloadSucceeded()
            return
        }
        val availableNow = ConnectionManager.hasGlobalIpv6(app)
        val targetNow = Ipv6Mode.AUTO.effectiveIpv6(availableNow)
        if (targetNow != decision.to) {
            serviceLog(
                ServiceState.LEVEL_INFO,
                "ipv6 auto-follow superseded: planned=${decision.to.name.lowercase()} " +
                    "current=${targetNow.name.lowercase()} ipv6Available=$availableNow",
            )
            ipv6AutoFollowPolicy.reset()
            scheduleIpv6AutoFollowEvaluation()
            return
        }
        // 1.0.16 第五轮追加审计：捕获本次跟随对应的会话代次；build 期间若已停止/换代，不得写盘或复活会话。
        val requestGeneration = sessionGeneration.current()
        when (val outcome = ConnectionManager.build(app)) {
            is ConnectionManager.BuildOutcome.Failure -> {
                ipv6AutoFollowPolicy.onReloadFailed()
                val reason = outcome.errors.joinToString("；") { it.message }.ifBlank { "配置校验失败" }
                val message = "IPv6 自动跟随重载失败（${decision.from.name.lowercase()} → " +
                    "${decision.to.name.lowercase()}）：$reason；旧会话继续运行"
                ServiceState.error.value = LogRedactor.redact(message)
                serviceLog(
                    ServiceState.LEVEL_ERROR,
                    "ipv6 auto-follow reload failed: old=${decision.from.name.lowercase()} " +
                        "new=${decision.to.name.lowercase()} ipv6Available=$availableNow reason=$reason (old session kept)",
                )
                runCatching { notifyStatusNow() }
            }
            is ConnectionManager.BuildOutcome.Success -> {
                if (outcome.configuredIpv6Mode != Ipv6Mode.AUTO.name || outcome.effectiveIpv6Mode != decision.to.name) {
                    serviceLog(
                        ServiceState.LEVEL_INFO,
                        "ipv6 auto-follow skipped: rebuilt config not for target " +
                            "(configured=${outcome.configuredIpv6Mode} effective=${outcome.effectiveIpv6Mode} " +
                            "target=${decision.to.name.lowercase()})",
                    )
                    ipv6AutoFollowPolicy.reset()
                    scheduleIpv6AutoFollowEvaluation()
                    return
                }
                serviceLog(
                    ServiceState.LEVEL_INFO,
                    "ipv6 auto-follow reload: old=${decision.from.name.lowercase()} " +
                        "new=${decision.to.name.lowercase()} ipv6Available=$availableNow; persist + requestReload",
                )
                // 1.0.16 第五轮追加审计：写盘 + 入队提交放在 sessionMutex 内串行（与 stopFlow/reload 互斥），
                // 代次不一致则完全放弃（不写 active、不发重载）。
                val committed = sessionMutex.withLock {
                    if (stopping || stopInProgress || currentEngine == null ||
                        ServiceState.status.value != ConnectionStatus.STARTED ||
                        sessionGeneration.current() != requestGeneration
                    ) {
                        false
                    } else {
                        ConnectionManager.persistActive(app, outcome)
                        true
                    }
                }
                if (!committed) {
                    serviceLog(
                        ServiceState.LEVEL_WARN,
                        "ipv6 auto-follow aborted: session changed during build " +
                            "(generation=$requestGeneration current=${sessionGeneration.current()})",
                    )
                    ipv6AutoFollowPolicy.reset()
                    return
                }
                // 1.0.16 第五轮追加审计：与 start/reload/stop 同 FIFO 队列，并沿用构建前捕获的代次，
                // 排队期间被停止/换代则按旧代次丢弃（不复活会话）。
                submitControlCommand(
                    SessionControlCommand.Reload(
                        source = SOURCE_IPV6_AUTO_FOLLOW,
                        requestGeneration = requestGeneration,
                        startId = lastStartCommandId,
                    ),
                )
            }
        }
    }

    private fun String?.parseIpv6Mode(): Ipv6Mode? =
        this?.let { runCatching { Ipv6Mode.valueOf(it) }.getOrNull() }

    private fun pickUnderlyingNetwork(): Network? {
        val tracked = underlyingNetworks().filter { isUnderlyingNetwork(it) }
        if (tracked.isNotEmpty()) return tracked.first()
        // 回退：扫描全部网络（仅当网络回调尚未收到任何网络时）。
        val all = runCatching { connectivity.allNetworks }.getOrDefault(emptyArray()).filter { isUnderlyingNetwork(it) }
        fun capsOf(network: Network) = runCatching { connectivity.getNetworkCapabilities(network) }.getOrNull()
        val validated = all.filter { capsOf(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true }
        val candidates = if (validated.isNotEmpty()) validated else all
        return candidates.firstOrNull { capsOf(it)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true }
            ?: candidates.firstOrNull { capsOf(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
            ?: candidates.firstOrNull { capsOf(it)?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true }
            ?: candidates.firstOrNull()
    }

    // ===================== helpers =====================

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun Cidr.toIpPrefix(): IpPrefix = IpPrefix(InetAddress.getByName(address), prefix)

    companion object {
        private const val TAG = "YuyVpnService"
        const val ACTION_START = "com.yuybox.app.action.START"
        const val ACTION_CYCLE_MODE = "com.yuybox.app.action.CYCLE_MODE"
        const val ACTION_RELOAD = "com.yuybox.app.action.RELOAD"
        const val ACTION_STOP = "com.yuybox.app.action.STOP"
        const val EXTRA_ROOT_HANDOFF = "com.yuybox.app.extra.ROOT_HANDOFF"
        const val ACTIVE_DIR = "active"
        const val ACTIVE_CONFIG = "config.json"
        private const val FAILURE_NOTIFICATION_ID = YuyNotifications.NOTIFICATION_ID + 1
        private const val RELOAD_DEBOUNCE_MS = 300L
        private const val SOURCE_IPV6_AUTO_FOLLOW = "IPV6_AUTO_FOLLOW"
        /** 1.0.16 健康检查故障转移的 reload 来源（终态确认路径）。 */
        private const val SOURCE_HEALTH_FAILOVER = "HEALTH_FAILOVER"
        private const val HEALTH_PROBE_GRACE_MS = 2_000L
        private const val HEALTH_IDLE_POLL_MS = 5_000L
        private const val HEALTH_MAX_CANDIDATE_TESTS = 5
        private const val HEALTH_FAILURE_THRESHOLD = NodeHealthPolicy.DEFAULT_FAILURE_THRESHOLD
    }
}

/**
 * 恢复旧会话（旧引擎/旧配置）后的连通性判定：VPN 模式必须有本服务的 TUN 才能恢复已连接；
 * 无 TUN 一律按失败处理，由 onEngineFailure 接管守卫/阻断并发出失败通知。
 */
internal object RestoredSessionTunPolicy {
    fun restoreEstablished(serviceMode: ServiceMode, hasTun: Boolean): Boolean =
        serviceMode != ServiceMode.VPN || hasTun
}
