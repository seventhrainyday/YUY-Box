package com.yuybox.core.backup

import com.yuybox.core.model.AppJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * 备份相关错误。所有消息均为英文、可直接展示给用户；[code] 供程序分支使用。
 *
 * BackupCrypto 使用：[PASSWORD_REQUIRED]、[BAD_PASSWORD_OR_TAMPERED]、[INVALID_ENVELOPE]、
 * [CRYPTO_UNAVAILABLE]。
 *
 * BackupCodec 使用：[INVALID_BACKUP]、[BACKUP_TOO_LARGE]、[PASSWORD_REQUIRED]。
 */
class BackupException(
    val code: String,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * 备份口令加密。
 *
 * 信封格式（紧凑 JSON，字段顺序固定）：
 * ```
 * {"format":"yuybox-backup-envelope","version":1,"encrypted":true,
 *  "kdf":"PBKDF2WithHmacSHA256","iterations":600000,"salt":"<base64 16 bytes>",
 *  "cipher":"AES-256-GCM","iv":"<base64 12 bytes>","ciphertext":"<base64>"}
 * ```
 * - 口令经 PBKDF2WithHmacSHA256 派生为 256-bit AES 密钥。
 * - AES/GCM/NoPadding，128-bit 认证标签；IV 每次随机 12 字节，盐每次随机 16 字节。
 * - AAD 固定为 `yuybox-backup-envelope:v1`，防止信封被改作其他用途/格式。
 * - 解密时先校验 format、version、kdf、cipher、iterations（[MIN_ITERATIONS]..[MAX_ITERATIONS]）
 *   以及盐/IV/密文字段长度，再派生密钥，避免恶意文件用超大迭代次数拖死客户端。
 * - 认证失败（口令错或密文/盐/IV 被改动）统一抛
 *   [BackupException] code=[BAD_PASSWORD_OR_TAMPERED]；信封结构问题抛 [INVALID_ENVELOPE]。
 *
 * [encrypt] 始终输出加密信封；明文备份的文件包装由 [BackupCodec] 负责。
 */
object BackupCrypto {
    /** 信封 JSON 的 format 值。 */
    const val ENVELOPE_FORMAT = "yuybox-backup-envelope"

    const val ENVELOPE_VERSION = 1
    const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    const val CIPHER_NAME = "AES-256-GCM"
    const val CIPHER_TRANSFORMATION = "AES/GCM/NoPadding"
    // 仅提高新包写入成本；读取仍按旧信封中经过范围校验的次数派生。
    const val DEFAULT_ITERATIONS = 600_000
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 2_000_000
    const val KEY_LENGTH_BITS = 256
    const val SALT_BYTES = 16
    const val IV_BYTES = 12
    const val GCM_TAG_BITS = 128
    const val AAD = "yuybox-backup-envelope:v1"

    const val BAD_PASSWORD_OR_TAMPERED = "BAD_PASSWORD_OR_TAMPERED"
    const val INVALID_ENVELOPE = "INVALID_ENVELOPE"
    const val PASSWORD_REQUIRED = "PASSWORD_REQUIRED"
    const val CRYPTO_UNAVAILABLE = "CRYPTO_UNAVAILABLE"
    const val ENCRYPTION_FAILED = "ENCRYPTION_FAILED"

    private const val BACKUP_FILE_FORMAT = "yuybox-backup"
    private const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
    private const val MAX_ENVELOPE_CHARS = 100 * 1024 * 1024
    private const val MAX_SALT_BASE64_CHARS = 512
    private const val MAX_IV_BASE64_CHARS = 512
    private const val MAX_CIPHERTEXT_BASE64_CHARS = 100 * 1024 * 1024

    private val aadBytes: ByteArray = AAD.toByteArray(Charsets.UTF_8)
    private val secureRandom: SecureRandom = SecureRandom()

    private val badPasswordMessage =
        "Wrong password, or the encrypted backup envelope was tampered with."

    /**
     * 用 [password] 加密 [payloadJson]，返回加密信封 JSON。
     * 口令不允许为空；每次调用都生成新的随机盐和 IV。
     */
    fun encrypt(payloadJson: String, password: CharArray): String {
        requirePassword(password)
        val salt = ByteArray(SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }

        val key = deriveKey(password, salt, DEFAULT_ITERATIONS)
        val cipher = newCipher()
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aadBytes)
        } catch (e: GeneralSecurityException) {
            throw BackupException(
                CRYPTO_UNAVAILABLE,
                "AES-GCM encryption is not available on this device.",
                e,
            )
        }
        val ciphertext = try {
            cipher.doFinal(payloadJson.toByteArray(Charsets.UTF_8))
        } catch (e: GeneralSecurityException) {
            throw BackupException(ENCRYPTION_FAILED, "Unable to encrypt the backup.", e)
        }

        val encoder = Base64.getEncoder()
        val envelope = JsonObject(
            linkedMapOf(
                "format" to JsonPrimitive(ENVELOPE_FORMAT),
                "version" to JsonPrimitive(ENVELOPE_VERSION),
                "encrypted" to JsonPrimitive(true),
                "kdf" to JsonPrimitive(KDF_ALGORITHM),
                "iterations" to JsonPrimitive(DEFAULT_ITERATIONS),
                "salt" to JsonPrimitive(encoder.encodeToString(salt)),
                "cipher" to JsonPrimitive(CIPHER_NAME),
                "iv" to JsonPrimitive(encoder.encodeToString(iv)),
                "ciphertext" to JsonPrimitive(encoder.encodeToString(ciphertext)),
            ),
        )
        return AppJson.encodeToString(JsonObject.serializer(), envelope)
    }

    /**
     * 解密 [envelopeJson] 并返回原始 [payloadJson]。
     *
     * @throws BackupException [INVALID_ENVELOPE] 信封格式/字段非法；
     * [PASSWORD_REQUIRED] 口令为空；
     * [BAD_PASSWORD_OR_TAMPERED] 口令错或密文/盐/IV 被篡改；
     * [CRYPTO_UNAVAILABLE] 设备缺少所需算法。
     */
    fun decrypt(envelopeJson: String, password: CharArray): String {
        if (envelopeJson.isBlank()) throw invalidEnvelope("Envelope is empty.")
        if (envelopeJson.length > MAX_ENVELOPE_CHARS) throw invalidEnvelope("Envelope is too large.")
        val obj = parseEnvelopeObject(envelopeJson)

        if (obj.requiredString("format") != ENVELOPE_FORMAT) {
            throw invalidEnvelope("Unsupported envelope format.")
        }
        if (obj.requiredInt("version") != ENVELOPE_VERSION) {
            throw invalidEnvelope("Unsupported envelope version.")
        }
        if (!obj.requiredBoolean("encrypted")) {
            throw invalidEnvelope("Envelope is not marked as encrypted.")
        }
        if (obj.requiredString("kdf") != KDF_ALGORITHM) {
            throw invalidEnvelope("Unsupported key derivation function.")
        }
        if (obj.requiredString("cipher") != CIPHER_NAME) {
            throw invalidEnvelope("Unsupported cipher.")
        }
        // 迭代次数必须在派生密钥之前校验，避免恶意备份用极大值拖死客户端。
        val iterations = obj.requiredInt("iterations")
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) {
            throw invalidEnvelope("Unsupported PBKDF2 iteration count.")
        }
        val salt = decodeBase64Field(obj.requiredString("salt"), "salt", MAX_SALT_BASE64_CHARS)
        val iv = decodeBase64Field(obj.requiredString("iv"), "iv", MAX_IV_BASE64_CHARS)
        val ciphertext =
            decodeBase64Field(obj.requiredString("ciphertext"), "ciphertext", MAX_CIPHERTEXT_BASE64_CHARS)
        if (salt.size != SALT_BYTES) throw invalidEnvelope("Invalid salt length.")
        if (iv.size != IV_BYTES) throw invalidEnvelope("Invalid IV length.")
        if (ciphertext.size < GCM_TAG_BYTES) throw invalidEnvelope("Ciphertext is too short.")

        requirePassword(password)
        val key = deriveKey(password, salt, iterations)
        val cipher = newCipher()
        try {
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(aadBytes)
        } catch (e: GeneralSecurityException) {
            throw invalidEnvelope("Envelope parameters are invalid.", e)
        }

        val plaintext = try {
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw BackupException(BAD_PASSWORD_OR_TAMPERED, badPasswordMessage, e)
        } catch (e: GeneralSecurityException) {
            throw BackupException(BAD_PASSWORD_OR_TAMPERED, badPasswordMessage, e)
        }
        return String(plaintext, Charsets.UTF_8)
    }

    /**
     * 判断一段 JSON 文本是否表示“已加密的备份内容”。
     *
     * - 加密信封（format=`yuybox-backup-envelope` 且 encrypted=true）→ true
     * - [BackupCodec] 的加密文件包装（format=`yuybox-backup` 且 encrypted=true）→ true
     * - 明文备份、明文载荷、非法 JSON、空文本 → false
     *
     * 不会解密，也不会泄露内容。
     */
    fun isEncrypted(envelopeJson: String): Boolean {
        if (envelopeJson.isBlank()) return false
        val obj = try {
            AppJson.parseToJsonElement(envelopeJson) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } ?: return false
        val format = obj.stringOrNull("format") ?: return false
        val encrypted = obj.booleanOrNull("encrypted") ?: return false
        return encrypted && (format == ENVELOPE_FORMAT || format == BACKUP_FILE_FORMAT)
    }

    private fun requirePassword(password: CharArray) {
        if (password.isEmpty()) {
            throw BackupException(PASSWORD_REQUIRED, "A backup password is required.")
        }
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        // PBEKeySpec 会保留传入的字符数组；使用副本并在结束后清零，尽量缩短口令驻留时间。
        val passwordCopy = password.copyOf()
        var spec: PBEKeySpec? = null
        try {
            spec = PBEKeySpec(passwordCopy, salt, iterations, KEY_LENGTH_BITS)
            val factory = SecretKeyFactory.getInstance(KDF_ALGORITHM)
            val secret = factory.generateSecret(spec)
            return SecretKeySpec(secret.encoded, "AES")
        } catch (e: GeneralSecurityException) {
            throw BackupException(
                CRYPTO_UNAVAILABLE,
                "PBKDF2 key derivation is not available on this device.",
                e,
            )
        } catch (e: IllegalArgumentException) {
            throw BackupException(
                CRYPTO_UNAVAILABLE,
                "Unable to derive the encryption key from the supplied parameters.",
                e,
            )
        } finally {
            spec?.clearPassword()
            passwordCopy.fill('\u0000')
        }
    }

    private fun newCipher(): Cipher = try {
        Cipher.getInstance(CIPHER_TRANSFORMATION)
    } catch (e: GeneralSecurityException) {
        throw BackupException(
            CRYPTO_UNAVAILABLE,
            "AES-GCM encryption is not available on this device.",
            e,
        )
    }

    private fun parseEnvelopeObject(envelopeJson: String): JsonObject {
        val element = try {
            AppJson.parseToJsonElement(envelopeJson)
        } catch (e: SerializationException) {
            throw invalidEnvelope("Envelope is not valid JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw invalidEnvelope("Envelope is not valid JSON.", e)
        }
        return element as? JsonObject ?: throw invalidEnvelope("Envelope must be a JSON object.")
    }

    private fun decodeBase64Field(value: String, field: String, maxChars: Int): ByteArray {
        if (value.isEmpty() || value.length > maxChars) {
            throw invalidEnvelope("Envelope field '$field' has an invalid length.")
        }
        return try {
            Base64.getDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            throw invalidEnvelope("Envelope field '$field' is not valid Base64.", e)
        }
    }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.intOrNull(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.intOrNull
    }

    private fun JsonObject.booleanOrNull(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.booleanOrNull
    }

    private fun JsonObject.requiredString(key: String): String =
        stringOrNull(key) ?: throw invalidEnvelope("Envelope field '$key' is missing or invalid.")

    private fun JsonObject.requiredInt(key: String): Int =
        intOrNull(key) ?: throw invalidEnvelope("Envelope field '$key' is missing or invalid.")

    private fun JsonObject.requiredBoolean(key: String): Boolean =
        booleanOrNull(key) ?: throw invalidEnvelope("Envelope field '$key' is missing or invalid.")

    private fun invalidEnvelope(message: String, cause: Throwable? = null): BackupException =
        BackupException(INVALID_ENVELOPE, message, cause)
}
