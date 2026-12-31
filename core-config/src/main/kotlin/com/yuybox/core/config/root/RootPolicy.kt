package com.yuybox.core.config.root

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine

/** Fixed messages only: never interpolate privileged output, configuration or node data. */
enum class RootError(val description: String) {
    ROOT_SU_UNAVAILABLE("未找到可用 su；root 截流未接管网络"),
    ROOT_PERMISSION_DENIED("root 授权被拒绝或不可用；未切换到其他服务模式"),
    ROOT_SU_TIMEOUT("root 命令超时；请检查 root 管理器授权与残留状态"),
    ROOT_TOOL_MISSING("缺少 ip、iptables 或 ip6tables，无法建立完整阻断保护"),
    ROOT_KERNEL_UNSUPPORTED("内核或 SELinux 不允许 TPROXY、owner、connmark 或策略路由"),
    ROOT_RULE_CONFLICT("专用链、mark、策略优先级或路由表冲突；未覆盖其他软件规则"),
    ROOT_RULE_INSTALL_FAILED("root 截流规则安装失败；已有阻断保护保留"),
    ROOT_CLEANUP_FAILED("root 清理未确认；残留标记保留，请重试清理"),
    ROOT_ENGINE_UNSUPPORTED("root TPROXY 第一阶段仅支持 sing-box，不能使用 Mihomo/Xray"),
    ROOT_IPV6_UNSUPPORTED("root TPROXY 第一阶段请先将 IPv6 设为禁用；受管 IPv6 将被阻断"),
    ROOT_FAKEIP_UNSUPPORTED("root TPROXY 第一阶段不支持 FakeIP，请先关闭 FakeIP"),
    ROOT_COMBINATION_UNSUPPORTED("root TPROXY 第一阶段不支持本地 mixed/LAN 分享或此节点组合"),
    ROOT_VPN_CONFLICT("请先停止已有 VPN 与守卫并确认清理，再启动 root TPROXY"),
    ROOT_ACTIVE_CONFLICT("root TPROXY 正在运行或有残留；请先在 root 面板停止并确认清理"),
    ROOT_PACKAGE_UNRESOLVED("应用未安装、不可见或 UID 无效，无法建立 root 应用策略"),
    ROOT_PACKAGE_AMBIGUOUS("PACKAGE 不能唯一匹配共享 UID；请显式使用完整 UID 规则"),
    ROOT_UID_EXCLUDED("规则 UID 不进入 root 截流范围（含 root、本应用和 shell）"),
    ROOT_TOO_MANY_UIDS("root UID 通道超过阶段一上限，未截断规则"),
    ROOT_EMPTY_ALLOWLIST("root 应用允许名单为空，未启动空截流会话"),
    ROOT_CONFIG_INVALID("root 配置生成或原生校验失败，请核对节点和规则"),
    ROOT_CORE_UNAVAILABLE("此安装包缺少可执行的 sing-box root 内核"),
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
    const val MAX_UIDS = 128
    const val DEFAULT_TAG = "root-default"
    const val CT_BASE = 0x59550000
    val BYPASS_UIDS = setOf(0, 2000)
    fun tag(uid: Int) = "root-uid-" + uid

    fun validate(settings: AppSettings, engine: KernelEngine) {
        if (engine != KernelEngine.SING_BOX) throw RootFailure(RootError.ROOT_ENGINE_UNSUPPORTED)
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
