package com.yuybox.app.system

import com.yuybox.core.config.FakeIpRangeGuard
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/** Read a verified GeoSiteList or GeoIPList once per batch without resolving any names. */
internal object RoutingDat {
    fun match(file: File, ip: Boolean, tags: Set<String>, targets: List<String>): Map<String, Map<String, Boolean?>> {
        if (targets.isEmpty()) return emptyMap()
        require(targets.size <= 512 && targets.all { it.length in 1..253 && FakeIpRangeGuard.isIpLiteral(it) == ip })
        val kind = if (ip) "geoip-" else "geosite-"
        val requested = tags.filter { it.startsWith(kind) }.groupBy {
            val code = it.removePrefix(kind)
            if (ip) code else code.substringBefore('@')
        }
        if (requested.isEmpty()) return emptyMap()
        val addresses = if (ip) targets.associateWith { requireNotNull(FakeIpRangeGuard.literalBytes(it)) } else emptyMap()
        val results = mutableMapOf<String, Map<String, Boolean?>>()
        file.inputStream().channel.use { channel ->
            val size = channel.size()
            require(size in 1L..64L * 1024 * 1024)
            val list = channel.map(FileChannel.MapMode.READ_ONLY, 0, size)
            while (list.hasRemaining()) {
                require(list.number() == 10)
                val entry = list.message()
                require(entry.number() == 10)
                val name = entry.string(64).lowercase(Locale.ROOT)
                for (tag in requested[name].orEmpty()) {
                    require(tag !in results)
                    val filter = if (ip) emptyList() else tag.split('@').drop(1)
                    val matches = targets.associateWithTo(linkedMapOf<String, Boolean?>()) { false }
                    val reader = entry.duplicate()
                    var count = 0
                    while (reader.hasRemaining()) {
                        require(reader.number() == 18)
                        val item = reader.message()
                        if (ip) item.cidr(addresses, matches) else if (!item.domain(filter, matches)) continue
                        count++
                    }
                    if (count > 0) results[tag] = matches
                }
            }
        }
        return results
    }

    private fun ByteBuffer.domain(filter: List<String>, matches: MutableMap<String, Boolean?>): Boolean {
        var type = 0
        var value: String? = null
        val attrs = if (filter.isEmpty()) null else mutableSetOf<String>()
        while (hasRemaining()) {
            when (number()) {
                8 -> type = number()
                18 -> value = string(4096)
                26 -> {
                    val attr = message()
                    if (attrs != null) {
                        require(attr.number() == 10)
                        attrs.add(attr.string(64).lowercase(Locale.ROOT))
                    }
                }
                else -> error("Invalid domain")
            }
        }
        // Xray and Mihomo both require every literal attribute key. For example @!cn
        // selects records explicitly marked !cn, not every record that lacks @cn.
        if (attrs != null && !attrs.containsAll(filter)) return false
        val raw = requireNotNull(value).also { require(it.isNotEmpty()) }
        val pattern = if (type == 1) geoDomainRegex(raw) else null
        val text = if (type == 1) raw else raw.lowercase(Locale.ROOT)
        for (entry in matches.entries) {
            if (entry.value == true) continue
            val host = entry.key
            val verdict = when (type) {
                0 -> text in host
                1 -> pattern?.containsMatchIn(host)
                2 -> host == text || (host.endsWith(text) && host.getOrNull(host.length - text.length - 1) == '.')
                3 -> host == text
                else -> null
            }
            // Unsupported expressions block only negative conclusions. A later positive is decisive.
            if (verdict != false) entry.setValue(verdict)
        }
        return true
    }

    private fun ByteBuffer.cidr(addresses: Map<String, ByteArray>, matches: MutableMap<String, Boolean?>) {
        require(number() == 10)
        val bytes = message()
        val size = bytes.remaining()
        require(size == 4 || size == 16)
        val bits = if (hasRemaining()) { require(number() == 16); number() } else 0
        require(!hasRemaining() && bits in 0..size * 8)
        for ((host, address) in addresses) {
            if (address.size != size || matches[host] == true) continue
            val full = bits / 8
            if ((0 until full).any { bytes[it] != address[it] }) continue
            val extra = bits % 8
            if (extra == 0 || ((bytes[full].toInt() xor address[full].toInt()) and (255 shl (8 - extra))) == 0) {
                matches[host] = true
            }
        }
    }

    private fun ByteBuffer.number(): Int {
        var result = 0
        for (shift in 0..28 step 7) {
            val part = get().toInt() and 255
            require(shift != 28 || part <= 7)
            result = result or ((part and 127) shl shift)
            if (part < 128) return result
        }
        error("Invalid varint")
    }

    private fun ByteBuffer.message(): ByteBuffer {
        val length = number()
        require(length in 1..remaining())
        val content = slice().apply { limit(length) }
        position(position() + length)
        return content
    }

    private fun ByteBuffer.string(max: Int): String {
        val value = message()
        require(value.remaining() <= max)
        return ByteArray(value.remaining()).also { value.get(it) }.decodeToString(throwOnInvalidSequence = true)
    }
}
