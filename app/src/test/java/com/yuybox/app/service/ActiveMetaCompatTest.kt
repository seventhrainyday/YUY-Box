package com.yuybox.app.service

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.KernelEngine
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ActiveMeta 旧数据兼容：缺 engine/format/version 默认 SING_BOX；损坏 JSON 解码失败由服务兜底。 */
class ActiveMetaCompatTest {
    @Test
    fun legacyMetaWithoutEngineFieldsDecodesToSingBox() {
        val raw = """{"profileTags":{"p1":"p_p1"},"tagProfiles":{"p_p1":"p1"},"finalTag":"p_p1","profileName":"节点","mode":"VPN"}"""
        val meta = AppJson.decodeFromString(ActiveMeta.serializer(), raw)
        assertEquals(KernelEngine.SING_BOX, meta.engine)
        assertEquals(ConfigFormat.SING_BOX_JSON, meta.format)
        assertEquals("", meta.version)
        assertTrue(meta.groupTags.isEmpty())
        assertTrue(meta.chainHopTags.isEmpty())
        assertEquals("旧 meta 缺 groupName 时默认空（标题不拼分组）", "", meta.groupName)
        assertEquals("p_p1", meta.profileTags["p1"])
        assertEquals("p1", meta.tagProfiles["p_p1"])
    }

    @Test
    fun newFieldsRoundTripEngineFormatVersionAndTags() {
        val meta = ActiveMeta(
            profileTags = mapOf("p1" to "p_p1"),
            tagProfiles = mapOf("p_p1" to "p1"),
            groupTags = mapOf("g1" to "g_g1"),
            chainHopTags = mapOf("chain1" to listOf("c_chain1_0", "c_chain1_1")),
            finalTag = "p_p1",
            profileName = "节点",
            groupName = "节点分组",
            mode = "VPN",
            engine = KernelEngine.MIHOMO,
            format = ConfigFormat.MIHOMO_YAML,
            version = "1.19.36",
        )
        val decoded = AppJson.decodeFromString(ActiveMeta.serializer(), AppJson.encodeToString(ActiveMeta.serializer(), meta))
        assertEquals(meta, decoded)
        assertEquals(KernelEngine.MIHOMO, decoded.engine)
        assertEquals(ConfigFormat.MIHOMO_YAML, decoded.format)
        assertEquals("节点分组", decoded.groupName)
        assertEquals(listOf("c_chain1_0", "c_chain1_1"), decoded.chainHopTags["chain1"])
    }

    @Test
    fun legacyConstantDefaultsToSingBoxAndConfigFileNameFollowsFormat() {
        assertEquals(KernelEngine.SING_BOX, ActiveMeta.LEGACY.engine)
        assertEquals(ConfigFormat.SING_BOX_JSON, ActiveMeta.LEGACY.format)
        assertEquals("config.json", ActiveMeta.configFileName(ConfigFormat.SING_BOX_JSON))
        assertEquals("config.json", ActiveMeta.configFileName(ConfigFormat.XRAY_JSON))
        assertEquals("config.yaml", ActiveMeta.configFileName(ConfigFormat.MIHOMO_YAML))
    }

    @Test
    fun corruptMetaFailsDecodeSoServiceMustReportExplicitError() {
        val result = runCatching { AppJson.decodeFromString(ActiveMeta.serializer(), "{not-json") }
        assertTrue(result.isFailure)
    }

    @Test
    fun validateAcceptsLegacyAndConsistentNewMeta() {
        val legacy = AppJson.decodeFromString(
            ActiveMeta.serializer(),
            """{"profileTags":{"p1":"p_p1"},"tagProfiles":{"p_p1":"p1"},"finalTag":"p_p1","profileName":"节点","mode":"VPN"}""",
        )
        assertNull(ActiveMeta.validate(legacy))
        assertNull(
            ActiveMeta.validate(
                ActiveMeta(finalTag = "p_x", engine = KernelEngine.MIHOMO, format = ConfigFormat.MIHOMO_YAML),
            ),
        )
        assertNull(
            ActiveMeta.validate(
                ActiveMeta(finalTag = "p_x", engine = KernelEngine.XRAY, format = ConfigFormat.XRAY_JSON),
            ),
        )
    }

    @Test
    fun validateRejectsMissingFinalTagAndInconsistentEngineFormat() {
        // 缺关键字段：空 meta（finalTag 为空）不能静默当作合法旧会话启动
        assertNotNull(ActiveMeta.validate(ActiveMeta()))
        // 只写了 engine 没写 format：默认 format 与 engine 不一致，视为损坏/缺字段
        val partial = ActiveMeta(finalTag = "p_x", engine = KernelEngine.XRAY)
        assertEquals(ConfigFormat.SING_BOX_JSON, partial.format)
        val reason = ActiveMeta.validate(partial)
        assertTrue(reason != null && reason.contains("xray") && reason.contains("不一致"))
        // 反之只写 format 没写 engine
        val partialFormat = ActiveMeta(finalTag = "p_x", format = ConfigFormat.MIHOMO_YAML)
        assertNotNull(ActiveMeta.validate(partialFormat))
    }
}
