package com.yuybox.app.engine.xray

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class XrayAppUrlTesterTest {
    @Test
    fun sendsHeadToTestUrlThroughHttpProxyAndMeasuresLatency() {
        val requestLine = AtomicReference("")
        val server = ServerSocket(0)
        val worker = thread(start = true, isDaemon = true) {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                requestLine.set(reader.readLine().orEmpty())
                // 读完请求头，再返回 204。
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                socket.getOutputStream().flush()
            }
        }
        try {
            val ms = HttpHeadLatencyTester.measure(
                url = "http://example.test/generate_204",
                endpoint = LocalMixedEndpoint(port = server.localPort),
                timeoutMs = 2000,
            )
            assertTrue("首字节耗时必须为正：$ms", ms >= 1)
            assertTrue("必须发 HEAD 并走代理：${requestLine.get()}", requestLine.get().startsWith("HEAD http://example.test/generate_204 HTTP/1.1"))
        } finally {
            runCatching { server.close() }
            worker.join(1000)
        }
    }

    @Test
    fun timeoutFailsHumanReadably() {
        val server = ServerSocket(0)
        val worker = thread(start = true, isDaemon = true) {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                reader.readLine()
                Thread.sleep(1500)
            }
        }
        try {
            val thrown = runCatching {
                HttpHeadLatencyTester.measure(
                    url = "http://example.test/generate_204",
                    endpoint = LocalMixedEndpoint(port = server.localPort),
                    timeoutMs = 250,
                )
            }.exceptionOrNull()
            assertTrue(thrown is IOException)
            assertTrue(thrown?.message.orEmpty().contains("请求超时"))
        } finally {
            runCatching { server.close() }
            worker.join(1000)
        }
    }

    @Test
    fun proxyAuthFailureIsHumanReadable() {
        val server = ServerSocket(0)
        val worker = thread(start = true, isDaemon = true) {
            server.accept().use { socket ->
                val reader = socket.getInputStream().bufferedReader()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }
                socket.getOutputStream().write("HTTP/1.1 407 Proxy Authentication Required\r\nConnection: close\r\n\r\n".toByteArray())
                socket.getOutputStream().flush()
            }
        }
        try {
            val thrown = runCatching {
                HttpHeadLatencyTester.measure(
                    url = "http://example.test/generate_204",
                    endpoint = LocalMixedEndpoint(port = server.localPort, username = "u", password = "p"),
                    timeoutMs = 2000,
                )
            }.exceptionOrNull()
            assertTrue(thrown is IOException)
            assertTrue(thrown?.message.orEmpty().contains("HTTP 407"))
        } finally {
            runCatching { server.close() }
            worker.join(1000)
        }
    }
}
