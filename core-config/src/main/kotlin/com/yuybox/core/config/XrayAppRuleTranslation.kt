package com.yuybox.core.config

import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import com.yuybox.core.model.RuleValues

/**
 * Xray 路由无法按应用（包名/UID）指定出站。
 *
 * 唯一可安全自动翻译的形态：出站为 `direct` 的 PACKAGE/UID 规则 —— 对应的应用直接从
 * VpnService disallowed 名单绕过 VPN（等价于直连），不会进入隧道误发给代理。
 * 出站为代理/分组/具体节点的 PACKAGE/UID 规则无法翻译，必须由 EngineValidator 报错拦截
 * （并发起三选一降级弹窗，默认阻断保持 fail-closed）。
 */
object XrayAppRuleTranslation {
    data class Result(
        val disallowedPackages: List<String>,
        val unresolvedUids: List<Long>,
    )

    fun isTranslatable(rule: RouteRule): Boolean =
        rule.enabled &&
            rule.outbound.trim() == OutboundRefs.DIRECT &&
            (rule.type == RuleType.PACKAGE || rule.type == RuleType.UID)

    /**
     * 汇总被 Xray 翻译的应用规则：
     * - PACKAGE 的包名直接进入 disallowed 名单；
     * - UID 需要用 [uidResolver]（Android 侧 PackageManager.getPackagesForUid）解析成包名，
     *   解析不到时记入 [Result.unresolvedUids]，由调用方 WARN，不静默丢弃。
     */
    fun translate(
        rules: List<RouteRule>,
        uidResolver: (Long) -> List<String> = { emptyList() },
    ): Result {
        val packages = LinkedHashSet<String>()
        val unresolved = LinkedHashSet<Long>()
        for (rule in rules) {
            if (!isTranslatable(rule)) continue
            when (rule.type) {
                RuleType.PACKAGE -> RuleValues.split(RuleType.PACKAGE, rule.value).forEach { packages += it }
                RuleType.UID -> for (token in RuleValues.split(RuleType.UID, rule.value)) {
                    val uid = token.toLongOrNull() ?: continue
                    val resolved = uidResolver(uid)
                    if (resolved.isEmpty()) unresolved += uid else packages += resolved
                }
                else -> Unit
            }
        }
        return Result(packages.toList(), unresolved.toList())
    }
}
