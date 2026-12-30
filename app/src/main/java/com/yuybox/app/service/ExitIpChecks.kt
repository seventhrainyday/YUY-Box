package com.yuybox.app.service

import com.yuybox.core.config.FakeIpRangeGuard
import com.yuybox.core.config.LogRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ExitIpInfo(
    val ip: String,
    val country: String = "",
    val region: String = "",
    val city: String = "",
    val isp: String = "",
    val checkedAt: Long = 0L,
)

/** Each pending instance identifies a single request. Never compare these by value. */
internal class ExitIpState(val checking: Boolean = false, val info: ExitIpInfo? = null, val error: String? = null)

internal class ExitIpChecks {
    private val current = MutableStateFlow(ExitIpState())
    val state = current.asStateFlow()

    fun clear() { current.value = ExitIpState() }

    suspend fun check(fetch: suspend () -> ExitIpInfo) {
        val previous = current.value
        val pending = ExitIpState(checking = true)
        if (previous.checking || !current.compareAndSet(previous, pending)) return
        val result = try {
            val info = fetch()
            check(FakeIpRangeGuard.isIpLiteral(info.ip)) { "未返回有效 IP" }
            ExitIpState(info = info)
        } catch (cancelled: CancellationException) {
            current.compareAndSet(pending, ExitIpState())
            throw cancelled
        } catch (error: Exception) {
            ExitIpState(error = LogRedactor.redact(error.message ?: error.javaClass.simpleName))
        }
        // A reset or a new probe invalidates late responses, including errors.
        current.compareAndSet(pending, result)
    }
}
