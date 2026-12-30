package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.engine.singbox.SingBoxFactory
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** XrayFactory 初始化/错误隔离/版本回退/配置校验（通过 initializeProbe seam，不触碰 JNI）。 */
class XrayFactoryTest {
    @Before
    fun setUp() {
        XrayFactory.resetForTest()
    }

    @After
    fun tearDown() {
        XrayFactory.resetForTest()
    }

    @Test
    fun versionFallsBackBeforeInitAndWhenNativeLoadFails() {
        assertEquals("26.12.22", XrayFactory.version)
        XrayFactory.initializeProbe { throw UnsatisfiedLinkError("libxray.so missing") }
        val error = XrayFactory.initError
        assertNotNull(error)
        assertTrue(error!!.contains("Xray 内核初始化失败"))
        // 初始化失败不影响版本号的兜底展示。
        assertEquals("26.12.22", XrayFactory.version)

        val thrown = runCatching { XrayFactory.create() }.exceptionOrNull()
        assertTrue(thrown is IllegalStateException)
        assertEquals(error, thrown!!.message)
    }

    @Test
    fun initializeFailureIsIdempotentAndDoesNotAffectOtherKernels() {
        val singBoxBefore = SingBoxFactory.initError
        var probeCalls = 0
        XrayFactory.initializeProbe {
            probeCalls++
            throw UnsatisfiedLinkError("no libxray")
        }
        assertNotNull(XrayFactory.initError)
        // 已失败后再次 initialize 不重复探测、不覆盖失败原因。
        XrayFactory.initializeProbe {
            probeCalls++
            "26.12.22"
        }
        assertEquals(1, probeCalls)
        assertNotNull(XrayFactory.initError)
        assertEquals(singBoxBefore, SingBoxFactory.initError)
        assertNotNull(EngineRegistry.factory(KernelEngine.SING_BOX))
        assertEquals(KernelEngine.XRAY, XrayFactory.id)
        assertEquals(ConfigFormat.XRAY_JSON, XrayFactory.format)
        assertEquals("Xray", XrayFactory.displayName)
    }

    @Test
    fun initializeSuccessReportsVersionAndCreatesEngine() {
        XrayFactory.initializeProbe { "v26.12.22" }
        assertNull(XrayFactory.initError)
        assertEquals("26.12.22", XrayFactory.version)
        val engine = XrayFactory.create()
        assertEquals(KernelEngine.XRAY, engine.id)
        assertEquals(ConfigFormat.XRAY_JSON, engine.format)
        assertNull(XrayFactory.validateConfig("""{"outbounds":[]}"""))
    }

    @Test
    fun versionMismatchIsExposedButDoesNotThrowFromInitialize() {
        XrayFactory.initializeProbe { "1.2.3" }
        val error = XrayFactory.initError
        assertNotNull(error)
        assertTrue(error!!.contains("版本不匹配"))
        assertTrue(runCatching { XrayFactory.create() }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun refusesPrereleaseAndLongerVersionEvenWhenThePrefixMatches() {
        for (reported in listOf("v26.12.22-rc.1", "26.12.220")) {
            XrayFactory.resetForTest()
            XrayFactory.initializeProbe { reported }
            assertTrue(XrayFactory.initError.orEmpty().contains("版本不匹配"))
            assertTrue(runCatching { XrayFactory.create() }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test
    fun validateConfigRejectsEmptyAndMalformedJsonWithoutNativeCheck() {
        XrayFactory.initializeProbe { "26.12.22" }
        assertNull(XrayFactory.initError)
        val empty = XrayFactory.validateConfig("")
        assertNotNull(empty)
        val malformed = XrayFactory.validateConfig("{not json")
        assertNotNull(malformed)
        assertTrue(malformed!!.contains("JSON"))
        val notObject = XrayFactory.validateConfig("[]")
        assertNotNull(notObject)
        assertTrue(notObject!!.contains("JSON 对象"))
        // 初始化失败原因优先于配置校验。
        XrayFactory.resetForTest()
        XrayFactory.initializeProbe { throw UnsatisfiedLinkError("no libxray") }
        assertEquals(XrayFactory.initError, XrayFactory.validateConfig("""{"outbounds":[]}"""))
    }
}
