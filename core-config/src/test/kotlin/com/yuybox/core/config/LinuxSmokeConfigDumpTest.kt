package com.yuybox.core.config

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.ServiceMode
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 非真机 Linux 数据面冒烟用的配置导出器（默认 skip；仅设置 YUYBOX_LINUX_SMOKE_DIR 时运行）。
 * 生成 PROXY_ONLY + 本地 mixed 入站的 sing-box/Mihomo/Xray 配置，供开发容器里的官方
 * Linux 二进制做 TCP/UDP/DNS 与两跳链式验证。它不是 Android 真机 TUN 验收。
 */
class LinuxSmokeConfigDumpTest {
    @Test
    fun dumpLinuxSmokeConfigs() {
        val dirText = System.getenv("YUYBOX_LINUX_SMOKE_DIR")?.takeIf { it.isNotBlank() }
        assumeTrue("YUYBOX_LINUX_SMOKE_DIR 未设置，跳过 Linux 数据面配置导出", dirText != null)
        val outDir = File(dirText!!).apply { mkdirs() }
        val uuid = EngineFixtures.FAKE_UUID
        val settings = AppSettings(
            routeMode = RouteMode.RULE,
            serviceMode = ServiceMode.PROXY_ONLY,
            localMixedEnabled = true,
            localSocksPort = 2080,
            ipv6Mode = Ipv6Mode.DISABLED,
            bypassLan = false,
            bypassCn = false,
            sniffEnabled = false,
        )
        val a = EngineFixtures.profile(
            id = "smoke-a",
            type = Protocols.VLESS,
            server = "127.0.0.1",
            port = 10808,
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.TLS to "false"),
            name = "smoke-a",
        )
        val b = EngineFixtures.profile(
            id = "smoke-b",
            type = Protocols.VLESS,
            server = "127.0.0.1",
            port = 10809,
            fields = mapOf(FieldKeys.UUID to uuid, FieldKeys.TLS to "false"),
            name = "smoke-b",
        )
        val chain = ProxyGroup(
            id = "chain-smoke",
            name = "chain-smoke",
            type = GroupType.CHAIN,
            members = listOf("smoke-a", "smoke-b"),
        )
        val directRequest = ConfigRequest(
            profiles = listOf(a),
            groups = emptyList(),
            rules = emptyList(),
            selectedProfileId = a.id,
            settings = settings,
            workingDir = outDir.absolutePath,
        )
        val chainRequest = ConfigRequest(
            profiles = listOf(a, b),
            groups = listOf(chain),
            rules = emptyList(),
            selectedProfileId = chain.id,
            settings = settings,
            workingDir = outDir.absolutePath,
        )
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val direct = EngineConfigs.generate(directRequest, engine)
            assertTrue("$engine direct 配置生成失败：$direct", direct is EngineConfigResult.Success)
            val chainResult = EngineConfigs.generate(chainRequest, engine)
            assertTrue("$engine chain 配置生成失败：$chainResult", chainResult is EngineConfigResult.Success)
            val ext = (direct as EngineConfigResult.Success).format.extension
            val prefix = when (engine) {
                KernelEngine.SING_BOX -> "singbox"
                KernelEngine.MIHOMO -> "mihomo"
                KernelEngine.XRAY -> "xray"
            }
            File(outDir, "$prefix-direct.$ext").writeText(direct.content)
            File(outDir, "$prefix-chain.$ext").writeText((chainResult as EngineConfigResult.Success).content)
        }
        // 只给链式的 sing-box/mihomo/xray 留下成功标记
        File(outDir, "DONE").writeText("ok")
    }
}
