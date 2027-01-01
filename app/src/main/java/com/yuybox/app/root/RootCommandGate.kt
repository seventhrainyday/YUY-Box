package com.yuybox.app.root

/** Explicit stop wins over debounced configuration edits, including edits queued before the stop. */
internal class RootCommandGate {
    private var userStopped: Boolean? = null
    private var version = 0L
    @Synchronized fun start(userInitiated: Boolean, automaticRestore: Boolean = false): Boolean {
        version++
        if (userInitiated) userStopped = false
        if (automaticRestore && userStopped == null) userStopped = false
        return userStopped == false
    }
    @Synchronized fun stop() { version++; userStopped = true }
    @Synchronized fun automaticStartAllowed(): Boolean = userStopped == false
    @Synchronized fun version(): Long = version
}
