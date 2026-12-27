package com.yuybox.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
