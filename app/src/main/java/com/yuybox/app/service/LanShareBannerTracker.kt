package com.yuybox.app.service

import com.yuybox.app.engine.LocalMixedPostcheck

/**
 * 1.0.16 第四轮追加审计 (c)：lanShare「通配监听未校验」横幅的归属状态机（纯 JVM，便于单测）。
 *
 * 引擎在 lanShare + /proc 不可读只能回退 loopback connect 时，通过
 * [com.yuybox.app.engine.EngineEvent.Warning] 上报横幅。旧引擎（已停止/已换代）在途的 Warning、
 * 或旧引擎遗留的校验结果，都可能让新会话显示不属于它的 banner（残留/误报）。因此：
 * - 只接受「当前引擎实例」的 Warning 事件，旧引擎事件一律忽略，不得设置新会话 banner；
 * - 启动/重载成功后按当前引擎最近一次校验结果覆盖或清除横幅，不残留旧引擎结果；
 * - 横幅文案只认 [LAN_SHARE_BANNER] 固定文案，其它 Warning 文本不得写进 lanShare 横幅。
 */
class LanShareBannerTracker {
    private var currentEngine: Any? = null
    private var lastUnverified: Boolean = false

    /** 绑定当前引擎实例（新会话/切内核/停止传 null）：旧引擎结果清零，横幅随之清空。 */
    fun bindEngine(engine: Any?) {
        currentEngine = engine
        lastUnverified = false
    }

    /**
     * 处理一条引擎 Warning 事件；返回 false 表示事件来自旧引擎（不是当前引擎），
     * 调用方必须忽略、不得写新会话 banner。message=null 表示引擎明确清除横幅（校验通过/本地入站关闭）。
     */
    fun onWarning(engine: Any?, message: String?): Boolean {
        if (engine == null || engine !== currentEngine) return false
        lastUnverified = isLanShareUnverifiedWarning(message)
        return true
    }

    /** 启动/重载成功后按当前引擎结果覆盖或清除横幅（null=清除）。 */
    fun bannerAfterSuccess(): String? = bannerFor(lastUnverified)

    /** 当前引擎最近一次校验结果（测试/日志）。 */
    val lastUnverifiedResult: Boolean get() = lastUnverified

    companion object {
        /** UI 横幅固定文案；引擎 Warning 必须逐字等于它才算「通配监听未校验」。 */
        const val LAN_SHARE_BANNER: String = LocalMixedPostcheck.LAN_SHARE_WILDCARD_UNVERIFIED_BANNER

        fun isLanShareUnverifiedWarning(message: String?): Boolean =
            message?.trim() == LAN_SHARE_BANNER

        fun bannerFor(unverified: Boolean): String? = if (unverified) LAN_SHARE_BANNER else null
    }
}
