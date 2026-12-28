package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.LocalListenVerifier
import com.yuybox.core.model.AppSettings

/**
 * 27：三核 start/reload/restore 统一的本地 mixed 入站监听后验。
 *
 * 启动前预检（[LocalMixedPortPreflight]）只能证明端口当时没被占用；内核启动后仍可能因为
 * 自身监听绑定失败而「启动成功但本地入站不可用」。因此引擎在 start/reload/restore 成功后
 * 必须做一次真实监听后验（/proc 优先，读不到回退 loopback connect），失败即抛错由服务层回滚
 * 旧会话，绝不能对外报「已连接」。
 */
object LocalMixedPostcheck {
    const val DEFAULT_TIMEOUT_MS = 2_500L

    /** 默认探测：复用 mihomo 的 /proc + loopback connect 后验执行器。 */
    private fun defaultProbe(port: Int, requireWildcard: Boolean, timeoutMs: Long): Boolean =
        LocalListenVerifier().verify(port, requireWildcard, timeoutMs).ok

    /**
     * 返回错误信息；null 表示本地混合入站监听后验通过（或未启用本地入站）。
     * [probe] 可注入，便于 JVM 单测不依赖真实 /proc / 端口。
     */
    fun failureMessage(
        settings: AppSettings,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        /** 生成的配置文本：用于确认配置里确实包含本地混合入站（未包含则无需后验）。 */
        config: String? = null,
        probe: (port: Int, requireWildcard: Boolean, timeoutMs: Long) -> Boolean = ::defaultProbe,
    ): String? {
        if (!settings.localMixedEnabled) return null
        val port = settings.localSocksPort
        if (port !in 1..65535) {
            return "本地入站端口设置无效：$port（必须在 1 到 65535 之间），启动/重载后验失败"
        }
        if (config != null && !config.contains(port.toString())) return null
        val ok = runCatching { probe(port, settings.lanShareEnabled, timeoutMs) }.getOrDefault(false)
        if (ok) return null
        return "本地 mixed 入站监听后验失败：127.0.0.1:$port 未在超时 ${timeoutMs}ms 内确认监听" +
            "（lanShare=${settings.lanShareEnabled}）；本次启动/重载不报已连接"
    }

    /** 引擎侧调用：后验失败直接抛异常（服务层 catch 后回滚旧会话，不报 STARTED）。 */
    fun verifyOrThrow(settings: AppSettings, config: String? = null, timeoutMs: Long = DEFAULT_TIMEOUT_MS) {
        failureMessage(settings, timeoutMs, config)?.let { throw IllegalStateException(it) }
    }
}
