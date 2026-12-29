package com.yuybox.app.engine.singbox

import com.yuybox.app.engine.EngineEvent

/**
 * 27：sing-box `openTun` 的确定性校验策略（纯 JVM 可测）。
 * 任何「空地址名单 / autoRoute=false / Android<13 请求 exclude 路由 / MTU 与设置不一致 /
 * getDNSMode 异常 / fd 无效」都必须明确报错，绝不静默降级成另一个 TUN。
 */
object SingBoxTunPolicy {
    data class Inputs(
        val ipv4AddressCount: Int,
        val ipv6AddressCount: Int,
        val autoRoute: Boolean,
        val requestedExcludeRouteCount: Int,
        val sdkInt: Int,
        val optionsMtu: Int,
        val settingsMtu: Int,
        /** getDNSMode() 抛出的异常描述（null 表示读取成功）。 */
        val dnsModeError: String? = null,
    )

    sealed interface Check {
        data object Ok : Check
        data class Error(val message: String) : Check
    }

    fun validateBuilderInputs(inputs: Inputs): Check {
        if (inputs.ipv4AddressCount <= 0 && inputs.ipv6AddressCount <= 0) {
            return Check.Error("sing-box TUN 地址名单为空（IPv4/IPv6 都未提供），拒绝建立空 TUN")
        }
        if (!inputs.autoRoute) {
            return Check.Error("sing-box TUN 要求 auto_route=true；autoRoute=false 无法保证流量进入隧道，拒绝静默降级")
        }
        if (inputs.requestedExcludeRouteCount > 0 && inputs.sdkInt < 33) {
            return Check.Error(
                "Android ${inputs.sdkInt} 不支持 excludeRoute（请求排除 ${inputs.requestedExcludeRouteCount} 条路由），" +
                    "拒绝静默忽略排除路由",
            )
        }
        if (inputs.settingsMtu > 0 && inputs.optionsMtu > 0 && inputs.optionsMtu != inputs.settingsMtu) {
            return Check.Error(
                "sing-box TUN MTU 不一致（内核选项=${inputs.optionsMtu}，设置=${inputs.settingsMtu}），" +
                    "拒绝静默改用不同 MTU",
            )
        }
        if (inputs.dnsModeError != null) {
            return Check.Error("读取 sing-box TUN DNS 模式失败（${inputs.dnsModeError}），拒绝静默当作启用 DNS")
        }
        return Check.Ok
    }

    fun validateFd(fd: Int): Check =
        if (fd <= 0) Check.Error("sing-box TUN 建立失败：VpnService.Builder.establish 返回无效 fd=$fd") else Check.Ok

    fun protectFailedMessage(fd: Int): String =
        "protect(fd=$fd) 失败：无法保护出站套接字避免回环，已中止拨号"

    /** 拒绝未受保护的单次拨号，不让单个 fd 的错误触发会话级 onEngineFailure。 */
    fun requireProtected(fd: Int, protected: Boolean, report: (EngineEvent.Failed) -> Unit) {
        if (protected) return
        val message = protectFailedMessage(fd)
        report(EngineEvent.Failed(message, fatal = false))
        throw IllegalStateException(message)
    }
}
