package com.yuybox.app.system

import com.yuybox.core.model.RuleValues
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.Locale

/** Read the GeoSiteList / GeoIPList envelope and skip domain or CIDR payloads in place.
 * A code without any entries cannot be offered as a usable routing category. */
internal object GeoDataFormat {
    fun isValidDat(bytes: ByteArray, requiredCode: String? = null): Boolean {
        val codes = codes(DataInputStream(bytes.inputStream()), bytes.size) ?: return false
        return requiredCode == null || requiredCode.lowercase(Locale.ROOT) in codes
    }

    fun codes(file: File): Set<String>? {
        val length = file.length()
        if (length !in 1L..64L * 1024 * 1024) return null
        return DataInputStream(file.inputStream().buffered(64 * 1024)).use { codes(it, length.toInt()) }
    }

    /** GeoSiteList is a sequence of field-1 records. Preserve the original field tag, length
     * and payload so a single record can be appended without decoding or rewriting the rest. */
    fun gfwEntry(bytes: ByteArray): ByteArray? {
        var range: IntRange? = null
        codes(DataInputStream(bytes.inputStream()), bytes.size) { start, end ->
            range = start until end
        } ?: return null // Even trailing damage or a later duplicate invalidates the whole source.
        return range?.let { bytes.copyOfRange(it.first, it.last + 1) }
    }

    private fun codes(
        input: DataInputStream, size: Int, onGfwEntry: ((Int, Int) -> Unit)? = null,
    ): Set<String>? {
        var remaining = size
        fun number(): Int {
            var result = 0
            for (shift in 0..28 step 7) {
                if (remaining <= 0) return -1
                val byte = input.readUnsignedByte()
                remaining--
                if (shift == 28 && byte > 7) return -1
                result = result or ((byte and 127) shl shift)
                if (byte < 128) return result
            }
            return -1
        }
        val populated = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        // MetaCubeX GFW is a list of RootDomain records. A GeoIP/CIDR with a GFW label,
        // an empty domain, or a different predicate must not silently change the template.
        fun readGfwDomain(end: Int): Boolean {
            if (number() != 8 || number() != 2 || number() != 18) return false
            val length = number()
            if (length !in 1..253 || remaining - length != end) return false
            val value = ByteArray(length)
            input.readFully(value)
            remaining -= length
            val host = String(value, Charsets.US_ASCII)
            return '.' in host && '*' !in host && host == host.trim() && RuleValues.isValidDomain(host)
        }
        try {
            while (remaining > 0) {
                val start = size - remaining
                if (number() != 10) return null // repeated entry = 1, length-delimited
                val length = number()
                if (length !in 1..remaining) return null
                val end = remaining - length
                var code: String? = null
                var hasContent = false
                while (remaining > end) {
                    val tag = number()
                    val count = number()
                    if (count <= 0 || count > remaining - end) return null
                    when (tag) {
                        10 -> {
                            if (code != null || count > 64) return null
                            val text = ByteArray(count)
                            input.readFully(text)
                            code = String(text, Charsets.UTF_8).lowercase(Locale.ROOT)
                        }
                        18 -> {
                            if (onGfwEntry != null && code == null) return null
                            hasContent = true
                            if (onGfwEntry != null && code == "gfw") {
                                if (!readGfwDomain(remaining - count)) return null
                                continue
                            }
                            if (input.skipBytes(count) != count) return null
                        }
                        else -> return null
                    }
                    remaining -= count
                }
                if (code == null || code.isBlank() || !seen.add(code) || seen.size > 100_000) return null
                if (hasContent) {
                    populated.add(code)
                    if (code == "gfw") onGfwEntry?.invoke(start, size - end)
                }
            }
            return populated.takeIf { it.isNotEmpty() && input.read() == -1 }
        } catch (_: IOException) {
            return null
        }
    }
}
