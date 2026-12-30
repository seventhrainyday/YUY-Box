package com.yuybox.app.service

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LanDnsNetworkPolicyTest {
    private fun candidate(vararg servers: String, active: Boolean = false, vpn: Boolean = false,
        validated: Boolean = true, local: Boolean = true, internet: Boolean = true) =
        LanDnsNetworkPolicy.Candidate(active, vpn, internet, validated, local,
            servers.map { InetAddress.getByName(it) })

    @Test fun activeVpnResolverIsExcludedAndWifiDoesNotMergeCellularDns() {
        assertEquals(listOf("192.168.10.1"), LanDnsNetworkPolicy.select(listOf(
            candidate("172.19.0.2", active = true, vpn = true),
            candidate("10.1.1.1", local = false),
            candidate("192.168.10.1"),
        )))
    }

    @Test fun publicLoopbackLinkLocalAndFakeIpResolversAreNeverUsed() {
        assertTrue(LanDnsNetworkPolicy.select(listOf(candidate(
            "223.5.5.5", "1.1.1.1", "127.0.0.1", "169.254.1.1",
            "198.18.0.1", "2001:db8::53", "::1", "fe80::1",
        ))).isEmpty())
    }

    @Test fun activePhysicalNetworkWinsAndDoesNotBorrowAnotherNetworksResolver() {
        assertTrue(LanDnsNetworkPolicy.select(listOf(
            candidate("1.1.1.1", active = true, local = false),
            candidate("192.168.1.1"),
        )).isEmpty())
    }

    @Test fun privateResolverAddressesArePreservedAndDeduplicated() {
        val servers = LanDnsNetworkPolicy.select(listOf(candidate(
            "10.0.0.53", "172.16.0.53", "192.168.1.53", "fd00::53", "10.0.0.53",
        )))
        assertEquals(4, servers.size)
        assertTrue(servers.map { InetAddress.getByName(it) }.contains(InetAddress.getByName("fd00::53")))
    }

    @Test fun absentOrIneligibleNetworkReturnsNoResolver() {
        assertTrue(LanDnsNetworkPolicy.select(emptyList()).isEmpty())
        assertTrue(LanDnsNetworkPolicy.select(listOf(
            candidate("10.0.0.53", vpn = true), candidate("192.168.1.1", internet = false),
        )).isEmpty())
    }
}
