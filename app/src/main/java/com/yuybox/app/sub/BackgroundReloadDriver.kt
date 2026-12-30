package com.yuybox.app.sub

import java.io.File
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException

/** A dispatch is only a request. Success requires the service's applied hash to match. */
internal class BackgroundReloadDriver(
    private val attempts: Int = 2,
    private val pollsPerAttempt: Int = 100,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) {
    enum class Result { APPLIED, CANCELLED, FAILED }

    suspend fun run(
        isCurrent: suspend () -> Boolean,
        isApplied: () -> Boolean,
        dispatch: () -> Unit,
    ): Result {
        repeat(attempts) { attempt ->
            if (!isCurrent()) return Result.CANCELLED
            if (isApplied()) return Result.APPLIED
            try {
                dispatch()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (attempt + 1 < attempts) pause(500L * (attempt + 1))
                return@repeat
            }
            repeat(pollsPerAttempt) {
                if (!isCurrent()) return Result.CANCELLED
                if (isApplied()) return Result.APPLIED
                pause(100L)
            }
        }
        // The final delay can span a stop/start or a newer settings request as well. Never
        // acknowledge an obsolete request merely because an old applied hash remains visible.
        return if (!isCurrent()) Result.CANCELLED else if (isApplied()) Result.APPLIED else Result.FAILED
    }
}

/** Shared by the real background poller and regressions for rapid stop/start between polls. */
internal object BackgroundReloadOwnershipPolicy {
    fun isCurrent(expectedGeneration: Long, currentGeneration: Long, userStopped: Boolean): Boolean =
        !userStopped && expectedGeneration == currentGeneration
}

/** Survives worker/process restarts so unchanged downloads still retry an unapplied configuration. */
internal class PendingBackgroundReload(private val root: File) {
    private val marker get() = File(root, "background-reload.pending")
    fun exists(): Boolean = synchronized(lock) { marker.exists() }
    fun mark() = synchronized(lock) {
        root.mkdirs()
        marker.outputStream().use { it.write(1); it.fd.sync() }
    }
    fun clear() = synchronized(lock) {
        if (marker.exists() && !marker.delete()) throw IOException("Cannot clear pending background reload")
    }
    private companion object { val lock = Any() }
}
