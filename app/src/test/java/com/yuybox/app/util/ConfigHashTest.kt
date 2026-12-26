package com.yuybox.app.util

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** 配置/重载 hash 必须纳入 engine+format：同配置切内核不得被幂等跳过。 */
class ConfigHashTest {
    @Test
    fun hashIncludesEngineAndFormat() {
        val config = """{"outbounds":[]}"""
        val singBox = ConfigHash.of(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON, config)
        val xray = ConfigHash.of(KernelEngine.XRAY, ConfigFormat.XRAY_JSON, config)
        val mihomo = ConfigHash.of(KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML, config)
        assertNotEquals(singBox, xray)
        assertNotEquals(xray, mihomo)
        assertNotEquals(singBox, mihomo)
        // 同一内核+格式+配置：稳定复现
        assertEquals(singBox, ConfigHash.of(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON, config))
        // 配置文本变化：hash 变化
        assertNotEquals(singBox, ConfigHash.of(KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON, "$config "))
    }
}
