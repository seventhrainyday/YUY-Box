package com.yuybox.app.engine

import com.yuybox.app.service.HealthProbeErrorCode
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Status from the target, separate from CONNECT and the local controller. */
internal data class HealthProbeResponse(val status: Int, val delayMs: Int) {
    fun checkedDelay(): Int {
        if (status == 0 && delayMs == 0) return 0 // transport failure, no HTTP response
        if (status !in 100..599 || (status in 200..399 && delayMs <= 0)) {
            throw healthError(HealthProbeErrorCode.ENGINE_API_ERROR, "内核未返回有效探活结果")
        }
        if (status !in 200..399) throw healthError(
            HealthProbeErrorCode.TARGET_HTTP_STATUS, "探活目标返回 HTTP $status，无法确认节点健康状态，请检查测速地址",
        )
        return delayMs
    }
}

internal fun healthError(code: HealthProbeErrorCode, message: String) = EngineException(HealthProbeErrorCode.encode(code, message))

internal fun healthTarget(url: String): String {
    val target = url.trim().toHttpUrlOrNull()
    if (target == null || target.username.isNotEmpty() || target.password.isNotEmpty()) {
        throw healthError(HealthProbeErrorCode.UNSUPPORTED, "节点健康检查需要不含账号密码的 HTTP 或 HTTPS 地址")
    }
    return target.toString()
}
