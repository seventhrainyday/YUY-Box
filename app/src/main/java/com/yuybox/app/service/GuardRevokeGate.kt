package com.yuybox.app.service

import java.util.concurrent.atomic.AtomicBoolean

/** The system revokes the TUN, which can span several START ownership tokens. Begin and clear
 * run on the service looper. A Binder callback marks its TUN immediately and queues cleanup there. */
internal class GuardRevokeGate {
    @Volatile private var tunnel: AtomicBoolean? = null

    val revoked: Boolean get() = tunnel?.get() == true

    fun begin() {
        tunnel = AtomicBoolean()
    }

    fun clear() {
        tunnel = null
    }

    fun revoke(post: (Runnable) -> Boolean, cleanup: () -> Unit): Boolean {
        val target = tunnel ?: return true
        target.set(true)
        return post(Runnable {
            if (tunnel === target) cleanup()
        })
    }
}
