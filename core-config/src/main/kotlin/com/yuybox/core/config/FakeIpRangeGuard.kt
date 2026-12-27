package com.yuybox.core.config

import java.math.BigInteger
import java.net.InetAddress

/**
 * FakeIP 段保护：识别用户 IP-CIDR 是否与 FakeIP 地址段重叠。
 * 三内核 FakeIP 段：IPv4 198.18.0.0/15；IPv6 fc00::/18（sing-box）、2001:2::/48（Xray）。
 */
object FakeIpRangeGuard {
    private data class Net(val start: BigInteger, val end: BigInteger, val v6: Boolean)

    private val FAKE_RANGES = listOf("198.18.0.0/15", "fc00::/18", "2001:2::/48").mapNotNull(::parse)

    fun overlapsFakeIpRange(cidr: String): Boolean {
        val net = parse(cidr.trim()) ?: return false
        return FAKE_RANGES.any { it.v6 == net.v6 && net.start <= it.end && it.start <= net.end }
    }

    private fun parse(cidr: String): Net? {
        val parts = cidr.split('/')
        if (parts.size != 2) return null
        val host = parts[0].trim()
        val prefix = parts[1].toIntOrNull() ?: return null
        val isV6 = host.contains(':')
        if (!isV6 && !host.contains('.')) return null
        val bytes = runCatching { InetAddress.getByName(host).address }.getOrNull() ?: return null
        if (bytes.size * 8 != if (isV6) 128 else 32) return null
        if (prefix < 0 || prefix > bytes.size * 8) return null
        val start = BigInteger(1, bytes)
        val bits = bytes.size * 8
        val mask = if (prefix == 0) BigInteger.ZERO else BigInteger.ONE.shiftLeft(prefix).subtract(BigInteger.ONE)
            .shiftLeft(bits - prefix)
        val network = start.and(mask)
        val end = network.or(BigInteger.ONE.shiftLeft(bits - prefix).subtract(BigInteger.ONE))
        return Net(network, end, isV6)
    }
}
