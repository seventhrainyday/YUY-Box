package com.yuybox.app.util

import com.yuybox.app.util.ProcFsSocketOwner.Failure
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
    fun tcpRereadsBothTablesWhenTheSynPortHasNotAppearedYet() {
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
    fun mappedSynMustPublishItsActualLocalAddressWithoutChangingSocketOrOwner() {
        val files = listOf(temp.newFile("tcp"), temp.newFile("tcp6"))
        val header = "sl local_address rem_address st\n"
        val mapped = "0000000000000000FFFF00000100007F"
        val ready = "0: $mapped:0050 0000000000000000FFFF00000200007F:C350 02 0:0 00:0 0 10124 0 12345\n"
        val pending = ready.replace(mapped, "0".repeat(32))
        fun owner(before: String, after: String?, extra: String = ""): Int? {
            files.first().writeText(header)
            files.last().writeText(header + before)
            var waits = 0
            val result = ProcFsSocketOwner.lookup(6, "127.0.0.1", 80, "127.0.0.2", 50000, files, waitForSyn = {
                waits++
                files.first().writeText(header + extra)
                files.last().writeText(header + after)
            })
            assertEquals(if (after == null) 0 else 1, waits)
            return result
        }
        assertEquals(10124, owner(pending, ready))
        assertEquals(10124, owner(pending, ready.replace(" 02 ", " 01 ")))
        assertEquals(10124, owner(ready.replace(mapped, mapped.replace("0100007F", "00000000")), ready))
        assertNull(owner(pending, pending))
        assertNull(owner(pending, ""))
        assertNull(owner(pending, ready.replace("12345", "12346")))
        assertNull(owner(pending, ready.replace("10124", "10125")))
        assertNull(owner(pending, ready.replace("0100007F", "0300007F")))
        assertNull(owner(pending, ready.replace("C350", "C351")))
        assertNull(owner(pending, ready.replace("0200007F", "0300007F")))
        assertNull(owner(pending, ready.replace(" 02 ", " 06 ")))
        assertNull(owner(pending, ready + ready))
        assertNull(owner(pending, ready, "0: 0100007F:0050 0200007F:C350 02 0:0 00:0 0 10123 0 11111\n"))
        assertNull(owner(pending, ready, "damaged\n"))
        assertNull(owner(pending + pending, null))
        assertNull(owner(pending + ready.replace("10124", "10125"), null))
        assertNull(owner(pending.replace("10124", "0") + ready, null))
        assertNull(owner(pending.replace("0200007F", "0300007F"), null))
        assertNull(owner(pending.replace("C350", "C351"), null))
        assertNull(owner(pending.replace(" 02 ", " 01 "), null))
        assertNull(owner(pending.replace("10124", "0"), null))
        assertNull(owner(pending.replace("12345", "0"), null))
        assertNull(owner(ready.replace("0100007F", "0300007F"), null))
    }

    @Test
    fun malformedCompetingRowCannotHideAnOwnerInTheOtherTable() {
        val tables = listOf(temp.newFile("tcp"), temp.newFile("tcp6"))
        val header = "sl local_address rem_address st\n"
        val live = "0: 0100007F:0050 0200007F:C350 02 0:0 00:0 0 10123 0 54321\n"
        val competing = "0: 0000000000000000FFFF00000100007F:0050 0000000000000000FFFF00000200007F:C350 02 0:0 00:0 0 10124 0 12345\n"
        val failures = mutableListOf<Failure>()
        fun lookup() = ProcFsSocketOwner.lookup(6, "127.0.0.1", 80, "127.0.0.2", 50000, tables,
            waitForSyn = { throw AssertionError("unexpected retry") }, onFailure = { failures.add(it) })
        tables.first().writeText(header + live)
        for (malformed in listOf(
            competing.replace("12345", "truncated"), competing.replace("12345", "18446744073709551616"),
            competing.replace("12345", "+1"), competing.replace("10124", "-1"), competing.replace(" 02 ", " +2 "),
            competing.replace(":0050", ":10050"), competing.replace(":C350", ":+350"), competing.replace("0100007F", "-100007F"),
        )) {
            tables.last().writeText(header + malformed)
            assertNull(lookup())
            assertEquals(listOf(Failure.TABLE_FORMAT), failures)
            failures.clear()
        }
        tables.last().writeText(header + competing)
        assertNull(lookup())
        assertEquals(listOf(Failure.AMBIGUOUS), failures)
        failures.clear()
        tables.last().writeText(header + competing.replace("12345", "0"))
        assertEquals(10123, lookup())
        assertTrue(failures.isEmpty())
    }

    @Test
    fun failureCategoriesDistinguishMissingSocketFromClosedInvalidOrUnreadableRows() {
        val tables = listOf(temp.newFile("tcp"), temp.newFile("tcp6"))
        val header = "sl local_address rem_address st\n"
        val row = "0: 0100007F:0050 0200007F:C350 02 0:0 00:0 0 10123 0 12345\n"
        fun rejected(reason: Failure) {
            val failures = mutableListOf<Failure>()
            assertNull(ProcFsSocketOwner.lookup(6, "127.0.0.1", 80, "127.0.0.2", 50000, tables,
                waitForSyn = {}, onFailure = { failures.add(it) }))
            assertEquals(listOf(reason), failures)
        }
        tables.forEach { it.writeText(header) }
        rejected(Failure.PORT_ABSENT)
        tables.first().appendText(row.replace("12345", "0"))
        rejected(Failure.NO_LIVE_MATCH)
        tables.first().writeText(header + row.replace("10123", "0"))
        rejected(Failure.INVALID_UID)
        tables.first().writeText(header)
        tables.last().writeText(header + "0: " + "0".repeat(32) + ":0050 0000000000000000FFFF00000200007F:C350 02 0:0 00:0 0 10123 0 12345\n")
        val failures = mutableListOf<Failure>()
        assertNull(ProcFsSocketOwner.lookup(6, "127.0.0.1", 80, "127.0.0.2", 50000, tables,
            waitForSyn = { tables.last().writeText(header) }, onFailure = { failures.add(it) }))
        assertEquals(listOf(Failure.SYN_CHANGED), failures)
        tables.last().delete()
        rejected(Failure.TABLE_READ)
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
        assertNull(owner(entry.copy(inode = 0uL)))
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
        assertEquals(12345uL, entry.inode)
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
