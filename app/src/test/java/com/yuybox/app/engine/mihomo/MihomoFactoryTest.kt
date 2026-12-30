package com.yuybox.app.engine.mihomo

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** MihomoFactory 初始化/错误隔离/版本回退/配置校验（通过 initializeProbe seam，不触碰 JNI）。 */
class MihomoFactoryTest {
    @Before
    fun setUp() {
        MihomoFactory.resetForTest()
    }

    @After
    fun tearDown() {
        MihomoFactory.resetForTest()
    }

    @Test
    fun versionFallsBackBeforeInitAndWhenNativeLoadFails() {
        assertEquals("1.19.36", MihomoFactory.version)
        MihomoFactory.initializeProbe { throw UnsatisfiedLinkError("libmihomo.so missing") }
        val error = MihomoFactory.initError
        assertNotNull(error)
        assertTrue(error!!.contains("Mihomo 内核初始化失败"))
        // 初始化失败不影响版本号的兜底展示。
        assertEquals("1.19.36", MihomoFactory.version)
        val thrown = runCatching { MihomoFactory.create() }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(error, thrown!!.message)
    }

    @Test
    fun initializeFailureIsIdempotent() {
        var probeCalls = 0
        MihomoFactory.initializeProbe {
            probeCalls++
            throw UnsatisfiedLinkError("no libmihomo")
        }
        assertNotNull(MihomoFactory.initError)
        // 已失败后再次 initialize 不重复探测、不覆盖失败原因。
        MihomoFactory.initializeProbe {
            probeCalls++
            "1.19.36"
        }
        assertEquals(1, probeCalls)
        assertNotNull(MihomoFactory.initError)
        assertEquals(KernelEngine.MIHOMO, MihomoFactory.id)
        assertEquals(ConfigFormat.MIHOMO_YAML, MihomoFactory.format)
        assertEquals("Mihomo", MihomoFactory.displayName)
    }

    @Test
    fun initializeSuccessReportsVersionAndCreatesEngine() {
        MihomoFactory.initializeProbe { "v1.19.36" }
        assertNull(MihomoFactory.initError)
        assertEquals("1.19.36", MihomoFactory.version)
        val engine = MihomoFactory.create()
        assertEquals(KernelEngine.MIHOMO, engine.id)
        assertEquals(ConfigFormat.MIHOMO_YAML, engine.format)
        assertNull(MihomoFactory.validateConfig("mode: rule\nrules:\n  - MATCH,DIRECT\n"))
    }

    @Test
    fun rejectNonStableOrLongerVersionWithPinnedPrefix() {
        for (suffix in listOf("-rc.1", "0")) {
            MihomoFactory.resetForTest()
            MihomoFactory.initializeProbe { "v1.19.36$suffix" }
            assertNotNull(MihomoFactory.initError)
        }
    }

    @Test
    fun versionMismatchIsExposedButDoesNotThrowFromInitialize() {
        MihomoFactory.initializeProbe { "v1.20.0" }
        val error = MihomoFactory.initError
        assertNotNull(error)
        assertTrue(error!!.contains("版本不匹配"))
        assertTrue(runCatching { MihomoFactory.create() }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun validateConfigRejectsEmptyAndNonMihomoYamlWithoutNativeCheck() {
        MihomoFactory.initializeProbe { "1.19.36" }
        assertNull(MihomoFactory.initError)
        val empty = MihomoFactory.validateConfig("   ")
        assertNotNull(empty)
        assertTrue(empty!!.contains("为空"))
        val malformed = MihomoFactory.validateConfig("hello: world")
        assertNotNull(malformed)
        assertTrue(malformed!!.contains("顶层字段"))
        // 初始化失败原因优先于配置校验。
        MihomoFactory.resetForTest()
        MihomoFactory.initializeProbe { throw UnsatisfiedLinkError("no libmihomo") }
        assertEquals(MihomoFactory.initError, MihomoFactory.validateConfig("mode: rule"))
    }
}
