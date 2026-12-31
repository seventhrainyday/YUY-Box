package com.yuybox.app.ui.state

import com.yuybox.app.YuyBoxApp
import com.yuybox.app.service.ActiveMeta
import com.yuybox.app.service.ActiveSessionStore
import com.yuybox.app.service.AppRouteHost
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.LogLine
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.SessionNetwork
import com.yuybox.app.service.YuyVpnService
import com.yuybox.app.system.GeoDataProvisioner
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataTransaction
import com.yuybox.app.system.RoutingDat
import com.yuybox.app.system.RoutingSrs
import com.yuybox.app.system.availableGeoTags
import com.yuybox.app.test.RouteNodeChecks
import com.yuybox.app.test.RouteProbeExpected
import com.yuybox.app.test.RouteProbeLevel
import com.yuybox.app.test.RouteProbes
import com.yuybox.app.util.ConfigDataFingerprint
import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.FakeIpRangeGuard
import com.yuybox.core.config.RoutingDiagnostics
import com.yuybox.core.config.RoutingGeoMatcher
import com.yuybox.core.model.AppJson
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Immutable editor snapshot. Pasted domains only leave the app in the explicit DNS mode. */
internal suspend fun MainViewModel.testRoutes(
    state: UiState, targets: List<String>, selectedApp: String?, mode: RouteTestMode,
): RouteReport = withContext(Dispatchers.IO) {
    require(state.settingsLoaded && !state.locked && !state.settingsUnreadable && targets.size <= 100)
    val selfCheck = mode == RouteTestMode.SELF_CHECK
    // Automatic requests use fixed samples only, regardless of what is still in the manual form.
    val manualApp = selectedApp?.takeUnless { selfCheck || it.isBlank() }
    val inputs = when {
        selfCheck -> emptyList()
        targets.isEmpty() && manualApp != null -> listOf("")
        else -> targets
    }
    val app = getApplication<YuyBoxApp>()
    val settings = state.settings
    val rules = state.rules
    val profiles = state.routingSnapshot().enabledProfiles()
    val base = ConfigRequest(profiles, state.groups, rules, settings.selectedProfileId, settings,
        ruleSetDir = app.ruleSetUpdater.directory.absolutePath, workingDir = app.filesDir.absolutePath)
    val needed = RouteDataRequirements(base, selfCheck)
    val engine = needed.engine
    val samples = if (selfCheck) RouteProbes.samples(rules) else emptyList()
    val hosts = (inputs + samples.map { it.host }).mapNotNull(RoutingDiagnostics::normalizeHost)
        .filter(String::isNotEmpty).distinct()
    val (ipInputs, domains) = hosts.partition(FakeIpRangeGuard::isIpLiteral)
    val answers = routeDnsAnswers(mode, domains)
    // All live samples are domain names. Validate GeoIP ranges offline with a documentation address.
    val ips = if (selfCheck) listOf("192.0.2.1") else (ipInputs + answers.values.flatten()).distinct()
    val files = app.filesDir
    val session = ServiceState.activeRouting()
    val generation = ServiceState.appliedGeneration.value
    val appliedHash = ServiceState.appliedConfigHash.value
    val activeEngine = ServiceState.engine.value
    val fingerprint = if (selfCheck) ConfigDataFingerprint.of(files) else null
    val cached = mutableSetOf<String>()
    val srs = mutableMapOf<String, Map<String, Boolean?>>()
    val oldSrs = mutableSetOf<String>()
    for (tag in needed.srs) {
        currentCoroutineContext().ensureActive()
        val snapshot = app.ruleSetUpdater.readCached(tag) ?: continue
        cached += tag
        if (System.currentTimeMillis() - snapshot.lastModifiedMs > 7L * 86_400_000) oldSrs += tag
        val values = if (tag.startsWith("geoip-")) ips else domains
        if (values.isNotEmpty()) srs[tag] = buildMap {
            for (batch in values.chunked(512)) {
                currentCoroutineContext().ensureActive()
                putAll(RoutingSrs.match(snapshot.bytes, batch))
            }
        }
    }
    val dat = mutableMapOf<String, Map<String, Boolean?>>()
    val datTags = needed.dat
    val assets = if (datTags.isEmpty()) RoutingAssets(emptySet(), cached) else synchronized(GeoDataTransaction.lock) {
        val status = GeoDataProvisioner.status(app)
        if (status.state != GeoDataState.READY) RoutingAssets(emptySet(), cached, status)
        else try {
            val available = availableGeoTags(files)
            dat.putAll(RoutingDat.match(File(files, GeoDataProvisioner.GEOSITE_FILE), false, datTags, domains))
            val geoIp = File(files, GeoDataProvisioner.GEOIP_FILE)
            for (batch in ips.chunked(512)) {
                for ((tag, matches) in RoutingDat.match(geoIp, true, datTags, batch)) {
                    dat[tag] = dat[tag].orEmpty() + matches
                }
            }
            RoutingAssets(available, cached, status)
        } catch (_: Exception) {
            dat.clear()
            RoutingAssets(emptySet(), cached, status.copy(state = GeoDataState.INVALID))
        }
    }
    val missingDat = missingDatTags(datTags, assets.geoTags, dat.keys, domains.isNotEmpty(), ips.isNotEmpty())
    val matcher = RoutingGeoMatcher { engine, tag, host ->
        (if (engine == KernelEngine.SING_BOX) srs else dat)[tag]?.get(host)
    }
    val lookup = if (manualApp == null) rules else rules + RouteRule("test", RuleType.PACKAGE, manualApp)
    val host = AppRouteHost.read(app, lookup, settings, excludeSelf = false)
    val request = base.copy(
        availableRuleSets = cached,
        geoDataAvailable = assets.geoStatus?.state == GeoDataState.READY && missingDat.isEmpty(),
        platform = host.platform,
        packageUidMap = host.packageUids,
    ).forDiagnostics(session?.takeIf { selfCheck }) {
        SessionNetwork(ConnectionManager.hasGlobalIpv6(app), ConnectionManager.lanDnsServers(app))
    }
    val diagnostic = RoutingDiagnostics(request, matcher)
    // The native Mihomo and Xray TUNs exclude the host application itself.
    val self = app.applicationInfo.uid
    val nativeRequest = request.copy(platform = request.platform.copy(
        excludedAppUids = request.platform.excludedAppUids + self,
    ))
    val ownerExcluded = if (self in host.packageUids.values || rules.any { it.enabled && it.type == RuleType.UID }) {
        RoutingDiagnostics(nativeRequest, matcher)
    } else diagnostic
    val useSrs = engine == KernelEngine.SING_BOX
    val current = if (useSrs) diagnostic else ownerExcluded
    if (!selfCheck) {
        val manual = inputs.map { input ->
            currentCoroutineContext().ensureActive()
            val resolved = answers[RoutingDiagnostics.normalizeHost(input)]
            val matches = diagnostic.simulate(input, manualApp, resolvedIps = resolved.orEmpty())
            val results = if (diagnostic === ownerExcluded) matches else matches.filter { it.engine == KernelEngine.SING_BOX } +
                ownerExcluded.simulate(input, manualApp, resolvedIps = resolved.orEmpty()).filter { it.engine != KernelEngine.SING_BOX }
            RouteSimulation(input, results, resolved?.size)
        }
        return@withContext RouteReport(engine, simulations = manual)
    }
    val checks = mutableListOf<RouteCheck>()
    val dataFix = if (useSrs) RouteFix.SRS else RouteFix.GEO
    if (needed.srs.isNotEmpty()) {
        checks += checkRouteData(RouteFix.SRS, needed.srs.size, needed.srs - cached, oldSrs.isNotEmpty(), srs)
    }
    if (datTags.isNotEmpty()) {
        checks += checkRouteData(RouteFix.GEO, datTags.size, missingDat,
            staleGeo(assets.geoStatus?.dataDate, LocalDate.now(ZoneOffset.UTC)), dat)
    }
    if (rules.any { it.enabled && it.type == RuleType.PACKAGE }) {
        val previous = when (ServiceState.status.value) {
            ConnectionStatus.STARTED -> session?.appUids.orEmpty()
            ConnectionStatus.STOPPED -> previousBindings(File(files, YuyVpnService.ACTIVE_DIR))
            else -> emptyMap()
        }
        checks += checkPackageBindings(rules, host.packageUids, previous)
    }
    val issues = current.inspect(engine)
    for (issue in issues) {
        val (kind, fix) = when (issue.code) {
            "GEO" -> CheckKind.DATA to dataFix
            "APP" -> CheckKind.APP to RouteFix.APP
            "OUTBOUND" -> CheckKind.OUTBOUND to RouteFix.NODES
            "DUPLICATE" -> CheckKind.DUPLICATE to RouteFix.RULES
            "SHADOWED" -> CheckKind.SHADOWED to RouteFix.RULES
            else -> CheckKind.CONFIG to RouteFix.RULES
        }
        checks += RouteCheck(kind, if (issue.failed) RouteProbeLevel.FAILED else RouteProbeLevel.WARNING,
            issue.reason, fix, issue.number)
    }
    if (issues.isEmpty()) checks += RouteCheck(CheckKind.CONFIG, RouteProbeLevel.PASS,
        "配置可生成，未发现重复或完全遮蔽的规则", RouteFix.RULES)
    currentCoroutineContext().ensureActive()
    // Recreate the service fingerprint without publishing, downloading or initializing a native engine.
    val probeRequest = if (useSrs) request else nativeRequest
    val blocked = when {
        session != null && session.network == null -> FingerprintBlock.NO_NETWORK_SNAPSHOT
        fingerprint != ConfigDataFingerprint.of(files) -> FingerprintBlock.DATA_CHANGED
        checks.any { it.level == RouteProbeLevel.FAILED && it.fix == dataFix } -> FingerprintBlock.DATA_INVALID
        checks.any { it.level == RouteProbeLevel.FAILED && it.kind == CheckKind.APP } -> FingerprintBlock.APP_BINDING
        else -> null
    }
    val identity = RouteConfigIdentity.generate(probeRequest, engine, checkNotNull(fingerprint), blocked)
    if (identity.blocked == FingerprintBlock.NO_NETWORK_SNAPSHOT) {
        checks += RouteCheck(CheckKind.CONFIG, RouteProbeLevel.WARNING,
            "旧连接缺少网络快照，请断开后重新连接再自检", RouteFix.CONNECT)
    }
    val expectedHash = identity.hash
    val level = if (expectedHash == appliedHash) ServiceState.LEVEL_INFO else ServiceState.LEVEL_WARN
    ServiceState.appendLogs(listOf(LogLine(System.currentTimeMillis(), level, ServiceState.levelName(level),
        identity.log(probeRequest, engine, appliedHash, generation))), force = true)
    val predicted = samples.associate { sample ->
        sample.host to current.simulateProbe(sample.host).first { it.engine == engine }
    }
    fun ensureCurrent() {
        val now = ui.value
        check(session === ServiceState.activeRouting() && generation == ServiceState.appliedGeneration.value &&
            appliedHash == ServiceState.appliedConfigHash.value && activeEngine == ServiceState.engine.value) { "连接已更改，请重新自检" }
        check(!now.locked && now.settingsLoaded && !now.settingsUnreadable && now.settings == settings &&
            now.routingSnapshot() == state.routingSnapshot() && !now.geodataBusy && !now.ruleSetsBusy &&
            now.geodataRevision == state.geodataRevision) { "配置或数据已更改，请重新自检" }
    }
    ensureCurrent()
    val results = RouteProbes.run(engine, samples, expectedConfigHash = expectedHash) { target ->
        val result = predicted.getValue(target)
        result.outbound?.let { RouteProbeExpected(it, result.number, result.outboundTag) }
    }
    ensureCurrent()
    val profileTags = ServiceState.profileTags.value
    val groupTags = ServiceState.groupTags.value
    val profileNames = profiles.mapNotNull { profile -> profileTags[profile.id]?.let { it to profile.name } }.toMap()
    val groupNames = state.groups.mapNotNull { group -> groupTags[group.id]?.let { it to group.name } }.toMap()
    for (result in results) {
        val expected = predicted.getValue(result.sample.host)
        val fix = when {
            result.level == RouteProbeLevel.WARNING -> RouteFix.CONNECT
            expected.outbound == null -> RouteFix.RULES
            else -> RouteFix.LOGS
        }
        checks += RouteCheck(CheckKind.PROBE, result.level, result.reason, fix, expected.number,
            result.sample, result.exitIp, expected, result.issue,
            actualOutbound = probeOutboundLabel(result.actualOutbounds, profileNames, groupNames))
    }
    ensureCurrent()
    for (node in RouteNodeChecks.run(profiles, state.groups, rules, settings, expectedConfigHash = expectedHash)) {
        val name = profiles.firstOrNull { it.id == node.profileId }?.name.orEmpty()
        checks += RouteCheck(CheckKind.OUTBOUND, node.level, listOf(name, node.reason).filter { it.isNotBlank() }.joinToString(" · "), RouteFix.NODES)
    }
    ensureCurrent()
    check(fingerprint == ConfigDataFingerprint.of(files)) { "规则集已更改，请重新自检" }
    RouteReport(engine, checks.sortedByDescending { it.level.ordinal })
}

/** Only compare a disconnected session with a complete publication, never a partly written marker. */
private fun previousBindings(directory: File): Map<String, Int> = runCatching {
    val meta = AppJson.decodeFromString(ActiveMeta.serializer(), File(directory, ConnectionManager.ACTIVE_META).readText())
    val generation = File(directory, ActiveSessionStore.GENERATION_FILE).readText().trim().toLong()
    check(ActiveMeta.validate(meta) == null && generation > 0 && meta.generation == generation)
    meta.appRouteUids
}.getOrDefault(emptyMap())
