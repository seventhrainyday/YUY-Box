package com.yuybox.app.engine

import com.yuybox.core.model.PerAppVpnMode

/** IPv4/IPv6 地址 + 前缀长度（例如 172.19.0.1/30 → Cidr("172.19.0.1", 30)）。 */
data class Cidr(val address: String, val prefix: Int)

/** 分应用 VPN 策略（Android 的按应用绕过/仅代理；与路由规则里的按应用出站无关）。 */
data class PerAppPolicy(
    val mode: PerAppVpnMode,
    val packages: List<String>,
) {
    companion object {
        /** 保留空白名单给 openTun 拒绝，只有空黑名单才等价于无限制。 */
        fun from(settings: com.yuybox.core.model.AppSettings): PerAppPolicy? {
            if (!settings.perAppVpnEnabled) return null
            val packages = normalizePerAppPackages(settings.perAppVpnPackages)
            if (packages.isEmpty() && settings.perAppVpnMode == PerAppVpnMode.DENYLIST) return null
            return PerAppPolicy(settings.perAppVpnMode, packages)
        }
    }
}

/**
 * 分应用包名统一规范化：trim、去空、去重、排序。
 * 三核构建 [PerAppPolicy] 与 TUN 指纹必须使用同一口径，避免同一组包名因顺序/空白/重复
 * 产生不同指纹或重复调用 addAllowed/DisallowedApplication。
 */
fun normalizePerAppPackages(packages: List<String>): List<String> =
    packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

/**
 * 引擎创建 TUN 所需的一切，与 libbox / Android VpnService.Builder 的类型解耦。
 * [EngineHost.openTun] 负责把这些地址、路由、DNS、分应用策略落到 Android VpnService.Builder。
 */
data class TunRequest(
    val sessionName: String = "YUY-Box",
    val mtu: Int = 9000,
    val ipv4Addresses: List<Cidr> = emptyList(),
    val ipv6Addresses: List<Cidr> = emptyList(),
    /** DNS 服务器地址；[addDnsServers] 为 false 时（内核关闭 DNS）不得返回给系统。 */
    val dnsServers: List<String> = emptyList(),
    val addDnsServers: Boolean = true,
    val autoRoute: Boolean = true,
    val ipv4Routes: List<Cidr> = emptyList(),
    val ipv6Routes: List<Cidr> = emptyList(),
    val ipv4ExcludeRoutes: List<Cidr> = emptyList(),
    val ipv6ExcludeRoutes: List<Cidr> = emptyList(),
    val allowBypass: Boolean = false,
    val metered: Boolean = false,
    /** null 表示不限制应用（所有应用进入隧道）。 */
    val perApp: PerAppPolicy? = null,
    /**
     * 是否把本应用自身排除在 VPN 之外。sing-box 通过 PlatformInterface.protect 保护自身出站 socket，
     * 保持 false；Mihomo/Xray 当前没有 JNI protect 回调，必须由宿主把自身包名加入 disallowed，
     * 避免引擎出站流量回环进入 TUN。
     */
    val excludeSelf: Boolean = false,
)

/**
 * 建 TUN 参数指纹：reload 复用同一 TUN fd 前必须比较；任何影响 VpnService.Builder 的参数
 * （MTU、IPv6 地址、DNS 服务器、路由、per-app、allowBypass、excludeSelf 等）变化都不得静默复用。
 *
 * 每个字段用「字段名=长度:值」编码，避免用分隔符拼接时字符串内容包含分隔符导致的字段串位；
 * [TunRequest] 新增字段时必须同步加入这里，否则 reload 会静默沿用旧 TUN。
 */
fun TunRequest.tunFingerprint(): String = buildString {
    fun field(name: String, value: String) {
        append(name).append('=').append(value.length).append(':').append(value).append('\n')
    }
    fun cidrs(values: List<Cidr>): String = values.joinToString(",") { "${it.address}/${it.prefix}" }

    // 编码版本：编码方式变化时递增，保证新旧指纹不会偶然相等。
    field("format", "2")
    field("sessionName", sessionName)
    field("mtu", mtu.toString())
    field("ipv4Addresses", cidrs(ipv4Addresses))
    field("ipv6Addresses", cidrs(ipv6Addresses))
    field("dnsServers", dnsServers.joinToString(","))
    field("addDnsServers", addDnsServers.toString())
    field("autoRoute", autoRoute.toString())
    field("ipv4Routes", cidrs(ipv4Routes))
    field("ipv6Routes", cidrs(ipv6Routes))
    field("ipv4ExcludeRoutes", cidrs(ipv4ExcludeRoutes))
    field("ipv6ExcludeRoutes", cidrs(ipv6ExcludeRoutes))
    field("allowBypass", allowBypass.toString())
    field("metered", metered.toString())
    field("perApp", perApp?.let { "${it.mode}:${normalizePerAppPackages(it.packages).joinToString(",")}" } ?: "all")
    field("excludeSelf", excludeSelf.toString())
}

/** 连接所属进程；[packages] 为 Android 包名列表（可能为空）。 */
data class SocketOwner(
    val userId: Int = -1,
    val userName: String = "",
    val processPath: String = "",
    val packages: List<String> = emptyList(),
)

/** 日志只标注系统能唯一确认的包。不得缓存 UID、猜测共享 UID 的首包或影响选路。 */
internal fun EngineHost.routePackage(uid: Int): String {
    if (uid <= 0) return "<unknown>"
    val owner = runCatching { ownerForUid(uid) }.getOrNull()
    if (owner == null || owner.userId != uid) return "<unknown>"
    if (owner.packages.size > 1) return "<shared>"
    return owner.packages.singleOrNull()?.takeIf { name ->
        name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '.' || it == '_' }
    } ?: "<unknown>"
}

enum class HostInterfaceType { WIFI, CELLULAR, ETHERNET, OTHER }

/** 底层（非 VPN）网络接口，已排除 VPN 自身 TUN。 */
data class HostInterface(
    val index: Int,
    val name: String,
    val mtu: Int = 0,
    /** `host/prefix` 形式，例如 `192.168.1.5/24`。 */
    val addresses: List<String> = emptyList(),
    val dnsServers: List<String> = emptyList(),
    val gateways: List<String> = emptyList(),
    /** POSIX IFF_* 标志位。 */
    val flags: Int = 0,
    val type: HostInterfaceType = HostInterfaceType.OTHER,
    val metered: Boolean = false,
)

/** 系统底层（非 VPN）网络；auto_detect_interface 语义由各引擎自行处理。 */
data class HostNetwork(
    val name: String,
    val index: Int,
    val expensive: Boolean = false,
    val constrained: Boolean = false,
)

/** 底层网络变化监听（由各引擎适配成自己的回调）。默认无操作。 */
interface DefaultInterfaceListener {
    fun onDefaultInterfaceChanged(network: HostNetwork) {}
    fun onNoDefaultInterface() {}
}

/**
 * 引擎可用的 Android/VpnService 能力。EngineHost 由 YuyVpnService 实现并跨引擎复用；
 * C/D 线的 Mihomo/Xray 引擎只依赖本接口即可建立 TUN / 保护套接字 / 查询进程归属。
 *
 * 线程约定：这些方法可能在任意线程（含内核线程）被调用，实现必须自身线程安全，
 * 且不得依赖服务的 sessionMutex（否则与 start/reload 锁互等）。
 */
interface EngineHost {
    /** Screen power state, used to avoid frequent telemetry while the screen is off. */
    fun isInteractive(): Boolean = true

    /** 建立 TUN 并返回 fd。同一时刻只允许一个 TUN：实现负责先关闭旧 fd。 */
    fun openTun(request: TunRequest): Int

    /** 关闭当前 TUN（若存在）。 */
    fun closeTun()

    /** 保护出站套接字，避免流量回环进入 TUN。 */
    fun protectSocket(fd: Int): Boolean

    /** 查询连接所属进程；找不到返回 null（引擎自行决定是否抛错）。 */
    fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): SocketOwner?

    /** 仅对内核已查得的 UID 在决策时重新核验包名，不能代替原始 socket 查询。 */
    fun ownerForUid(uid: Int): SocketOwner? = null

    /** 当前可用的底层网络接口（必须排除 VPN 自身接口）。 */
    fun interfaces(): List<HostInterface>

    /** 开始监听系统默认底层接口变化。 */
    fun startDefaultInterfaceMonitor(listener: DefaultInterfaceListener)

    /** 停止监听（只移除自己的 listener）。 */
    fun closeDefaultInterfaceMonitor(listener: DefaultInterfaceListener)

    /** 引擎注册了自己的 TUN 接口名（用于日志/验收）。 */
    fun registerTunInterface(name: String)

    /** 当前选中的底层（非 VPN）网络；没有可用网络时返回 null。 */
    fun underlyingNetwork(): HostNetwork?

    /** 底层网络变化（切换/丢失）回调；返回注销句柄。 */
    fun addUnderlyingNetworkListener(listener: () -> Unit): AutoCloseable = AutoCloseable { }

    /** 清空系统 DNS 缓存（可选）。 */
    fun clearDnsCache() = Unit
}
