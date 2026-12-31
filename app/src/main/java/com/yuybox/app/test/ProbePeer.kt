package com.yuybox.app.test

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit

/** A successful TCP connect alone cannot identify the listener during a kernel reload.
 * All three kernels accept the private HTTP connection inside this process. Match its
 * reverse tuple on an accepted descriptor before OkHttp can write the CONNECT headers.
 * This works in proxy mode too, without access to other processes or /proc/net. */
internal object ProbePeer {
    private val descriptors = File("/proc/self/fd")
    private val acceptBudget = TimeUnit.MILLISECONDS.toNanos(400)

    fun matches(actual: SocketAddress?, expected: InetSocketAddress): Boolean {
        if (actual !is InetSocketAddress || actual.port != expected.port) return false
        val bytes = actual.address?.address ?: return false
        // A dual-stack socket may report an IPv4-mapped IPv6 endpoint.
        return InetAddress.getByAddress(bytes) == expected.address
    }

    fun acceptedHere(client: Socket): Boolean {
        val server = client.remoteSocketAddress as? InetSocketAddress ?: return false
        val source = client.localSocketAddress as? InetSocketAddress ?: return false
        if (server.address?.hostAddress != "127.0.0.1" || source.address?.isLoopbackAddress != true) return false
        val start = System.nanoTime()
        // connect() can finish before accept(). Re-snapshot briefly, including on a busy device.
        repeat(12) {
            val names = descriptors.list() ?: return false
            for (name in names.reversed()) {
                if (client.isClosed || System.nanoTime() - start >= acceptBudget) return false
                val number = name.toIntOrNull() ?: continue
                try {
                    if (!Os.readlink("$descriptors/$name").startsWith("socket:[")) continue
                    // Never adopt or close the kernel's descriptor. Both lookups must use the
                    // same duplicate even if a concurrent reload closes and reuses its number.
                    ParcelFileDescriptor.fromFd(number).use { copy ->
                        val fd = copy.fileDescriptor
                        if (matches(Os.getsockname(fd), server) && matches(Os.getpeername(fd), source)) return true
                    }
                } catch (_: Exception) {
                    // A descriptor may disappear between list, readlink and dup.
                }
            }
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }
}
