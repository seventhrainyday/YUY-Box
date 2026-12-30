package com.yuybox.app.data

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/** Persisted fallback keys outlive a temporary Keystore outage and keep their identity. */
internal class SecretCipherKeys(
    private val readFallback: () -> String?,
    private val persistFallback: (String) -> Boolean,
    private val loadOrCreateKeystore: () -> SecretKey,
    private val loadExistingKeystore: () -> SecretKey?,
    private val fallbackWarning: (String) -> Unit = {},
    private val randomBytes: () -> ByteArray = { ByteArray(32).also { SecureRandom().nextBytes(it) } },
) {
    @Volatile private var fallbackUsed = false
    @Volatile private var fallbackPersistenceFailed = false

    val key: SecretKey by lazy {
        check(!fallbackPersistenceFailed) { "本地备用加密密钥未成功保存，请先恢复存储后重试" }
        val stored = readFallback()
        if (stored != null) {
            val restored = decodeFallback(stored)
            fallbackUsed = true
            fallbackWarning("persisted fallback key")
            restored
        } else {
            try {
                loadOrCreateKeystore()
            } catch (error: Exception) {
                val bytes = randomBytes()
                check(bytes.size == 32) { "无法创建本地加密密钥" }
                val encoded = Base64.getEncoder().encodeToString(bytes)
                val committed = try {
                    persistFallback(encoded)
                } catch (failure: Exception) {
                    fallbackPersistenceFailed = true
                    throw failure
                }
                if (!committed) {
                    fallbackPersistenceFailed = true
                    error("无法保存本地加密密钥，未写入新的加密数据")
                }
                fallbackUsed = true
                fallbackWarning(error.javaClass.simpleName)
                SecretKeySpec(bytes, "AES")
            }
        }
    }

    // Reading the About page must not create or persist a key. A saved fallback is authoritative
    // even before the first decrypt/encrypt in this process.
    val usingFallbackKey: Boolean get() = fallbackUsed || readFallback() != null

    /** Old enc1 data can predate the outage; never create a new Keystore key to decrypt it. */
    fun existingKeystoreAlternative(): SecretKey? =
        if (usingFallbackKey) runCatching(loadExistingKeystore).getOrNull() else null

    private fun decodeFallback(stored: String): SecretKey {
        val bytes = try {
            Base64.getDecoder().decode(stored)
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException("本地备用加密密钥损坏，已保留原始数据", error)
        }
        check(bytes.size == 32) { "本地备用加密密钥长度非法，已保留原始数据" }
        return SecretKeySpec(bytes, "AES")
    }
}
