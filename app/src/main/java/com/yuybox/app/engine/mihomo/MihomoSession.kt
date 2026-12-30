package com.yuybox.app.engine.mihomo

import com.yuybox.app.engine.Cidr
import com.yuybox.app.engine.PerAppPolicy
import com.yuybox.app.engine.TunRequest
import com.yuybox.app.engine.localIpv6ExclusionsWithoutFakeIp
import com.yuybox.app.engine.withIpv6Capture
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.ServiceMode
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.security.SecureRandom

/** 每次会话随机生成的 Clash API 端点：只监听回环 + 随机 secret。 */
internal data class MihomoControllerEndpoint(val address: String, val port: Int, val secret: String) {
    val baseUrl: String get() = "http://$address"
}

/**
 * Mihomo 会话参数构造（纯 JVM，便于单测）：
 * - Clash API 只允许 `127.0.0.1:<随机端口>` + 32 字节随机 secret（绝不 0.0.0.0、绝不空/固定）；
 * - TUN 由 EngineHost（YuyVpnService）创建，参数与 sing-box 生成器保持一致：
 *   IPv4 172.19.0.1/30、IPv6 fdfe:dcba:9876::1/126 与 JNI 的绑定地址一致。禁用 IPv6 仍捕获并拒绝，
 *   DNS 指向 TUN 内下一跳地址，禁用 IPv6 或仅代理时不下发 IPv6 DNS，
 *   分应用与 allowBypass 透传给 VpnService.Builder。
 */
internal object MihomoSession {
    const val DEFAULT_IPV4_ADDRESS = "172.19.0.1"
    const val DEFAULT_IPV4_PREFIX = 30
    const val DEFAULT_IPV6_ADDRESS = "fdfe:dcba:9876::1"
    const val DEFAULT_IPV6_PREFIX = 126

    /** 32 字节随机 secret → 64 位小写 hex（只含安全字符，避免 HTTP 头转义问题）。 */
    fun newSecret(random: SecureRandom): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    /**
     * 在 127.0.0.1 上找一个空闲端口。ServerSocket 绑定回环后立即关闭；
     * 端口由内核真正监听，极小概率被抢占，探测失败时由调用方重试。
     */
    fun pickLoopbackPort(): Int {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { socket ->
            return socket.localPort
        }
    }

    fun newController(random: SecureRandom, portPicker: () -> Int = { pickLoopbackPort() }): MihomoControllerEndpoint {
        val port = portPicker()
        require(port in 1..65535) { "无效的 Clash API 端口：$port" }
        return MihomoControllerEndpoint(address = "127.0.0.1:$port", port = port, secret = newSecret(random))
    }

    /**
     * 查找承载指定 TUN 地址的系统接口名（Android 上通常是 tun0/tun1）。
     * 只用于上报 TunRegistered 日志；找不到返回 null（不阻塞启动）。
     */
    fun findTunInterfaceName(expectedAddress: String = DEFAULT_IPV4_ADDRESS): String? = runCatching {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching null
        for (iface in interfaces) {
            if (!iface.isUp) continue
            val matched = iface.interfaceAddresses.any { addr ->
                addr.address?.hostAddress?.substringBefore('%') == expectedAddress
            }
            if (matched) return@runCatching iface.name
        }
        null
    }.getOrNull()

    /**
     * 构造 TUN 请求；仅 VPN 模式返回非空（PROXY_ONLY 不建立 TUN，返回 null）。
     * 与 MihomoConfigGenerator 的 tun 配置对应：stack/mtu 在 YAML 里，地址/路由/DNS/分应用由 VpnService 负责。
     */
    fun buildTunRequest(settings: AppSettings): TunRequest? {
        if (settings.serviceMode != ServiceMode.VPN) return null
        val exclude6 = if (settings.ipv6Mode == Ipv6Mode.PROXY_ONLY) {
            localIpv6ExclusionsWithoutFakeIp
        } else {
            emptyList()
        }
        val perApp = PerAppPolicy.from(settings)
        return TunRequest(
            sessionName = "YUY-Box",
            mtu = settings.tunMtu.coerceIn(1280, 65535),
            ipv4Addresses = listOf(Cidr(DEFAULT_IPV4_ADDRESS, DEFAULT_IPV4_PREFIX)),
            ipv6Addresses = listOf(Cidr(DEFAULT_IPV6_ADDRESS, DEFAULT_IPV6_PREFIX)),
            dnsServers = listOf("172.19.0.2", "fdfe:dcba:9876::2"),
            addDnsServers = true,
            autoRoute = true,
            ipv4Routes = emptyList(),
            ipv6Routes = emptyList(),
            ipv4ExcludeRoutes = emptyList(),
            ipv6ExcludeRoutes = exclude6,
            allowBypass = settings.allowBypass,
            metered = false,
            perApp = perApp,
            // Mihomo JNI 当前没有 VpnService.protect 回调：宿主必须排除自身包名，避免出站回环。
            excludeSelf = true,
        ).withIpv6Capture(settings.ipv6Mode)
    }
}
