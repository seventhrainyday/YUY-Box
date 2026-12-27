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
    fun fullProcScanIsThrottledToAtMostFourPerSecond() {
        assertTrue(ProcFsSocketOwner.canScanNow(0L, 100L))
        assertTrue(ProcFsSocketOwner.canScanNow(1000L, 1250L))
        assertFalse(ProcFsSocketOwner.canScanNow(1000L, 1249L))
        // 系统时间回拨不能把全扫永久锁死
        assertTrue(ProcFsSocketOwner.canScanNow(1000L, 999L))
    }

    @Test
    fun throttleAndCacheConstantsMatchAudit() {
        assertEquals("全扫最短间隔必须保持 250ms（最坏 4 次/秒）", 250L, ProcFsSocketOwner.MIN_SCAN_INTERVAL_MS)
        assertEquals("owner 正/负缓存 TTL 必须保持 5 秒", 5_000L, ProcFsSocketOwner.CACHE_TTL_MS)
    }

    @Test
    fun positiveAndNegativeCacheEntriesExpireAfterFiveSeconds() {
        // 命中（正缓存）与未命中（负缓存）使用同一 TTL；时钟回拨视为过期。
        assertTrue(ProcFsSocketOwner.isCacheFresh(1_000L, 1_000L))
        assertTrue(ProcFsSocketOwner.isCacheFresh(1_000L, 5_999L))
        assertFalse(ProcFsSocketOwner.isCacheFresh(1_000L, 6_000L))
        assertFalse(ProcFsSocketOwner.isCacheFresh(1_000L, 999L))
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
