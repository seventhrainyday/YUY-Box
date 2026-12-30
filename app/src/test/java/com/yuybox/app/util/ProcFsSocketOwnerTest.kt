package com.yuybox.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProcFsSocketOwnerTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun tcpRereadsBothTablesOnlyWhenTheSynPortHasNotAppearedYet() {
        val tables = listOf(temp.newFile("tcp"), temp.newFile("tcp6"))
        val header = "sl local_address rem_address st\n"
        val row = "0: 0100007F:0050 0200007F:C350 02 0:0 00:0 0 10123 0 12345\n"
        val mapped = "0: 0000000000000000FFFF00000100007F:0050 0000000000000000FFFF00000200007F:C350 02 0:0 00:0 0 10124 0 12345\n"
        fun owner(protocol: Int = 6, wait: () -> Unit = { throw AssertionError("unexpected retry") }) =
            ProcFsSocketOwner.lookup(protocol, "127.0.0.1", 80, "127.0.0.2", 50000, tables, wait)

        tables.forEach { it.writeText(header) }
        assertNull(owner(17))
        var attempts = 0
        assertNull(owner { attempts++ })
        assertEquals(1, attempts)
        assertEquals(10124, owner { tables[1].appendText(mapped) })
        tables[0].appendText(row)
        assertNull(owner()) // two UIDs, including mapped IPv6
        tables[1].writeText(header)
        assertEquals(10123, owner()) // no cached UID
        for (invalid in listOf(row.replace("10123", "0"), row.replace("12345", "0"), row.replace("C350", "C351"))) {
            tables[0].writeText(header + invalid)
            assertNull(owner())
        }
        tables[0].writeText(header + row)
        tables[1].writeText(header + "truncated")
        assertNull(owner())
        tables[1].writeText("")
        assertNull(owner())
        tables[1].delete()
        assertNull(owner())
    }

    @Test
    fun parsesLittleEndianProcIpv4AddressAndPort() {
        val parsed = ProcFsSocketOwner.parseProcAddress("0100007F:0050")
        assertNotNull(parsed)
        assertEquals("127.0.0.1", java.net.InetAddress.getByAddress(parsed!!.address).hostAddress)
        assertEquals(80, parsed.port)
    }

    @Test
    fun tcpNeedsAnActiveUniqueOwnerAndTheOriginalPeer() {
        val entry = checkNotNull(ProcFsSocketOwner.parseProcNetLine(
            "0: 0100007F:0050 0200007F:C350 02 0:0 00:0 0 10123 0 12345",
        ))
        fun owner(vararg rows: ProcFsSocketOwner.ProcEntry) = ProcFsSocketOwner.uniqueOwner(
            6, byteArrayOf(127, 0, 0, 1), 80, byteArrayOf(127, 0, 0, 2), 50000, rows.toList(),
        )
        assertEquals(10123, owner(entry))
        assertNull(owner(entry, entry.copy(uid = 10124)))
        assertEquals(10124, owner(entry.copy(uid = 10124)))
        assertNull(owner(entry.copy(remote = entry.remote.copy(port = 9000))))
        assertNull(owner(entry.copy(remote = entry.local.copy(port = 50000))))
        assertNull(owner(entry.copy(inode = "0")))
        for (state in listOf(6, 10)) assertNull(owner(entry.copy(state = state)))
    }

    @Test
    fun unconnectedUdpAcceptsOnlyUnambiguousBindings() {
        val entry = checkNotNull(ProcFsSocketOwner.parseProcNetLine(
            "0: 00000000:0050 00000000:0000 07 0:0 00:0 0 10123 0 12345",
        ))
        fun owner(vararg rows: ProcFsSocketOwner.ProcEntry) = ProcFsSocketOwner.uniqueOwner(
            17, byteArrayOf(127, 0, 0, 1), 80, byteArrayOf(127, 0, 0, 2), 50000, rows.toList(),
        )
        assertEquals(10123, owner(entry))
        assertNull(owner(entry, entry.copy(uid = 10124)))
        assertNull(owner(entry.copy(uid = 0)))
        assertNull(owner(entry.copy(local = entry.local.copy(port = 81))))
        assertNull(owner(entry.copy(remote = entry.remote.copy(port = 53))))
        assertEquals(16, ProcFsSocketOwner.normalizeAddress(ByteArray(16).apply { this[15] = 1 }).size)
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
