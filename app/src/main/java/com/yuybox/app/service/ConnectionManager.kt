package com.yuybox.app.service

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.core.content.ContextCompat
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.data.latencyTargetKey
import com.yuybox.app.logging.PersistentLog
import com.yuybox.app.util.ConfigFingerprint
import com.yuybox.app.system.ProcessRestart
import com.yuybox.app.system.GuardRestorePolicy
import com.yuybox.app.engine.EngineRegistry
import com.yuybox.app.ui.state.RuleDegradePolicy
import com.yuybox.app.ui.state.RuleSkipState
import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.config.ConfigMessage
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.config.EngineSelection
import com.yuybox.core.config.LogRedactor
import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.config.resolvedIpv6
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.RuleSets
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
    private val serviceDispatchSequence = java.util.concurrent.atomic.AtomicLong(0L)
    fun lanDnsServers(context: Context): List<String> = LanDnsNetworkPolicy.read(context)

    /**
     * 「仅本次跳过」的规则 id 进程内会话状态（纯 id，不存 rules[N] 下标）。
     *
     * ViewModel 在用户选「跳过这些规则（仅本次）」时写入，并在断开/重连/切核/改规则时清空
     * （见 RuleSkipState）；服务侧自动重载（IPv6 跟随、通知栏切模式、健康切换）沿用同一集合，
     * 不会因为没带上跳过集而把同一次连接整份打回失败；每次构建都会带上跳过提示（不静默）。
     */
    @Volatile
    var sessionSkippedRuleIds: Set<String> = emptySet()
        private set

    fun setSessionSkippedRuleIds(ids: Set<String>) {
        sessionSkippedRuleIds = ids.filter { it.isNotBlank() }.toSet()
    }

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
            val appRouteUids: Map<String, Int> = emptyMap(),
            val routeProbe: RouteProbeListener? = null,
            val network: SessionNetwork? = null,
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
        // 地址和可用的 IPv6 默认路由必须属于同一个非 VPN 网络。
        return supportsAutoIpv6(
            link.linkAddresses.map { it.address },
            link.routes.any { it.isDefaultRoute && it.destination.address is Inet6Address },
        )
    }

    internal fun supportsAutoIpv6(addresses: List<InetAddress>, hasIpv6Default: Boolean): Boolean =
        hasIpv6Default && addresses.any { isGlobalIpv6Address(it) }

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
        // 只认 2000::/3，且排除两个文档前缀（RFC 3849、9637）与基准测试/FakeIP 前缀。
        fun word(i: Int) = ((bytes[i].toInt() and 255) shl 8) or (bytes[i + 1].toInt() and 255)
        val first = word(0)
        if (first !in 0x2000..0x3fff) return false
        if (first == 0x3fff && word(2) < 0x1000) return false
        if (first == 0x2001 && (word(2) == 0x0db8 || (word(2) == 2 && word(4) == 0))) return false
        return true
    }

    private fun activeDir(app: YuyBoxApp): File = File(app.filesDir, YuyVpnService.ACTIVE_DIR).apply { mkdirs() }

    fun neededRuleSetTags(settings: AppSettings, rules: List<RouteRule>): Set<String> =
        RuleSets.requiredTags(settings, rules)

    /**
     * 按 [EngineSelection] 选择内核并生成配置、校验。ensureRuleSets=true 时先尝试补齐缺失规则集。
     * 选中节点覆盖的内核不可用（工厂未注册/初始化失败）时明确失败，绝不静默回退到其他内核。
     */
    suspend fun build(
        app: YuyBoxApp,
        ensureRuleSets: Boolean = true,
        kernelCheck: Boolean = true,
        /** 1.0.16 健康检查故障转移：在锁外按候选节点预先构建配置，不改写用户设置。 */
        selectedProfileIdOverride: String? = null,
        /** Health reload must use the same selector default that will be persisted on commit. */
        healthSelector: com.yuybox.core.model.ProxyGroup? = null,
        /** 用户选择「跳过不支持的规则（本次）」时排除的规则 id（不落库）；null=沿用进程内会话跳过集。 */
        skippedRuleIds: Set<String>? = null,
    ): BuildOutcome = withContext(Dispatchers.IO) {
        if (com.yuybox.app.root.RootRuntime.blocksVpn(app)) {
            return@withContext BuildOutcome.Failure(listOf(ConfigMessage(
                "ROOT_ACTIVE_CONFLICT", "settings.serviceMode",
                com.yuybox.core.config.root.RootError.ROOT_ACTIVE_CONFLICT.description,
            )))
        }
        try {
            app.repository.snapshotSubscriptions().filter { it.pendingLocalSync != null }.forEach {
                app.repository.replayPendingLocalSync(it.id)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return@withContext BuildOutcome.Failure(listOf(ConfigMessage(
                "SUBSCRIPTION_LOCAL_SYNC_PENDING", "subscriptions",
                "订阅节点已写入，但本地选中项或流量同步尚未恢复；请恢复存储后重试连接",
            )))
        }
        val effectiveSkippedRuleIds = skippedRuleIds ?: sessionSkippedRuleIds
        val settings = try {
            app.settingsRepository.currentState().requireConnectionSettings()
        } catch (e: com.yuybox.app.data.SettingsUnavailableException) {
            return@withContext BuildOutcome.Failure(
                listOf(ConfigMessage("SETTINGS_UNREADABLE", "settings", e.message.orEmpty())),
            )
        }
        val selectionId = selectedProfileIdOverride ?: settings.selectedProfileId
        // ALLOWLIST 空列表 ≠ 全部应用：白名单模式下没有选择任何应用会阻断所有 App，必须明确阻止连接。
        VpnTunPolicy.validationError(settings)?.let { message ->
            return@withContext BuildOutcome.Failure(
                listOf(
                    ConfigMessage(
                        "PER_APP_ALLOWLIST_EMPTY",
                        "settings.perAppVpnPackages",
                        message,
                        "在「按应用路由 / VPN 分应用」里选择至少一个应用，或改用黑名单/关闭分应用",
                    ),
                ),
            )
        }
        val network = SessionNetwork(hasGlobalIpv6(app), lanDnsServers(app), kernelLogLevel = settings.logLevel)
        val effectiveSettings = settings.resolvedIpv6(network.ipv6Available)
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
                        "当前网络缺少可用的全局 IPv6 地址或默认路由，自动模式已关闭 IPv6（TUN 接管并阻断 IPv6）",
                        "切换网络后自动检测 IPv6 能力变化并重载会话以重新评估",
                    )
                },
            )
        } else emptyList()
        val profilesRaw = app.repository.snapshotProfiles()
        // 禁用订阅的节点不可用（按禁用处理并明确告警），不依赖 UI 逐条禁用。
        val disabledSubIds = app.repository.snapshotSubscriptions().filter { !it.enabled }.map { it.id }.toSet()
        val disabledSubscriptionCount = if (disabledSubIds.isEmpty()) 0 else
            profilesRaw.count { it.subscriptionId != null && it.subscriptionId in disabledSubIds }
        val profiles = if (disabledSubscriptionCount == 0) profilesRaw else
            profilesRaw.map { p ->
                if (p.subscriptionId != null && p.subscriptionId in disabledSubIds) p.copy(enabled = false) else p
            }
        val subscriptionWarnings = if (disabledSubscriptionCount == 0) emptyList() else listOf(
            ConfigMessage(
                "SUBSCRIPTION_DISABLED_NODES",
                "profiles",
                "有 $disabledSubscriptionCount 个节点属于已禁用的订阅，已按禁用处理（不可用于连接、规则或链）",
                "在订阅页面重新启用该订阅，或把选中节点/规则改到其他出站",
            ),
        )
        val storedGroups = app.repository.snapshotGroups()
        if (healthSelector != null && (selectedProfileIdOverride == null ||
                storedGroups.firstOrNull { it.id == healthSelector.id } != healthSelector)) {
            return@withContext BuildOutcome.Failure(listOf(ConfigMessage(
                "HEALTH_SELECTOR_CHANGED", "groups", "选择组已变化，已放弃构建健康切换配置",
            )))
        }
        val groups = storedGroups.map { group ->
            if (group.id == healthSelector?.id) group.copy(defaultMemberId = selectedProfileIdOverride) else group
        }
        // 首项不是用户确认的出口。订阅清空选中项后，后台重载和健康候选预构建都必须等待用户确认。
        if (settings.routeMode != com.yuybox.core.model.RouteMode.DIRECT) {
            fun available(id: String?) = !id.isNullOrBlank() && (
                profiles.any { it.id == id && it.enabled } ||
                    groups.any { it.id == id && it.type == com.yuybox.core.model.GroupType.CHAIN }
                )
            if (!available(settings.selectedProfileId) || !available(selectionId)) {
                return@withContext BuildOutcome.Failure(
                    listOf(ConfigMessage("SELECTION_REQUIRED", "settings.selectedProfileId", "当前节点未选择或不可用，请手动选择节点后再连接")),
                )
            }
        }
        val allRules = app.repository.snapshotRules()
        // 「仅本次跳过」按规则 id 排除（不按下标），并保持原顺序以对齐 EngineValidator 的 rules[N] 下标。
        val rules = RuleSkipState.effectiveRules(allRules, effectiveSkippedRuleIds)
        // 只要跳过生效，每次构建都要显式提示（不能静默复用上一次的跳过决定）。
        val ruleSkipWarnings = listOfNotNull(RuleDegradePolicy.skippedNotice(effectiveSkippedRuleIds, allRules))
        val baseRequest = ConfigRequest(
            profiles = profiles,
            groups = groups,
            rules = rules,
            selectedProfileId = selectionId,
            settings = effectiveSettings,
            ruleSetDir = app.ruleSetUpdater.directory.absolutePath,
            workingDir = app.filesDir.absolutePath,
        )
        val engine = EngineSelection.resolve(baseRequest)
        val availableSrs = baseRequest.connectionRuleSets(
            engine, ensureRuleSets,
            ensure = { needed ->
                val failed = app.ruleSetUpdater.ensureAvailable(needed, settings.geoDataMode)
                if (failed.isNotEmpty()) {
                    Log.w(TAG, LogRedactor.redact("rule sets unavailable (old cache kept): $failed"))
                }
            },
            cached = app.ruleSetUpdater::cachedTags,
        )
        val host = AppRouteHost.read(app, rules, effectiveSettings, excludeSelf = engine != KernelEngine.SING_BOX)
        val probe = try {
            val active = ServiceState.activeRouting()?.takeIf { it.engine == engine && ServiceState.engine.value == engine }
            sessionProbe(effectiveSettings, active?.routeProbe, engine)
        } catch (_: Exception) {
            return@withContext BuildOutcome.Failure(listOf(ConfigMessage(
                "PROBE_INBOUND_UNAVAILABLE", "platform.routeProbe", "无法准备独立拨测通道，请检查回环网络和端口后重试",
            )))
        }
        val request = network.bind(baseRequest.copy(
            availableRuleSets = availableSrs,
            geoDataAvailable = engine != KernelEngine.SING_BOX && runCatching {
                com.yuybox.app.system.GeoDataProvisioner.status(app.filesDir).state == com.yuybox.app.system.GeoDataState.READY
            }.getOrDefault(false),
            platform = host.platform,
            packageUidMap = host.packageUids,
        ), probe)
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
                        // 1.0.16 第三轮：内核错误原文进 logcat 前统一脱敏。
                        Log.w(TAG, "kernel rejected config (${engine.wire}): ${LogRedactor.redact(kernelError).take(500)}")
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
                val selected = profiles.firstOrNull { it.id == selectionId }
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
                PersistentLog.append("INFO", ConfigFingerprint.generated(engine, result.format, request))
                BuildOutcome.Success(
                    configJson = result.content,
                    warnings = result.warnings + autoIpv6Warnings + subscriptionWarnings + ruleSkipWarnings,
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
                    appRouteUids = if (settings.routeMode == com.yuybox.core.model.RouteMode.RULE) request.packageUidMap else emptyMap(),
                    routeProbe = request.platform.routeProbe,
                    network = network.copy(latencyTargets = profiles.asSequence()
                        .filter { it.id in result.profileTags }
                        .associate { it.id to it.latencyTargetKey() }),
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
            selectedMemberTag = outcome.settings.selectedProfileId?.let { outcome.profileTags[it] }.orEmpty(),
            mode = outcome.settings.serviceMode.name,
            engine = outcome.engine,
            format = outcome.format,
            version = outcome.version,
            configuredIpv6Mode = outcome.configuredIpv6Mode,
            effectiveIpv6Mode = outcome.effectiveIpv6Mode,
            appRouteUids = outcome.appRouteUids,
            routeProbe = outcome.routeProbe,
            network = outcome.network,
        )
        PersistentLog.append(
            "INFO",
            "[ENGINE] active config prepared: engine=${outcome.engine.wire} routeMode=${outcome.settings.routeMode.name} bypassCn=${outcome.settings.bypassCn} ipv6Configured=${outcome.configuredIpv6Mode} ipv6Effective=${outcome.effectiveIpv6Mode}",
        )
        // 先写 config 再写 meta（meta 是提交点）；服务在 reload/切内核失败时会把这两个文件回滚到旧会话。
        // 25：写入 configHash/generation，读取时校验防新旧混搭；两阶段：config → generation → meta（提交点）。
        ActiveSessionStore(dir, app.cipher).writeCommitted(meta, outcome.configJson)
    }

    /**
     * selectOutbound 在组内切换成功后同步运行态与 active meta：
     * - ServiceState.groups 中该组的 selectedTag 更新为新成员 tag；
     * - 通知用的 connectedProfileName/connectedGroupName 更新为新节点/组名；
     * - meta.json 的 selectedMemberTag 写回，进程重建后仍能确认组内选中成员。
     */
    fun syncGroupSelection(
        app: YuyBoxApp,
        groupId: String,
        groupName: String,
        profileName: String,
        groupTag: String,
        profileTag: String,
    ) {
        val current = ServiceState.groups.value
        val view = current[groupTag]
        if (view != null && view.selectedTag != profileTag) {
            ServiceState.groups.value = current.toMutableMap().also { map ->
                map[groupTag] = view.copy(selectedTag = profileTag)
            }
        }
        ServiceState.connectedProfileName.value = profileName
        ServiceState.connectedGroupName.value = groupName
        ServiceState.exitIpChecks.clear()
        try {
            ActiveSessionStore(activeDir(app), app.cipher).rewriteMeta { meta ->
                meta.copy(selectedMemberTag = profileTag)
            }
        } catch (t: Throwable) {
            PersistentLog.append(
                "WARN",
                "[ENGINE] sync group selection meta failed: group=$groupId profileTag=$profileTag error=${t.javaClass.simpleName}",
            )
        }
    }

    /** 启动或热重载服务。initial=true 时先置 STARTING，让 UI 立即反馈。 */
    fun startService(
        app: YuyBoxApp,
        outcome: BuildOutcome.Success,
        reload: Boolean = false,
        userInitiated: Boolean = true,
    ) {
        if (outcome.settings.serviceMode.isRoot) {
            com.yuybox.app.root.RootRuntime.dispatch(app, com.yuybox.app.root.RootTproxyService.START, userInitiated)
            return
        }
        check(!com.yuybox.app.root.RootRuntime.blocksVpn(app)) {
            com.yuybox.core.config.root.RootError.ROOT_ACTIVE_CONFLICT.description
        }
        val dispatchSequence = serviceDispatchSequence.incrementAndGet()
        val dispatchGeneration = ProcessRestart.readSessionGeneration(app)
        // 1.0.16 第二轮追加审计：非用户发起的新连接（如开机自连/后台）在 user-stop 后直接拒绝，
        // 不再发送 ACTION_START，也不把状态置 STARTING（「手动停止后开机自连失效」）。
        if (!reload && !userInitiated && ProcessRestart.hasUserStopMarker(app)) {
            PersistentLog.append(
                "WARN",
                "[ENGINE] startService refused: user-stop marker present (non-user start must not resurrect connection)",
            )
            ServiceState.status.value = ConnectionStatus.STOPPED
            return
        }
        persistActive(app, outcome)
        // 会话元数据（engine/version/tags/profileName）由服务在引擎启动/热重载成功后才提交，
        // 失败时由服务回滚到旧会话；这里只负责磁盘落盘与发动作。
        ServiceState.serviceMode.value = outcome.settings.serviceMode
        if (!reload) {
            ServiceState.status.value = ConnectionStatus.STARTING
            ServiceState.error.value = null
            // 1.0.16 第二轮追加审计：不在 UI/发送侧提前清 user-stop——必须在服务 ACTION_START(userInitiated)
            // 入口内先清再处理 START（见 YuyVpnService.onStartCommand）；提前清会让迟到的非用户 START 复活连接。
        }
        // 兜底：本进程已加载其它内核时，启动服务前必须重启进程（同进程多 Go runtime 会崩溃）。
        if (EngineRegistry.requiresProcessRestart(outcome.engine)) {
            PersistentLog.append("INFO", "[ENGINE] startService blocked: loaded=${EngineRegistry.loadedEngine()?.wire} target=${outcome.engine.wire}; restarting process")
            ProcessRestart.restartForEngineSwitch(
                app,
                wasConnected = true,
                vpnMode = outcome.settings.serviceMode == ServiceMode.VPN,
                targetEngine = outcome.engine.wire,
                userInitiated = userInitiated,
                onFailure = { msg ->
                    ServiceState.status.value = ConnectionStatus.FAILED
                    ServiceState.error.value = "切内核失败：${LogRedactor.redact(msg)}"
                },
            )
            return
        }
        val action = if (reload) YuyVpnService.ACTION_RELOAD else YuyVpnService.ACTION_START
        val intent = Intent(app, YuyVpnService::class.java).setAction(action)
        if (!reload) {
            intent.putExtra(ProcessRestart.EXTRA_USER_INITIATED, userInitiated)
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        StartDispatchRetryDriver(schedule = { delayMs, retry ->
            handler.postDelayed({ retry() }, delayMs)
        }).submit(
            dispatch = {
                if (serviceDispatchSequence.get() != dispatchSequence ||
                    ProcessRestart.readSessionGeneration(app) != dispatchGeneration ||
                    (!userInitiated && ProcessRestart.hasUserStopMarker(app))
                ) StartDispatchOutcome.STALE
                else StartDispatchRetryDriver.serviceStart { ContextCompat.startForegroundService(app, intent) }
            },
            onExhausted = {
                if (serviceDispatchSequence.get() == dispatchSequence &&
                    ProcessRestart.readSessionGeneration(app) == dispatchGeneration
                ) {
                    if (!reload) ServiceState.status.value = ConnectionStatus.FAILED
                    ServiceState.error.value = "连接请求未送达，自动重试已用尽；请重试"
                    PersistentLog.append("ERROR", "[ENGINE] service dispatch retries exhausted; action=$action")
                }
            },
        )
    }

    /**
     * 用户主动停止。
     * 1.0.16 第三轮追加审计：即使 ServiceState 已是 STOPPED 也必须确认守卫黑洞真的消失
     * （GuardVpnService.isBlocking()==false 且守卫进程退出），不能因 state==STOPPED 直接 return；
     * 未消失时写 FAILED + 可重试提示，并把 ACTION_STOP 交给服务在 IO 侧继续有限轮询确认。
     * 1.0.16 第四轮追加审计：状态已 STOPPED 但无法确认引擎已停（ServiceState.engineStopConfirmed=false）
     * 时同样必须派发 ACTION_STOP 让服务侧做真实收尾（StopFinalizePolicy）。
     * 返回 true 表示当前确认可视为停止完成；false 表示守卫/引擎确认仍未完成（调用方提示可重试）。
     */
    fun stopService(context: Context, rootHandoff: Boolean = false): Boolean {
        if (!rootHandoff && com.yuybox.app.root.RootRuntime.blocksVpn(context)) {
            com.yuybox.app.root.RootRuntime.dispatch(context, com.yuybox.app.root.RootTproxyService.STOP)
            return !com.yuybox.app.root.RootRuntime.hasResidual(context) &&
                com.yuybox.app.root.RootRuntime.status.value.phase == com.yuybox.app.root.RootPhase.STOPPED
        }
        serviceDispatchSequence.incrementAndGet()
        // 26 + 1.0.16 追加审计：用户主动停止写 user-stop marker、restore-request disabled 并失效 generation。
        if (!rootHandoff) runCatching { ProcessRestart.recordUserStop(context) }
        // 用户主动停止是唯一允许恢复直连的路径：同时停止切内核守卫 VPN（若处于阻断状态）。
        val guardStopConfirmed = runCatching { GuardVpnService.stop(context, recordUserStop = !rootHandoff) }.getOrDefault(false)
        val intent = Intent(context, YuyVpnService::class.java).setAction(YuyVpnService.ACTION_STOP)
            .putExtra(YuyVpnService.EXTRA_ROOT_HANDOFF, rootHandoff)
        val alreadyStopped = ServiceState.status.value == ConnectionStatus.STOPPED
        val guardBlocking = runCatching { GuardVpnService.isBlocking(context) }.getOrDefault(true)
        val guardAlive = runCatching { GuardVpnService.isGuardProcessAlive(context) }.getOrDefault(true)
        val guardStillPresent = GuardRestorePolicy.userStopUiOutcome(guardBlocking, guardAlive) ==
            GuardRestorePolicy.UserStopUiOutcome.GUARD_STILL_PRESENT
        val engineStopConfirmed = ServiceState.engineStopConfirmed.value
        // 1.0.16 第四轮追加审计：状态已 STOPPED 也不能直接 return —— 只要不能确认引擎已停 / 守卫仍存在 /
        // 守卫停止未确认，就必须继续派发 ACTION_STOP 让服务侧做真实收尾（见 StopFinalizePolicy）。
        val mustDispatch = StopFinalizePolicy.mustDispatchActionStop(
            statusStopped = alreadyStopped,
            engineStopConfirmed = engineStopConfirmed,
            guardStillPresent = guardStillPresent,
            guardStopConfirmed = guardStopConfirmed,
        )
        if (!mustDispatch) return true
        val dispatched = runCatching { context.startService(intent) != null }
            .onFailure { runCatching { context.stopService(Intent(context, YuyVpnService::class.java)) } }
            .getOrDefault(false)
        if (alreadyStopped) {
            if (!engineStopConfirmed) {
                val message = "已请求停止，但引擎停止尚未确认（状态显示已停止但可能仍有引擎在运行）；" +
                    "已派发停止收尾，请稍后再次点击断开确认"
                PersistentLog.append(
                    "ERROR",
                    "[ENGINE] stop requested while state STOPPED but engine stop not confirmed " +
                        "(dispatched=$dispatched); ACTION_STOP sent to finish cleanup",
                )
                ServiceState.status.value = ConnectionStatus.FAILED
                ServiceState.error.value = LogRedactor.redact(message)
                return false
            }
            if (!guardStopConfirmed && guardStillPresent) {
                val message = GuardRestorePolicy.userStopStillBlockingMessage(guardBlocking, guardAlive)
                PersistentLog.append(
                    "ERROR",
                    "[ENGINE] stop requested while state STOPPED but guard still present " +
                        "(blocking=$guardBlocking alive=$guardAlive); surfacing FAILED/retry",
                )
                ServiceState.status.value = ConnectionStatus.FAILED
                ServiceState.error.value = LogRedactor.redact(message)
                return false
            }
            return dispatched
        }
        if (!guardStopConfirmed && guardStillPresent) {
            // 主线程无法等待守卫退出时，确认会延迟到服务侧 stopEverything（IO 有限轮询）完成；
            // 服务未收到 ACTION_STOP（派发失败）且守卫仍在时不能谎报成功，返回 false 让调用方提示重试。
            PersistentLog.append(
                if (dispatched) "WARN" else "ERROR",
                "[ENGINE] guard stop not confirmed at stop request (blocking=$guardBlocking alive=$guardAlive " +
                    "dispatched=$dispatched); service stopEverything will confirm and surface FAILED if still blocking",
            )
            if (!dispatched) return false
        }
        return true
    }

    /** 把内核校验错误翻译成人能看懂的提示，并保留原始信息便于定位。 */
    fun humanizeKernelError(raw: String): String {
        // 1.0.16 第三轮：内核错误原文（UI 错误/配置预览）统一脱敏后再展示。
        val safe = LogRedactor.redact(raw)
        val lower = safe.lowercase()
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
        return "$hint：${safe.take(300)}"
    }

    const val ACTIVE_META = "meta.json"
    private const val TAG = "ConnectionManager"
}
