package com.yuybox.core.backup

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import okhttp3.HttpUrl
import java.net.InetSocketAddress
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 轻量测试用 HTTP 服务器（JDK 内置 com.sun.net.httpserver），只监听 127.0.0.1。
 *
 * 用它替代 MockWebServer：当前 proot/arm64 测试环境里 MockWebServer.shutdown() 会等待
 * 内部任务队列 5 秒后抛 "Gave up waiting for queue to shut down"，与 WebDAV 客户端实现无关。
 * 这里按顺序返回预置响应并记录收到的请求，足以覆盖 PROPFIND/MKCOL/PUT/GET 等行为。
 */
class FakeResponse {
    var code: Int = 200
    var body: String = ""
    val headers = LinkedHashMap<String, String>()

    fun setResponseCode(code: Int): FakeResponse {
        this.code = code
        return this
    }

    fun setBody(body: String): FakeResponse {
        this.body = body
        return this
    }

    fun addHeader(name: String, value: String): FakeResponse {
        headers[name] = value
        return this
    }

    fun setHeader(name: String, value: String): FakeResponse = addHeader(name, value)
}

class RecordedHttpBody(private val text: String) {
    fun readUtf8(): String = text
}

class RecordedHttpRequest(
    val method: String,
    val path: String,
    private val headers: Map<String, String>,
    bodyText: String,
) {
    val body: RecordedHttpBody = RecordedHttpBody(bodyText)

    fun getHeader(name: String): String? = headers[name.lowercase()]
}

class FakeWebDavServer {
    private val server: HttpsServer = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val queuedResponses = LinkedBlockingQueue<FakeResponse>()
    private val recordedRequests = LinkedBlockingQueue<RecordedHttpRequest>()
    private val count = AtomicInteger(0)
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "fake-webdav-server").apply { isDaemon = true }
    }

    val requestCount: Int get() = count.get()

    val port: Int get() = server.address.port

    init {
        // 测试服务器使用自签名证书（webdav-test.p12，仅测试用假证书），以 https 运行；
        // WebDavClient 对 http:// 上的用户名/密码拒绝发送（避免明文泄露），因此测试必须走 https。
        val keyStore = KeyStore.getInstance("PKCS12")
        javaClass.classLoader.getResourceAsStream("webdav-test.p12").use { input ->
            requireNotNull(input) { "missing test keystore webdav-test.p12" }
            keyStore.load(input, "changeit".toCharArray())
        }
        val keyManagerFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        keyManagerFactory.init(keyStore, "changeit".toCharArray())
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(keyManagerFactory.keyManagers, null, null)
        server.httpsConfigurator = HttpsConfigurator(sslContext)
        server.createContext("/") { exchange -> handle(exchange) }
        server.executor = executor
        server.start()
    }

    /** 兼容原 MockWebServer 测试中的 start() 调用（服务器已在 init 中启动）。 */
    fun start() = Unit

    fun enqueue(response: FakeResponse) {
        queuedResponses.add(response)
    }

    fun url(path: String): HttpUrl = HttpUrl.Builder()
        .scheme("https")
        .host("127.0.0.1")
        .port(server.address.port)
        .encodedPath(path)
        .build()

    fun takeRequest(): RecordedHttpRequest =
        recordedRequests.poll(5, TimeUnit.SECONDS) ?: error("No request received by FakeWebDavServer")

    fun shutdown() {
        runCatching { server.stop(0) }
        executor.shutdownNow()
    }

    private fun handle(exchange: HttpExchange) {
        try {
            count.incrementAndGet()
            val requestBody = exchange.requestBody.use { it.readBytes() }
            val headers = HashMap<String, String>()
            for ((name, values) in exchange.requestHeaders) {
                headers[name.lowercase()] = values.firstOrNull().orEmpty()
            }
            val rawPath = exchange.requestURI.rawPath ?: "/"
            val query = exchange.requestURI.rawQuery
            val path = if (query.isNullOrEmpty()) rawPath else "$rawPath?$query"
            recordedRequests.add(
                RecordedHttpRequest(
                    method = exchange.requestMethod,
                    path = path,
                    headers = headers,
                    bodyText = String(requestBody, Charsets.UTF_8),
                ),
            )
            val response = queuedResponses.poll(5, TimeUnit.SECONDS)
                ?: FakeResponse().setResponseCode(500).setBody("No response queued in FakeWebDavServer")
            response.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            val bytes = response.body.toByteArray(Charsets.UTF_8)
            if (response.code == 204 || bytes.isEmpty()) {
                exchange.sendResponseHeaders(response.code, -1)
            } else {
                exchange.sendResponseHeaders(response.code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            exchange.close()
        } catch (t: Throwable) {
            runCatching {
                exchange.sendResponseHeaders(500, -1)
                exchange.close()
            }
        }
    }
}
