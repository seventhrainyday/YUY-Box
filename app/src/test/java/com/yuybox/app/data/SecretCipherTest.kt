package com.yuybox.app.data

import java.util.Base64
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Test

class SecretCipherTest {
    private val platformKey = SecretKeySpec(ByteArray(32) { 11 }, "AES")
    private val fallbackBytes = ByteArray(32) { 23 }

    @Test fun protectionLevelQueryDoesNotGenerateOrPersistKeys() {
        var calls = 0
        val cipher = SecretCipher(SecretCipherKeys(
            readFallback = { null }, persistFallback = { calls++; true },
            loadOrCreateKeystore = { calls++; platformKey }, loadExistingKeystore = { calls++; platformKey },
        ))
        assertFalse(cipher.usingFallbackKey)
        assertEquals(0, calls)
    }

    @Test fun persistedFallbackSurvivesKeystoreRecoveryAndRetainsReadableCiphertext() {
        var stored: String? = null
        var writes = 0
        val first = SecretCipher(SecretCipherKeys(
            readFallback = { stored },
            persistFallback = { stored = it; writes++; true },
            loadOrCreateKeystore = { error("Keystore temporarily unavailable") },
            loadExistingKeystore = { null },
            randomBytes = { fallbackBytes },
        ))
        val encrypted = first.encrypt("fallback protected value")
        assertEquals(1, writes)
        assertTrue(first.usingFallbackKey)
        var keystoreCreations = 0
        val recovered = SecretCipher(SecretCipherKeys(
            readFallback = { stored },
            persistFallback = { error("must retain saved key") },
            loadOrCreateKeystore = { keystoreCreations++; platformKey },
            loadExistingKeystore = { platformKey },
        ))
        assertTrue(recovered.usingFallbackKey)
        assertEquals("fallback protected value", recovered.decrypt(encrypted))
        assertEquals(0, keystoreCreations)
        assertEquals("another value", recovered.decrypt(recovered.encrypt("another value")))
    }

    @Test fun failedFallbackPersistenceNeverProducesCiphertext() {
        val events = mutableListOf<String>()
        var memoryOnlyKey: String? = null
        val cipher = SecretCipher(SecretCipherKeys(
            readFallback = { memoryOnlyKey },
            // SharedPreferences can update its cache while commit() reports disk failure.
            persistFallback = { memoryOnlyKey = it; events += "persist"; false },
            loadOrCreateKeystore = { error("Keystore unavailable") },
            loadExistingKeystore = { null },
            fallbackWarning = { events += "warning" },
            randomBytes = { fallbackBytes },
        ))
        assertThrows(IllegalStateException::class.java) { cipher.encrypt("must not be lost") }
        assertThrows(IllegalStateException::class.java) { cipher.encrypt("retry must not trust memory-only key") }
        assertEquals(listOf("persist"), events)
    }

    @Test fun malformedSavedFallbackNeverCreatesOrOverwritesAKey() {
        listOf("not-base64!", Base64.getEncoder().encodeToString(ByteArray(16))).forEach { saved ->
            var writes = 0
            var creations = 0
            val cipher = SecretCipher(SecretCipherKeys(
                readFallback = { saved }, persistFallback = { writes++; true },
                loadOrCreateKeystore = { creations++; platformKey }, loadExistingKeystore = { platformKey },
            ))
            assertThrows(IllegalStateException::class.java) { cipher.encrypt("preserve original store") }
            assertEquals(0, writes)
            assertEquals(0, creations)
        }
    }

    @Test fun preOutageKeystoreCiphertextRemainsReadableAlongsideFallbackCiphertext() {
        val original = SecretCipher(SecretCipherKeys(
            readFallback = { null }, persistFallback = { error("unexpected fallback") },
            loadOrCreateKeystore = { platformKey }, loadExistingKeystore = { platformKey },
        ))
        val originalCiphertext = original.encrypt("before outage")
        val mixed = SecretCipher(SecretCipherKeys(
            readFallback = { Base64.getEncoder().encodeToString(fallbackBytes) },
            persistFallback = { error("must not replace") },
            loadOrCreateKeystore = { error("must not generate") }, loadExistingKeystore = { platformKey },
        ))
        val fallbackCiphertext = mixed.encrypt("during outage")
        assertEquals("before outage", mixed.decrypt(originalCiphertext))
        assertEquals("during outage", mixed.decrypt(fallbackCiphertext))
        assertTrue(mixed.usingFallbackKey)
    }

    @Test fun plaintextEnvelopePrefixIsEncryptedAndTamperingStillFailsClosed() {
        val cipher = SecretCipher(SecretCipherKeys(
            readFallback = { null }, persistFallback = { false },
            loadOrCreateKeystore = { platformKey }, loadExistingKeystore = { null },
        ))
        val plain = "enc1:literal password"
        val encoded = cipher.encrypt(plain)
        assertNotEquals(plain, encoded)
        assertEquals(plain, cipher.decrypt(encoded))
        assertEquals("legacy plaintext", cipher.decrypt("legacy plaintext"))
        val raw = Base64.getDecoder().decode(encoded.removePrefix("enc1:"))
        raw[raw.lastIndex] = (raw.last().toInt() xor 1).toByte()
        assertThrows(IllegalStateException::class.java) {
            cipher.decrypt("enc1:" + Base64.getEncoder().encodeToString(raw))
        }
    }
}
