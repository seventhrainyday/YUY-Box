package com.yuybox.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.yuybox.core.config.LogRedactor
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * 本地敏感数据（节点凭据、订阅 URL、WebDAV/LAN 口令）的 AES-256-GCM 加解密。
 * 主密钥保存在 Android Keystore；极少数设备 Keystore 异常时回退到应用私有目录内的随机密钥，
 * 仍然保证落盘为密文（回退密钥受应用沙箱保护，安全强度弱于 Keystore，会在关于页/日志中提示）。
 */
class SecretCipher(context: Context) {
    private val prefs = context.getSharedPreferences("yuybox_crypto", Context.MODE_PRIVATE)

    @Volatile
    private var fallbackUsed = false

    private val key: SecretKey by lazy { loadOrCreateKey() }

    private fun loadOrCreateKey(): SecretKey {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            (keyStore.getKey(KEY_ALIAS, null) as? SecretKey) ?: generateKeystoreKey()
        } catch (t: Throwable) {
            Log.w(TAG, LogRedactor.redact("Keystore unavailable, using app-private fallback key: ${t.javaClass.simpleName}"))
            fallbackUsed = true
            val stored = prefs.getString(FALLBACK_KEY, null) ?: Base64.encodeToString(
                ByteArray(32).also { SecureRandom().nextBytes(it) },
                Base64.NO_WRAP,
            ).also { prefs.edit().putString(FALLBACK_KEY, it).apply() }
            SecretKeySpec(Base64.decode(stored, Base64.NO_WRAP), "AES")
        }
    }

    private fun generateKeystoreKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    val usingFallbackKey: Boolean get() = fallbackUsed

    /** 输入始终是明文；即使内容恰好以 enc1: 开头也必须加密。 */
    fun encrypt(plain: String): String {
        if (plain.isEmpty()) return plain
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    /**
     * 解密；非密文原样返回。密钥失效/数据被篡改时抛出 [IllegalStateException]，
     * 由调用方决定展示占位项还是回退默认设置，绝不静默当作成功。
     */
    fun decrypt(stored: String): String {
        if (!isEncrypted(stored)) return stored
        val raw = try {
            Base64.decode(stored.removePrefix(PREFIX), Base64.NO_WRAP)
        } catch (t: Throwable) {
            throw IllegalStateException("无法解密本地数据：编码损坏", t)
        }
        if (raw.size < IV_SIZE + TAG_SIZE) throw IllegalStateException("无法解密本地数据：长度非法")
        val iv = raw.copyOfRange(0, IV_SIZE)
        val body = raw.copyOfRange(IV_SIZE, raw.size)
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        } catch (t: Throwable) {
            throw IllegalStateException("无法解密本地数据：密钥不匹配或数据损坏", t)
        }
    }

    internal fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX)

    companion object {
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
