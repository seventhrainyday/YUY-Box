package com.yuybox.app.service

import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.normalizePerAppPackages
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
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
    /** 会话和 UI 指纹都只合并生效中的黑名单，不恢复关闭分应用前留存的选择。 */
    fun mergeXrayDirect(settings: AppSettings, engine: KernelEngine, translated: List<String>): AppSettings {
        if (engine != KernelEngine.XRAY) return settings
        val extra = normalizePerAppPackages(translated)
        if (extra.isEmpty()) return settings
        if (settings.perAppVpnEnabled && settings.perAppVpnMode == PerAppVpnMode.ALLOWLIST) return settings
        val active = if (settings.perAppVpnEnabled) settings.perAppVpnPackages else emptyList()
        return settings.copy(
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.DENYLIST,
            perAppVpnPackages = normalizePerAppPackages(active + extra),
        )
    }

    fun checkedPackages(policy: PerAppPolicy, self: String): List<String> {
        val packages = normalizePerAppPackages(policy.packages).filterNot { it == self }
        check(policy.mode != PerAppVpnMode.ALLOWLIST || packages.isNotEmpty()) {
            "分应用白名单为空，已中止建立 TUN；请至少选择一个其他应用"
        }
        return packages
    }

    fun denylistWarning(failed: List<String>): String? = if (failed.isEmpty()) null else
        "以下应用未能排除，可能仍走 VPN（请检查是否已卸载或包名无效）：${failed.joinToString("、")}"

    fun applyDnsServers(enabled: Boolean, servers: List<String>, add: (String) -> Boolean) {
        if (!enabled) return
        // 不用 any：即使首个地址成功，仍需添加其余 IPv4/IPv6 服务器。
        check(servers.count(add) > 0) { "未能添加任何 VPN DNS 服务器，已中止建立 TUN；请检查 DNS 地址" }
    }

    fun requireExcludeSupport(sdk: Int, request: com.yuybox.app.engine.TunRequest) {
        if (request.ipv4ExcludeRoutes.isEmpty() && request.ipv6ExcludeRoutes.isEmpty()) return
        check(sdk >= 33 && request.autoRoute) {
            "无法应用 VPN 排除路由：excludeRoute 需要 Android 13 及以上并启用自动路由，已中止建立 TUN"
        }
    }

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
