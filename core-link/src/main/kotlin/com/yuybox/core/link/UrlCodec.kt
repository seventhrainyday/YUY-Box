package com.yuybox.core.link

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * URL 与 base64 编解码工具。
 *
 * 这里刻意不使用 `java.net.URLDecoder`：它的 form 模式会把 `+` 当成空格，
 * 而分享链接的 query / path / fragment 都应遵循 RFC 3986 的 percent-decoding
 * （`+` 就是字面量 `+`，空格必须编码成 `%20`）。
 */
internal object UrlCodec {
    private const val HEX = "0123456789ABCDEF"

    /** 解码百分号转义；非法转义会按字面量保留，`+` 始终保持为 `+`。 */
    fun percentDecode(input: String): String {
        if (input.indexOf('%') < 0) return input
        val out = ByteArrayOutputStream(input.length)
        var index = 0
        while (index < input.length) {
            val ch = input[index]
            if (ch == '%' && index + 2 < input.length) {
                val high = hexValue(input[index + 1])
                val low = hexValue(input[index + 2])
                if (high >= 0 && low >= 0) {
                    out.write((high shl 4) or low)
                    index += 3
                    continue
                }
            }
            val codePoint = input.codePointAt(index)
            val chars = Character.toChars(codePoint)
            out.write(String(chars).toByteArray(Charsets.UTF_8))
            index += chars.size
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    /** UTF-8 百分号编码，只保留 unreserved 字符以及 [keep] 中指定的字符。 */
    fun percentEncode(input: String, keep: String = ""): String {
        val out = StringBuilder(input.length + 8)
        for (byte in input.toByteArray(Charsets.UTF_8)) {
            val value = byte.toInt() and 0xFF
            val char = if (value < 0x80) value.toChar() else '\u0000'
            if (value < 0x80 && (isUnreserved(char) || keep.indexOf(char) >= 0)) {
                out.append(char)
            } else {
                out.append('%')
                out.append(HEX[value ushr 4])
                out.append(HEX[value and 0x0F])
            }
        }
        return out.toString()
    }

    private fun isUnreserved(char: Char): Boolean =
        char in 'A'..'Z' || char in 'a'..'z' || char in '0'..'9' ||
            char == '-' || char == '.' || char == '_' || char == '~'

    private fun hexValue(char: Char): Int = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        in 'A'..'F' -> char - 'A' + 10
        else -> -1
    }

    /**
     * 容错 base64 解码：兼容标准与 URL-safe 字母表、缺 padding、换行/空格。
     * 解码结果必须是合法 UTF-8 文本，否则返回 null（避免把二进制误认为链接）。
     */
    fun base64Decode(text: String): String? {
        val compact = buildString {
            for (char in text) {
                if (!char.isWhitespace()) append(char)
            }
        }
        if (compact.isEmpty()) return null
        val withoutPadding = compact.trimEnd('=')
        if (withoutPadding.isEmpty()) return null
        val padding = (4 - withoutPadding.length % 4) % 4
        val variants = listOf(
            withoutPadding + "=".repeat(padding),
            withoutPadding.replace('-', '+').replace('_', '/') + "=".repeat(padding),
        )
        for (variant in variants) {
            try {
                val bytes = Base64.getDecoder().decode(variant)
                val decoded = decodeUtf8(bytes) ?: continue
                return decoded
            } catch (_: IllegalArgumentException) {
                // 尝试下一种字母表
            }
        }
        return null
    }

    private fun decodeUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /** 标准 base64（带 padding），用于 VMess 的 JSON 载荷。 */
    fun base64Encode(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    /** URL-safe 且不带 padding 的 base64，用于 SIP002 的 userinfo。 */
    fun base64UrlEncodeNoPadding(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))
}
