package com.yuybox.app.ui.state

import com.yuybox.app.engine.TunFingerprint
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.SessionNetwork
import com.yuybox.app.system.GeoDataProxyRoute
import com.yuybox.app.util.ConfigFingerprint
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.resolvedIpv6
import com.yuybox.core.model.KernelEngine

/** Reuse only the committed network and listener. Offline and manual checks sample the current network. */
internal fun ConfigRequest.forDiagnostics(
    session: ServiceState.RoutingSession?, readNetwork: () -> SessionNetwork,
): ConfigRequest {
    val network = session?.network ?: readNetwork()
    return network.bind(this, (session?.proxy as? GeoDataProxyRoute.Ready)?.routeProbe)
}

internal enum class FingerprintBlock { NO_NETWORK_SNAPSHOT, DATA_CHANGED, DATA_INVALID, APP_BINDING, UNREADABLE_RULE, GENERATION_FAILED }

/** Only the reason code is logged on failure. Generator errors may contain user-provided values. */
internal class RouteConfigIdentity private constructor(
    private val fingerprint: ConfigFingerprint?,
    val blocked: FingerprintBlock?,
) {
    val hash get() = fingerprint?.hash

    fun log(request: ConfigRequest, engine: KernelEngine, applied: String, generation: Long): String {
        val result = blocked?.name ?: when {
            applied.isBlank() -> "NO_APPLIED"
            applied != hash -> "MISMATCH"
            else -> "MATCH"
        }
        return "[route-fingerprint] check engine=${engine.wire} generation=$generation result=$result " +
            "applied=${ConfigFingerprint.id(applied)} expected=${ConfigFingerprint.id(hash)} " +
            "${fingerprint?.fields.orEmpty()} ${ConfigFingerprint.inputs(request)}"
    }

    companion object {
        fun generate(
            request: ConfigRequest, engine: KernelEngine, dataFingerprint: String, blocked: FingerprintBlock? = null,
        ): RouteConfigIdentity {
            if (blocked != null) return RouteConfigIdentity(null, blocked)
            if (request.rules.any { it.unreadable }) return RouteConfigIdentity(null, FingerprintBlock.UNREADABLE_RULE)
            val config = EngineConfigs.generate(request, engine) as? EngineConfigResult.Success
                ?: return RouteConfigIdentity(null, FingerprintBlock.GENERATION_FAILED)
            val settings = request.settings.resolvedIpv6(request.platform.ipv6Available)
            val fingerprint = ConfigFingerprint(engine, config.format, config.content, TunFingerprint.of(engine, settings), dataFingerprint)
            return RouteConfigIdentity(fingerprint, null)
        }
    }
}
