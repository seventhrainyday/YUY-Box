package com.yuybox.app.test

import android.os.ParcelFileDescriptor
import android.system.Os
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.TimeUnit

internal class ProbePeerTimeout : IOException()

/** A successful TCP connect alone cannot identify the listener during a kernel reload.
 * All three kernels accept the private HTTP connection inside this process. Match its
 * reverse tuple on an accepted descriptor before OkHttp can write the CONNECT headers.
 * This works in proxy mode too, without access to other processes or /proc/net. */
internal object ProbePeer {
    private val descriptors = File("/proc/self/fd")
    // Included in OkHttp's seven-second call deadline. A busy process may need several
    // scheduler turns before a native accept, then another descriptor snapshot.
    private val acceptBudget = TimeUnit.SECONDS.toNanos(2)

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
        return awaitAccepted(active = { !client.isClosed }) { checkActive ->
            val names = descriptors.list() ?: throw IOException()
            for (index in names.indices.reversed()) {
                if (!checkActive()) return@awaitAccepted false
                val name = names[index]
                val number = name.toIntOrNull() ?: continue
                try {
                    if (!Os.readlink("$descriptors/$name").startsWith("socket:[")) continue
                    // Never adopt or close the kernel's descriptor. Both lookups must use the
                    // same duplicate even if a concurrent reload closes and reuses its number.
                    ParcelFileDescriptor.fromFd(number).use { copy ->
                        val fd = copy.fileDescriptor
                        if (matches(Os.getsockname(fd), server) && matches(Os.getpeername(fd), source)) {
                            return@awaitAccepted true
                        }
                    }
                } catch (_: Exception) {
                    // A descriptor may disappear between list, readlink and dup.
                }
            }
            false
        }
    }

    /** Bound both scanning and backoff by elapsed time. A fixed retry count can expire much
     * earlier on a process with few open files. Never accept a match after cancellation. */
    internal fun awaitAccepted(
        active: () -> Boolean,
        now: () -> Long = System::nanoTime,
        pause: (Long) -> Unit = TimeUnit.NANOSECONDS::sleep,
        scan: (checkActive: () -> Boolean) -> Boolean,
    ): Boolean {
        val start = now()
        fun remaining(): Long {
            val left = acceptBudget - (now() - start)
            if (left <= 0) throw ProbePeerTimeout()
            return left
        }
        fun checkActive() = active() && !Thread.currentThread().isInterrupted && remaining() > 0
        var backoff = TimeUnit.MILLISECONDS.toNanos(10)
        while (checkActive()) {
            if (scan(::checkActive)) return checkActive()
            if (!checkActive()) return false
            try {
                pause(minOf(backoff, remaining()))
                backoff = minOf(backoff * 2, TimeUnit.MILLISECONDS.toNanos(100))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }
}
