package com.yuybox.core.config

import com.yuybox.core.model.KernelEngine
import java.math.BigInteger

/**
 * FakeIP 段保护：识别用户 IP-CIDR 是否与 FakeIP 地址段重叠。
 *
 * 三内核 FakeIP 段：
 * - sing-box / Mihomo：IPv4 198.18.0.0/15；IPv6 fc00::/18（IPv6 开启时）
 * - Xray：IPv4 198.18.0.0/15；IPv6 2001:2::/48（IPv6 开启时）
 *
 * 解析只做纯字面量解析（绝不调用 InetAddress.getByName，避免对非法字符串触发真实 DNS 查询），
 * 支持裸 IP（按 /32 或 /128 处理）、IPv4-mapped IPv6（::ffff:198.18.0.1 视为 IPv4）与 invert 补集语义。
 */
object FakeIpRangeGuard {
    // 注意：这两个正则在 FAKE_V4 等静态初始化常量之前声明，否则 parseIpv4 在 <clinit> 中会读到 null。
    private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
    private val IPV6_CHARS_REGEX = Regex("""^[0-9a-fA-F:.]+$""")

    internal data class Net(val start: BigInteger, val end: BigInteger, val bits: Int)

    private val FAKE_V4 = parseCidr("198.18.0.0/15")!!
    private val FAKE_V6_SING_BOX = parseCidr("fc00::/18")!!
    private val FAKE_V6_XRAY = parseCidr("2001:2::/48")!!

    /** 兼容旧调用：三种内核的全部 FakeIP 段是否与 cidr 重叠。 */
    fun overlapsFakeIpRange(cidr: String): Boolean {
        val net = parseCidr(cidr) ?: return false
        return listOf(FAKE_V4, FAKE_V6_SING_BOX, FAKE_V6_XRAY).any { overlaps(net, it) }
    }

    /** 按当前内核（与 IPv6 是否开启）判断 cidr 是否与 FakeIP 段重叠。 */
    fun overlapsFakeIpRange(cidr: String, engine: KernelEngine, ipv6Enabled: Boolean = true): Boolean {
        val net = parseCidr(cidr) ?: return false
        return rangesFor(engine, ipv6Enabled).any { overlaps(net, it) }
    }

    /**
     * 规则是否与当前内核 FakeIP 段冲突：
     * - 仅在 FakeIP 开启时判断（FakeIP 关闭时用户 IP-CIDR 规则针对真实 IP）；
     * - 仅按当前内核的 FakeIP 段（不再跨内核段误报）；
     * - invert=true 时按补集语义：规则匹配的是 cidr 之外的所有地址，
     *   只要某个 FakeIP 段没有被 cidr 完全覆盖（或规则是另一地址族）即视为冲突。
     */
    fun conflictsWithFakeIpRange(
        cidr: String,
        engine: KernelEngine,
        fakeIpEnabled: Boolean,
        ipv6Enabled: Boolean = true,
        invert: Boolean = false,
    ): Boolean {
        if (!fakeIpEnabled) return false
        val net = parseCidr(cidr) ?: return false
        val ranges = rangesFor(engine, ipv6Enabled)
        return if (!invert) {
            ranges.any { overlaps(net, it) }
        } else {
            ranges.any { range ->
                if (range.bits != net.bits) {
                    true
                } else {
                    !(net.start <= range.start && range.end <= net.end)
                }
            }
        }
    }

    private fun rangesFor(engine: KernelEngine, ipv6Enabled: Boolean = true): List<Net> {
        val list = ArrayList<Net>(3)
        list += FAKE_V4
        if (ipv6Enabled) {
            when (engine) {
                KernelEngine.XRAY -> list += FAKE_V6_XRAY
                KernelEngine.SING_BOX, KernelEngine.MIHOMO -> list += FAKE_V6_SING_BOX
            }
        }
        return list
    }

    /** 纯字面量判断（不触发 DNS 解析）。 */
    fun isIpLiteral(raw: String): Boolean = literalBytes(raw) != null

    /** Match the same mapped-IPv4 semantics as CIDR validation, without DNS or network access. */
    fun literalBytes(input: String): ByteArray? {
        val value = input.trim().removeSurrounding("[", "]")
        return if (':' in value) parseIpv6(value)?.let { mappedIpv4(it) ?: it } else parseIpv4(value)
    }

    internal fun containsAddress(cidr: String, address: String): Boolean {
        val network = parseCidr(cidr) ?: return false
        val host = parseCidr(address) ?: return false
        return network.bits == host.bits && network.start <= host.start && host.end <= network.end
    }

    private fun overlaps(a: Net, b: Net): Boolean =
        a.bits == b.bits && a.start <= b.end && b.start <= a.end

    internal fun parseCidr(cidr: String): Net? {
        val text = cidr.trim()
        if (text.isEmpty()) return null
        val slash = text.indexOf('/')
        val hostRaw = if (slash >= 0) text.substring(0, slash).trim() else text.trim()
        val host = hostRaw.removeSurrounding("[", "]")
        val prefixRaw = if (slash >= 0) text.substring(slash + 1).trim() else null
        if (slash >= 0 && (prefixRaw.isNullOrEmpty() || text.indexOf('/', slash + 1) >= 0)) return null

        var prefix = prefixRaw?.toIntOrNull()
        if (prefixRaw != null && prefix == null) return null
        val bytes: ByteArray = if (host.contains(':')) {
            val v6 = parseIpv6(host) ?: return null
            val mapped = mappedIpv4(v6)
            if (mapped != null && (prefix == null || prefix >= 96)) {
                if (prefix != null) prefix -= 96
                mapped
            } else {
                v6
            }
        } else {
            parseIpv4(host) ?: return null
        }
        val bitCount = bytes.size * 8
        val effectivePrefix = prefix ?: bitCount
        if (effectivePrefix < 0 || effectivePrefix > bitCount) return null
        val start = BigInteger(1, bytes)
        val mask = if (effectivePrefix == 0) {
            BigInteger.ZERO
        } else {
            BigInteger.ONE.shiftLeft(effectivePrefix).subtract(BigInteger.ONE).shiftLeft(bitCount - effectivePrefix)
        }
        val network = start.and(mask)
        val end = network.or(BigInteger.ONE.shiftLeft(bitCount - effectivePrefix).subtract(BigInteger.ONE))
        return Net(network, end, bitCount)
    }

    private fun mappedIpv4(v6: ByteArray): ByteArray? {
        if (v6.size != 16) return null
        for (i in 0 until 10) if (v6[i].toInt() != 0) return null
        if ((v6[10].toInt() and 0xff) != 0xff || (v6[11].toInt() and 0xff) != 0xff) return null
        return byteArrayOf(v6[12], v6[13], v6[14], v6[15])
    }

    private fun parseIpv4(raw: String): ByteArray? {
        val text = raw.trim()
        if (!IPV4_REGEX.matches(text)) return null
        val parts = text.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.length > 1 && part.startsWith("0")) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            bytes[index] = value.toByte()
        }
        return bytes
    }

    private fun parseIpv6(raw: String): ByteArray? {
        val text = raw.trim()
        if (text.isEmpty() || !text.contains(':') || !IPV6_CHARS_REGEX.matches(text)) return null
        val parts = text.split("::")
        // A dotted IPv4 suffix occupies the final two groups, never the part before ::.
        if (parts.size > 2 || parts.size == 2 && '.' in parts.first()) return null
        val head = parseV6Groups(parts[0]) ?: return null
        val tail = if (parts.size == 2) parseV6Groups(parts[1]) ?: return null else emptyList()
        val groups: List<Int> = if (parts.size == 2) {
            if (head.size + tail.size > 7) return null
            head + List(8 - head.size - tail.size) { 0 } + tail
        } else {
            if (head.size != 8) return null
            head
        }
        val bytes = ByteArray(16)
        for ((index, group) in groups.withIndex()) {
            bytes[index * 2] = ((group shr 8) and 0xff).toByte()
            bytes[index * 2 + 1] = (group and 0xff).toByte()
        }
        return bytes
    }

    private fun parseV6Groups(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        val tokens = part.split(':')
        val out = ArrayList<Int>(tokens.size)
        for ((index, token) in tokens.withIndex()) {
            if (token.isEmpty()) return null
            if (token.contains('.')) {
                if (index != tokens.lastIndex) return null
                val v4 = parseIpv4(token) ?: return null
                out += ((v4[0].toInt() and 0xff) shl 8) or (v4[1].toInt() and 0xff)
                out += ((v4[2].toInt() and 0xff) shl 8) or (v4[3].toInt() and 0xff)
            } else {
                if (token.length > 4) return null
                if (token.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
                out += token.toInt(16)
            }
        }
        return out
    }

}
