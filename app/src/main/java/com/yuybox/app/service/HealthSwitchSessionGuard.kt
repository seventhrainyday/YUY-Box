package com.yuybox.app.service

/** A plan built outside sessionMutex may only replace the session that requested it. */
internal class HealthSwitchSessionGuard(private val read: () -> Snapshot?) {
    class Snapshot(
        val engine: Any,
        val generation: Long,
        val routing: Any,
        val commandSequence: Long,
    ) {
        fun matches(other: Snapshot?): Boolean = other != null && engine === other.engine &&
            generation == other.generation && routing === other.routing && commandSequence == other.commandSequence
    }

    private var expected = read()

    fun isCurrent(): Boolean = expected?.matches(read()) == true

    /** Caller holds sessionMutex. Recheck after suspending preflight reads, before any write.
     * Only this round's successful switch may advance the expected session for another candidate. */
    suspend fun <T> commit(
        changed: () -> T,
        applied: (T) -> Boolean,
        action: suspend (stillCurrent: () -> Boolean) -> T,
    ): T {
        if (!isCurrent()) return changed()
        val commandSequence = expected?.commandSequence
        val result = action(::isCurrent)
        if (applied(result)) {
            expected = read()?.takeIf { it.commandSequence == commandSequence }
        }
        return result
    }
}
