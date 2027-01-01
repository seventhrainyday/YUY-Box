package com.yuybox.app.root

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Process
import android.util.AtomicFile
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.service.ConnectionManager
import com.yuybox.app.service.ConnectionStatus
import com.yuybox.app.service.GuardVpnService
import com.yuybox.app.service.ServiceState
import com.yuybox.app.service.connectionGeoTags
import com.yuybox.app.service.connectionRuleSets
import com.yuybox.app.system.GeoDataProvisioner
import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataTransaction
import com.yuybox.core.config.*
import com.yuybox.core.config.root.*
import com.yuybox.core.model.ServiceMode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RuleSets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

internal class AndroidRootEffects(private val app: YuyBoxApp) : RootSessionController.Effects {
    private val shell = SuRootShell(onFailure = { command, result, error ->
        recordFailure("su", command, result, error)
    })
    private val directory = RootRuntime.directory(app)
    private var plan: RootUidPlan? = null
    private var config: String? = null
    private var spec: RootLaunchSpec? = null
    private var assets: RootAssetSnapshot? = null
    private var assetsClaimed = false
    private var networkIdentity: String? = null
    private var eventOffset = 0
    override fun residual() = RootRuntime.hasResidual(app)
    override fun ownsNetwork() = RootRuntime.hasNetworkOwnership(app)

    private fun write(name: String, value: String) {
        try {
            check(directory.exists() || directory.mkdirs())
            val atomic = AtomicFile(File(directory, name))
            val stream = atomic.startWrite()
            try { stream.write(value.toByteArray()); atomic.finishWrite(stream) }
            catch (failure: Exception) { atomic.failWrite(stream); throw failure }
            File(directory, name).setReadable(false, false)
            File(directory, name).setWritable(false, false)
            check(File(directory, name).setReadable(true, true) && File(directory, name).setWritable(true, true))
        } catch (_: Exception) { throw RootFailure(RootError.ROOT_STORAGE_FAILED) }
    }
    private suspend fun authorize() {
        shell.probe()
        if (!File(directory, "plan.sh").exists()) writePlan(
            RootUidPlan(Process.myUid(), false, emptySet(), emptyList(), emptyMap()),
            RootLaunchSpec(ServiceMode.ROOT_TPROXY, com.yuybox.core.model.KernelEngine.SING_BOX),
        )
        // Install script atomically; a surviving supervisor keeps its open old script descriptor.
        write("control.sh", app.assets.open("root/control.sh").bufferedReader().use { it.readText() })
    }
    override suspend fun probe() {
        authorize()
        val selected = checkNotNull(spec)
        // Probe arguments select capabilities without replacing a surviving session's cleanup plan.
        com.yuybox.app.logging.PersistentLog.append("INFO",
            "[ROOT] ROOT_PROBE_BEGIN mode=${selected.mode.name} engine=${selected.engine.name}")
        command("probe", "ROOT_PROBE_OK", RootError.ROOT_PROBE_PROTOCOL_FAILED, listOf(selected.mode.name, selected.engine.name))
    }
    override suspend fun prepareProbe() {
        val request = request()
        val selected = RootLaunchSpec(request.settings.serviceMode, EngineSelection.resolve(request), request.settings.tunMtu)
        RootPolicy.validate(request.settings, selected.engine)
        requireExecutables(selected)
        spec = selected
    }
    override suspend fun authorizeCleanup() { authorize() }
    private fun ownVpnPresent(): Boolean =
        ServiceState.status.value in setOf(ConnectionStatus.STARTED, ConnectionStatus.STARTING, ConnectionStatus.STOPPING) ||
            !ServiceState.engineStopConfirmed.value || GuardVpnService.isBlocking(app) || GuardVpnService.isGuardProcessAlive(app)
    fun vpnPresent(): Boolean {
        if (ServiceState.status.value in setOf(ConnectionStatus.STARTED, ConnectionStatus.STARTING, ConnectionStatus.STOPPING)) return true
        if (GuardVpnService.isBlocking(app) || GuardVpnService.isGuardProcessAlive(app)) return true
        val manager = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        return manager.allNetworks.any { manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
    }
    override suspend fun prepare(): String {
        // Our VPN/guard is stopped only after install() has established the persistent root gate.
        if (vpnPresent() && !ownVpnPresent()) throw RootFailure(RootError.ROOT_VPN_CONFLICT)
        val request = request()
        val settings = request.settings
        val rules = request.rules
        val selected = RootLaunchSpec(settings.serviceMode, EngineSelection.resolve(request), settings.tunMtu)
        RootPolicy.validate(settings, selected.engine)
        requireExecutables(selected)
        val pm = app.packageManager
        val next = diagnoseAppRules(selected) {
            RootUidPlan.resolve(settings, rules, Process.myUid(),
                { runCatching { pm.getPackageUid(it, 0) }.getOrNull() },
                { pm.getPackagesForUid(it)?.toList().orEmpty() })
        }
        val (readyRequest, snapshot) = prepareAssets(request, selected)
        val result = try {
            diagnoseAppRules(selected) {
                RootConfigCompiler.generate(readyRequest, next) as? ConfigResult.Success
                    ?: throw RootFailure(RootError.ROOT_CONFIG_INVALID)
            }
        } catch (failure: Exception) {
            runCatching { snapshot.discard() }
            throw failure
        }
        config = result.json
        result.warnings.filter { it.code == "ROOT_APP_RULE_SCOPE_SPECIALIZED" }.forEach {
            com.yuybox.app.logging.PersistentLog.append("INFO", "[ROOT] ${it.code}: ${it.message}")
        }
        plan = next
        spec = selected
        assets = snapshot
        assetsClaimed = false
        return selected.mode.name
    }
    private inline fun <T> diagnoseAppRules(selected: RootLaunchSpec, block: () -> T): T = try {
        block()
    } catch (failure: RootFailure) {
        failure.appRuleDiagnostic?.let {
            com.yuybox.app.logging.PersistentLog.append("ERROR",
                "[ROOT] ROOT_APP_RULE_REJECTED mode=${selected.mode.name} engine=${selected.engine.name} $it")
        }
        throw failure
    }
    override suspend fun discardPrepared() {
        if (!assetsClaimed) {
            assets?.discard()
            assets = null
        }
    }
    private suspend fun request(): ConfigRequest {
        val original = app.settingsRepository.currentState().requireConnectionSettings()
        val settings = RootPolicy.sessionSettings(original)
        val subscriptions = app.repository.snapshotSubscriptions()
        subscriptions.filter { it.pendingLocalSync != null }.forEach { app.repository.replayPendingLocalSync(it.id) }
        val disabled = subscriptions.filter { !it.enabled }.mapTo(hashSetOf()) { it.id }
        val profiles = app.repository.snapshotProfiles().map { profile ->
            if (profile.subscriptionId != null && profile.subscriptionId in disabled) profile.copy(enabled = false) else profile
        }
        val groups = app.repository.snapshotGroups()
        val rules = app.repository.snapshotRules()
        return ConfigRequest(profiles, groups, rules, settings.selectedProfileId, settings,
            ruleSetDir = app.ruleSetUpdater.directory.absolutePath,
            availableRuleSets = app.ruleSetUpdater.cachedTags(), workingDir = directory.absolutePath,
            geoDataAvailable = false,
            platform = ConfigPlatform(isAndroid = false, tunAvailable = false, ipv6Available = false,
                lanDnsServers = ConnectionManager.lanDnsServers(app)))
    }
    private suspend fun prepareAssets(request: ConfigRequest, selected: RootLaunchSpec): Pair<ConfigRequest, RootAssetSnapshot> {
        val snapshot = try { RootAssetSnapshot.create(directory) }
        catch (_: Exception) { throw RootFailure(RootError.ROOT_STORAGE_FAILED) }
        try {
            val needed = request.connectionGeoTags(selected.engine)
            if (selected.engine == KernelEngine.SING_BOX) {
                val available = request.connectionRuleSets(selected.engine, allowDownload = true,
                    ensure = { tags ->
                        if (app.ruleSetUpdater.ensureAvailable(tags, request.settings.geoDataMode).isNotEmpty()) {
                            throw RootFailure(RootError.ROOT_RESOURCES_UNAVAILABLE)
                        }
                    }, cached = app.ruleSetUpdater::cachedTags)
                check(available.containsAll(needed))
                for (tag in needed) snapshot.ruleSet(tag, checkNotNull(app.ruleSetUpdater.readCached(tag)).bytes)
            } else if (needed.isNotEmpty()) {
                val includeGfw = needed.any(RuleSets::isGfwTag)
                GeoDataProvisioner.ensure(app, includeGfw) {
                    app.geoDataUpdater.updateBlocking(includeGfw, request.settings.geoDataMode, request.settings.geoDataMirror)
                }
                synchronized(GeoDataTransaction.lock) {
                    check(GeoDataProvisioner.status(app.filesDir, verifySha = true).state == GeoDataState.READY)
                    val meta = GeoDataProvisioner.readMeta(app.filesDir)
                    snapshot.geoData(app.filesDir, meta?.geositeSha256 ?: GeoDataProvisioner.GEOSITE_SHA256,
                        meta?.geoipSha256 ?: GeoDataProvisioner.GEOIP_SHA256)
                }
            }
            return request.copy(ruleSetDir = snapshot.ruleSetDirectory.absolutePath,
                availableRuleSets = if (selected.engine == KernelEngine.SING_BOX) needed else emptySet(),
                geoDataAvailable = selected.engine != KernelEngine.SING_BOX && needed.isNotEmpty()) to snapshot
        } catch (failure: Exception) {
            runCatching { snapshot.discard() }
            if (failure is CancellationException) throw failure
            throw RootFailure(RootError.ROOT_RESOURCES_UNAVAILABLE)
        }
    }
    private fun requireExecutables(selected: RootLaunchSpec) {
        if (selected.requiredExecutables.any { name ->
            val executable = File(app.applicationInfo.nativeLibraryDir, name)
            !executable.isFile || !executable.canExecute()
        }) throw RootFailure(RootError.ROOT_CORE_UNAVAILABLE)
    }
    override fun engineName(): String = spec?.engine?.name.orEmpty()
    override suspend fun claim() {
        // Cross-mode exclusion marker precedes any firewall mutation.
        write("claimed", "root-runtime-v2\n")
        command("block", "ROOT_BLOCKED", RootError.ROOT_RULE_INSTALL_FAILED)
        val selected = checkNotNull(spec)
        write(selected.configName, checkNotNull(config))
        if (selected.bridge) write(RootLaunchSpec.BRIDGE_CONFIG_NAME, selected.bridgeConfig)
        // Once plan replacement begins, a failed AtomicFile permission update may still
        // leave a durable reference. Keep the snapshot until explicit confirmed cleanup.
        assetsClaimed = true
        writePlan(checkNotNull(plan), selected, checkNotNull(assets).directory)
        write("session.meta", selected.mode.name + "\n" + selected.engine.name + "\n")
        heartbeat()
        runCatching { RootAssetSnapshot.discardOthers(directory, checkNotNull(assets).directory) }
    }
    private fun writePlan(plan: RootUidPlan, selected: RootLaunchSpec, assetDirectory: File = directory) {
        val ownerStart = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')[19]
        fun executable(name: String) = RootQuote.word(File(app.applicationInfo.nativeLibraryDir, name).absolutePath)
        write("plan.sh", listOf(
            "MODE=" + RootQuote.word(selected.mode.name),
            "ENGINE=" + RootQuote.word(selected.engine.name),
            "APP_UID=" + plan.appUid,
            "SCOPE=" + if (plan.allowlist) "allow" else "deny",
            "SCOPE_UIDS=" + RootQuote.word(plan.scopeUids.sorted().joinToString(" ")),
            "CHANNEL_UIDS=" + RootQuote.word(plan.channelUids.joinToString(" ")),
            "PORTS=" + RootQuote.word(plan.ports.joinToString(" ")),
            "CORE=" + executable(selected.coreName),
            "CONFIG=" + RootQuote.word(File(directory, selected.configName).absolutePath),
            "BRIDGE=" + executable(RootLaunchSpec.BRIDGE_NAME),
            "BRIDGE_CONFIG=" + RootQuote.word(File(directory, RootLaunchSpec.BRIDGE_CONFIG_NAME).absolutePath),
            "BPF=" + executable(RootLaunchSpec.BPF_NAME),
            "TUN_NAME=" + RootQuote.word(RootPolicy.TUN_NAME),
            "GEO_DIR=" + RootQuote.word(assetDirectory.absolutePath),
            "OWNER_PID=" + Process.myPid(), "OWNER_START=" + ownerStart,
        ).joinToString("\n", postfix = "\n"))
    }
    override suspend fun install() { command("install", "ROOT_RULES_INSTALLED", RootError.ROOT_RULE_INSTALL_FAILED) }
    override suspend fun handoff() {
        if (ownVpnPresent()) {
            ConnectionManager.stopService(app, rootHandoff = true)
            val stopped = withTimeoutOrNull(15_000) {
                while (ownVpnPresent() || vpnPresent()) delay(100)
                true
            } ?: false
            if (!stopped) throw RootFailure(RootError.ROOT_VPN_CONFLICT)
        }
        if (vpnPresent()) throw RootFailure(RootError.ROOT_VPN_CONFLICT)
        networkIdentity = networkKey()
        heartbeat()
    }
    override suspend fun launch() {
        if (vpnPresent()) throw RootFailure(RootError.ROOT_VPN_CONFLICT)
        write("events", "")
        write("fault", "")
        eventOffset = 0
        command("launch", "ROOT_LAUNCH_REQUESTED", RootError.ROOT_LISTENER_UNCONFIRMED)
    }
    override suspend fun confirm() {
        repeat(30) {
            heartbeat()
            recordedFault()?.let { throw RootFailure(it) }
            if (commandOrNull("verify", "ROOT_LISTENERS_CONFIRMED")) {
                if (vpnPresent()) throw RootFailure(RootError.ROOT_VPN_CONFLICT)
                return
            }
            delay(200)
        }
        throw RootFailure(RootError.ROOT_LISTENER_UNCONFIRMED)
    }
    override suspend fun release() { command("release", "ROOT_RUNNING", RootError.ROOT_LISTENER_UNCONFIRMED) }
    override suspend fun block() { command("block", "ROOT_BLOCKED", RootError.ROOT_RULE_INSTALL_FAILED) }
    override suspend fun stop() {
        command("stop", "ROOT_CLEANUP_CONFIRMED", RootError.ROOT_CLEANUP_FAILED)
        if (RootRuntime.ownershipMarkers.filterNot { it == "claimed" }.any { File(directory, it).exists() }) {
            throw RootFailure(RootError.ROOT_CLEANUP_FAILED)
        }
        if (File(directory, "claimed").exists() && !File(directory, "claimed").delete()) throw RootFailure(RootError.ROOT_STORAGE_FAILED)
        if (RootRuntime.hasResidual(app)) throw RootFailure(RootError.ROOT_CLEANUP_FAILED)
        plan = null; config = null; spec = null; assets = null
        runCatching { RootAssetSnapshot.discardOthers(directory) }
        for (name in listOf("config.json", "config.yaml", RootLaunchSpec.BRIDGE_CONFIG_NAME, "session.meta")) File(directory, name).delete()
    }
    private fun networkKey(): String {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return "none"
        val properties = cm.getLinkProperties(network)
        return network.toString() + ":" + properties?.interfaceName
    }
    private fun heartbeat() { write("heartbeat", (android.os.SystemClock.elapsedRealtime() / 1000).toString()) }
    private fun recordedFault(): RootError? {
        val fault = File(directory, "fault")
        if (!fault.exists()) return null
        if (fault.length() == 0L) return null
        val code = runCatching { fault.takeIf { it.length() <= 128 }?.readText()?.trim() }.getOrNull()
        return RootError.entries.firstOrNull { it.name == code } ?: RootError.ROOT_PROCESS_DIED
    }
    suspend fun health(): RootError? {
        heartbeat()
        if (networkKey() != networkIdentity) return RootError.ROOT_NETWORK_CHANGED
        if (vpnPresent()) return RootError.ROOT_NETWORK_CHANGED
        recordedFault()?.let { return it }
        if (!commandOrNull("verify", "ROOT_LISTENERS_CONFIRMED")) return RootError.ROOT_NETWORK_CHANGED
        val pm = app.packageManager
        if (plan?.packageUids?.any { (pkg, uid) ->
            runCatching { pm.getPackageUid(pkg, 0) }.getOrNull() != uid || pm.getPackagesForUid(uid)?.singleOrNull() != pkg
        } == true) return RootError.ROOT_PACKAGE_CHANGED
        val events = File(directory, "events").takeIf { it.isFile && it.length() <= 66048 }?.readText().orEmpty()
        if (eventOffset > events.length) eventOffset = 0
        val pattern = Regex("ROOT_ROUTE inbound=root-(default|uid-[0-9]+) network=(tcp|udp) rule=-?[0-9]+ outbound=[A-Za-z0-9_-]{1,96}")
        events.substring(eventOffset).lineSequence().filter { pattern.matches(it) }.forEach {
            com.yuybox.app.logging.PersistentLog.append("INFO", "[ROOT] " + it)
        }
        eventOffset = events.lastIndexOf('\n').let { if (it < 0) 0 else it + 1 }
        heartbeat()
        return null
    }
    private fun invocation(action: String, arguments: List<String> = emptyList()): String =
        "YUY_ROOT_BPF=" + RootQuote.word(File(app.applicationInfo.nativeLibraryDir, RootLaunchSpec.BPF_NAME).absolutePath) +
        " /system/bin/sh " + RootQuote.word(File(directory, "control.sh").absolutePath) +
        (listOf(directory.absolutePath, action) + arguments).joinToString(separator = " ", prefix = " ", transform = RootQuote::word)
    private suspend fun commandOrNull(action: String, expected: String): Boolean = runCatching {
        val result = shell.run(invocation(action))
        recordNotices(result)
        result.ok && result.output.lineSequence().any { it == expected }
    }.getOrDefault(false)
    private suspend fun command(action: String, expected: String, fallback: RootError, arguments: List<String> = emptyList()) {
        val script = invocation(action, arguments)
        val result = shell.run(script)
        recordNotices(result)
        if (!result.ok || result.output.lineSequence().none { it == expected }) {
            throw RootFailure(recordFailure(action, script, result, fallback))
        }
    }
    private fun recordNotices(result: RootResult) {
        RootCommandDiagnostics.notices(result).forEach {
            com.yuybox.app.logging.PersistentLog.append("WARN", it)
        }
    }
    private fun recordFailure(action: String, command: String, result: RootResult, fallback: RootError): RootError {
        val report = RootCommandDiagnostics.report(action, command, result, fallback, mapOf(
            directory.absolutePath to "<root-work>",
            app.applicationInfo.nativeLibraryDir to "<native-lib>",
            app.filesDir.absolutePath to "<app-files>",
        ))
        report.lines.forEach { com.yuybox.app.logging.PersistentLog.append("ERROR", it) }
        return report.error
    }
}
