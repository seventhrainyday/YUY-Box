package com.yuybox.core.config

import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues
import com.yuybox.core.model.ServiceMode

/** Shared by the editor, matrix preflight and the independent sing-box generator. */
internal object AppRouteValidation {
    fun error(request: ConfigRequest, rule: RouteRule, path: String): ConfigMessage? {
        if (rule.type != RuleType.PACKAGE && rule.type != RuleType.UID) return null
        val platform = request.platform
        if (!platform.isAndroid) return null
        if (request.settings.serviceMode != ServiceMode.VPN || !platform.tunAvailable) {
            return ConfigMessage("APP_RULE_NEEDS_TUN", "$path.type", "按应用规则需要 VPN 模式的 TUN 入站")
        }
        if (!platform.androidProcessLookupAvailable) {
            return ConfigMessage(
                "ANDROID_PROCESS_LOOKUP_UNAVAILABLE", "$path.type",
                "当前设备无法查询 VPN 连接所属 UID，已阻止应用规则生效",
                "请检查系统的 VPN 授权及连接归属查询能力",
            )
        }
        for (token in RuleValues.split(rule.type, rule.value)) {
            val uid = if (rule.type == RuleType.PACKAGE) {
                // Leave syntax errors to the normal per-type validator.
                if (RuleValues.formatError(rule.type, token) != null) continue
                request.packageUidMap[token]?.takeIf { it > 0 } ?: return ConfigMessage(
                    "PACKAGE_UID_UNRESOLVED", "$path.value",
                    "应用 $token 未安装、不可见或与其他应用共享 UID，无法唯一确定归属",
                    "请核对当前用户下的已安装应用，若要匹配共享 UID 下的所有应用可明确指定 UID",
                )
            } else {
                token.toIntOrNull()?.takeIf { it > 0 } ?: return ConfigMessage(
                    "INVALID_RULE", "$path.value", "Android 应用 UID 必须为 1 到 2147483647 的整数",
                )
            }
            if (!rule.invert && uid in platform.excludedAppUids) {
                return ConfigMessage("APP_RULE_OUTSIDE_VPN", "$path.value", "UID $uid 不进入当前 VPN，无法执行这条应用规则", "请检查 VPN 分应用名单及应用自身的排除策略")
            }
        }
        return null
    }
}
