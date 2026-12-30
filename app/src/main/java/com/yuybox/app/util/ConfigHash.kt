package com.yuybox.app.util

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine

/**
 * 配置/重载比较 hash：必须纳入 engine + format，避免同一配置切换内核（或格式）时被幂等逻辑误跳过。
 * 服务端（YuyVpnService）与 ViewModel（reloadNow）必须使用同一算法。
 */
object ConfigHash {
    fun of(engine: KernelEngine, format: ConfigFormat, config: String, tunFingerprint: String = "", dataFingerprint: String = ""): String =
        Hashes.sha256Hex("${engine.wire}:${format.wire}:$tunFingerprint:$dataFingerprint:$config")
}
