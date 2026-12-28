package com.yuybox.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcFsSocketOwnerTest {
    @Test
    fun parsesLittleEndianProcIpv4AddressAndPort() {
        val parsed = ProcFsSocketOwner.parseProcAddress("0100007F:0050")
        assertNotNull(parsed)
        assertEquals("127.0.0.1", java.net.InetAddress.getByAddress(parsed!!.address).hostAddress)
        assertEquals(80, parsed.port)
    }

    @Test
    fun positiveCacheEntryExpiresAfterFiveSeconds() {
        // 只有命中（正缓存）进缓存；未命中不缓存，避免漏命中被放大。时钟回拨视为过期。
        assertEquals(5_000L, ProcFsSocketOwner.CACHE_TTL_MS)
        assertTrue(ProcFsSocketOwner.isCacheFresh(1_000L, 1_000L))
        assertTrue(ProcFsSocketOwner.isCacheFresh(1_000L, 5_999L))
        assertFalse(ProcFsSocketOwner.isCacheFresh(1_000L, 6_000L))
        assertFalse(ProcFsSocketOwner.isCacheFresh(1_000L, 999L))
    }

    @Test
    fun parsesUidColumnDirectlyFromProcNetLine() {
        // /proc/net/tcp 行：local 0100007F:0050 remote 00000000:0000 state 0A uid 10123 inode 12345
        val entry = ProcFsSocketOwner.parseProcNetLine(
            "   0: 0100007F:0050 0100007F:C350 01 00000000:00000000 00:00000000 00000000  10123        0 12345 1 0000000000000000 100 0 0 10 0",
        )
        assertNotNull(entry)
        assertEquals(10123, entry!!.uid)
        assertEquals(80, entry.local.port)
        assertEquals(0x01, entry.state)
        assertEquals("12345", entry.inode)
        // 非 socket 行/格式错误返回 null
        assertNull(ProcFsSocketOwner.parseProcNetLine("garbage"))
    }

    @Test
    fun normalizesIpv4MappedIpv6AddressToFourBytes() {
        // ::ffff:127.0.0.1（proc tcp6 的映射地址）必须归一化为 4 字节 IPv4，才能和 TUN 传入的 IPv4 源地址匹配。
        val mapped = ByteArray(16).apply {
            this[10] = 0xFF.toByte(); this[11] = 0xFF.toByte()
            this[12] = 127; this[13] = 0; this[14] = 0; this[15] = 1
        }
        val normalized = ProcFsSocketOwner.normalizeAddress(mapped)
        assertEquals(4, normalized.size)
        assertEquals("127.0.0.1", java.net.InetAddress.getByAddress(normalized).hostAddress)
        // 普通 IPv6 地址保持不变
        val v6 = ByteArray(16).apply { this[0] = 0x20; this[1] = 0x01; this[15] = 1 }
        assertEquals(16, ProcFsSocketOwner.normalizeAddress(v6).size)
    }

    @Test
    fun parsesProcIpv6WordsAndRejectsMalformed() {
        val parsed = ProcFsSocketOwner.parseProcAddress("00000000000000000000000000000001:01BB")
        assertNotNull(parsed)
        assertEquals(443, parsed!!.port)
        assertEquals(16, parsed.address.size)
        assertNull(ProcFsSocketOwner.parseProcAddress("not-an-address"))
    }
}
