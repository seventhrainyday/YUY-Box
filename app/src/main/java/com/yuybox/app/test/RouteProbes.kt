package com.yuybox.app.test

import com.yuybox.app.service.LogLine
import com.yuybox.app.service.ServiceState
import com.yuybox.app.sub.LocalProxyEndpoint
import com.yuybox.app.sub.SubscriptionHttpClients
import com.yuybox.core.config.RouteProbeSource
import com.yuybox.core.config.RoutingPlan
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionSpec
import okhttp3.EventListener
import okhttp3.Request

private class ProbeAuthRejected : IOException()
private class UnverifiedProbePeer : IOException()

/** Deliberately separate from node latency tests, which force a specific proxy or protect the socket. */
internal object RouteProbes {
    private val slots = Semaphore(3)
    private class Reply(val http: Int? = null, val ip: String? = null, val issue: RouteProbeIssue? = null)

    fun samples(rules: List<RouteRule>): List<RouteProbeSample> {
        val tags = RoutingPlan.geoTags(rules).map { it.lowercase() }.toSet()
        val standard = setOf(RouteProbeSample.YOUTUBE, RouteProbeSample.TELEGRAM, RouteProbeSample.GOOGLE, RouteProbeSample.CHINA)
        return RouteProbeSample.entries.filter { sample ->
            sample.category == null || sample in standard || sample.category.tags.any { it in tags }
        }
    }

    suspend fun run(
        engine: KernelEngine,
        samples: List<RouteProbeSample>,
        expectedConfigHash: String?,
        verifyPeer: (Socket) -> Boolean = ProbePeer::acceptedHere,
        expected: (String) -> RouteProbeExpected?,
    ): List<RouteProbeResult> = withContext(Dispatchers.IO) {
        val targets = samples.distinct()
        if (targets.isEmpty()) return@withContext emptyList()
        try {
            runBatch(engine, targets, expectedConfigHash, verifyPeer, expected)
        } catch (e: CancellationException) {
            summary(engine, "status=CANCELLED samples=" + targets.size)
            throw e
        } catch (e: Exception) {
            // Exception text can contain the destination or the proxy challenge.
            summary(engine, "status=ABORTED samples=" + targets.size)
            throw e
        }
    }

    private suspend fun runBatch(
        engine: KernelEngine,
        targets: List<RouteProbeSample>,
        expectedConfigHash: String?,
        verifyPeer: (Socket) -> Boolean,
        expected: (String) -> RouteProbeExpected?,
    ): List<RouteProbeResult> = coroutineScope {
        val session = ServiceState.activeRouting()
        val generation = ServiceState.appliedGeneration.value
        val groups = ServiceState.groups.value
        val issue = unavailable(engine, session, expectedConfigHash)
        if (issue != null) {
            return@coroutineScope targets.map { sample ->
                RouteProbeResult(sample, RouteProbeLevel.WARNING, issue)
            }.also { log(engine, it, skipped = true) }
        }
        checkNotNull(session)
        fun current() = ServiceState.activeRouting() === session && ServiceState.appliedGeneration.value == generation &&
            ServiceState.engine.value == engine && ServiceState.routeMode.value == RouteMode.RULE &&
            ServiceState.appliedConfigHash.value == expectedConfigHash && ServiceState.groups.value == groups
        // The simulator and its Geo readers may have per-batch caches. Call it serially, before I/O.
        val predictions = targets.associateWith { expected(it.host) }
        val address = RouteProbeSource.newAddress()
        val listener = checkNotNull(session.routeProbe)
        val endpoint = LocalProxyEndpoint(port = listener.port, username = listener.username, password = listener.password)
        val results = targets.map { sample ->
            async {
                slots.withPermit {
                    if (!current()) return@withPermit changed(sample)
                    val prediction = predictions[sample]
                    val liveTag = resolveTag(engine, session, prediction)
                    probe(engine, endpoint, address, sample, prediction, liveTag, verifyPeer, ::current)
                }
            }
        }.awaitAll()
        val checked = if (current()) results else targets.map(::changed)
        log(engine, checked)
        checked
    }

    private fun unavailable(engine: KernelEngine, session: ServiceState.RoutingSession?, expectedConfigHash: String?): String? = when {
        session == null -> "请先连接 YUY-Box，未发送拨测请求"
        session.engine != engine || ServiceState.engine.value != engine -> "当前内核与检查配置不同，请重连"
        ServiceState.routeMode.value != RouteMode.RULE -> "请切换到规则模式并重连后拨测"
        session.routeProbe == null -> "当前连接缺少独立拨测通道，未发送拨测请求，请断开后重新连接"
        expectedConfigHash.isNullOrBlank() -> "无法生成自检配置指纹，未发送拨测请求，请查看自检结果和日志"
        ServiceState.appliedConfigHash.value.isBlank() -> "连接尚未确认生效，未发送拨测请求，请稍后重试"
        ServiceState.appliedConfigHash.value != expectedConfigHash ->
            "当前配置与运行中的连接不一致，未发送拨测请求，请先重连"
        else -> null
    }

    private fun changed(sample: RouteProbeSample) =
        RouteProbeResult(sample, RouteProbeLevel.WARNING, "拨测期间连接发生变化，本次结果已作废")

    private fun resolveTag(engine: KernelEngine, session: ServiceState.RoutingSession, expected: RouteProbeExpected?): String? {
        val ref = expected?.outbound ?: return null
        return when {
            ref == OutboundRefs.DIRECT -> if (engine == KernelEngine.MIHOMO) "DIRECT" else "direct"
            ref == OutboundRefs.BLOCK -> if (engine == KernelEngine.MIHOMO) "REJECT" else "block"
            ref == OutboundRefs.PROXY -> session.finalTag
            OutboundRefs.isProfile(ref) -> ServiceState.profileTags.value[OutboundRefs.profileId(ref)]
            OutboundRefs.isGroup(ref) -> ServiceState.groupTags.value[OutboundRefs.groupId(ref)]
            else -> null
        }
    }

    private suspend fun probe(
        engine: KernelEngine,
        endpoint: LocalProxyEndpoint,
        address: String,
        sample: RouteProbeSample,
        prediction: RouteProbeExpected?,
        liveTag: String?,
        verifyPeer: (Socket) -> Boolean,
        current: () -> Boolean,
    ): RouteProbeResult = coroutineScope {
        val baseline = ServiceState.logs.value.lastOrNull()?.id ?: 0L
        val active = ServiceState.connections.value.keys.toSet()
        val socket = ProbeLoopbackSockets(address, verifyPeer, current)
        val call = socket.call(endpoint, sample)
        val response = async(Dispatchers.IO) {
            try {
                call.execute().use { reply ->
                    val ip = if (sample == RouteProbeSample.EXIT && reply.isSuccessful) {
                        RouteProbePolicy.exitIp(reply.peekBody(4096).string())
                    } else null
                    Reply(reply.code, ip)
                }
            } catch (_: ProbePeerTimeout) {
                Reply(issue = RouteProbeIssue.LISTENER_TIMEOUT)
            } catch (_: UnverifiedProbePeer) {
                Reply(issue = RouteProbeIssue.LISTENER)
            } catch (_: ProbeAuthRejected) {
                Reply(issue = RouteProbeIssue.AUTHENTICATION)
            } catch (_: InterruptedIOException) {
                // Includes socket timeouts and OkHttp's overall call deadline.
                Reply(issue = RouteProbeIssue.TIMEOUT)
            } catch (_: IOException) {
                // Never include URLs, node addresses or authentication errors in an exported result.
                Reply()
            } catch (_: SecurityException) {
                Reply()
            }
        }
        var actual = emptySet<String>()
        var observedSource: String? = null
        try {
            var remaining = 12 // Allow late native access log delivery after a short-lived connection.
            while (current()) {
                val source = socket.boundSource
                if (source != observedSource) {
                    // An authentication challenge can open another local proxy connection.
                    observedSource = source
                    actual = emptySet()
                }
                if (source != null && actual.isEmpty()) {
                    actual = RouteProbeEvidence.fromConnections(
                        engine, ServiceState.connections.value.values, active, source, sample.host,
                    ).ifEmpty {
                        val fresh = ServiceState.logs.value.takeLastWhile { it.id > baseline }.map { it.message }
                        RouteProbeEvidence.fromLogs(engine, fresh, source, sample.host)
                    }
                }
                if (response.isCompleted && (response.await().issue != null || actual.isNotEmpty() || source == null || --remaining == 0)) break
                delay(100)
            }
            if (!current()) return@coroutineScope changed(sample)
            val reply = response.await()
            reply.issue?.let { issue ->
                return@coroutineScope RouteProbeResult(sample, RouteProbeLevel.WARNING, issue.reason, issue = issue)
            }
            if (reply.http == null && !socket.connected) {
                return@coroutineScope RouteProbeResult(sample, RouteProbeLevel.WARNING,
                    "独立拨测通道无法建立，未验证目标，请断开后重新连接")
            }
            RouteProbePolicy.evaluate(sample, prediction, liveTag, actual, reply.http, reply.ip)
        } finally {
            if (!response.isCompleted) call.cancel()
        }
    }

    private fun log(engine: KernelEngine, results: List<RouteProbeResult>, skipped: Boolean = false) {
        // For a common preflight failure one explanation suffices. The summary
        // still lists every requested sample, including warnings and failures.
        val details = if (skipped) results.take(1) else results
        ServiceState.appendLogs(details.map {
            val level = if (it.level == RouteProbeLevel.PASS) ServiceState.LEVEL_INFO else ServiceState.LEVEL_WARN
            LogLine(System.currentTimeMillis(), level, ServiceState.levelName(level),
                "[route-probe] engine=" + engine.wire + " sample=" + it.sample.name + " result=" + it.level + " " + it.reason)
        })
        summary(engine, results.joinToString(" ") { it.sample.name + "=" + it.level.name })
    }

    private fun summary(engine: KernelEngine, outcome: String) {
        val level = ServiceState.LEVEL_INFO
        ServiceState.appendLogs(listOf(LogLine(System.currentTimeMillis(), level, ServiceState.levelName(level),
            "[route-probe] engine=" + engine.wire + " " + outcome)), force = true)
    }
}

/** Use only the authenticated loopback HTTP listener committed for this session. */
internal class ProbeLoopbackSockets(
    private val address: String,
    private val verifyPeer: (Socket) -> Boolean = ProbePeer::acceptedHere,
    private val current: () -> Boolean,
) : SocketFactory() {
    init { require(RouteProbeSource.valid(address)) }

    @Volatile private var clientSocket: Socket? = null
    val connected: Boolean get() = clientSocket?.isConnected == true
    @Volatile var boundSource: String? = null
        private set

    // Xray acknowledges CONNECT before inspecting TLS or dialing the node. Failures
    // before the tunnel opens belong to the local listener, never to the node.
    @Volatile var tunnelEstablished: Boolean = false
        private set

    fun call(endpoint: LocalProxyEndpoint, sample: RouteProbeSample): Call {
        val request = Request.Builder().url("https://" + sample.host + "/")
            .apply { if (sample != RouteProbeSample.EXIT) head() }
            .build()
        return call(endpoint, request, 7_000)
    }

    fun call(endpoint: LocalProxyEndpoint, request: Request, timeoutMs: Int): Call {
        require(request.url.isHttps && request.url.port == 443)
        require(endpoint.host == "127.0.0.1" && endpoint.port in 1..65535)
        require(!endpoint.username.isNullOrBlank() && !endpoint.password.isNullOrBlank())
        val proxy = SubscriptionHttpClients.viaProxy(endpoint)
        val client = proxy.newBuilder()
            .proxyAuthenticator { route, response ->
                // OkHttp synthesizes a 407 before sending CONNECT. Only a second challenge
                // on the credentialed CONNECT indicates rejection by the private listener.
                val request = response.request
                when {
                    request.method != "CONNECT" -> null
                    response.code == 407 && request.header("Proxy-Authorization") != null -> throw ProbeAuthRejected()
                    else -> proxy.proxyAuthenticator.authenticate(route, response)
                }
            }
            .socketFactory(this)
            .eventListener(object : EventListener() {
                override fun secureConnectStart(call: Call) { tunnelEstablished = true }
            })
            // CONNECT is a tunnel, not evidence of TLS. Disallow cleartext target requests.
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(minOf(4_000, timeoutMs).toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .build()
        return client.newCall(request.newBuilder()
            .header("User-Agent", "YUY-Box/1.0")
            .header("Connection", "close")
            .build())
    }

    override fun createSocket(): Socket {
        if (!current()) throw IOException("Session changed")
        val socket = object : Socket(Proxy.NO_PROXY) {
            override fun connect(endpoint: SocketAddress?, timeout: Int) {
                if (!current()) throw IOException("Session changed")
                super.connect(endpoint, timeout)
                val verified = try {
                    verifyPeer(this)
                } catch (e: ProbePeerTimeout) {
                    close()
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!verified || !current()) {
                    close()
                    throw UnverifiedProbePeer()
                }
            }
        }
        try {
            socket.bind(InetSocketAddress(InetAddress.getByName(address), 0))
            clientSocket = socket
            boundSource = address + ":" + socket.localPort
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    override fun createSocket(host: String, port: Int): Socket = throw IOException("Unbound probe")
    override fun createSocket(host: InetAddress, port: Int): Socket = throw IOException("Unbound probe")
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("Unbound probe")
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket = throw IOException("Unbound probe")
}
