package com.yuybox.app.root

/** Explicit stop wins over debounced configuration edits, including edits queued before the stop. */
internal class RootCommandGate {
    private var userStopped = true
    private var version = 0L
    @Synchronized fun start(userInitiated: Boolean): Boolean {
        version++
        if (userInitiated) userStopped = false
        return !userStopped
    }
    @Synchronized fun stop() { version++; userStopped = true }
    @Synchronized fun automaticStartAllowed(): Boolean = !userStopped
    @Synchronized fun version(): Long = version
}
