package com.yuybox.app.service

import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import java.net.InetAddress
import java.net.ServerSocket
import java.security.SecureRandom

/** Keep the active listener stable across idempotent config builds. A cold connection creates a
 * new authenticated HTTP listener. Each kernel must also check the actual bind at startup. */
internal fun sessionProbe(
    settings: AppSettings,
    current: RouteProbeListener?,
    engine: KernelEngine = settings.defaultEngine,
    freePort: () -> Int = { ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort } },
): RouteProbeListener? {
    if (!RouteProbeListener.needed(settings.routeMode, engine)) return null
    if (current != null && current.port != settings.localSocksPort) return current
    val port = generateSequence(freePort).take(4).first { it != settings.localSocksPort }
    val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }
    return RouteProbeListener(port, secret.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') })
}

/** Use the committed credentials only when they belong to a private listener on this session. */
internal fun ActiveMeta.privateProbe(settings: AppSettings): RouteProbeListener? = routeProbe?.takeIf {
    network != null && RouteProbeListener.needed(settings.routeMode, engine) && it.port != settings.localSocksPort
}
