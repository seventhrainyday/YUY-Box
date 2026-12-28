package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * 三内核 golden 测试（G 线）。
 *
 * 覆盖：
 * - sing-box：复用既有 `golden/vless-reality-rule.json`（EngineConfigs 与旧 ConfigGenerator 必须逐字节一致）；
 *   两跳链式新 golden 待 A 线合并后用 `YUYBOX_UPDATE_GOLDEN=1` 生成；
 * - Mihomo：两跳链式（dialer-proxy）+ Clash 订阅导入(proxies)与规则集分流，文本断言 + golden；
 * - Xray：两跳链式（proxySettings/dialerProxy）+ XHTTP/VLESS Encryption/REALITY/Vision，JSON 结构断言 + golden。
 *
 * 环境变量：
 * - `YUYBOX_UPDATE_GOLDEN=1`：写出/覆盖 golden（与 ConfigGeneratorTest 一致）；写完后必须人工复核 diff 再提交；
 * - `YUYBOX_DUMP_KERNEL_CONFIGS=1`：把成功生成的示例配置写到
 *   `core-config/build/kernel-config-samples/<engine>/<name>.<ext>`，供
 *   `scripts/validate-kernel-configs.sh` 用官方二进制做解析校验；
 * - `YUYBOX_STRICT_ENGINE_TESTS=1`：把“生成器/链式尚未合并”的待定跳过改为失败（CI 全量合并后应打开）。
 *
 * 当前 C/D/A 生成器尚未合并到本分支时，相关用例会以 JUnit assumption 形式标记为 skipped（不是 passed）；
 * 任何真实生成失败（非 ENGINE_NOT_CONFIGURED / 链式未接入）都会直接失败。
 */
class EngineGoldenTest {
    private val strict: Boolean = System.getenv("YUYBOX_STRICT_ENGINE_TESTS") == "1"

    private fun parseJson(content: String): JsonObject = AppJson.parseToJsonElement(content).jsonObject

    private fun pending(reason: String): Nothing {
        if (strict) fail("严格模式：$reason")
        assumeTrue(reason, false)
        // assumeTrue(false) 已抛出 AssumptionViolatedException；下面仅为满足编译器对返回类型的要求。
        throw AssertionError(reason)
    }

    private fun generateSuccess(
        request: ConfigRequest,
        engine: KernelEngine,
        allowPendingChain: Boolean = false,
    ): EngineConfigResult.Success {
        val result = EngineConfigs.generate(request, engine)
        if (result is EngineConfigResult.Failure) {
            val codes = result.errors.map { it.code }.toSet()
            val detail = result.errors.joinToString { "${it.code}@${it.path}: ${it.message}" }
            if ("ENGINE_NOT_CONFIGURED" in codes) {
                pending("$engine 生成器尚未接入（ENGINE_NOT_CONFIGURED），跳过 golden/结构断言：$detail")
            }
            if (allowPendingChain && codes.any { it == "CHAIN_NOT_READY" || it == "ERROR_CHAIN_NOT_READY" || it == "CHAIN_EMPTY" || it == "NO_ACTIVE_PROFILE" }) {
                pending("$engine 链式代理展开尚未接入（${codes.joinToString()}），等待 A 线合并后再生成 golden：$detail")
            }
            fail("$engine 配置生成失败：$detail")
        }
        return result as EngineConfigResult.Success
    }

    private fun assertCommon(result: EngineConfigResult.Success, engine: KernelEngine, format: ConfigFormat) {
        assertEquals(engine, result.engine)
        assertEquals(format, result.format)
        assertTrue("配置内容为空", result.content.isNotBlank())
    }

    private fun goldenPath(engineDir: String, name: String, extension: String): Path {
        val base = Path.of("src/test/resources/golden")
        return if (engineDir.isEmpty()) base.resolve("$name.$extension") else base.resolve(engineDir).resolve("$name.$extension")
    }

    /**
     * 与既有 ConfigGeneratorTest.assertGolden 一致：只有显式设置 YUYBOX_UPDATE_GOLDEN=1 才会写入。
     * 缺少 golden 时给出明确生成命令，绝不自动创建（避免 CI 里悄悄把变化当成通过）。
     */
    private fun assertGolden(engineDir: String, name: String, extension: String, content: String) {
        val path = goldenPath(engineDir, name, extension)
        if (System.getenv("YUYBOX_UPDATE_GOLDEN") == "1") {
            Files.createDirectories(path.parent)
            Files.writeString(path, content)
        }
        if (!Files.exists(path)) {
            fail(
                "缺少 golden：$path。请先合入对应生成器，然后运行 " +
                    "`YUYBOX_UPDATE_GOLDEN=1 ./gradlew :core-config:test --tests '*EngineGoldenTest*'`，" +
                    "人工复核生成内容后提交 golden 文件。",
            )
        }
        assertEquals(
            "golden mismatch for ${if (engineDir.isEmpty()) name else "$engineDir/$name"}：" +
                "核对内核配置语义后再用 YUYBOX_UPDATE_GOLDEN=1 更新并人工复核 diff",
            Files.readString(path),
            content,
        )
    }

    private fun dumpSample(engineDir: String, name: String, extension: String, content: String) {
        if (System.getenv("YUYBOX_DUMP_KERNEL_CONFIGS") != "1") return
        val path = Path.of("build/kernel-config-samples", engineDir, "$name.$extension")
        Files.createDirectories(path.parent)
        Files.writeString(path, content)
    }

    private fun assertYamlBasics(content: String, requireProxyGroups: Boolean) {
        assertTrue("Mihomo YAML 缺少顶层 proxies 段:\n$content", content.contains("proxies:"))
        if (requireProxyGroups) {
            assertTrue("Mihomo YAML 缺少顶层 proxy-groups 段:\n$content", content.contains("proxy-groups:"))
        }
        assertTrue("Mihomo YAML 缺少顶层 rules 段:\n$content", content.contains("rules:"))
    }

    // ------------------------------------------------------------ sing-box

    @Test
    fun goldenSingboxReusesLegacyGolden() {
        val result = generateSuccess(EngineFixtures.legacyRealityRuleScenario(), KernelEngine.SING_BOX)
        assertCommon(result, KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
        assertEquals("g_grpselect", result.finalTag)
        assertTrue("普通节点场景不应产生 chainHopTags", result.chainHopTags.isEmpty())
        // 与现有 ConfigGeneratorTest 共用同一份 golden：新旧入口输出必须完全一致。
        assertGolden("", "vless-reality-rule", "json", result.content)
        dumpSample("singbox", "vless-reality-rule", "json", result.content)
    }

    @Test
    fun goldenSingboxChainTwoHop() {
        val result = generateSuccess(EngineFixtures.chainScenario(), KernelEngine.SING_BOX, allowPendingChain = true)
        assertCommon(result, KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
        val hopTags = ChainTags.hopTags("chain-main", 2)
        assertEquals(hopTags, result.chainHopTags["chain-main"])
        assertEquals(hopTags.last(), result.finalTag)
        assertEquals("c_chainmain_0", hopTags[0])
        assertEquals("c_chainmain_1", hopTags[1])

        val root = parseJson(result.content)
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        val byTag = outbounds.associateBy { it["tag"]!!.jsonPrimitive.content }
        val firstHop = byTag.getValue(hopTags[0])
        val exitHop = byTag.getValue(hopTags[1])
        // sing-box 语义：末跳出站通过 detour 先连首跳；首跳没有 detour。
        assertNull("首跳不应带 detour", firstHop["detour"])
        assertEquals("末跳应以首跳为 detour", hopTags[0], exitHop["detour"]!!.jsonPrimitive.content)
        assertEquals("trojan", exitHop["type"]!!.jsonPrimitive.content)
        assertEquals("198.51.100.11", exitHop["server"]!!.jsonPrimitive.content)

        val route = root["route"]!!.jsonObject
        assertEquals(hopTags.last(), route["final"]!!.jsonPrimitive.content)
        val ruleTargets = route["rules"]!!.jsonArray.map { it.jsonObject }.filter { rule ->
            rule["domain_suffix"]?.jsonArray?.any { it.jsonPrimitive.content == "example.com" } == true
        }
        assertTrue("规则引用 group:chain-main 应指向末跳 tag", ruleTargets.any { it["outbound"]?.jsonPrimitive?.content == hopTags.last() })

        assertGolden("singbox", "chain-two-hop", "json", result.content)
        dumpSample("singbox", "chain-two-hop", "json", result.content)
    }

    // ------------------------------------------------------------ Mihomo

    @Test
    fun goldenMihomoChainTwoHop() {
        val result = generateSuccess(EngineFixtures.chainScenario(), KernelEngine.MIHOMO, allowPendingChain = true)
        assertCommon(result, KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML)
        val hopTags = ChainTags.hopTags("chain-main", 2)
        assertEquals(hopTags, result.chainHopTags["chain-main"])
        assertEquals(hopTags.last(), result.finalTag)
        assertYamlBasics(result.content, requireProxyGroups = false)
        assertTrue("Mihomo 配置应包含首跳出站 tag ${hopTags[0]}\n${result.content}", result.content.contains(hopTags[0]))
        assertTrue("Mihomo 配置应包含末跳出站 tag ${hopTags[1]}\n${result.content}", result.content.contains(hopTags[1]))
        // Mihomo 链式：末跳 proxy 通过 dialer-proxy 指向前一跳（YAML 文本容错，允许引号）。
        val dialerPattern = Regex("""dialer-proxy\s*:\s*['"]?${Regex.escape(hopTags[0])}['"]?""")
        assertTrue(
            "Mihomo 链式应以 dialer-proxy 指向首跳 ${hopTags[0]}，实际配置：\n${result.content}",
            dialerPattern.containsMatchIn(result.content),
        )
        assertGolden("mihomo", "chain-two-hop", "yaml", result.content)
        dumpSample("mihomo", "chain-two-hop", "yaml", result.content)
    }

    @Test
    fun goldenMihomoClashImportAndRuleSetSplit() {
        val request = EngineFixtures.mihomoClashImportScenario()
        val result = generateSuccess(request, KernelEngine.MIHOMO)
        assertCommon(result, KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML)
        assertEquals("Clash 订阅 3 个 proxies 都应生成出站", request.profiles.size, result.profileTags.size)
        assertYamlBasics(result.content, requireProxyGroups = true)
        for (profile in request.profiles) {
            val tag = result.profileTags[profile.id]
            assertNotNull("导入节点 ${profile.name} 缺少 profileTags 映射", tag)
            assertTrue(
                "Mihomo 配置缺少导入节点 ${profile.name}（tag=$tag）",
                result.content.contains(tag!!),
            )
        }
        // 规则集分流：配置里应出现规则集引用/规则提供者；若矩阵最终判定不支持，应由能力校验明确拒绝而不是静默降级。
        val hasRuleSet = result.content.contains("geosite-cn") ||
            result.content.contains("geoip-cn") ||
            result.content.contains("rule-providers") ||
            result.content.contains("GEOSITE") ||
            result.content.contains("GEOIP")
        assertTrue("Mihomo 规则集分流应显式出现在配置中（规则集/provider/GEOSITE），实际：\n${result.content}", hasRuleSet)
        assertTrue("Mihomo rules 应以 MATCH 兜底", result.content.contains("MATCH"))
        assertGolden("mihomo", "clash-import-ruleset", "yaml", result.content)
        dumpSample("mihomo", "clash-import-ruleset", "yaml", result.content)
    }

    // ------------------------------------------------------------ Xray

    @Test
    fun goldenXrayChainTwoHop() {
        val result = generateSuccess(EngineFixtures.chainScenario(), KernelEngine.XRAY, allowPendingChain = true)
        assertCommon(result, KernelEngine.XRAY, ConfigFormat.XRAY_JSON)
        val hopTags = ChainTags.hopTags("chain-main", 2)
        assertEquals(hopTags, result.chainHopTags["chain-main"])
        assertEquals(hopTags.last(), result.finalTag)

        val root = parseJson(result.content)
        assertNotNull("Xray 配置缺少 inbound", root["inbounds"])
        val outbounds = root["outbounds"]!!.jsonArray.map { it.jsonObject }
        val tags = outbounds.mapNotNull { it["tag"]?.jsonPrimitive?.content }
        assertTrue("Xray outbounds 缺少首跳 ${hopTags[0]}：$tags", tags.contains(hopTags[0]))
        assertTrue("Xray outbounds 缺少末跳 ${hopTags[1]}：$tags", tags.contains(hopTags[1]))
        val exitOutbound = outbounds.first { it["tag"]?.jsonPrimitive?.content == hopTags[1] }
        // Xray 链式：proxySettings.tag（D 线计划）或 streamSettings.sockopt.dialerProxy 指向首跳。
        val dialerTag = exitOutbound["proxySettings"]?.jsonObject?.get("tag")?.jsonPrimitive?.content
            ?: exitOutbound["streamSettings"]?.jsonObject?.get("sockopt")?.jsonObject?.get("dialerProxy")?.jsonPrimitive?.content
        assertEquals("Xray 末跳出站应通过 proxySettings/dialerProxy 指向首跳", hopTags[0], dialerTag)
        assertTrue("Xray 配置应包含最终出站 tag ${hopTags.last()}", result.content.contains("\"${hopTags.last()}\""))

        assertGolden("xray", "chain-two-hop", "json", result.content)
        dumpSample("xray", "chain-two-hop", "json", result.content)
    }

    @Test
    fun goldenXrayXhttpVlessEncryptionRealityVision() {
        val request = EngineFixtures.xrayAdvancedScenario()
        val result = generateSuccess(request, KernelEngine.XRAY)
        assertCommon(result, KernelEngine.XRAY, ConfigFormat.XRAY_JSON)
        assertEquals(2, result.profileTags.size)
        val root = parseJson(result.content)
        val outboundTags = root["outbounds"]!!.jsonArray.mapNotNull { it.jsonObject["tag"]?.jsonPrimitive?.content }
        for (profile in request.profiles) {
            val tag = result.profileTags[profile.id]
            assertNotNull("节点 ${profile.name} 缺少 profileTags 映射", tag)
            assertTrue("Xray outbounds 缺少节点 ${profile.name}（tag=$tag）：$outboundTags", outboundTags.contains(tag!!))
        }
        assertTrue("Xray 配置应保留 XHTTP transport", result.content.contains("xhttp"))
        assertTrue("Xray 配置应保留 VLESS Encryption 参数", result.content.contains(EngineFixtures.FAKE_VLESS_ENCRYPTION))
        assertTrue("Xray 配置应保留 Reality 设置", result.content.contains("reality"))
        assertTrue("Xray 配置应保留 Vision flow", result.content.contains("xtls-rprx-vision"))
        assertGolden("xray", "xhttp-vless-encryption", "json", result.content)
        dumpSample("xray", "xhttp-vless-encryption", "json", result.content)
    }

    @Test
    fun goldenXrayFakeIpEnabled() {
        val settings = EngineFixtures.baseSettings().let { base ->
            base.copy(dns = base.dns.copy(fakeIp = true))
        }
        val node = EngineFixtures.profile(
            id = "fakeip-node",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to EngineFixtures.FAKE_UUID,
                FieldKeys.TLS to "true",
                FieldKeys.SNI to "edge.example.com",
            ),
            name = "FakeIP Node",
        )
        val request = EngineFixtures.request(listOf(node), selected = node.id, settings = settings)
        val result = generateSuccess(request, KernelEngine.XRAY)
        assertCommon(result, KernelEngine.XRAY, ConfigFormat.XRAY_JSON)
        val root = parseJson(result.content)
        val fakeDns = root["fakeDns"]?.jsonArray
            ?: error("Xray FakeIP 开启时必须输出 top-level fakeDns 数组")
        val pools = fakeDns.map { it.jsonObject }
        assertTrue("fakeDns 应包含 IPv4 池：$pools", pools.any { it["ipPool"]?.jsonPrimitive?.content == "198.18.0.0/15" && it["poolSize"]?.jsonPrimitive?.content == "65535" })
        assertTrue("fakeDns 应包含 IPv6 池：$pools", pools.any { it["ipPool"]?.jsonPrimitive?.content == "2001:2::/48" && it["poolSize"]?.jsonPrimitive?.content == "32768" })
        assertGolden("xray", "fakeip-dns", "json", result.content)
        dumpSample("xray", "fakeip-dns", "json", result.content)
    }

    @Test
    fun xrayFakeIpUsesOnlyIpv4PoolWhenIpv6Disabled() {
        val base = EngineFixtures.baseSettings()
        val settings = base.copy(
            ipv6Mode = com.yuybox.core.model.Ipv6Mode.DISABLED,
            dns = base.dns.copy(fakeIp = true, strategy = com.yuybox.core.model.IpStrategy.IPV4_ONLY),
        )
        val node = EngineFixtures.profile(
            id = "fakeip-v4",
            type = Protocols.VLESS,
            port = 443,
            fields = mapOf(FieldKeys.UUID to EngineFixtures.FAKE_UUID, FieldKeys.TLS to "true", FieldKeys.SNI to "edge.example.com"),
        )
        val request = EngineFixtures.request(listOf(node), selected = node.id, settings = settings)
        val result = generateSuccess(request, KernelEngine.XRAY)
        val root = parseJson(result.content)
        val pools = root["fakeDns"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, pools.size)
        assertEquals("198.18.0.0/15", pools[0]["ipPool"]?.jsonPrimitive?.content)
    }

    // ------------------------------------------------------------ 三内核绕过大陆（A 项）

    @Test
    fun goldenSingboxBypassCn() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(), KernelEngine.SING_BOX)
        assertCommon(result, KernelEngine.SING_BOX, ConfigFormat.SING_BOX_JSON)
        val root = parseJson(result.content)
        val rules = root["route"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val directTags = rules.filter { it["outbound"]?.jsonPrimitive?.content == "direct" }
            .flatMap { r -> r["rule_set"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty() }
        assertTrue("sing-box bypassCn 应使用 geosite-cn/geoip-cn .srs 直连规则，实际=$directTags", directTags.containsAll(listOf("geosite-cn", "geoip-cn")))
        assertGolden("singbox", "bypass-cn", "json", result.content)
        dumpSample("singbox", "bypass-cn", "json", result.content)
    }

    @Test
    fun goldenMihomoBypassCn() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(), KernelEngine.MIHOMO)
        assertCommon(result, KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML)
        assertTrue("Mihomo bypassCn 应生成 GEOSITE,cn 直连", result.content.contains("GEOSITE,cn,DIRECT"))
        assertTrue("Mihomo bypassCn 应生成 GEOIP,cn 直连", result.content.contains("GEOIP,cn,DIRECT,no-resolve"))
        assertTrue("Mihomo 应使用离线 geodata-mode", result.content.contains("geodata-mode: true"))
        assertTrue("Mihomo 绕过大陆不应再引用 .srs", !result.content.contains("geosite-cn.srs"))
        assertGolden("mihomo", "bypass-cn", "yaml", result.content)
        dumpSample("mihomo", "bypass-cn", "yaml", result.content)
    }

    @Test
    fun goldenMihomoBypassCnWithFakeIpKeepsDnsDirect() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(fakeIp = true), KernelEngine.MIHOMO)
        assertTrue("FakeIP 开启时国内域名应进入 fake-ip-filter", result.content.contains("fake-ip-filter") && result.content.contains("geosite:cn"))
        assertTrue("FakeIP 开启时国内域名 DNS 应走直连策略", result.content.contains("geosite:cn") && result.content.contains("nameserver-policy"))
        assertTrue("Mihomo 应持久化 fakeip 映射", result.content.contains("store-fake-ip: true"))
        assertTrue("FakeIP 开启时仍保留绕过大陆直连规则", result.content.contains("GEOSITE,cn,DIRECT"))
    }

    @Test
    fun goldenXrayBypassCn() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(), KernelEngine.XRAY)
        assertCommon(result, KernelEngine.XRAY, ConfigFormat.XRAY_JSON)
        val root = parseJson(result.content)
        val rules = root["routing"]!!.jsonObject["rules"]!!.jsonArray.map { it.jsonObject }
        val geoSiteDirect = rules.any { r ->
            r["outboundTag"]?.jsonPrimitive?.content == "direct" &&
                r["domain"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:cn" } == true
        }
        val geoIpDirect = rules.any { r ->
            r["outboundTag"]?.jsonPrimitive?.content == "direct" &&
                r["ip"]?.jsonArray?.any { it.jsonPrimitive.content == "geoip:cn" } == true
        }
        assertTrue("Xray bypassCn 应生成 geosite:cn 直连", geoSiteDirect)
        assertTrue("Xray bypassCn 应生成 geoip:cn 直连", geoIpDirect)
        val dnsServers = root["dns"]!!.jsonObject["servers"]!!.jsonArray.map { it.jsonObject }
        assertTrue(
            "Xray 国内域名 DNS 应走直连 DNS 服务器（geosite:cn）",
            dnsServers.any { s -> s["domains"]?.jsonArray?.any { it.jsonPrimitive.content == "geosite:cn" } == true },
        )
        assertGolden("xray", "bypass-cn", "json", result.content)
        dumpSample("xray", "bypass-cn", "json", result.content)
    }

    @Test
    fun singboxFakeIpEnablesPersistentCacheFile() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(fakeIp = true), KernelEngine.SING_BOX)
        val root = parseJson(result.content)
        val cache = root["experimental"]?.jsonObject?.get("cache_file")?.jsonObject
        assertNotNull("sing-box FakeIP 应启用 experimental.cache_file 持久化映射", cache)
        assertEquals("true", cache!!["enabled"]?.jsonPrimitive?.content)
        assertEquals("true", cache["store_fakeip"]?.jsonPrimitive?.content)
        assertTrue(cache["path"]?.jsonPrimitive?.content.orEmpty().endsWith("cache.db"))
    }

    @Test
    fun xrayFakeIpForcesSniffingAndMetadataRestore() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(fakeIp = true), KernelEngine.XRAY)
        val root = parseJson(result.content)
        val tun = root["inbounds"]!!.jsonArray.first { it.jsonObject["tag"]?.jsonPrimitive?.content == "tun-in" }.jsonObject
        val sniffing = tun["sniffing"]?.jsonObject
        assertNotNull("Xray FakeIP 必须带 sniffing", sniffing)
        assertEquals("true", sniffing!!["enabled"]?.jsonPrimitive?.content)
        val metadataOnly = sniffing["metadataOnly"]?.jsonPrimitive?.content
        assertTrue("FakeIP 必须使用 metadataOnly=false 以保留内容嗅探/明确覆盖语义，实际=$metadataOnly", metadataOnly == "false" || metadataOnly == null)
        assertTrue(sniffing["destOverride"]!!.jsonArray.any { it.jsonPrimitive.content == "fakedns" })
        assertTrue("FakeIP 配置必须生成 fakeDns 池", root["fakeDns"] != null)
    }

    @Test
    fun mihomoFakeIpBypassRulesNeverSendFakeIpRangeDirect() {
        val result = generateSuccess(EngineFixtures.bypassCnScenario(fakeIp = true), KernelEngine.MIHOMO)
        val yaml = (result as EngineConfigResult.Success).content
        assertTrue("bypassLan 不得把 FakeIP 段 198.18.0.0/15 直连：\n$yaml", !yaml.contains("IP-CIDR,198.18.0.0/15,DIRECT"))
        assertTrue("direct DNS bootstrap 必须是纯 IP UDP/TCP", yaml.contains("default-nameserver") && yaml.contains("udp://223.5.5.5:53"))
    }

    @Test
    fun bypassCnOffEmitsNoGeoDirectRulesForAnyEngine() {
        val req = EngineFixtures.bypassCnScenario(bypassCn = false)
        val sb = (EngineConfigs.generate(req, KernelEngine.SING_BOX) as EngineConfigResult.Success).content
        assertTrue("sing-box 关闭绕过大陆不应出现 geosite-cn 直连", !sb.contains("\"geosite-cn\""))
        val mh = (EngineConfigs.generate(req, KernelEngine.MIHOMO) as EngineConfigResult.Success).content
        assertTrue("Mihomo 关闭绕过大陆不应出现 GEOSITE,cn 规则", !mh.contains("GEOSITE,cn,DIRECT") && !mh.contains("GEOIP,cn,DIRECT"))
        val xr = (EngineConfigs.generate(req, KernelEngine.XRAY) as EngineConfigResult.Success).content
        assertTrue("Xray 关闭绕过大陆不应出现 geosite:cn/geoip:cn 规则", !xr.contains("geosite:cn") && !xr.contains("geoip:cn"))
    }

    @Test
    fun goldenMihomoGlobalMode() {
        val result = generateSuccess(EngineFixtures.globalRouteScenario(), KernelEngine.MIHOMO)
        assertCommon(result, KernelEngine.MIHOMO, ConfigFormat.MIHOMO_YAML)
        assertTrue("GLOBAL 模式 YAML 应包含 GLOBAL 选择组", result.content.contains("name: \"GLOBAL\""))
        assertGolden("mihomo", "global-mode", "yaml", result.content)
        dumpSample("mihomo", "global-mode", "yaml", result.content)
    }

    @Test
    fun mihomoGlobalModePinsSelectedNodeInExplicitGlobalGroup() {
        val result = generateSuccess(EngineFixtures.globalRouteScenario(), KernelEngine.MIHOMO)
        val yaml = (result as EngineConfigResult.Success).content
        val nodeTag = result.profileTags.values.single()
        assertTrue("GLOBAL 模式必须显式生成 GLOBAL 组：\n$yaml", yaml.contains("name: \"GLOBAL\""))
        // GLOBAL 组 proxies 首项必须是选中的 finalTag，Mihomo 启动即选中，不留 GLOBAL 默认节点窗口。
        val globalIdx = yaml.indexOf("name: \"GLOBAL\"")
        val selectedIdx = yaml.indexOf("- \"$nodeTag\"", globalIdx)
        assertTrue("GLOBAL 组首项应为选中节点 $nodeTag", selectedIdx > globalIdx)
    }

    @Test
    fun mihomoGlobalModePinsGroupFinalTag() {
        val base = EngineFixtures.globalRouteScenario()
        val node = base.profiles[0].copy(groupId = "grp-global")
        val group = com.yuybox.core.model.ProxyGroup(
            id = "grp-global",
            name = "Global Group",
            type = com.yuybox.core.model.GroupType.SELECTOR,
        )
        val request = base.copy(
            profiles = listOf(node),
            groups = listOf(group),
            selectedProfileId = node.id,
            settings = base.settings.copy(selectedProfileId = node.id),
        )
        val result = generateSuccess(request, KernelEngine.MIHOMO)
        val tag = result.groupTags["grp-global"]
        assertNotNull("选中分组必须生成 finalTag 分组 tag", tag)
        val yaml = (result as EngineConfigResult.Success).content
        assertTrue("GLOBAL 组必须存在", yaml.contains("name: \"GLOBAL\""))
        val globalIdx = yaml.indexOf("name: \"GLOBAL\"")
        val groupIdx = yaml.indexOf("name: \"$tag\"")
        assertTrue("分组本身必须生成：$tag", groupIdx >= 0)
        val groupInGlobal = yaml.indexOf("- \"$tag\"", globalIdx)
        assertTrue("GLOBAL 组第一项必须是选中分组的 tag $tag", groupInGlobal > globalIdx)
        // proxies 紧随 GLOBAL；若分组名出现在 GLOBAL 之前或更晚另一个代理，断言需看到本行确在 GLOBAL 块内。
        val block = yaml.substring(globalIdx, minOf(yaml.length, globalIdx + 600))
        assertTrue("GLOBAL 组块首项应为分组：$block", block.contains("- \"$tag\""))
    }

    // ------------------------------------------------------------ 不支持组合：必须明确失败，不能静默生成

    private fun assertRejected(engine: KernelEngine) {
        val tsubasa = EngineFixtures.profile(
            id = "tsubasa-1",
            type = Protocols.TSUBASA,
            fields = emptyMap(),
            name = "Tsubasa",
        )
        val request = EngineFixtures.request(listOf(tsubasa), selected = "tsubasa-1")
        val result = EngineConfigs.generate(request, engine)
        if (result is EngineConfigResult.Failure && result.errors.any { it.code == "ENGINE_NOT_CONFIGURED" }) {
            pending("$engine 生成器尚未接入（ENGINE_NOT_CONFIGURED），跳过不支持组合断言")
        }
        assertTrue(
            "$engine 应明确拒绝 tsubasa 预留协议，不能成功生成或静默回退：" +
                when (result) {
                    is EngineConfigResult.Success -> "success(finalTag=${result.finalTag})"
                    is EngineConfigResult.Failure -> result.errors.joinToString { "${it.code}@${it.path}" }
                },
            result is EngineConfigResult.Failure,
        )
        val failure = result as EngineConfigResult.Failure
        assertTrue("$engine 拒绝时必须给出可读错误", failure.errors.isNotEmpty())
        assertTrue(
            "$engine 错误必须带 code/path/message",
            failure.errors.all { it.code.isNotBlank() && it.path.isNotBlank() && it.message.isNotBlank() },
        )
    }

    @Test
    fun singBoxRejectsReservedTsubasa() = assertRejected(KernelEngine.SING_BOX)

    @Test
    fun mihomoRejectsReservedTsubasa() = assertRejected(KernelEngine.MIHOMO)

    @Test
    fun xrayRejectsReservedTsubasa() = assertRejected(KernelEngine.XRAY)

    @Test
    fun generatorsExposeContractFormats() {
        assertEquals(ConfigFormat.SING_BOX_JSON, EngineConfigs.generator(KernelEngine.SING_BOX).format)
        assertEquals(ConfigFormat.MIHOMO_YAML, EngineConfigs.generator(KernelEngine.MIHOMO).format)
        assertEquals(ConfigFormat.XRAY_JSON, EngineConfigs.generator(KernelEngine.XRAY).format)
        assertEquals(KernelEngine.SING_BOX, EngineConfigs.generator(KernelEngine.SING_BOX).engine)
        assertEquals(KernelEngine.MIHOMO, EngineConfigs.generator(KernelEngine.MIHOMO).engine)
        assertEquals(KernelEngine.XRAY, EngineConfigs.generator(KernelEngine.XRAY).engine)
    }
}
