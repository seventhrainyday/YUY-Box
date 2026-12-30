package com.yuybox.app.system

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

    private fun codes(input: DataInputStream, size: Int): Set<String>? {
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
        try {
            while (remaining > 0) {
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
                            if (input.skipBytes(count) != count) return null
                            hasContent = true
                        }
                        else -> return null
                    }
                    remaining -= count
                }
                if (code == null || code.isBlank() || !seen.add(code) || seen.size > 100_000) return null
                if (hasContent) populated.add(code)
            }
            return populated.takeIf { it.isNotEmpty() && input.read() == -1 }
        } catch (_: IOException) {
            return null
        }
    }
}
