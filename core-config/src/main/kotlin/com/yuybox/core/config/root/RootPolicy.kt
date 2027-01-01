package com.yuybox.core.config.root

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.IpStrategy
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.ServiceMode

/** Fixed messages only: never interpolate privileged output, configuration or node data. */
enum class RootError(val description: String) {
    ROOT_SU_UNAVAILABLE("未找到可用 su；root 截流未接管网络"),
    ROOT_PERMISSION_DENIED("root 授权被拒绝或不可用；未切换到其他服务模式"),
    ROOT_SU_TIMEOUT("root 命令超时；请检查 root 管理器授权与残留状态"),
    ROOT_TOOL_MISSING("缺少 ip、iptables 或 ip6tables，无法建立完整阻断保护"),
    ROOT_KERNEL_UNSUPPORTED("内核或 SELinux 不允许所选模式、owner、connmark 或策略路由"),
    ROOT_PROBE_IDENTITY_FAILED("探测 root 身份失败；请查看日志中的 identity 命令与错误详情"),
    ROOT_PROBE_TOOL_FAILED("探测所需系统工具失败；日志列明缺失的工具"),
    ROOT_PROBE_ROUTE_FAILED("探测 IPv4 路由表失败；请查看失败命令与 stderr"),
    ROOT_PROBE_RULE_FAILED("探测 IPv4 策略路由失败；请查看失败命令与 stderr"),
    ROOT_PROBE_TUN_FAILED("探测 TUN 设备失败；请查看设备检查详情"),
    ROOT_PROBE_BPF_FAILED("探测 eBPF 后端失败；请查看 helper 命令与 stderr"),
    ROOT_PROBE_CONFLICT_FAILED("探测发现对象冲突或无法确认归属；未覆盖现有对象"),
    ROOT_PROBE_CHAIN_FAILED("探测专用防火墙链失败；日志包含协议族、表与失败命令"),
    ROOT_PROBE_OWNER_FAILED("探测防火墙 owner 扩展失败；请查看命令与 stderr"),
    ROOT_PROBE_MARK_FAILED("探测防火墙 MARK 扩展失败；请查看命令与 stderr"),
    ROOT_PROBE_CONNMARK_FAILED("探测防火墙 CONNMARK 扩展失败；请查看命令与 stderr"),
    ROOT_PROBE_ADDRTYPE_FAILED("探测防火墙 addrtype 扩展失败；请查看命令与 stderr"),
    ROOT_PROBE_LOCAL_BYPASS_FAILED("探测本机地址兼容绕过失败；请查看命令与 stderr"),
    ROOT_PROBE_TPROXY_TCP_FAILED("探测 TCP TPROXY 失败；请查看命令与 stderr"),
    ROOT_PROBE_TPROXY_UDP_FAILED("探测 UDP TPROXY 失败；请查看命令与 stderr"),
    ROOT_PROBE_REDIRECT_TCP_FAILED("探测 TCP REDIRECT 失败；请查看命令与 stderr"),
    ROOT_PROBE_REDIRECT_UDP_FAILED("探测 UDP REDIRECT 失败；请查看命令与 stderr"),
    ROOT_PROBE_FILTER_FAILED("探测 IPv4/IPv6 阻断规则失败；请查看命令与 stderr"),
    ROOT_PROBE_CLEANUP_FAILED("探测临时对象清理未确认；残留标记保留，请停止并清理"),
    ROOT_PROBE_STORAGE_FAILED("探测诊断或归属记录无法保存；未报告探测成功"),
    ROOT_PROBE_PROTOCOL_FAILED("探测未返回完整成功标记；请查看日志中的命令、退出码与错误详情"),
    ROOT_RULE_CONFLICT("专用链、mark、策略优先级或路由表冲突；未覆盖其他软件规则"),
    ROOT_RULE_INSTALL_FAILED("root 截流规则安装失败；已有阻断保护保留"),
    ROOT_CLEANUP_FAILED("root 清理未确认；残留标记保留，请重试清理"),
    ROOT_MODE_UNSUPPORTED("请求的运行模式不能用于 root 会话；未切换到其他模式"),
    ROOT_ENGINE_UNSUPPORTED("所选内核不支持此 root 运行模式；Xray 不支持 eBPF"),
    ROOT_IPV6_UNSUPPORTED("root 会话副本必须禁用 IPv6；受管 IPv6 将被阻断"),
    ROOT_FAKEIP_UNSUPPORTED("root 会话副本必须关闭 FakeIP"),
    ROOT_COMBINATION_UNSUPPORTED("所选 root 模式不支持此入站或节点组合"),
    ROOT_APP_RULE_UNSUPPORTED("此 root 模式不能可靠恢复应用 UID，规则模式不支持 PACKAGE/UID 出站规则；应用截流名单仍可用"),
    ROOT_VPN_CONFLICT("已有 VPN 无法安全停止或第三方 VPN 正在运行；root 未接管网络"),
    ROOT_ACTIVE_CONFLICT("root 正在运行或有残留；请先停止并确认清理"),
    ROOT_PACKAGE_UNRESOLVED("应用未安装、不可见或 UID 无效，无法建立 root 应用策略"),
    ROOT_PACKAGE_AMBIGUOUS("PACKAGE 不能唯一匹配共享 UID；请显式使用完整 UID 规则"),
    ROOT_UID_EXCLUDED("规则 UID 不进入 root 截流范围（含 root、本应用和 shell）"),
    ROOT_TOO_MANY_UIDS("root UID 通道超过上限，未截断规则"),
    ROOT_EMPTY_ALLOWLIST("root 应用允许名单为空，未启动空截流会话"),
    ROOT_CONFIG_INVALID("root 配置生成或原生校验失败，请核对节点和规则"),
    ROOT_RESOURCES_UNAVAILABLE("所选 root 内核需要的 GeoIP/GeoSite 或 SRS 资源未就绪或校验失败；请联网更新数据后重试，原规则未禁用"),
    ROOT_CORE_UNAVAILABLE("此安装包缺少所选模式所需的可执行 root 内核或桥接程序"),
    ROOT_LISTENER_UNCONFIRMED("root 进程或 TCP/UDP 监听归属未确认，阻断保护保留"),
    ROOT_PROCESS_DIED("root 内核或控制进程已退出，阻断保护保留"),
    ROOT_PACKAGE_CHANGED("应用 UID 绑定已变化，已阻断；请重新应用 root 配置"),
    ROOT_NETWORK_CHANGED("VPN 或网络规则发生变化，已阻断；请重新应用 root 配置"),
    ROOT_NOTIFICATION_DENIED("root 前台服务需要通知权限，请在系统设置中允许后重试"),
    ROOT_STORAGE_FAILED("无法持久记录 root 接管状态；未报告启动或清理成功"),
    ROOT_CANCELLED("root 启动已被后续命令取消，阻断保护保留"),
}

class RootFailure(val code: RootError) : IllegalStateException(code.name + ": " + code.description)

object RootPolicy {
    const val MARK = "0x01000000/0x01000000"
    const val TABLE = 20200
    const val PRIORITY = 9000
    const val FIRST_PORT = 12380
    const val DNS_PORT = 12509
    const val DNS_TAG = "root-dns"
    const val MAX_UIDS = 128
    const val DEFAULT_TAG = "root-default"
    const val TUN_NAME = "yuyrtun"
    const val TUN_ADDRESS = "172.19.0.1/30"
    const val TUN_GATEWAY = "172.19.0.1"
    const val TUN_PEER = "172.19.0.2"
    const val CT_BASE = 0x59550000
    val BYPASS_UIDS = setOf(0, 2000)
    fun tag(uid: Int) = "root-uid-" + uid

    /** PROXY_ONLY is accepted only for the legacy explicit root entry point. */
    fun effectiveMode(mode: ServiceMode): ServiceMode = when {
        mode == ServiceMode.PROXY_ONLY -> ServiceMode.ROOT_TPROXY
        mode.isRoot -> mode
        else -> throw RootFailure(RootError.ROOT_MODE_UNSUPPORTED)
    }

    /** Never persist this copy: stopping root leaves the user's VPN preferences intact. */
    fun sessionSettings(settings: AppSettings): AppSettings = settings.copy(
        serviceMode = effectiveMode(settings.serviceMode),
        ipv6Mode = Ipv6Mode.DISABLED,
        dns = settings.dns.copy(fakeIp = false, strategy = IpStrategy.IPV4_ONLY),
        localMixedEnabled = false,
        lanShareEnabled = false,
    )

    fun usesBridge(mode: ServiceMode, engine: KernelEngine): Boolean = when (effectiveMode(mode)) {
        ServiceMode.ROOT_TUN2SOCKS, ServiceMode.ROOT_BPF2SOCKS -> true
        ServiceMode.ROOT_TUN -> engine == KernelEngine.XRAY
        else -> false
    }

    fun usesNativeTun(mode: ServiceMode, engine: KernelEngine): Boolean =
        effectiveMode(mode) in setOf(ServiceMode.ROOT_TUN, ServiceMode.ROOT_EBPF) && engine != KernelEngine.XRAY

    fun preservesUid(mode: ServiceMode): Boolean = effectiveMode(mode) in
        setOf(ServiceMode.ROOT_TPROXY, ServiceMode.ROOT_REDIRECT)

    fun preservesUid(mode: ServiceMode, @Suppress("UNUSED_PARAMETER") engine: KernelEngine): Boolean =
        preservesUid(mode)

    fun extension(engine: KernelEngine): String = if (engine == KernelEngine.MIHOMO) "yaml" else "json"

    fun validateAppRules(settings: AppSettings, rules: List<RouteRule>) {
        if (!preservesUid(settings.serviceMode) && settings.routeMode == RouteMode.RULE && rules.any {
                it.enabled && (it.type == RuleType.PACKAGE || it.type == RuleType.UID)
            }) {
            throw RootFailure(RootError.ROOT_APP_RULE_UNSUPPORTED)
        }
    }

    fun validate(settings: AppSettings, engine: KernelEngine) {
        val mode = effectiveMode(settings.serviceMode)
        if (mode == ServiceMode.ROOT_EBPF && engine == KernelEngine.XRAY) {
            throw RootFailure(RootError.ROOT_ENGINE_UNSUPPORTED)
        }
        if (settings.ipv6Mode != Ipv6Mode.DISABLED) throw RootFailure(RootError.ROOT_IPV6_UNSUPPORTED)
        if (settings.dns.fakeIp) throw RootFailure(RootError.ROOT_FAKEIP_UNSUPPORTED)
        if (settings.localMixedEnabled || settings.lanShareEnabled) {
            throw RootFailure(RootError.ROOT_COMBINATION_UNSUPPORTED)
        }
    }
}

/** Pure shell quoting, also used for native paths. User input is never a shell fragment. */
object RootQuote {
    fun word(value: String): String {
        require('\u0000' !in value && '\n' !in value && '\r' !in value)
        return "'" + value.replace("'", "'\"'\"'") + "'"
    }
}
