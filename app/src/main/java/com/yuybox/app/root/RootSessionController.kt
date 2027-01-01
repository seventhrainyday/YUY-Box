package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** Serializes real effects; commands invalidate older work at acceptance, not lock acquisition. */
internal class RootSessionController(private val effects: Effects, private val publish: (RootStatus) -> Unit) {
    interface Effects {
        fun residual(): Boolean
        /** Probe-only off-hook chains need cleanup but do not own or block network traffic. */
        fun ownsNetwork(): Boolean = residual()
        suspend fun probe()
        suspend fun prepareProbe() {}
        suspend fun authorizeCleanup() = probe()
        suspend fun prepare(): String
        /** Release only new local staging data, never a claimed session's resources. */
        suspend fun discardPrepared() {}
        fun engineName(): String = ""
        suspend fun claim()
        suspend fun install()
        /** The persistent root gate must exist before stopping an existing VPN/guard. */
        suspend fun handoff() {}
        suspend fun launch()
        suspend fun confirm()
        suspend fun release()
        suspend fun block()
        suspend fun stop()
    }
    private val mutex = Mutex()
    private val sequence = AtomicLong()
    private var mode = ""
    private var engine = ""
    fun accept(): Long = sequence.incrementAndGet()
    private fun current(token: Long) {
        if (sequence.get() != token) throw RootFailure(RootError.ROOT_CANCELLED)
    }
    suspend fun start(token: Long) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        var claimed = effects.ownsNetwork()
        try {
            publish(RootStatus(RootPhase.PROBING, generation = token))
            // Validate a new request before disturbing an already running configuration.
            mode = effects.prepare(); current(token)
            engine = effects.engineName()
            effects.probe(); current(token)
            effects.claim(); claimed = true; current(token)
            publish(RootStatus(RootPhase.BLOCKING, mode = mode, generation = token, engine = effects.engineName()))
            effects.install(); current(token)
            effects.handoff(); current(token)
            publish(RootStatus(RootPhase.STARTING, mode = mode, generation = token, engine = effects.engineName()))
            effects.launch(); current(token)
            effects.confirm(); current(token)
            effects.release(); current(token)
            publish(RootStatus(RootPhase.RUNNING, mode = mode, generation = token, engine = effects.engineName(), startedAt = System.currentTimeMillis()))
        } catch (failure: Exception) {
            claimed = claimed || effects.ownsNetwork()
            if (claimed) retainBlock()
            withContext(NonCancellable) { runCatching { effects.discardPrepared() } }
            if (sequence.get() == token) publish(RootStatus(
                if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED,
                (failure as? RootFailure)?.code ?: RootError.ROOT_RULE_INSTALL_FAILED, mode, token, engine = effects.engineName(),
            ))
        }
    }
    suspend fun stop(token: Long) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        if (!effects.residual()) {
            publish(RootStatus(RootPhase.STOPPED, generation = token))
            return@withLock
        }
        try {
            publish(RootStatus(RootPhase.STOPPING, mode = mode, generation = token, engine = engine))
            effects.authorizeCleanup(); current(token)
            effects.stop(); current(token)
            publish(RootStatus(RootPhase.STOPPED, generation = token))
        } catch (_: Exception) {
            val claimed = effects.ownsNetwork()
            if (claimed) retainBlock()
            if (sequence.get() == token) publish(RootStatus(
                if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED,
                if (claimed) RootError.ROOT_CLEANUP_FAILED else RootError.ROOT_PROBE_CLEANUP_FAILED,
                mode = mode, generation = token, engine = engine,
            ))
        }
    }
    suspend fun fault(token: Long, error: RootError) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        val claimed = effects.ownsNetwork()
        if (claimed) retainBlock()
        publish(RootStatus(if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED, error, mode = mode, generation = token, engine = engine))
    }
    suspend fun probeOnly(token: Long) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        try {
            effects.prepareProbe(); current(token)
            effects.probe()
            current(token)
            val claimed = effects.ownsNetwork()
            if (claimed) effects.block()
            val probeResidual = !claimed && effects.residual()
            publish(RootStatus(
                if (claimed) RootPhase.FAILED_BLOCKED else if (probeResidual) RootPhase.FAILED_UNOWNED else RootPhase.STOPPED,
                if (probeResidual) RootError.ROOT_PROBE_CLEANUP_FAILED else null,
                generation = token, probePassed = !probeResidual,
            ))
        } catch (failure: Exception) {
            val claimed = effects.ownsNetwork()
            if (claimed) retainBlock()
            if (sequence.get() == token) publish(RootStatus(
                if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED,
                (failure as? RootFailure)?.code ?: RootError.ROOT_PROBE_PROTOCOL_FAILED, generation = token,
            ))
        }
    }
    // Cancellation must not prevent a claimed transaction from restoring its persistent gate.
    private suspend fun retainBlock() = withContext(NonCancellable) { runCatching { effects.block() }; Unit }
}
