package com.yuybox.app.root

/** Explicit stop wins over debounced configuration edits, including edits queued before the stop. */
internal class RootCommandGate {
    private var userStopped = true
    @Synchronized fun start(userInitiated: Boolean): Boolean {
        if (userInitiated) userStopped = false
        return !userStopped
    }
    @Synchronized fun stop() { userStopped = true }
    @Synchronized fun automaticStartAllowed(): Boolean = !userStopped
}
