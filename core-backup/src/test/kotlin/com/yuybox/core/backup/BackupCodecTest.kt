package com.yuybox.core.backup

import com.yuybox.core.model.AppJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupCodecTest {

    @Test
    fun plainBackupRoundTripsWithoutPassword() {
        val payload = sampleBackupPayload()
        val text = BackupCodec.encode(payload)
        val root = rootObject(text)

        assertEquals("yuybox-backup", root.string("format"))
        assertEquals("1", root.string("version"))
        assertEquals("false", root.string("encrypted"))
        assertTrue(root.containsKey("payload"))
        assertFalse(root.containsKey("envelope"))
        assertFalse(root.containsKey("kdf"))
        assertFalse(root.containsKey("iterations"))

        assertEquals(payload, BackupCodec.decode(text))
        // 明文包忽略传入的口令。
        assertEquals(payload, BackupCodec.decode(text, "wrong-password".toCharArray()))
    }

    @Test
    fun prettyAndCompactEncodingKeepTheSameData() {
        val payload = sampleBackupPayload()
        val pretty = BackupCodec.encode(payload, pretty = true)
        val compact = BackupCodec.encode(payload, pretty = false)

        assertTrue(pretty.contains("\n"))
        assertFalse(compact.contains("\n"))
        assertEquals(payload, BackupCodec.decode(pretty))
        assertEquals(payload, BackupCodec.decode(compact))
    }

    @Test
    fun encryptedBackupHidesPayloadAndRoundTrips() {
        val payload = sampleBackupPayload()
        val password = samplePassword()
        val text = BackupCodec.encode(payload, password)
        val root = rootObject(text)

        assertEquals("yuybox-backup", root.string("format"))
        assertEquals("1", root.string("version"))
        assertEquals("true", root.string("encrypted"))
        assertFalse(root.containsKey("payload"))
        assertTrue(root["envelope"] is JsonObject)

        // 加密包装中不得出现明文名称、节点凭据、订阅令牌或口令。
        assertFalse(text.contains("香港 测试节点"))
        assertFalse(text.contains("fake-secret-password"))
        assertFalse(text.contains("fake-token-123456"))
        assertFalse(text.contains("test-password"))

        assertEquals(payload, BackupCodec.decode(text, password))
    }

    @Test
    fun encryptedBackupRequiresTheCorrectPassword() {
        val text = BackupCodec.encode(sampleBackupPayload(), samplePassword())

        assertBackupError("PASSWORD_REQUIRED") { BackupCodec.decode(text) }
        assertBackupError("PASSWORD_REQUIRED") { BackupCodec.decode(text, CharArray(0)) }
        assertBackupError("BAD_PASSWORD_OR_TAMPERED") {
            BackupCodec.decode(text, "wrong-password".toCharArray())
        }
    }

    @Test
    fun rawCryptoEnvelopeIsAcceptedAsBackupFile() {
        val payload = sampleBackupPayload()
        val payloadJson = AppJson.encodeToString(BackupPayload.serializer(), payload)
        val rawEnvelope = BackupCrypto.encrypt(payloadJson, samplePassword())

        assertEquals(payload, BackupCodec.decode(rawEnvelope, samplePassword()))
        assertBackupError("PASSWORD_REQUIRED") { BackupCodec.decode(rawEnvelope) }
    }

    @Test
    fun unsupportedFormatOrVersionIsRejected() {
        val plain = BackupCodec.encode(sampleBackupPayload(), pretty = false)

        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(mutateRoot(plain, "format", JsonPrimitive("other-backup")))
        }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(mutateRoot(plain, "version", JsonPrimitive(2)))
        }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(mutateRoot(plain, "version", JsonPrimitive("1")))
        }
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode(removeRoot(plain, "version")) }
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode(removeRoot(plain, "encrypted")) }
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode(removeRoot(plain, "payload")) }

        val encrypted = BackupCodec.encode(sampleBackupPayload(), samplePassword(), pretty = false)
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(mutateRoot(encrypted, "version", JsonPrimitive(2)), samplePassword())
        }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(removeRoot(encrypted, "envelope"), samplePassword())
        }
    }

    @Test
    fun malformedJsonAndInvalidPayloadsAreRejected() {
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode("") }
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode("   ") }
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode("not json") }
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode("[]") }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode("""{"format":"yuybox-backup","version":1,"encrypted":false,"payload":[]}""")
        }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(
                """{"format":"yuybox-backup","version":1,"encrypted":false,"payload":{"profiles":"bad"}}""",
            )
        }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode(
                """{"format":"yuybox-backup","version":1,"encrypted":false,"payload":{"profiles":[{"type":"shadowsocks"}]}}""",
            )
        }
        assertBackupError("INVALID_BACKUP") {
            BackupCodec.decode("""{"format":"yuybox-backup","version":1,"encrypted":true}""")
        }

        val badSchema = sampleBackupPayload().copy(schema = "other-schema")
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode(BackupCodec.encode(badSchema)) }
        val badPayloadVersion = sampleBackupPayload().copy(formatVersion = 2)
        assertBackupError("INVALID_BACKUP") { BackupCodec.decode(BackupCodec.encode(badPayloadVersion)) }
    }

    @Test
    fun unknownPayloadFieldsAreIgnoredForForwardCompatibility() {
        val payload = sampleBackupPayload()
        val root = rootObject(BackupCodec.encode(payload, pretty = false))
        val payloadObject = root["payload"]!!.jsonObject
        val extendedPayload = JsonObject(payloadObject + ("futureField" to JsonPrimitive("ignored")))
        val wrapper = JsonObject(root + ("payload" to extendedPayload))

        val text = AppJson.encodeToString(JsonObject.serializer(), wrapper)
        assertEquals(payload, BackupCodec.decode(text))
    }

    @Test
    fun encodingWithEmptyPasswordFails() {
        assertBackupError("PASSWORD_REQUIRED") {
            BackupCodec.encode(sampleBackupPayload(), CharArray(0))
        }
    }

    // ---- helpers ----

    private fun rootObject(text: String): JsonObject = AppJson.parseToJsonElement(text).jsonObject

    private fun JsonObject.string(key: String): String = this[key]!!.jsonPrimitive.content

    private fun mutateRoot(text: String, key: String, value: JsonElement): String {
        val root = rootObject(text)
        return AppJson.encodeToString(JsonObject.serializer(), JsonObject(root + (key to value)))
    }

    private fun removeRoot(text: String, key: String): String {
        val root = rootObject(text)
        return AppJson.encodeToString(JsonObject.serializer(), JsonObject(root - key))
    }

    private fun assertBackupError(expectedCode: String, block: () -> Unit) {
        val error = assertThrows(BackupException::class.java) { block() }
        assertEquals(expectedCode, error.code)
    }
}
