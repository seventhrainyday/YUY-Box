package com.yuybox.app.system

import com.yuybox.app.engine.mihomo.MihomoSession
import com.yuybox.app.engine.tunFingerprint
import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.LogRateLimitGate
import com.yuybox.app.service.ServiceEventMapper
import com.yuybox.app.service.isFakeIpMissingLog
import com.yuybox.core.config.resolvedIpv6
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

/**
 * E/F/G 审计回归：
 * - E：Mihomo GLOBAL/finalTag 分组生成已有 core-config 金测试覆盖，这里不重复生成器断言；
 *   仅保留与服务层/settings/日志契约相关的审计用例。
 * - F：procfs 限频与缓存常量、FakeIP missing 日志限频。
 * - G：IPv6 AUTO 地址判定、默认 ENABLED 不变、ActiveMeta 固化 configured/effective、
 *   服务把 effective 应用到 TUN 后与对应实际模式一致、reload 改 IPv6 时 TUN 指纹变化会被拒绝。
 */
class EfgAuditTest {
    private fun address(value: String): InetAddress = InetAddress.getByName(value)

    @Test
    fun efgAutoIpv6DetectionOnlyAcceptsGlobalUnicastAddresses() {
        assertTrue(ConnectionManager.isGlobalIpv6Address(address("2001:4860:4860::8888")))
        assertTrue(ConnectionManager.isGlobalIpv6Address(address("2400:cb00:2048:1::c629:d7a2")))
        // ULA：家用路由器 fd00:: 与本应用 TUN 自用的 fdfe:: 都不是全局 IPv6
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("fd00::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("fdfe:dcba:9876::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("fe80::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("ff02::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("::")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("::ffff:192.0.2.1")))
        // IPv4 永远不算 IPv6 能力
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("223.5.5.5")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("2001:db8::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("3fff:fff::1")))
        assertFalse(ConnectionManager.isGlobalIpv6Address(address("2001:2::1")))
    }

    @Test
    fun autoRequiresDefaultRouteAndUsableAddressTogether() {
        val global = listOf(address("2001:4860:4860::8888"))
        assertFalse(ConnectionManager.supportsAutoIpv6(global, false))
        assertFalse(ConnectionManager.supportsAutoIpv6(listOf(address("2001:db8::1")), true))
        assertTrue(ConnectionManager.supportsAutoIpv6(global, true))
    }

    @Test
    fun efgDefaultIpv6EnabledBehaviorIsUnchangedAndAutoResolvesByNetwork() {
        // 默认值保持 ENABLED：AUTO 只对显式选择 AUTO 的用户生效，默认实际行为不变。
        val defaults = AppSettings()
        assertEquals(Ipv6Mode.ENABLED, defaults.ipv6Mode)
        assertEquals(defaults, defaults.resolvedIpv6(false))
        assertEquals(Ipv6Mode.ENABLED, defaults.resolvedIpv6(true).ipv6Mode)

        val auto = AppSettings(ipv6Mode = Ipv6Mode.AUTO)
        assertEquals(Ipv6Mode.ENABLED, auto.resolvedIpv6(true).ipv6Mode)
        assertEquals(Ipv6Mode.DISABLED, auto.resolvedIpv6(false).ipv6Mode)
        // 旧 PROXY_ONLY 只做兼容，不受 AUTO 解析影响
        assertEquals(
            Ipv6Mode.PROXY_ONLY,
            AppSettings(ipv6Mode = Ipv6Mode.PROXY_ONLY).resolvedIpv6(false).ipv6Mode,
        )
    }

    @Test
    fun efgAutoResolvedSettingsProduceTheSameTunAsTheEffectiveMode() {
        val autoOff = AppSettings(ipv6Mode = Ipv6Mode.AUTO).resolvedIpv6(false)
        val autoOn = AppSettings(ipv6Mode = Ipv6Mode.AUTO).resolvedIpv6(true)
        val off = AppSettings(ipv6Mode = Ipv6Mode.DISABLED)
        val on = AppSettings(ipv6Mode = Ipv6Mode.ENABLED)
        val disabledFp = MihomoSession.buildTunRequest(off)!!.tunFingerprint()
        val enabledFp = MihomoSession.buildTunRequest(on)!!.tunFingerprint()
        assertEquals(disabledFp, MihomoSession.buildTunRequest(autoOff)!!.tunFingerprint())
        assertEquals(enabledFp, MihomoSession.buildTunRequest(autoOn)!!.tunFingerprint())
        assertNotEquals(
            "IPv6 开/关切换后 TUN 参数指纹必须变化，reload 才会明确拒绝并要求重连",
            enabledFp,
            disabledFp,
        )
    }

    @Test
    fun efgActiveMetaPersistsConfiguredAndEffectiveIpv6AndKeepsLegacyNull() {
        val meta = ActiveMeta(
            finalTag = "p_x",
            configuredIpv6Mode = "AUTO",
            effectiveIpv6Mode = "DISABLED",
        )
        val decoded = AppJson.decodeFromString(
            ActiveMeta.serializer(),
            AppJson.encodeToString(ActiveMeta.serializer(), meta),
        )
        assertEquals("AUTO", decoded.configuredIpv6Mode)
        assertEquals("DISABLED", decoded.effectiveIpv6Mode)
        assertNull(ActiveMeta.validate(decoded))

        // 旧 meta 没有这两个字段：解码为 null，由服务端回退到当前 settings
        val legacy = AppJson.decodeFromString(ActiveMeta.serializer(), """{"finalTag":"p_x"}""")
        assertNull(legacy.configuredIpv6Mode)
        assertNull(legacy.effectiveIpv6Mode)
    }

    @Test
    fun efgFakeIpMissingLogPredicateMatchesCrossKernelFailuresOnly() {
        assertTrue(isFakeIpMissingLog("fakeip record not found"))
        assertTrue(isFakeIpMissingLog("fake dns record missing"))
        assertTrue(isFakeIpMissingLog("fakeip mapping missing for example.com"))
        assertTrue(isFakeIpMissingLog("FAKE-IP: no record for 198.18.0.1"))
        assertTrue(isFakeIpMissingLog("dns: fakeip lookup not found"))
        assertFalse(isFakeIpMissingLog("fakeip server started"))
        assertFalse(isFakeIpMissingLog("sing-box started: source=ACTION_START"))
        assertFalse(isFakeIpMissingLog("dns: upstream timeout"))
    }

    @Test
    fun efgFakeIpMissingLogsAreRateLimitedToFiveSecondsWithSuppressedCount() {
        assertEquals(5_000L, ServiceEventMapper.FAKEIP_MISSING_LOG_INTERVAL_MS)
        val gate = LogRateLimitGate(ServiceEventMapper.FAKEIP_MISSING_LOG_INTERVAL_MS)

        val first = gate.check(1_000L)
        assertTrue(first.allowed)
        assertEquals(0, first.suppressed)

        assertFalse(gate.check(1_001L).allowed)
        assertFalse(gate.check(5_999L).allowed)

        val next = gate.check(6_000L)
        assertTrue(next.allowed)
        assertEquals("5 秒窗口内被抑制的 2 条应在下次放行时计数", 2, next.suppressed)

        // 窗口内无新日志时下次放行不带 suppressed
        val clean = gate.check(11_000L)
        assertTrue(clean.allowed)
        assertEquals(0, clean.suppressed)
    }
}
