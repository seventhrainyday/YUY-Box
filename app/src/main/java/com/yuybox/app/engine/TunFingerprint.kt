package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.MihomoSession
import com.yuybox.app.engine.xray.buildXrayTunRequest
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsServerConfig
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode

/**
 * 供 UI/service 幂等去重使用的 TUN 参数指纹：必须与各引擎 reload 检查的指纹语义一致。
 * 所有建 TUN 时决定的参数（MTU、IPv6、allowBypass、per-app、DNS 策略/fakeIP 等）变化时，
 * hash 必须变化，绝不能被「配置文本相同」静默吞掉。
 */
object TunFingerprint {
    fun of(engine: KernelEngine, settings: AppSettings): String {
        if (settings.serviceMode != ServiceMode.VPN) return "no-tun"
        return when (engine) {
            KernelEngine.MIHOMO -> MihomoSession.buildTunRequest(settings)?.tunFingerprint() ?: "no-tun"
            KernelEngine.XRAY -> buildXrayTunRequest(settings).tunFingerprint()
            KernelEngine.SING_BOX -> singBox(settings)
        }
    }

    /**
     * sing-box 的 TUN 选项来自 libbox 回调（TunOptions：地址/路由/exclude/DNS/MTU/autoRoute），
     * 这些输入由 AppSettings 生成；指纹必须覆盖全部影响 TUN 的字段（tunStack、DNS 参数、
     * 地址/路由/exclude routes 对应的 dns/route 设置等），字段完备性见 TunFingerprintTest。
     */
    fun singBox(settings: AppSettings): String {
        if (settings.serviceMode != ServiceMode.VPN) return "no-tun"
        val dns = settings.dns
        fun dnsServer(prefix: String, server: DnsServerConfig): List<String> = listOf(
            "$prefix.protocol=${server.protocol.name}",
            "$prefix.host=${server.host}",
            "$prefix.port=${server.port}",
            "$prefix.path=${server.path}",
            "$prefix.detour=${server.detour.name}",
            "$prefix.serverName=${server.serverName}",
            "$prefix.insecure=${server.insecure}",
        )
        return buildList {
            add("serviceMode=${settings.serviceMode.name}")
            add("tunStack=${settings.tunStack.wire}")
            add("tunMtu=${settings.tunMtu}")
            add("ipv6Mode=${settings.ipv6Mode.name}")
            add("allowBypass=${settings.allowBypass}")
            add("perAppVpnEnabled=${settings.perAppVpnEnabled}")
            add("perAppVpnMode=${settings.perAppVpnMode.name}")
            add("perAppVpnPackages=${normalizePerAppPackages(settings.perAppVpnPackages).joinToString(",")}")
            add("routeMode=${settings.routeMode.name}")
            add("bypassLan=${settings.bypassLan}")
            add("bypassCn=${settings.bypassCn}")
            add("sniffEnabled=${settings.sniffEnabled}")
            add("localMixedEnabled=${settings.localMixedEnabled}")
            add("localSocksPort=${settings.localSocksPort}")
            addAll(dnsServer("dns.remote", dns.remote))
            addAll(dnsServer("dns.direct", dns.direct))
            add("dns.fakeIp=${dns.fakeIp}")
            add("dns.cache=${dns.cache}")
            add("dns.strategy=${dns.strategy.name}")
            add("dns.finalTarget=${dns.finalTarget.name}")
            add("dns.resolveProxyDomainsVia=${dns.resolveProxyDomainsVia.name}")
            add(
                "dns.rules=" + dns.rules.sortedBy { it.id }.joinToString(";") {
                    "${it.id}:${it.type.name}:${it.value}:${it.target.name}:${it.enabled}:${it.sortOrder}"
                },
            )
        }.joinToString("|")
    }
}
