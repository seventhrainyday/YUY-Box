package com.yuybox.app.engine.mihomo

import com.yuybox.app.engine.EngineConnection
import com.yuybox.app.engine.EngineDelay
import com.yuybox.app.engine.EngineGroup
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.HealthProbeResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Clash API 返回非 2xx 时抛出；[body] 截断后仅用于日志/诊断，不含 secret。 */
internal class ClashApiException(val status: Int, val body: String) :
    IllegalStateException("Clash API HTTP $status ${body.take(200)}")

internal data class ClashApiProxies(
    val groups: Map<String, EngineGroup>,
    val delays: Map<String, EngineDelay>,
)

internal data class ClashApiConnections(
    val uploadTotal: Long,
    val downloadTotal: Long,
    val memory: Long,
    val connections: List<EngineConnection>,
)

internal data class ClashTrafficSample(val up: Long, val down: Long)

internal data class ClashLogLine(val type: String, val payload: String)

/**
 * Mihomo Clash API 客户端（纯 JVM：java.net.HttpURLConnection + kotlinx.serialization，不依赖 Android）。
 *
 * 安全约定：
 * - [baseUrl] 只允许 `http://127.0.0.1:<port>`（内核只监听回环 + 随机 secret，由 Kotlin 每次会话生成）；
 * - 鉴权走 `Authorization: Bearer <secret>`，secret 只保存在内存，不写入日志。
 *
 * 线程约定：[stream] 是阻塞调用（由调用方放在 IO 协程里）；[close] 可从任意线程调用，
 * 会 disconnect 所有进行中的连接，让阻塞读尽快退出。遥测断线只由引擎重连，绝不触发内核重启。
 */
internal class ClashApiClient(
    private val baseUrl: String,
    private val secret: String,
    private val connectTimeoutMs: Int = 3000,
    private val readTimeoutMs: Int = 10000,
) : AutoCloseable {
    private val openConnections: MutableSet<HttpURLConnection> =
        ConcurrentHashMap.newKeySet<HttpURLConnection>()

    @Volatile
    private var closed = false

    init {
        require(baseUrl.startsWith("http://127.0.0.1:") || baseUrl.startsWith("http://[::1]:")) {
            "Clash API 只允许回环地址"
        }
        require(secret.isNotBlank()) { "Clash API secret 不能为空" }
    }

    private fun open(method: String, path: String, body: String? = null, readTimeoutOverride: Int? = null): HttpURLConnection {
        check(!closed) { "ClashApiClient 已关闭" }
        val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = connectTimeoutMs
        conn.readTimeout = readTimeoutOverride ?: readTimeoutMs
        conn.instanceFollowRedirects = false
        conn.useCaches = false
        conn.setRequestProperty("Authorization", "Bearer $secret")
        conn.setRequestProperty("Accept", "application/json")
        if (body != null) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
        }
        openConnections.add(conn)
        // close() can race between the initial check and registration. Never leave a late
        // subscription outside close()'s connection snapshot.
        if (closed) {
            openConnections.remove(conn)
            runCatching { conn.disconnect() }
            error("ClashApiClient 已关闭")
        }
        return conn
    }

    private fun request(method: String, path: String, body: String? = null, readTimeoutOverride: Int? = null): String {
        val conn = open(method, path, body, readTimeoutOverride)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) runCatching { conn.inputStream }.getOrNull() else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw ClashApiException(code, text)
            return text
        } finally {
            openConnections.remove(conn)
            runCatching { conn.disconnect() }
        }
    }

    /** 阻塞读取换行分隔的 JSON 流（/logs、/traffic），直到 EOF 或 [close]。 */
    fun stream(path: String, onLine: (String) -> Unit) {
        Stream(path).use { it.read(onLine) }
    }

    /** A separately cancellable subscription; closing it never closes logs or the shared API client. */
    inner class Stream internal constructor(
        private val path: String,
        private val timeoutMs: Int = 0,
    ) : AutoCloseable {
        private val cancelled = AtomicBoolean(false)
        private val started = AtomicBoolean(false)
        private val connectionLock = Any()
        private var connection: HttpURLConnection? = null

        fun read(onLine: (String) -> Unit) {
            check(started.compareAndSet(false, true)) { "Clash API stream already consumed" }
            if (cancelled.get()) return
            val conn = open("GET", path, readTimeoutOverride = timeoutMs)
            try {
                synchronized(connectionLock) {
                    if (!cancelled.get()) connection = conn
                }
                if (cancelled.get()) return
                val code = conn.responseCode
                if (code !in 200..299) {
                    val text = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    throw ClashApiException(code, text)
                }
                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                    while (!cancelled.get() && !closed) {
                        val line = reader.readLine() ?: break
                        if (!cancelled.get() && !closed && line.isNotBlank()) onLine(line)
                    }
                }
            } finally {
                synchronized(connectionLock) { connection = null }
                openConnections.remove(conn)
                runCatching { conn.disconnect() }
            }
        }

        override fun close() {
            cancelled.set(true)
            val conn = synchronized(connectionLock) { connection }
            if (conn != null) runCatching { conn.disconnect() }
        }
    }

    /**
     * v1.19.36 hub/route/server.go: traffic() fixes its ticker at one second; no interval query exists.
     * The finite read timeout bounds close() even when disconnect waits for a blocked reader.
     */
    fun trafficStream(): Stream = Stream("/traffic", timeoutMs = TRAFFIC_READ_TIMEOUT_MS)

    fun version(): String? = ClashApiParser.parseVersion(request("GET", "/version"))

    fun proxies(): ClashApiProxies = ClashApiParser.parseProxies(request("GET", "/proxies"))

    fun connections(): ClashApiConnections = ClashApiParser.parseConnections(request("GET", "/connections"))

    /** PUT /proxies/{group}  {"name": outbound} */
    fun selectProxy(groupTag: String, outboundTag: String) {
        val body = buildJsonObject { put("name", outboundTag) }.toString()
        request("PUT", "/proxies/${encodePathSegment(groupTag)}", body)
    }

    /** GET /proxies/{tag}/delay?url=..&timeout=..；超时/失败返回 0。 */
    fun delay(proxyTag: String, url: String, timeoutMs: Int): Int {
        val timeout = timeoutMs.coerceIn(100, 30000)
        val text = request("GET", "/proxies/${encodePathSegment(proxyTag)}/delay?url=${encodeQuery(url)}&timeout=$timeout")
        return ClashApiParser.parseDelay(text)
    }

    fun healthDelay(proxyTag: String, url: String, timeoutMs: Int): HealthProbeResponse {
        val timeout = timeoutMs.coerceIn(1000, 30000)
        val path = "/proxies/${encodePathSegment(proxyTag)}/delay?url=${encodeQuery(url)}&timeout=$timeout&yuy-health=1"
        // The local API must have time to return the outbound's actual timeout.
        return ClashApiParser.parseHealthDelay(request("GET", path, readTimeoutOverride = timeout + 2000))
    }

    /** GET /group/{tag}/delay?url=..&timeout=.. 返回 成员名→延迟(毫秒)。 */
    fun groupDelay(groupTag: String, url: String, timeoutMs: Int): Map<String, Int> {
        val timeout = timeoutMs.coerceIn(100, 30000)
        val text = request("GET", "/group/${encodePathSegment(groupTag)}/delay?url=${encodeQuery(url)}&timeout=$timeout")
        return ClashApiParser.parseGroupDelays(text)
    }

    fun closeConnection(id: String) {
        request("DELETE", "/connections/${encodePathSegment(id)}")
    }

    fun closeConnections() {
        request("DELETE", "/connections")
    }

    fun logs(level: String, onLine: (String) -> Unit) {
        stream("/logs?level=${encodeQuery(level)}", onLine)
    }

    fun traffic(onLine: (String) -> Unit) {
        trafficStream().use { it.read(onLine) }
    }

    override fun close() {
        closed = true
        val snapshot = openConnections.toList()
        openConnections.clear()
        for (conn in snapshot) runCatching { conn.disconnect() }
    }

    companion object {
        internal const val TRAFFIC_READ_TIMEOUT_MS = 2_500
        internal fun encodePathSegment(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")

        internal fun encodeQuery(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
    }
}

/**
 * Clash API JSON 解析（纯函数，便于 JVM 单测）。字段缺失/非法时返回空值，不抛异常。
 *
 * 上游依据（Mihomo v1.19.36）：
 * - `/proxies`：hub/route/proxies.go + adapter/adapter.go（history/now/all/type）；
 * - `/connections`：tunnel/statistic/manager.go（uploadTotal/downloadTotal/memory/connections）
 *   与 constant/metadata.go（network/sourceIP/sourcePort/destinationIP/destinationPort/host/...）；
 * - `/traffic`：hub/route/server.go（每秒一行 `{"up":..,"down":..}`）；
 * - `/logs`：hub/route/server.go（每行 `{"type":"info","payload":"..."}`）。
 */
internal object ClashApiParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun parseObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.longValue(key: String): Long =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull() ?: 0L

    private fun JsonObject.intValue(key: String): Int =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull() ?: 0

    fun parseVersion(text: String): String? {
        val root = parseObject(text) ?: return null
        return root.str("version").takeIf { it.isNotBlank() }
    }

    fun parseProxies(text: String): ClashApiProxies {
        val root = parseObject(text) ?: return ClashApiProxies(emptyMap(), emptyMap())
        val proxies = root["proxies"] as? JsonObject ?: return ClashApiProxies(emptyMap(), emptyMap())
        val groups = LinkedHashMap<String, EngineGroup>()
        val delays = LinkedHashMap<String, EngineDelay>()
        for ((name, element) in proxies) {
            val obj = element as? JsonObject ?: continue
            val type = obj.str("type")
            if (obj["all"] is JsonArray) {
                groups[name] = EngineGroup(
                    tag = name,
                    type = type,
                    selectedTag = obj.str("now"),
                    selectable = type.equals("Selector", ignoreCase = true),
                )
            }
            val last = (obj["history"] as? JsonArray)?.lastOrNull() as? JsonObject ?: continue
            val timeSeconds = parseRfc3339Seconds(last.str("time"))
            if (timeSeconds > 0) {
                delays[name] = EngineDelay(
                    tag = name,
                    type = type,
                    delayMs = last.intValue("delay"),
                    timeSeconds = timeSeconds,
                )
            }
        }
        return ClashApiProxies(groups, delays)
    }

    fun parseConnections(text: String): ClashApiConnections {
        val root = parseObject(text) ?: return ClashApiConnections(0, 0, 0, emptyList())
        val out = ArrayList<EngineConnection>()
        val array = root["connections"] as? JsonArray
        if (array != null) {
            for (element in array) {
                val obj = element as? JsonObject ?: continue
                val metadata = obj["metadata"] as? JsonObject ?: JsonObject(emptyMap())
                val network = metadata.str("network")
                val sourceIp = metadata.str("sourceIP")
                val sourcePort = metadata.str("sourcePort")
                val destIp = metadata.str("destinationIP")
                val destPort = metadata.str("destinationPort")
                val host = metadata.str("host").ifBlank { metadata.str("sniffHost") }
                val chains = (obj["chains"] as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    .orEmpty()
                val outbound = chains.firstOrNull().orEmpty()
                val rule = obj.str("rule")
                val rulePayload = obj.str("rulePayload")
                val ruleText = if (rulePayload.isBlank()) rule else "$rule($rulePayload)"
                val destinationHost = host.ifBlank { destIp }
                val destination = joinHostPort(destinationHost, destPort)
                val process = metadata.str("process").ifBlank { metadata.str("processPath") }
                val uid = metadata["uid"]?.let { (it as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull() }?.toInt() ?: -1
                val upload = obj.longValue("upload")
                val download = obj.longValue("download")
                out += EngineConnection(
                    id = obj.str("id"),
                    network = network,
                    source = joinHostPort(sourceIp, sourcePort),
                    destination = destination,
                    displayDestination = destination,
                    domain = host,
                    protocol = "",
                    inbound = metadata.str("inboundName").ifBlank { metadata.str("type") },
                    outbound = outbound,
                    outboundType = "",
                    rule = ruleText,
                    chain = chains,
                    userId = uid,
                    packageName = process,
                    uplink = upload,
                    downlink = download,
                    uploadTotal = upload,
                    downloadTotal = download,
                    createdAt = parseRfc3339Millis(obj.str("start")),
                    closedAt = 0L,
                )
            }
        }
        return ClashApiConnections(
            uploadTotal = root.longValue("uploadTotal"),
            downloadTotal = root.longValue("downloadTotal"),
            memory = root.longValue("memory"),
            connections = out,
        )
    }

    fun parseTrafficLine(line: String): ClashTrafficSample? {
        val obj = parseObject(line.trim()) ?: return null
        if (obj["up"] == null && obj["down"] == null) return null
        return ClashTrafficSample(obj.longValue("up"), obj.longValue("down"))
    }

    fun parseLogLine(line: String): ClashLogLine? {
        val obj = parseObject(line.trim()) ?: return null
        val type = obj.str("type").ifBlank { obj.str("level") }.lowercase()
        if (type == "silent") return null
        val payload = obj.str("payload").ifBlank { obj.str("message") }
        if (payload.isBlank()) return null
        return ClashLogLine(type = type, payload = payload)
    }

    fun engineLogLevel(type: String): EngineLogLevel = when (type.trim().lowercase()) {
        "debug", "trace" -> EngineLogLevel.DEBUG
        "info" -> EngineLogLevel.INFO
        "warning", "warn" -> EngineLogLevel.WARN
        "error" -> EngineLogLevel.ERROR
        "fatal" -> EngineLogLevel.FATAL
        "panic" -> EngineLogLevel.PANIC
        else -> EngineLogLevel.INFO
    }

    fun parseDelay(text: String): Int {
        val root = parseObject(text) ?: return 0
        return root.intValue("delay")
    }

    fun parseHealthDelay(text: String): HealthProbeResponse {
        val root = requireNotNull(parseObject(text))
        val status = root.intValue("targetStatus")
        require(status in 100..599)
        return HealthProbeResponse(status, root.intValue("delay"))
    }

    fun parseGroupDelays(text: String): Map<String, Int> {
        val root = parseObject(text) ?: return emptyMap()
        val out = LinkedHashMap<String, Int>()
        for ((key, value) in root) {
            val delay = (value as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull() ?: continue
            out[key] = delay
        }
        return out
    }

    fun parseRfc3339Millis(value: String): Long {
        if (value.isBlank()) return 0L
        return runCatching { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            .recoverCatching { Instant.parse(value).toEpochMilli() }
            .getOrDefault(0L)
    }

    fun parseRfc3339Seconds(value: String): Long {
        val millis = parseRfc3339Millis(value)
        return if (millis > 0) millis / 1000 else 0L
    }

    private fun joinHostPort(host: String, port: String): String {
        if (host.isBlank()) return ""
        val portValue = port.trim()
        if (portValue.isEmpty() || portValue == "0") return host
        return if (host.contains(':') && !host.startsWith("[")) "[$host]:$portValue" else "$host:$portValue"
    }
}
