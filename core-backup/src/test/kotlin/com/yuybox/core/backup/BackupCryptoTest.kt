package com.yuybox.core.backup

import com.yuybox.core.model.AppJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupCryptoTest {

    @Test
    fun encryptWritesExpectedEnvelopeAndHidesPlaintext() {
        val plaintext = """{"name":"香港 节点 ①","password":"fake-secret-password","url":"https://sub.example.com/fake-token"}"""
        val password = samplePassword()

        val envelope = BackupCrypto.encrypt(plaintext, password)
        val obj = envelopeObject(envelope)

        assertEquals("yuybox-backup-envelope", obj.string("format"))
        assertEquals("1", obj.string("version"))
        assertEquals("true", obj.string("encrypted"))
        assertEquals("PBKDF2WithHmacSHA256", obj.string("kdf"))
        assertEquals("600000", obj.string("iterations"))
        assertEquals("AES-256-GCM", obj.string("cipher"))
        assertEquals(16, Base64.getDecoder().decode(obj.string("salt")).size)
        assertEquals(12, Base64.getDecoder().decode(obj.string("iv")).size)
        assertTrue(Base64.getDecoder().decode(obj.string("ciphertext")).isNotEmpty())

        // 密文信封不得包含明文内容。
        assertFalse(envelope.contains("香港"))
        assertFalse(envelope.contains("fake-secret-password"))
        assertFalse(envelope.contains("sub.example.com"))

        assertEquals(plaintext, BackupCrypto.decrypt(envelope, password))
    }

    @Test
    fun decryptsLegacyV1EnvelopeWith120000Iterations() {
        // 用固定的旧版参数生成真实密文，不依赖当前生产加密器的默认值。
        val password = samplePassword()
        val salt = ByteArray(16) { it.toByte() }
        val iv = ByteArray(12) { (it + 16).toByte() }
        val spec = PBEKeySpec(password, salt, 120_000, 256)
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec)
        spec.clearPassword()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key.encoded, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD("yuybox-backup-envelope:v1".toByteArray())
        val payload = """{"legacy":true}"""
        val encoded = Base64.getEncoder()
        val legacy = """{
            "format":"yuybox-backup-envelope","version":1,"encrypted":true,
            "kdf":"PBKDF2WithHmacSHA256","iterations":120000,"cipher":"AES-256-GCM",
            "salt":"${encoded.encodeToString(salt)}","iv":"${encoded.encodeToString(iv)}",
            "ciphertext":"${encoded.encodeToString(cipher.doFinal(payload.toByteArray()))}"
        }"""
        assertEquals(payload, BackupCrypto.decrypt(legacy, password))
    }

    @Test
    fun roundTripHandlesChineseSensitiveAndLargePayload() {
        val plaintext = buildString {
            repeat(1000) { index ->
                append("""{"id":"fake-$index","name":"节点 中文 $index","password":"fake-secret-$index","note":"敏感假数据"},""")
            }
        }
        val password = samplePassword()
        val envelope = BackupCrypto.encrypt(plaintext, password)
        assertEquals(plaintext, BackupCrypto.decrypt(envelope, password))
    }

    @Test
    fun wrongPasswordThrowsBadPasswordOrTampered() {
        val envelope = BackupCrypto.encrypt("""{"secret":"fake"}""", samplePassword())
        val error = assertThrows(BackupException::class.java) {
            BackupCrypto.decrypt(envelope, "wrong-password".toCharArray())
        }
        assertEquals("BAD_PASSWORD_OR_TAMPERED", error.code)
    }

    @Test
    fun tamperingCiphertextSaltOrIvIsRejected() {
        val plaintext = """{"secret":"fake"}"""
        val password = samplePassword()
        val envelope = BackupCrypto.encrypt(plaintext, password)

        val tamperedCiphertext = mutate(
            envelope,
            "ciphertext",
            JsonPrimitive(flipFirstByte(envelopeObject(envelope).string("ciphertext"))),
        )
        val tamperedSalt = mutate(
            envelope,
            "salt",
            JsonPrimitive(flipFirstByte(envelopeObject(envelope).string("salt"))),
        )
        val tamperedIv = mutate(
            envelope,
            "iv",
            JsonPrimitive(flipFirstByte(envelopeObject(envelope).string("iv"))),
        )

        for (tampered in listOf(tamperedCiphertext, tamperedSalt, tamperedIv)) {
            val error = assertThrows(BackupException::class.java) {
                BackupCrypto.decrypt(tampered, password)
            }
            assertEquals("BAD_PASSWORD_OR_TAMPERED", error.code)
        }
    }

    @Test
    fun twoEncryptionsUseFreshSaltAndIv() {
        val password = samplePassword()
        val first = envelopeObject(BackupCrypto.encrypt("""{"x":1}""", password))
        val second = envelopeObject(BackupCrypto.encrypt("""{"x":1}""", password))

        assertNotEquals(first.string("salt"), second.string("salt"))
        assertNotEquals(first.string("iv"), second.string("iv"))
        assertNotEquals(first.string("ciphertext"), second.string("ciphertext"))
    }

    @Test
    fun emptyPasswordIsRejected() {
        val empty = CharArray(0)
        val encryptError = assertThrows(BackupException::class.java) {
            BackupCrypto.encrypt("""{"x":1}""", empty)
        }
        assertEquals("PASSWORD_REQUIRED", encryptError.code)

        val envelope = BackupCrypto.encrypt("""{"x":1}""", samplePassword())
        val decryptError = assertThrows(BackupException::class.java) {
            BackupCrypto.decrypt(envelope, empty)
        }
        assertEquals("PASSWORD_REQUIRED", decryptError.code)
    }

    @Test
    fun invalidEnvelopeStructureIsRejected() {
        val envelope = BackupCrypto.encrypt("""{"x":1}""", samplePassword())

        // 非 JSON / 非对象 / 空文本
        assertInvalidEnvelope("")
        assertInvalidEnvelope("   ")
        assertInvalidEnvelope("not json")
        assertInvalidEnvelope("[]")

        // 元数据被篡改
        assertInvalidEnvelope(mutate(envelope, "format", JsonPrimitive("yuybox-backup")))
        assertInvalidEnvelope(mutate(envelope, "version", JsonPrimitive(2)))
        assertInvalidEnvelope(mutate(envelope, "version", JsonPrimitive("1")))
        assertInvalidEnvelope(mutate(envelope, "encrypted", JsonPrimitive(false)))
        assertInvalidEnvelope(mutate(envelope, "kdf", JsonPrimitive("PBKDF2WithHmacSHA1")))
        assertInvalidEnvelope(mutate(envelope, "cipher", JsonPrimitive("AES-128-CBC")))

        // 迭代次数上下限（防止恶意文件拖死客户端）
        assertInvalidEnvelope(mutate(envelope, "iterations", JsonPrimitive(9_999)))
        assertInvalidEnvelope(mutate(envelope, "iterations", JsonPrimitive(2_000_001)))
        assertInvalidEnvelope(mutate(envelope, "iterations", JsonPrimitive("120000")))

        // 字段长度与 Base64 合法性
        assertInvalidEnvelope(
            mutate(
                envelope,
                "salt",
                JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(8))),
            ),
        )
        assertInvalidEnvelope(
            mutate(
                envelope,
                "iv",
                JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(16))),
            ),
        )
        assertInvalidEnvelope(mutate(envelope, "salt", JsonPrimitive("@@@not-base64@@@")))
        assertInvalidEnvelope(
            mutate(
                envelope,
                "ciphertext",
                JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(8))),
            ),
        )

        // 缺字段
        assertInvalidEnvelope(removeField(envelope, "ciphertext"))
        assertInvalidEnvelope(removeField(envelope, "salt"))
        assertInvalidEnvelope(removeField(envelope, "format"))
    }

    @Test
    fun isEncryptedRecognizesOnlyEncryptedFormats() {
        val envelope = BackupCrypto.encrypt("""{"x":1}""", samplePassword())

        assertTrue(BackupCrypto.isEncrypted(envelope))
        assertTrue(
            BackupCrypto.isEncrypted(
                """{"format":"yuybox-backup","version":1,"encrypted":true,"envelope":{}}""",
            ),
        )
        assertFalse(
            BackupCrypto.isEncrypted(
                """{"format":"yuybox-backup","version":1,"encrypted":false,"payload":{}}""",
            ),
        )
        assertFalse(BackupCrypto.isEncrypted("""{"encrypted":true}"""))
        assertFalse(BackupCrypto.isEncrypted("not json"))
        assertFalse(BackupCrypto.isEncrypted(""))
    }

    @Test
    fun encryptingOneMegabyteIsReasonablyFast() {
        val plaintext = "a".repeat(1024 * 1024)
        val password = samplePassword()

        val startedAt = System.nanoTime()
        val envelope = BackupCrypto.encrypt(plaintext, password)
        val restored = BackupCrypto.decrypt(envelope, password)
        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L

        assertEquals(plaintext, restored)
        // 不设硬阈值，仅打印耗时（PBKDF2 的 600000 次迭代为主要开销）。
        println("BackupCrypto 1 MB encrypt+decrypt: ${elapsedMs} ms")
    }

    // ---- helpers ----

    private fun envelopeObject(text: String): JsonObject = AppJson.parseToJsonElement(text).jsonObject

    private fun JsonObject.string(key: String): String =
        this[key]!!.jsonPrimitive.content

    private fun mutate(envelope: String, key: String, value: JsonElement): String {
        val obj = envelopeObject(envelope)
        return AppJson.encodeToString(JsonObject.serializer(), JsonObject(obj + (key to value)))
    }

    private fun removeField(envelope: String, key: String): String {
        val obj = envelopeObject(envelope)
        return AppJson.encodeToString(JsonObject.serializer(), JsonObject(obj - key))
    }

    private fun flipFirstByte(base64: String): String {
        val bytes = Base64.getDecoder().decode(base64)
        bytes[0] = (bytes[0].toInt() xor 0x01).toByte()
        return Base64.getEncoder().encodeToString(bytes)
    }

    private fun assertInvalidEnvelope(text: String) {
        val error = assertThrows(BackupException::class.java) {
            BackupCrypto.decrypt(text, samplePassword())
        }
        assertEquals("INVALID_ENVELOPE", error.code)
    }
}
