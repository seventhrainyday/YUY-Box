package com.yuybox.app.util

import java.security.MessageDigest

/** 配置/重载比较用的 SHA-256 十六进制摘要。 */
object Hashes {
    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
