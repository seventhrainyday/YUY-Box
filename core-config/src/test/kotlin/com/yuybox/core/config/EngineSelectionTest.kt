package com.yuybox.core.config

import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 内核选择契约测试（配置生成前的路由，不依赖具体内核生成器是否合并）：
 * - 节点级 engineOverride 优先于全局默认；
 * - 选中 CHAIN 组时取末跳节点的覆盖值（未覆盖则走全局默认）；
 * - EngineConfigs.generate 不显式传 engine 时按上述规则选择。
 */
class EngineSelectionTest {
    private fun node(id: String, engineOverride: KernelEngine? = null) = EngineFixtures.profile(
        id = id,
        type = Protocols.SHADOWSOCKS,
        server = "198.51.100.40",
        port = 8388,
        fields = mapOf(
            com.yuybox.core.model.FieldKeys.METHOD to "aes-256-gcm",
            com.yuybox.core.model.FieldKeys.PASSWORD to EngineFixtures.FAKE_PASSWORD,
        ),
        name = "node-$id",
        engineOverride = engineOverride,
    )

    @Test
    fun globalDefaultEngineIsUsedWithoutOverride() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.MIHOMO)
        val request = EngineFixtures.request(listOf(node("a")), selected = "a", settings = settings)
        assertEquals(KernelEngine.MIHOMO, EngineSelection.resolve(request))
        assertEquals(KernelEngine.MIHOMO, EngineSelection.forProfile(node("a"), settings))
    }

    @Test
    fun profileOverrideWinsOverGlobalDefault() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.SING_BOX)
        val overridden = node("a", engineOverride = KernelEngine.XRAY)
        val request = EngineFixtures.request(listOf(overridden), selected = "a", settings = settings)
        assertEquals(KernelEngine.XRAY, EngineSelection.resolve(request))
        assertEquals(KernelEngine.XRAY, EngineSelection.forProfile(overridden, settings))
    }

    @Test
    fun chainUsesLastHopOverride() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.SING_BOX)
        val first = node("first")
        val last = node("last", engineOverride = KernelEngine.MIHOMO)
        val chain = ProxyGroup(
            id = "chain",
            name = "chain",
            type = GroupType.CHAIN,
            members = listOf("first", "last"),
        )
        val request = EngineFixtures.request(
            profiles = listOf(first, last),
            groups = listOf(chain),
            selected = "chain",
            settings = settings,
        )
        assertEquals(KernelEngine.MIHOMO, EngineSelection.resolve(request))
    }

    @Test
    fun chainFallsBackToDefaultWhenLastHopHasNoOverride() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.XRAY)
        val first = node("first", engineOverride = KernelEngine.MIHOMO)
        val last = node("last")
        val chain = ProxyGroup(
            id = "chain",
            name = "chain",
            type = GroupType.CHAIN,
            members = listOf("first", "last"),
        )
        val request = EngineFixtures.request(
            profiles = listOf(first, last),
            groups = listOf(chain),
            selected = "chain",
            settings = settings,
        )
        // 覆盖值只看末跳；首跳的 MIHOMO 覆盖不参与链整体内核选择。
        assertEquals(KernelEngine.XRAY, EngineSelection.resolve(request))
    }

    @Test
    fun engineConfigsRoutesToSelectedEngineWithoutExplicitArgument() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.SING_BOX)
        val overridden = node("a", engineOverride = KernelEngine.MIHOMO)
        val request = EngineFixtures.request(listOf(overridden), selected = "a", settings = settings)
        val result = EngineConfigs.generate(request)
        // 当前分支 Mihomo 生成器仍是桩，返回 Failure 也足以证明路由到了 Mihomo。
        assertEquals(KernelEngine.MIHOMO, result.engine)
    }

    @Test
    fun chainLastHopWithProfilePrefixUsesItsEngineOverride() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.SING_BOX)
        val first = node("first")
        val last = node("last", engineOverride = KernelEngine.XRAY)
        val chain = ProxyGroup(
            id = "chain",
            name = "chain",
            type = GroupType.CHAIN,
            members = listOf("profile:first", "profile:last"),
        )
        val request = EngineFixtures.request(
            profiles = listOf(first, last),
            groups = listOf(chain),
            selected = "chain",
            settings = settings,
        )
        // 链末跳可能是 `profile:` / 裸 id / 嵌套 group: 引用，必须归一化后取覆盖值，不能静默回退默认内核。
        assertEquals(KernelEngine.XRAY, EngineSelection.resolve(request))
    }

    @Test
    fun chainNestedGroupLastHopUsesDefaultMemberOverride() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.SING_BOX)
        val a = node("a")
        val b = node("b", engineOverride = KernelEngine.MIHOMO)
        val selector = ProxyGroup(
            id = "sel",
            name = "sel",
            type = GroupType.SELECTOR,
            defaultMemberId = "b",
        )
        val chain = ProxyGroup(id = "chain", name = "chain", type = GroupType.CHAIN, members = listOf("profile:a", "group:sel"))
        val request = EngineFixtures.request(
            profiles = listOf(a, b),
            groups = listOf(selector, chain),
            selected = "chain",
            settings = settings,
        )
        assertEquals(KernelEngine.MIHOMO, EngineSelection.resolve(request))
    }

    @Test
    fun directlySelectedSelectorGroupUsesDefaultMemberOverride() {
        val settings = EngineFixtures.baseSettings().copy(defaultEngine = KernelEngine.SING_BOX)
        val a = node("a")
        val b = node("b", engineOverride = KernelEngine.XRAY)
        val selector = ProxyGroup(
            id = "sel",
            name = "sel",
            type = GroupType.SELECTOR,
            defaultMemberId = "b",
        )
        val request = EngineFixtures.request(
            profiles = listOf(a, b),
            groups = listOf(selector),
            selected = "sel",
            settings = settings,
        )
        assertEquals(KernelEngine.XRAY, EngineSelection.resolve(request))
    }
}
