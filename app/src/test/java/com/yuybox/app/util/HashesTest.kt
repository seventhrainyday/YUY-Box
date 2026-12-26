package com.yuybox.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 审计残留修复第 5 项：reload 配置 hash 使用 SHA-256。 */
class HashesTest {
    @Test
    fun sha256KnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Hashes.sha256Hex("abc"),
        )
    }

    @Test
    fun differentConfigsProduceDifferentHashes() {
        assertNotEquals(Hashes.sha256Hex("config-a"), Hashes.sha256Hex("config-b"))
        assertEquals(64, Hashes.sha256Hex("config-a").length)
    }
}
