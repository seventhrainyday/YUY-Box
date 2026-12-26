package com.yuybox.app.service

import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.core.model.PerAppVpnMode

/** 本应用自身在 VPN 中的归属策略（VpnService.Builder 的 allowed/disallowed 不能混用同一包名）。 */
enum class SelfVpnPolicy {
    /** sing-box 路径：自身进入隧道，由内核 protect(fd) 保护自身出站 socket。 */
    INCLUDED,
    /** ALLOWLIST + excludeSelf：自身不加入 allowed 列表即被排除；绝不能同时 addDisallowedApplication。 */
    EXCLUDED_BY_ALLOWLIST,
    /** DENYLIST/无 perApp + excludeSelf：显式 addDisallowedApplication(自身包名)。 */
    DISALLOWED_EXPLICITLY,
}

object VpnTunPolicy {
    fun selfPolicy(perApp: PerAppPolicy?, excludeSelf: Boolean): SelfVpnPolicy {
        if (!excludeSelf) return SelfVpnPolicy.INCLUDED
        val allowlist = perApp != null &&
            perApp.mode == PerAppVpnMode.ALLOWLIST &&
            perApp.packages.any { it.isNotBlank() }
        return if (allowlist) SelfVpnPolicy.EXCLUDED_BY_ALLOWLIST else SelfVpnPolicy.DISALLOWED_EXPLICITLY
    }

    /**
     * 仅在明确需要 disallow 时调用 [addDisallowed]；失败必须抛出中止（不得吞掉后继续建立 TUN，
     * 否则 Mihomo/Xray 的出站流量会回环进入 TUN）。
     */
    fun applyExplicitDisallow(policy: SelfVpnPolicy, packageName: String, addDisallowed: (String) -> Unit) {
        if (policy != SelfVpnPolicy.DISALLOWED_EXPLICITLY) return
        try {
            addDisallowed(packageName)
        } catch (t: Throwable) {
            throw IllegalStateException("无法将自身包名排除在 VPN 外（会回环）：${t.message ?: t.javaClass.simpleName}", t)
        }
    }
}
