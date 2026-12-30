package com.yuybox.app.ui.state

import com.yuybox.core.config.FakeIpRangeGuard
import com.yuybox.core.config.RoutingDiagnostics
import java.net.InetAddress
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

internal enum class RouteTestMode { OFFLINE, SYSTEM_DNS, SELF_CHECK }

/** DNS is a separate, explicit action. Never send a pasted target to a web server or force an
 * underlying network. JVM address lookups may block after cancellation, so share a small limit
 * between all batches and skip cancelled work before entering the system resolver. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private val dnsExecutor = Dispatchers.IO.limitedParallelism(4).asExecutor()

internal suspend fun routeDnsAnswers(
    mode: RouteTestMode,
    targets: List<String>,
    timeoutMs: Long = 12_000,
    resolve: (String) -> List<String> = { name -> InetAddress.getAllByName(name).mapNotNull { it.hostAddress } },
): Map<String, List<String>> {
    if (mode != RouteTestMode.SYSTEM_DNS) return emptyMap()
    require(targets.size <= 100)
    val domains = targets.mapNotNull(RoutingDiagnostics::normalizeHost).distinct().filter { name ->
        '.' in name && !FakeIpRangeGuard.isIpLiteral(name) && !RoutingDiagnostics.isLanDomain(name) &&
            !name.endsWith(".onion") && !name.endsWith(".localdomain")
    }
    return coroutineScope {
        domains.map { host ->
            async {
                val answers = withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine<List<String>> { continuation ->
                        dnsExecutor.execute {
                            if (!continuation.isActive) return@execute
                            val result = try {
                                resolve(host).distinct().takeIf { ips ->
                                    ips.size <= 32 && ips.all { ip ->
                                        FakeIpRangeGuard.isIpLiteral(ip) && !FakeIpRangeGuard.overlapsFakeIpRange(ip)
                                    }
                                }.orEmpty()
                            } catch (_: Exception) {
                                emptyList()
                            }
                            continuation.resume(result)
                        }
                    }
                }
                host to answers.orEmpty()
            }
        }.awaitAll().toMap()
    }
}
