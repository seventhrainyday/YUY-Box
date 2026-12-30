package com.yuybox.app.ui.state

import com.yuybox.core.model.RuleType

data class InstalledApp(
    val label: String,
    val packageName: String,
    /** Android 应用 uid；用于 UID 规则与“应用 UID”显示。 */
    val uid: Int = 0,
)

/**
 * 「按应用路由」规则值的纯逻辑（不依赖 Android，可直接 JVM 单测）。
 *
 * 约定与现有生成/校验保持一致：ConfigGenerator.splitValues 按逗号/换行/回车切分并 trim，
 * 忽略空值；PACKAGE 写包名，UID 写十进制 uid。应用选择器只接管“能对应到已安装应用”的
 * token，手动输入的未知包名/未知 uid 原样保留，避免破坏规则校验与生成。
 */
object AppRuleLogic {
    fun parseTokens(raw: String): List<String> =
        raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun formatTokens(tokens: Collection<String>): String =
        tokens.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")

    /** 已安装应用在某种规则类型下对应的 token 集合。 */
    fun managedTokens(type: RuleType, apps: List<InstalledApp>): Set<String> = when (type) {
        RuleType.PACKAGE -> apps.map { it.packageName }.toSet()
        RuleType.UID -> apps.map { it.uid.toString() }.toSet()
        else -> emptySet()
    }

    /** 选择器首次打开时应勾选的包名集合（只包含能对应到已安装应用的 token）。 */
    fun selectedPackages(raw: String, type: RuleType, apps: List<InstalledApp>): Set<String> {
        val tokens = parseTokens(raw).toSet()
        return when (type) {
            RuleType.PACKAGE -> apps.filter { it.packageName in tokens }.map { it.packageName }.toSet()
            RuleType.UID -> apps.filter { it.uid.toString() in tokens }.map { it.packageName }.toSet()
            else -> emptySet()
        }
    }

    /**
     * 合并选择器结果：
     * 1) 保留规则值里所有不是已安装应用对应的手动 token；
     * 2) 用当前勾选的应用重建应用 token（按应用列表顺序，列表本身按应用名排序）；
     * 3) 去重并以 ", " 连接，结果仍满足 ConfigGenerator / EngineValidator 的格式要求。
     */
    fun mergeSelection(
        raw: String,
        type: RuleType,
        selectedPackages: Collection<String>,
        apps: List<InstalledApp>,
    ): String {
        if (type != RuleType.PACKAGE && type != RuleType.UID) return raw.trim()
        val managed = managedTokens(type, apps)
        val manual = parseTokens(raw).filter { it !in managed }
        val picked = apps.asSequence()
            .filter { it.packageName in selectedPackages }
            .map { app -> if (type == RuleType.PACKAGE) app.packageName else app.uid.toString() }
            .toList()
        return formatTokens(manual + picked)
    }

    /** UID rules always affect the entire shared UID, including rows hidden by the search. */
    fun toggleApp(selected: Set<String>, app: InstalledApp, apps: List<InstalledApp>, uidMode: Boolean): Set<String> {
        val affected = if (uidMode) apps.filter { it.uid == app.uid }.map { it.packageName } else listOf(app.packageName)
        return if (app.packageName in selected) selected - affected.toSet() else selected + affected
    }

    data class AppDisplay(
        val token: String,
        val app: InstalledApp?,
        /** 能解析到应用时为应用名，否则回退原始 token（包名 / UID）。 */
        val primary: String,
        /** 解析到应用时为包名，未知 token 为 null。 */
        val secondary: String?,
        val sharedUid: Boolean = false,
    )

    /**
     * 规则列表 / 分应用列表的显示解析：未知包名回退包名，未知 UID 回退 UID；
     * 已安装应用列表为空（加载中/失败）时全部按原始 token 显示。
     */
    fun displays(
        tokens: Collection<String>,
        type: RuleType,
        apps: List<InstalledApp>,
    ): List<AppDisplay> = tokens
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
        .map { token ->
            val matches = when (type) {
                RuleType.PACKAGE -> apps.filter { it.packageName == token }
                RuleType.UID -> apps.filter { it.uid.toString() == token }
                else -> emptyList()
            }
            val app = matches.singleOrNull()
            if (app == null) {
                AppDisplay(token = token, app = null, primary = token, secondary = null,
                    sharedUid = type == RuleType.UID && matches.size > 1)
            } else {
                AppDisplay(
                    token = token,
                    app = app,
                    primary = app.label.ifBlank { app.packageName },
                    secondary = app.packageName,
                )
            }
        }

    fun ruleDisplays(raw: String, type: RuleType, apps: List<InstalledApp>): List<AppDisplay> =
        displays(parseTokens(raw), type, apps)

    fun packageDisplays(packages: Collection<String>, apps: List<InstalledApp>): List<AppDisplay> =
        displays(packages, RuleType.PACKAGE, apps)

    /** 应用选择器的搜索过滤：应用名、包名；UID 模式下额外匹配 uid。 */
    fun filterApps(apps: List<InstalledApp>, query: String, uidMode: Boolean = false): List<InstalledApp> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return apps
        return apps.filter { app ->
            app.label.lowercase().contains(q) ||
                app.packageName.lowercase().contains(q) ||
                (uidMode && app.uid.toString().contains(q))
        }
    }

    /** 选择器确定时写回的包名列表：只保留列表中存在的应用，按列表顺序去重。 */
    fun orderedSelection(selectedPackages: Collection<String>, apps: List<InstalledApp>): List<String> =
        apps.asSequence()
            .filter { it.packageName in selectedPackages }
            .map { it.packageName }
            .distinct()
            .toList()
}
