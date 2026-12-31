package com.yuybox.app.engine.mihomo

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 假 HTTP 服务器记录的请求（路径含 query；请求头名统一小写）。 */
internal data class FakeHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
) {
    val auth: String? get() = headers["authorization"]
}

internal data class FakeHttpResponse(
    val code: Int = 200,
    val body: String = "",
    val headers: Map<String, String> = emptyMap(),
    val keepOpen: Boolean = false,
)

/**
 * 纯 JDK `java.net.ServerSocket` 假 HTTP 服务（只监听 127.0.0.1）。
 *
 * Android 单元测试 classpath 不提供 `com.sun.net.httpserver`，所以不用 JDK HttpServer/MockWebServer。
 * 只实现测试需要的部分：HTTP/1.1 请求行、请求头、Content-Length 请求体、固定长度响应 + Connection: close。
 * 流式接口（/traffic /logs）由测试返回「多行 JSON + 关闭连接」模拟，客户端 readLine 读到 EOF 即可。
 */
internal class FakeHttpServer(
    port: Int = 0,
    private val bindAddress: String = "127.0.0.1",
) : Closeable {
    val requests = CopyOnWriteArrayList<FakeHttpRequest>()
    val activeStreams = AtomicInteger(0)

    @Volatile
    var responder: (FakeHttpRequest) -> FakeHttpResponse = { FakeHttpResponse(404, "{}") }

    private val server = ServerSocket(port, 50, InetAddress.getByName(bindAddress))
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val closed = AtomicBoolean(false)

    val port: Int get() = server.localPort
    val baseUrl: String get() = "http://$bindAddress:$port"

    init {
        executor.execute { acceptLoop() }
    }

    private fun acceptLoop() {
        while (!closed.get() && !server.isClosed) {
            val socket = try {
                server.accept()
            } catch (t: Throwable) {
                if (closed.get()) return
                continue
            }
            try {
                executor.execute { handle(socket) }
            } catch (e: RejectedExecutionException) {
                // A health request may be accepted while the test tears down its controller.
                socket.close()
                if (!closed.get()) throw e
                return
            }
        }
    }

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 5000
            val input = socket.getInputStream()
            val headerBytes = readHeaders(input) ?: run {
                socket.close()
                return
            }
            val lines = String(headerBytes, Charsets.UTF_8).split("\r\n")
            val requestLine = lines.firstOrNull().orEmpty().split(" ")
            if (requestLine.size < 2) {
                socket.close()
                return
            }
            val method = requestLine[0]
            val path = requestLine[1]
            val headers = LinkedHashMap<String, String>()
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val bodyBytes = readExactly(input, contentLength)
            val request = FakeHttpRequest(method, path, headers, String(bodyBytes, Charsets.UTF_8))
            requests += request
            val response = try {
                responder(request)
            } catch (t: Throwable) {
                FakeHttpResponse(500, "{\"message\":\"fake failure\"}")
            }
            writeResponse(socket, response)
        } catch (t: Throwable) {
            runCatching { socket.close() }
        }
    }

    private fun readHeaders(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val delimiter = byteArrayOf(13, 10, 13, 10)
        var matched = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toByteArray()
            out.write(b)
            if (b.toByte() == delimiter[matched]) {
                matched++
                if (matched == delimiter.size) return out.toByteArray().copyOf(out.size() - delimiter.size)
            } else {
                matched = if (b.toByte() == delimiter[0]) 1 else 0
            }
        }
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val data = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(data, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == length) data else data.copyOf(offset)
    }

    private fun writeResponse(socket: Socket, response: FakeHttpResponse) {
        val bytes = response.body.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(response.code).append(' ').append(reason(response.code)).append("\r\n")
        head.append("Content-Type: application/json\r\n")
        if (!response.keepOpen) head.append("Content-Length: ").append(bytes.size).append("\r\n")
        head.append("Connection: close\r\n")
        for ((key, value) in response.headers) head.append(key).append(": ").append(value).append("\r\n")
        head.append("\r\n")
        val out = socket.getOutputStream()
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
        if (response.keepOpen) {
            activeStreams.incrementAndGet()
            try {
                while (socket.getInputStream().read() >= 0) Unit
            } finally {
                activeStreams.decrementAndGet()
                socket.close()
            }
        } else socket.close()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        500 -> "Internal Server Error"
        else -> "Status"
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        runCatching { executor.shutdownNow() }
    }
}
