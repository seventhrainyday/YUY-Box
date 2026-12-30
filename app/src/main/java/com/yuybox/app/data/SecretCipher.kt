package com.yuybox.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import com.yuybox.core.config.LogRedactor
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * 本地敏感数据（节点凭据、订阅 URL、WebDAV/LAN 口令）的 AES-256-GCM 加解密。
 * 主密钥保存在 Android Keystore；极少数设备 Keystore 异常时回退到应用私有目录内的随机密钥，
 * 仍然保证落盘为密文（回退密钥受应用沙箱保护，安全强度弱于 Keystore，会在关于页/日志中提示）。
 */
class SecretCipher internal constructor(private val keys: SecretCipherKeys) {
    constructor(context: Context) : this(createKeys(context))

    private val key: SecretKey get() = keys.key

    val usingFallbackKey: Boolean get() = keys.usingFallbackKey

    /** 输入始终是明文；即使内容恰好以 enc1: 开头也必须加密。 */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return plain
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getEncoder().encodeToString(iv + ciphertext)
    }

    /**
     * 解密；非密文原样返回。密钥失效/数据被篡改时抛出 [IllegalStateException]，
     * 由调用方保护原始数据并提示恢复，绝不以默认设置写回覆盖。
     */
    fun decrypt(stored: String): String {
        if (!isEncrypted(stored)) return stored
        val raw = try {
            Base64.getDecoder().decode(stored.removePrefix(PREFIX))
        } catch (t: Throwable) {
            throw IllegalStateException("无法解密本地数据：编码损坏", t)
        }
        if (raw.size < IV_SIZE + TAG_SIZE) throw IllegalStateException("无法解密本地数据：长度非法")
        val iv = raw.copyOfRange(0, IV_SIZE)
        val body = raw.copyOfRange(IV_SIZE, raw.size)
        fun decryptWith(candidate: SecretKey): String {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, candidate, javax.crypto.spec.GCMParameterSpec(128, iv))
            return String(cipher.doFinal(body), Charsets.UTF_8)
        }
        return try {
            decryptWith(key)
        } catch (first: Exception) {
            val previous = keys.existingKeystoreAlternative()
            if (previous != null) {
                try { return decryptWith(previous) } catch (_: Exception) { /* Retain failure below. */ }
            }
            throw IllegalStateException("无法解密本地数据：密钥不匹配或数据损坏", first)
        }
    }

    internal fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    companion object {
        private fun existingKeystoreKey(): SecretKey? =
            KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }.getKey(KEY_ALIAS, null) as? SecretKey

        private fun createKeys(context: Context): SecretCipherKeys {
            val prefs = context.getSharedPreferences("yuybox_crypto", Context.MODE_PRIVATE)
            return SecretCipherKeys(
                readFallback = { prefs.getString(FALLBACK_KEY, null) },
                persistFallback = { encoded ->
                    val committed = prefs.edit().putString(FALLBACK_KEY, encoded).commit()
                    // SharedPreferences changes memory even when commit fails. Remove that phantom
                    // value so another cipher instance cannot use a key that never reached disk.
                    if (!committed) prefs.edit().remove(FALLBACK_KEY).commit()
                    committed
                },
                loadOrCreateKeystore = { existingKeystoreKey() ?: generateKeystoreKey() },
                loadExistingKeystore = ::existingKeystoreKey,
                fallbackWarning = { reason -> Log.w(TAG, LogRedactor.redact("Using app-private fallback key: $reason")) },
            )
        }

        private fun generateKeystoreKey(): SecretKey {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
            return generator.generateKey()
        }

        private const val TAG = "SecretCipher"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "yuybox_data_key_v1"
        private const val FALLBACK_KEY = "fallback_aes_key"
        private const val PREFIX = "enc1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_SIZE = 12
        private const val TAG_SIZE = 16
    }
}
