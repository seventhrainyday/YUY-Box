package com.yuybox.app.service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.core.content.ContextCompat
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.system.ProcessRestart
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.config.ConfigPlatform
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.resolvedIpv6
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.RuleSetKind
import com.yuybox.core.model.RuleSets
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.InetAddress
import java.net.Inet6Address

/**
 * 连接编排：从仓库/设置按内核生成配置 → 生成期校验 → 对应内核工厂的配置校验 → 原子写盘 → 启动/热重载服务。
 * 校验失败不会触碰正在运行的连接或旧配置。
 */
object ConnectionManager {
    sealed interface BuildOutcome {
        data class Success(
            /** 配置文本（按 [format] 为 JSON 或 YAML）。字段名沿用 configJson 以保持调用方兼容。 */
            val configJson: String,
            val warnings: List<ConfigMessage>,
            val profileTags: Map<String, String>,
            val groupTags: Map<String, String>,
            val finalTag: String,
            val profileName: String,
            /** 通知标题分组名；选中节点所属分组，未分组/组本身即出站时为空。 */
            val groupName: String = "",
            val settings: AppSettings,
            val engine: KernelEngine = KernelEngine.SING_BOX,
            val format: ConfigFormat = ConfigFormat.SING_BOX_JSON,
            val version: String = "",
            val chainHopTags: Map<String, List<String>> = emptyMap(),
            val chainHopProfiles: Map<String, List<String>> = emptyMap(),
            val configuredIpv6Mode: String? = null,
            val effectiveIpv6Mode: String? = null,
        ) : BuildOutcome

        data class Failure(val errors: List<ConfigMessage>) : BuildOutcome
    }

    /**
     * 当前活动网络是否有全局 IPv6 地址（AUTO 模式用；无法读取时按无 IPv6 处理并明确告警）。
     *
     * 注意：VPN 运行时 ConnectivityManager.activeNetwork 是本应用自己的 TUN，
     * 它的 LinkProperties 只有 TUN 内网地址（fdfe:... ULA），不能用来判断底层网络能力；
     * 因此活动网络是 VPN 时回退到非 VPN 的 INTERNET 网络再判断。
     */
    fun hasGlobalIpv6(app: Context): Boolean = runCatching {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (active != null && activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return@runCatching networkHasGlobalIpv6(cm, active)
        }
        cm.allNetworks.any { network -> networkHasGlobalIpv6(cm, network) }
    }.getOrDefault(false)

    private fun networkHasGlobalIpv6(cm: ConnectivityManager, network: Network): Boolean {
        val caps = cm.getNetworkCapabilities(network) ?: return false
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        val link = cm.getLinkProperties(network) ?: return false
        return link.linkAddresses.any { isGlobalIpv6Address(it.address) }
    }

    /**
     * 是否为可用于 AUTO 判定的全局单播 IPv6 地址：排除回环、链路本地、组播、未指定、站点本地、
     * ULA（fc00::/7，含本应用 TUN 的 fdfe:...）以及 IPv4-mapped/IPv4-compatible 地址。
     */
    internal fun isGlobalIpv6Address(address: InetAddress): Boolean {
        if (address !is Inet6Address) return false
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) {
            return false
        }
        val bytes = address.address
        // ULA fc00::/7：家用路由器的 fd00:: 与本应用 TUN 自用的 fdfe:... 都不是公网可路由 IPv6。
        if (bytes.isNotEmpty() && (bytes[0].toInt() and 0xFE) == 0xFC) return false
        // IPv4-mapped ::ffff:0:0/96 与 IPv4-compatible ::/96 不算全局 IPv6。
        if (bytes.size == 16 && (0 until 10).all { bytes[it].toInt() == 0 }) {
            val b10 = bytes[10].toInt() and 0xFF
            val b11 = bytes[11].toInt() and 0xFF
            if ((b10 == 0xFF && b11 == 0xFF) || (b10 == 0 && b11 == 0)) return false
        }
        return true
    }

    private fun activeDir(app: YuyBoxApp): File = File(app.filesDir, YuyVpnService.ACTIVE_DIR).apply { mkdirs() }

    fun neededRuleSetTags(settings: AppSettings, rules: List<RouteRule>): Set<String> {
        val tags = LinkedHashSet<String>()
        if (settings.bypassCn) {
            tags += "geosite-cn"
            tags += "geoip-cn"
        }
        for (rule in rules) {
            if (!rule.enabled) continue
            val kind = when (rule.type) {
                RuleType.GEOSITE -> RuleSetKind.GEOSITE
                RuleType.GEOIP -> RuleSetKind.GEOIP
                else -> null
            } ?: continue
            val name = rule.value.trim()
            RuleSets.definition(kind, name)?.let { tags += it.tag }
        }
        return tags
    }

    /**
     * 按 [EngineSelection] 选择内核并生成配置、校验。ensureRuleSets=true 时先尝试补齐缺失规则集。
     * 选中节点覆盖的内核不可用（工厂未注册/初始化失败）时明确失败，绝不静默回退到其他内核。
     */
    suspend fun build(
        app: YuyBoxApp,
        ensureRuleSets: Boolean = true,
        kernelCheck: Boolean = true,
    ): BuildOutcome = withContext(Dispatchers.IO) {
        val settings = app.settingsRepository.current()
        val ipv6Available = hasGlobalIpv6(app)
        val effectiveSettings = settings.resolvedIpv6(ipv6Available)
        val autoIpv6Warnings = if (settings.ipv6Mode == Ipv6Mode.AUTO) {
            listOf(
                if (effectiveSettings.ipv6Mode == Ipv6Mode.ENABLED) {
                    ConfigMessage(
                        "IPV6_AUTO_ENABLED", "settings.ipv6Mode",
                        "当前网络检测到全局 IPv6，IPv6 自动模式已启用（TUN 分配 IPv6、AAAA 正常解析）",
                        "切换网络后自动检测 IPv6 能力变化并重载会话以重新评估",
                    )
                } else {
                    ConfigMessage(
                        "IPV6_AUTO_DISABLED", "settings.ipv6Mode",
                        "当前网络未检测到全局 IPv6，IPv6 自动模式已关闭 IPv6（TUN 不分配 IPv6、AAAA 返回空 NOERROR）",
                        "切换网络后自动检测 IPv6 能力变化并重载会话以重新评估",
                    )
                },
            )
        } else emptyList()
        val profiles = app.repository.snapshotProfiles()
        val groups = app.repository.snapshotGroups()
        val rules = app.repository.snapshotRules()
        val needed = neededRuleSetTags(settings, rules)
        if (ensureRuleSets && needed.isNotEmpty()) {
            val failed = app.ruleSetUpdater.ensureAvailable(needed)
            if (failed.isNotEmpty()) {
                Log.w(TAG, "rule sets unavailable (old cache kept): $failed")
            }
        }
        val request = ConfigRequest(
            profiles = profiles,
            groups = groups,
            rules = rules,
            selectedProfileId = settings.selectedProfileId,
            settings = effectiveSettings,
            ruleSetDir = app.ruleSetUpdater.directoryPath(),
            availableRuleSets = app.ruleSetUpdater.cachedTags(),
            workingDir = app.filesDir.absolutePath,
            platform = ConfigPlatform(isAndroid = true, tunAvailable = true, ipv6Available = ipv6Available),
        )
        val engine = EngineSelection.resolve(request)
        // 本进程已加载另一个内核原生库时不能在此加载新内核（会触发多 Go runtime 崩溃）；
        // 构建阶段只做生成校验，真正的内核初始化留给新进程的 service（切内核走进程重启）。
        val restartRequired = EngineRegistry.requiresProcessRestart(engine)
        if (!restartRequired) {
            EngineRegistry.ensureInitialized(engine, app)
            EngineRegistry.initError(engine)?.let { initError ->
                return@withContext BuildOutcome.Failure(
                    listOf(
                        ConfigMessage(
                            "KERNEL_UNAVAILABLE",
                            "engine.${engine.wire}",
                            initError,
                            "所选内核不可用；请在设置中更换默认内核或移除该节点的内核覆盖",
                        ),
                    ),
                )
            }
        }
        when (val result = EngineConfigs.generate(request, engine)) {
            is EngineConfigResult.Failure -> BuildOutcome.Failure(result.errors)
            is EngineConfigResult.Success -> {
                if (kernelCheck && !restartRequired) {
                    val kernelError = EngineRegistry.validateConfig(engine, result.content)
                    if (kernelError != null) {
                        Log.w(TAG, "kernel rejected config (${engine.wire}): ${kernelError.take(500)}")
                        val readable = humanizeKernelError(kernelError)
                        return@withContext BuildOutcome.Failure(
                            listOf(
                                ConfigMessage(
                                    "KERNEL_REJECTED",
                                    "config",
                                    readable,
                                    "这是 ${EngineRegistry.displayName(engine)} 内核返回的最终校验结果；请对照「配置预览」检查相邻字段，或反馈该错误。",
                                ),
                            ),
                        )
                    }
                }
                val selected = profiles.firstOrNull { it.id == settings.selectedProfileId }
                val finalGroup = groups.firstOrNull { result.groupTags[it.id] == result.finalTag }
                val selectedGroupName = selected?.groupId
                    ?.let { id -> groups.firstOrNull { it.id == id }?.name }
                    .orEmpty()
                val profileName = when {
                    selected == null && finalGroup != null && finalGroup.type == com.yuybox.core.model.GroupType.CHAIN -> finalGroup.name
                    finalGroup != null && selected?.groupId == finalGroup.id -> finalGroup.name
                    selected != null -> selected.name
                    else -> result.finalTag
                }
                BuildOutcome.Success(
                    configJson = result.content,
                    warnings = result.warnings + autoIpv6Warnings,
                    profileTags = result.profileTags,
                    groupTags = result.groupTags,
                    finalTag = result.finalTag,
                    profileName = profileName,
                    groupName = selectedGroupName,
                    settings = settings,
                    engine = result.engine,
                    format = result.format,
                    version = EngineRegistry.version(engine),
                    chainHopTags = result.chainHopTags,
                    chainHopProfiles = result.chainHopProfiles,
                    configuredIpv6Mode = settings.ipv6Mode.name,
                    effectiveIpv6Mode = effectiveSettings.ipv6Mode.name,
                )
            }
        }
    }

    /** 将构建结果写入 active 目录：config.<ext>、meta.json（进程重建后恢复 tag 映射/内核/格式/版本）。 */
    fun persistActive(app: YuyBoxApp, outcome: BuildOutcome.Success) {
        val dir = activeDir(app)
        val tagProfiles = outcome.profileTags.entries.associate { (profileId, tag) -> tag to profileId }
        val meta = ActiveMeta(
            profileTags = outcome.profileTags,
            tagProfiles = tagProfiles,
            groupTags = outcome.groupTags,
            chainHopTags = outcome.chainHopTags,
            chainHopProfiles = outcome.chainHopProfiles,
            finalTag = outcome.finalTag,
            profileName = outcome.profileName,
            groupName = outcome.groupName,
            mode = outcome.settings.serviceMode.name,
            engine = outcome.engine,
            format = outcome.format,
            version = outcome.version,
            configuredIpv6Mode = outcome.configuredIpv6Mode,
            effectiveIpv6Mode = outcome.effectiveIpv6Mode,
        )
        PersistentLog.append(
            "INFO",
            "[ENGINE] active config prepared: engine=${outcome.engine.wire} routeMode=${outcome.settings.routeMode.name} bypassCn=${outcome.settings.bypassCn} ipv6Configured=${outcome.configuredIpv6Mode} ipv6Effective=${outcome.effectiveIpv6Mode}",
        )
        // 先写 config 再写 meta（meta 是提交点）；服务在 reload/切内核失败时会把这两个文件回滚到旧会话。
        ActiveSessionStore(dir).write(meta, outcome.configJson)
    }

    /** 启动或热重载服务。initial=true 时先置 STARTING，让 UI 立即反馈。 */
    fun startService(app: YuyBoxApp, outcome: BuildOutcome.Success, reload: Boolean = false) {
        persistActive(app, outcome)
        // 会话元数据（engine/version/tags/profileName）由服务在引擎启动/热重载成功后才提交，
        // 失败时由服务回滚到旧会话；这里只负责磁盘落盘与发动作。
        ServiceState.serviceMode.value = outcome.settings.serviceMode
        if (!reload) {
            ServiceState.status.value = ConnectionStatus.STARTING
            ServiceState.error.value = null
        }
        // 兜底：本进程已加载其它内核时，启动服务前必须重启进程（同进程多 Go runtime 会崩溃）。
        if (EngineRegistry.requiresProcessRestart(outcome.engine)) {
            PersistentLog.append("INFO", "[ENGINE] startService blocked: loaded=${EngineRegistry.loadedEngine()?.wire} target=${outcome.engine.wire}; restarting process")
            ProcessRestart.restartForEngineSwitch(
                app,
                wasConnected = true,
                vpnMode = outcome.settings.serviceMode == ServiceMode.VPN,
                targetEngine = outcome.engine.wire,
                onFailure = { msg ->
                    ServiceState.status.value = ConnectionStatus.FAILED
                    ServiceState.error.value = "切内核失败：$msg"
                },
            )
            return
        }
        val action = if (reload) YuyVpnService.ACTION_RELOAD else YuyVpnService.ACTION_START
        ContextCompat.startForegroundService(
            app,
            Intent(app, YuyVpnService::class.java).setAction(action),
        )
    }

    fun stopService(context: Context) {
        // 用户主动停止是唯一允许恢复直连的路径：同时停止切内核守卫 VPN（若处于阻断状态）。
        runCatching { GuardVpnService.stop(context) }
        val intent = Intent(context, YuyVpnService::class.java).setAction(YuyVpnService.ACTION_STOP)
        if (ServiceState.status.value == ConnectionStatus.STOPPED) return
        runCatching { context.startService(intent) }
            .onFailure { runCatching { context.stopService(Intent(context, YuyVpnService::class.java)) } }
    }

    /** 把内核校验错误翻译成人能看懂的提示，并保留原始信息便于定位。 */
    fun humanizeKernelError(raw: String): String {
        val lower = raw.lowercase()
        val hint = when {
            "missing dns server" in lower || "dns server not found" in lower -> "DNS 规则引用了不存在的 DNS 服务器标签"
            "missing outbound" in lower || "outbound not found" in lower -> "规则或 detour 引用了不存在的出站"
            "missing rule_set" in lower || "rule-set not found" in lower -> "规则引用了尚未下载的规则集"
            "unknown field" in lower -> "生成的配置包含当前内核不认识的字段（可能是版本不匹配）"
            "unknown type" in lower -> "协议/出站/入站类型不被当前内核支持"
            "duplicate" in lower && "tag" in lower -> "出站/入站标签重复"
            "address" in lower || "invalid" in lower || "parse" in lower -> "字段格式非法（地址、端口或 CIDR 写法有误）"
            "json" in lower -> "配置 JSON 无法解析"
            "yaml" in lower -> "配置 YAML 无法解析"
            else -> "内核配置校验未通过"
        }
        return "$hint：${raw.take(300)}"
    }

    const val ACTIVE_META = "meta.json"
    private const val TAG = "ConnectionManager"
}
