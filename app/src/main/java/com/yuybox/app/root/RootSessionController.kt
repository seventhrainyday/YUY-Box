package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Serializes real effects; commands invalidate older work at acceptance, not lock acquisition. */
internal class RootSessionController(private val effects: Effects, private val publish: (RootStatus) -> Unit) {
    interface Effects {
        fun residual(): Boolean
        suspend fun probe()
        suspend fun authorizeCleanup() = probe()
        suspend fun prepare(): String
        suspend fun claim()
        suspend fun install()
        suspend fun launch()
        suspend fun confirm()
        suspend fun release()
        suspend fun block()
        suspend fun stop()
    }
    private val mutex = Mutex()
    private val sequence = AtomicLong()
    fun accept(): Long = sequence.incrementAndGet()
    private fun current(token: Long) {
        if (sequence.get() != token) throw RootFailure(RootError.ROOT_CANCELLED)
    }
    suspend fun start(token: Long) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        var claimed = effects.residual()
        var mode = ""
        try {
            publish(RootStatus(RootPhase.PROBING, generation = token))
            effects.probe(); current(token)
            // Validate a new request before disturbing an already running configuration.
            mode = effects.prepare(); current(token)
            effects.claim(); claimed = true
            publish(RootStatus(RootPhase.BLOCKING, mode = mode, generation = token))
            effects.install(); current(token)
            publish(RootStatus(RootPhase.STARTING, mode = mode, generation = token))
            effects.launch(); current(token)
            effects.confirm(); current(token)
            effects.release(); current(token)
            publish(RootStatus(RootPhase.RUNNING, mode = mode, generation = token))
        } catch (failure: Exception) {
            claimed = claimed || effects.residual()
            if (claimed) runCatching { effects.block() }
            if (sequence.get() == token) publish(RootStatus(
                if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED,
                (failure as? RootFailure)?.code ?: RootError.ROOT_RULE_INSTALL_FAILED, mode, token,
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
            publish(RootStatus(RootPhase.STOPPING, generation = token))
            effects.authorizeCleanup(); current(token)
            effects.stop(); current(token)
            publish(RootStatus(RootPhase.STOPPED, generation = token))
        } catch (_: Exception) {
            runCatching { effects.block() }
            if (sequence.get() == token) publish(RootStatus(RootPhase.FAILED_BLOCKED, RootError.ROOT_CLEANUP_FAILED, generation = token))
        }
    }
    suspend fun fault(token: Long, error: RootError) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        val claimed = effects.residual()
        if (claimed) runCatching { effects.block() }
        publish(RootStatus(if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED, error, generation = token))
    }
    suspend fun probeOnly(token: Long) = mutex.withLock {
        if (sequence.get() != token) return@withLock
        try {
            effects.probe()
            current(token)
            if (effects.residual()) effects.block()
            publish(RootStatus(if (effects.residual()) RootPhase.FAILED_BLOCKED else RootPhase.STOPPED, generation = token, probePassed = true))
        } catch (failure: Exception) {
            val claimed = effects.residual()
            if (claimed) runCatching { effects.block() }
            if (sequence.get() == token) publish(RootStatus(
                if (claimed) RootPhase.FAILED_BLOCKED else RootPhase.FAILED_UNOWNED,
                (failure as? RootFailure)?.code ?: RootError.ROOT_KERNEL_UNSUPPORTED, generation = token,
            ))
        }
    }
}
