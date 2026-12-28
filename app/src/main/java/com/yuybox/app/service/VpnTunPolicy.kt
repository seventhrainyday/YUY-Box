package com.yuybox.app.service

import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.ServiceMode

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
    /**
     * 分应用设置的连接前校验（纯逻辑，可 JVM 单测）：
     * ALLOWLIST 的空列表不是「全部应用」，而是没有任何应用能进入 VPN（等于断网/误配），
     * 必须在连接/重载前明确阻止并提示，不允许静默忽略。
     */
    fun validationError(settings: AppSettings): String? {
        if (settings.serviceMode != ServiceMode.VPN) return null
        if (!settings.perAppVpnEnabled) return null
        if (settings.perAppVpnMode != PerAppVpnMode.ALLOWLIST) return null
        val packages = settings.perAppVpnPackages
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (packages.isEmpty()) {
            return "已启用 VPN 分应用白名单（仅所选 App 进入），但没有选择任何应用：空列表不等于全部应用，而是所有 App 都被排除在 VPN 之外。"
        }
        return null
    }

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
