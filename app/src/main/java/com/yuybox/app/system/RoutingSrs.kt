package com.yuybox.app.system

import com.yuybox.core.config.FakeIpRangeGuard
import com.yuybox.core.config.RoutingDiagnostics
import com.yuybox.core.model.RuleValues
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.InflaterInputStream

internal fun geoDomainRegex(raw: String): Regex? = RoutingDiagnostics.compileRegex(raw)

/** Read the installed GeoSite / GeoIP subset of sing-box common/srs without loading another Go runtime. */
internal object RoutingSrs {
    // Bound allocation and expansion independently of the compressed file's size and its claimed counts.
    private const val MAX_LABELS = 2_000_000
    private const val MAX_EXPANDED = 16 * 1024 * 1024
    private const val DOMAIN = 2
    private const val KEYWORD = 3
    private const val REGEX = 4
    private const val IP_SET = 6
    private const val END = 255

    private const val MAX_COMPRESSED = 32 * 1024 * 1024

    /** The cache and diagnostics use the same bounded decoder. An empty query set still validates
     * every trie, regular expression and range, including the final checksum and end of input. */
    fun validate(bytes: ByteArray, ip: Boolean): Boolean {
        if (bytes.size !in 12..MAX_COMPRESSED) return false
        return try {
            read(bytes.inputStream(), ip)
            true
        } catch (_: IOException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    /** Caller supplies normalized hosts, grouped by kind. Never interpret an incomplete read as a miss. */
    fun match(file: File, targets: List<String>): Map<String, Boolean?> {
        val hosts = targets.distinct()
        if (hosts.isEmpty()) return emptyMap()
        val found = try {
            require(file.isFile && file.length() in 12L..MAX_COMPRESSED.toLong())
            require(hosts.size <= 512 && hosts.all { it.length in 1..253 })
            file.inputStream().buffered().use { read(it, FakeIpRangeGuard.isIpLiteral(hosts.first()), hosts) }
        } catch (_: IOException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
        return hosts.indices.associate { hosts[it] to found?.get(it) }
    }

    private fun read(source: InputStream, ip: Boolean, hosts: List<String> = emptyList()): BooleanArray {
        require(source.read() == 83 && source.read() == 82 && source.read() == 83 && source.read() in 1..5)
        val addresses = hosts.map { target ->
            val address = FakeIpRangeGuard.literalBytes(target)
            require((address != null) == ip)
            // sing-box passes netip.ParseAddr through to IPSet.Contains without Unmap().
            if (address?.size == 4 && ':' in target) ByteArray(10) + byteArrayOf(-1, -1) + address else address
        }
        val sortedIps = if (ip) addresses.indices.sortedWith { a, b -> compare(addresses[a]!!, addresses[b]!!) } else emptyList()
        val found = BooleanArray(hosts.size)
        Payload(source).use { stream ->
            val input = DataInputStream(stream.buffered())
            var textBudget = 4096
            repeat(input.count(256)) {
                // Other rule kinds (logical expressions, port, source, etc.) need more metadata.
                require(input.readUnsignedByte() == 0)
                val matches = BooleanArray(hosts.size)
                val seen = mutableSetOf<Int>()
                while (true) {
                    val kind = input.readUnsignedByte()
                    if (kind == END) break
                    require(seen.add(kind) && (kind == IP_SET) == ip)
                    when (kind) {
                        DOMAIN -> {
                            val trie = DomainTrie(input)
                            hosts.forEachIndexed { index, host -> if (!matches[index]) matches[index] = trie.contains(host) }
                        }
                        KEYWORD, REGEX -> {
                            val size = input.count(textBudget)
                            textBudget -= size
                            repeat(size) expression@{
                                val bytes = ByteArray(input.count(256)).also(input::readFully)
                                require(bytes.all { it.toInt() in 32..126 })
                                val text = String(bytes, Charsets.US_ASCII)
                                require(text.isNotBlank())
                                // A valid native pattern can exceed the much smaller subset that
                                // we are willing to evaluate with a backtracking JVM matcher.
                                if (kind == REGEX && hosts.isEmpty()) {
                                    require(RuleValues.regexError(text) == null)
                                    return@expression
                                }
                                val regex = if (kind == REGEX) requireNotNull(geoDomainRegex(text)) else null
                                hosts.forEachIndexed { index, host ->
                                    if (!matches[index]) matches[index] = regex?.containsMatchIn(host) ?: host.contains(text)
                                }
                            }
                        }
                        IP_SET -> input.ipRanges(addresses, sortedIps, matches)
                        else -> throw IllegalArgumentException()
                    }
                }
                require(seen.isNotEmpty())
                val invert = input.readUnsignedByte().also { require(it <= 1) } == 1
                for (index in hosts.indices) found[index] = found[index] || (matches[index] != invert)
            }
            // Force checksum validation even after every target matched the first rule.
            require(input.read() == -1 && stream.complete())
        }
        return found
    }

    private class Payload(private val source: InputStream) : InflaterInputStream(source) {
        private var remaining = MAX_EXPANDED
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = super.read(buffer, offset, length)
            if (n > 0) remaining -= n
            require(remaining >= 0)
            return n
        }
        fun complete(): Boolean = inf.finished() && inf.remaining == 0 && source.read() == -1
    }

    /** Lengths are unsigned varints except the IP range count. Reject oversized and overlong encodings. */
    private fun DataInputStream.count(limit: Int): Int {
        var value = 0
        for (shift in 0..21 step 7) {
            val octet = readUnsignedByte()
            value = value or ((octet and 127) shl shift)
            require(value <= limit)
            if (octet < 128) {
                require(value > 0 && octet != 0)
                return value
            }
        }
        throw IllegalArgumentException()
    }

    private fun compare(a: ByteArray, b: ByteArray): Int {
        if (a.size != b.size) return a.size - b.size
        for (i in a.indices) if (a[i] != b[i]) return (a[i].toInt() and 255) - (b[i].toInt() and 255)
        return 0
    }

    private fun DataInputStream.ipRanges(addresses: List<ByteArray?>, order: List<Int>, matches: BooleanArray) {
        require(readUnsignedByte() == 1)
        val ranges = readLong().also { require(it in 1..500_000L) }.toInt()
        fun endpoint(): ByteArray {
            val size = count(16)
            require(size == 4 || size == 16)
            return ByteArray(size).also(::readFully)
        }
        // IPSet serializes disjoint inclusive ranges in network order. Merge the sorted queries in one pass.
        var previous = ByteArray(0)
        var next = 0
        repeat(ranges) {
            val start = endpoint()
            val end = endpoint()
            require(start.size == end.size && compare(previous, start) < 0 && compare(start, end) <= 0)
            previous = end
            while (next < order.size) {
                val index = order[next]
                val ip = addresses[index]!!
                if (compare(ip, end) > 0) break
                matches[index] = compare(ip, start) >= 0
                next++
            }
        }
    }

    private fun LongArray.bit(index: Int): Boolean = (this[index / 64] and (1L shl (index % 64))) != 0L

    /** sing/common/domain stores the reversed keys breadth first. Each 0 bit adds a labelled child,
     * and each 1 terminates one node's child list. Index those lists once for the entire batch. */
    private class DomainTrie(input: DataInputStream) {
        private val leaves: LongArray
        private val labels: ByteArray
        private val first: IntArray

        init {
            require(input.readUnsignedByte() == 0)
            leaves = LongArray(input.count(MAX_LABELS / 64 + 1)) { input.readLong() }
            val bitmap = LongArray(input.count(MAX_LABELS / 32 + 1)) { input.readLong() }
            labels = ByteArray(input.count(MAX_LABELS)).also(input::readFully)
            val nodes = labels.size + 1
            require(leaves.size == (nodes + 63) / 64 && bitmap.size == (2 * nodes - 1 + 63) / 64)
            require(!leaves.bit(0))
            first = IntArray(nodes + 1)
            var edge = 0
            for (node in 0 until nodes) {
                require(node <= edge)
                var last = -1
                while (!bitmap.bit(node + edge)) {
                    require(edge < labels.size)
                    val label = labels[edge++].toInt() and 255
                    require(label > last && (label >= 32 || label == 10 || label == 13))
                    last = label
                }
                first[node + 1] = edge
                require(edge != first[node] || leaves.bit(node))
                if (node > 0 && (labels[node - 1].toInt() and 255) < 32) {
                    require(edge == first[node] && node > first[1])
                }
            }
            require(edge == labels.size)
            for (bit in nodes + edge until bitmap.size * 64) require(!bitmap.bit(bit))
            for (bit in nodes until leaves.size * 64) require(!leaves.bit(bit))
        }

        fun contains(host: String): Boolean {
            var node = 0
            for (i in host.indices.reversed()) {
                var child = -1
                for (edge in first[node] until first[node + 1]) {
                    when (labels[edge].toInt()) {
                        13 -> return true // subdomain-only suffix with leading dot
                        10 -> if (host[i] == '.' && leaves.bit(edge + 1)) return true // suffix including root
                        host[i].code -> child = edge + 1
                    }
                }
                if (child < 0) return false
                node = child
            }
            if (leaves.bit(node)) return true
            for (edge in first[node] until first[node + 1]) {
                if (labels[edge].toInt() == 10 || labels[edge].toInt() == 13) return true
            }
            return false
        }
    }
}
