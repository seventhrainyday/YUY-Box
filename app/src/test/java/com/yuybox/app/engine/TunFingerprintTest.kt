package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.MihomoSession
import com.yuybox.app.engine.xray.buildXrayTunRequest
import com.yuybox.app.util.ConfigHash
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsProtocol
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.DnsTarget
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.TunStack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * TUN 参数指纹测试：reload 保留同一 TUN fd 前用指纹判断建 TUN 参数是否变化。
 * 只要 [TunRequest] 任一字段变化（MTU/IPv6/分应用/DNS/路由/allowBypass 等），指纹必须变化，
 * 否则 Mihomo/Xray 的 reload 会静默沿用旧 TUN，新参数看似成功却不生效。
 */
class TunFingerprintTest {
    private val baseTunRequest = TunRequest(
        sessionName = "YUY-Box",
        mtu = 9000,
        ipv4Addresses = listOf(Cidr("172.19.0.1", 30)),
        ipv6Addresses = listOf(Cidr("fdfe:dcba:9876::1", 126)),
        dnsServers = listOf("172.19.0.2", "fdfe:dcba:9876::2"),
        addDnsServers = true,
        autoRoute = true,
        ipv4Routes = listOf(Cidr("0.0.0.0", 0)),
        ipv6Routes = listOf(Cidr("::", 0)),
        ipv4ExcludeRoutes = listOf(Cidr("10.0.0.0", 8)),
        ipv6ExcludeRoutes = listOf(Cidr("fc00::", 7)),
        allowBypass = false,
        metered = false,
        perApp = PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.a")),
        excludeSelf = true,
    )

    private val base = AppSettings()
    private val baseMihomo = MihomoSession.buildTunRequest(base)!!.tunFingerprint()
    private val baseXray = buildXrayTunRequest(base).tunFingerprint()

    @Test
    fun mtuIpv6AndPerAppChangesAllAlterTunFingerprint() {
        val mtu = base.copy(tunMtu = 1400)
        val ipv6Disabled = base.copy(ipv6Mode = Ipv6Mode.DISABLED)
        val ipv6ProxyOnly = base.copy(ipv6Mode = Ipv6Mode.PROXY_ONLY)
        val perAppDenylist = base.copy(
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.DENYLIST,
            perAppVpnPackages = listOf("com.example.app"),
        )
        val perAppAllowlist = base.copy(
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.ALLOWLIST,
            perAppVpnPackages = listOf("com.example.app"),
        )
        val perAppOtherPackage = base.copy(
            perAppVpnEnabled = true,
            perAppVpnMode = PerAppVpnMode.ALLOWLIST,
            perAppVpnPackages = listOf("com.example.other"),
        )
        val allowBypass = base.copy(allowBypass = true)
        for (changed in listOf(
            mtu,
            ipv6Disabled,
            ipv6ProxyOnly,
            perAppDenylist,
            perAppAllowlist,
            perAppOtherPackage,
            allowBypass,
        )) {
            assertNotEquals("Mihomo TUN 参数变化必须改变指纹", baseMihomo, MihomoSession.buildTunRequest(changed)!!.tunFingerprint())
            assertNotEquals("Xray TUN 参数变化必须改变指纹", baseXray, buildXrayTunRequest(changed).tunFingerprint())
        }
    }

    @Test
    fun xrayDnsServerChangeAltersTunFingerprint() {
        val changedDns = base.copy(
            dns = base.dns.copy(direct = base.dns.direct.copy(host = "8.8.8.8")),
        )
        assertNotEquals(
            "Xray 下发给系统的 DNS 服务器变化必须改变指纹",
            baseXray,
            buildXrayTunRequest(changedDns).tunFingerprint(),
        )
    }

    @Test
    fun everyTunRequestFieldAltersFingerprint() {
        val baseFingerprint = baseTunRequest.tunFingerprint()
        val changes = listOf(
            "sessionName" to baseTunRequest.copy(sessionName = "Another"),
            "mtu" to baseTunRequest.copy(mtu = 1400),
            "ipv4Addresses" to baseTunRequest.copy(ipv4Addresses = listOf(Cidr("172.19.0.1", 24))),
            "ipv4Addresses 新增" to baseTunRequest.copy(
                ipv4Addresses = baseTunRequest.ipv4Addresses + Cidr("172.19.0.5", 30),
            ),
            "ipv6Addresses" to baseTunRequest.copy(ipv6Addresses = emptyList()),
            "dnsServers" to baseTunRequest.copy(dnsServers = listOf("172.19.0.2")),
            "dnsServers 顺序" to baseTunRequest.copy(
                dnsServers = baseTunRequest.dnsServers.reversed(),
            ),
            "addDnsServers" to baseTunRequest.copy(addDnsServers = false),
            "autoRoute" to baseTunRequest.copy(autoRoute = false),
            "ipv4Routes" to baseTunRequest.copy(ipv4Routes = emptyList()),
            "ipv6Routes" to baseTunRequest.copy(ipv6Routes = emptyList()),
            "ipv4ExcludeRoutes" to baseTunRequest.copy(ipv4ExcludeRoutes = emptyList()),
            "ipv6ExcludeRoutes" to baseTunRequest.copy(ipv6ExcludeRoutes = emptyList()),
            "allowBypass" to baseTunRequest.copy(allowBypass = true),
            "metered" to baseTunRequest.copy(metered = true),
            "perApp 置空" to baseTunRequest.copy(perApp = null),
            "perApp mode" to baseTunRequest.copy(
                perApp = PerAppPolicy(PerAppVpnMode.ALLOWLIST, listOf("com.example.a")),
            ),
            "perApp packages" to baseTunRequest.copy(
                perApp = PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.b")),
            ),
            "perApp 追加包名" to baseTunRequest.copy(
                perApp = PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.a", "com.example.b")),
            ),
            "excludeSelf" to baseTunRequest.copy(excludeSelf = false),
        )
        for ((name, changed) in changes) {
            assertNotEquals("$name 变化必须改变指纹", baseFingerprint, changed.tunFingerprint())
        }
    }

    @Test
    fun perAppPackageOrderDoesNotAlterFingerprint() {
        val first = baseTunRequest.copy(
            perApp = PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.a", "com.example.b")),
        )
        val second = baseTunRequest.copy(
            perApp = PerAppPolicy(PerAppVpnMode.DENYLIST, listOf("com.example.b", "com.example.a")),
        )
        assertEquals("同一组包的顺序不应造成误拒绝", first.tunFingerprint(), second.tunFingerprint())
    }

    @Test
    fun settingsWithoutEffectiveTunPolicyDoNotAlterMihomoFingerprint() {
        // perApp 启用但没勾选任何包时实际不限制应用，TUN 不变，不应误拒绝。
        val perAppEmpty = base.copy(perAppVpnEnabled = true, perAppVpnPackages = listOf(" "))
        assertEquals(baseMihomo, MihomoSession.buildTunRequest(perAppEmpty)!!.tunFingerprint())
    }

    @Test
    fun onlyPerAppOrAllowBypassChangeStillChangesReloadHashForEveryEngine() {
        val base = AppSettings()
        val perApp = base.copy(perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf("com.example.app"))
        val allowBypass = base.copy(allowBypass = true)
        val formats = mapOf(
            KernelEngine.SING_BOX to ConfigFormat.SING_BOX_JSON,
            KernelEngine.MIHOMO to ConfigFormat.MIHOMO_YAML,
            KernelEngine.XRAY to ConfigFormat.XRAY_JSON,
        )
        for ((engine, format) in formats) {
            val baseFp = TunFingerprint.of(engine, base)
            val perAppFp = TunFingerprint.of(engine, perApp)
            val bypassFp = TunFingerprint.of(engine, allowBypass)
            assertNotEquals("$engine per-app 指纹必须变化", baseFp, perAppFp)
            assertNotEquals("$engine allowBypass 指纹必须变化", baseFp, bypassFp)
            assertNotEquals(
                "$engine 仅改 per-app 时 reload hash 必须变化，不能被去重吞掉",
                ConfigHash.of(engine, format, "same-config", baseFp),
                ConfigHash.of(engine, format, "same-config", perAppFp),
            )
            assertNotEquals(
                "$engine 仅改 allowBypass 时 reload hash 必须变化",
                ConfigHash.of(engine, format, "same-config", baseFp),
                ConfigHash.of(engine, format, "same-config", bypassFp),
            )
        }
    }

    @Test
    fun singBoxFingerprintCoversEveryTunAffectingSettingField() {
        // 27：sing-box TUN 指纹字段完备性：下面每个字段都影响 TunOptions/Builder 入参（tunStack、
        // DNS 参数、地址/路由/exclude 对应的 dns/route 设置等），任一变化都必须改变指纹。
        val base = AppSettings()
        val baseFp = TunFingerprint.singBox(base)
        val mutations = listOf(
            "tunStack" to base.copy(tunStack = TunStack.GVISOR),
            "tunMtu" to base.copy(tunMtu = 1400),
            "ipv6Mode" to base.copy(ipv6Mode = Ipv6Mode.DISABLED),
            "allowBypass" to base.copy(allowBypass = true),
            "perAppVpnEnabled" to base.copy(perAppVpnEnabled = true, perAppVpnPackages = listOf("com.example.a")),
            "perAppVpnMode" to base.copy(
                perAppVpnEnabled = true,
                perAppVpnMode = PerAppVpnMode.ALLOWLIST,
                perAppVpnPackages = listOf("com.example.a"),
            ),
            "perAppVpnPackages" to base.copy(perAppVpnEnabled = true, perAppVpnPackages = listOf("com.example.b")),
            "routeMode" to base.copy(routeMode = RouteMode.GLOBAL),
            "bypassLan" to base.copy(bypassLan = false),
            "bypassCn" to base.copy(bypassCn = true),
            "sniffEnabled" to base.copy(sniffEnabled = false),
            "dns.fakeIp" to base.copy(dns = base.dns.copy(fakeIp = !base.dns.fakeIp)),
            "dns.cache" to base.copy(dns = base.dns.copy(cache = false)),
            "dns.strategy" to base.copy(dns = base.dns.copy(strategy = IpStrategy.IPV4_ONLY)),
            "dns.finalTarget" to base.copy(dns = base.dns.copy(finalTarget = DnsTarget.REJECT)),
            "dns.resolveProxyDomainsVia" to base.copy(dns = base.dns.copy(resolveProxyDomainsVia = DnsTarget.REMOTE)),
            "dns.remote.protocol" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(protocol = DnsProtocol.UDP))),
            "dns.remote.host" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(host = "9.9.9.9"))),
            "dns.remote.port" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(port = 8443))),
            "dns.remote.path" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(path = "/dns"))),
            "dns.remote.detour" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(detour = com.yuybox.core.model.DnsDetour.DIRECT))),
            "dns.remote.serverName" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(serverName = "dns.example"))),
            "dns.remote.insecure" to base.copy(dns = base.dns.copy(remote = base.dns.remote.copy(insecure = true))),
            "dns.direct.host" to base.copy(dns = base.dns.copy(direct = base.dns.direct.copy(host = "8.8.8.8"))),
            "dns.rules" to base.copy(
                dns = base.dns.copy(
                    rules = listOf(
                        DnsRule(
                            id = "r1",
                            type = DnsRuleType.DOMAIN_SUFFIX,
                            value = "example.com",
                            target = DnsTarget.DIRECT,
                        ),
                    ),
                ),
            ),
        )
        for ((name, changed) in mutations) {
            assertNotEquals("sing-box TUN 指纹必须覆盖 $name", baseFp, TunFingerprint.singBox(changed))
        }

        // 不相关字段（主题/日志/测速）不得改变 TUN 指纹，避免误拒绝 reload
        val irrelevant = base.copy(logLevel = com.yuybox.core.model.LogLevel.DEBUG, testTimeoutMs = 9999)
        assertEquals(baseFp, TunFingerprint.singBox(irrelevant))
    }
}
