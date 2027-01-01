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
import com.yuybox.core.config.*
import com.yuybox.core.config.root.*
import com.yuybox.core.model.ServiceMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

internal class AndroidRootEffects(private val app: YuyBoxApp) : RootSessionController.Effects {
    private val shell = SuRootShell()
    private val directory = RootRuntime.directory(app)
    private var plan: RootUidPlan? = null
    private var config: String? = null
    private var spec: RootLaunchSpec? = null
    private var networkIdentity: String? = null
    private var eventOffset = 0
    override fun residual() = RootRuntime.hasResidual(app) || File(directory, "probe.owned").exists()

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
        command("probe", "ROOT_PROBE_OK", RootError.ROOT_KERNEL_UNSUPPORTED, listOf(selected.mode.name, selected.engine.name))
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
        val next = RootUidPlan.resolve(settings, rules, Process.myUid(),
            { runCatching { pm.getPackageUid(it, 0) }.getOrNull() },
            { pm.getPackagesForUid(it)?.toList().orEmpty() })
        val result = RootConfigCompiler.generate(request, next) as? ConfigResult.Success
            ?: throw RootFailure(RootError.ROOT_CONFIG_INVALID)
        config = result.json
        plan = next
        spec = selected
        return selected.mode.name
    }
    private suspend fun request(): ConfigRequest {
        val original = app.settingsRepository.currentState().requireConnectionSettings()
        val settings = RootPolicy.sessionSettings(original)
        val profiles = app.repository.snapshotProfiles()
        val groups = app.repository.snapshotGroups()
        val rules = app.repository.snapshotRules()
        return ConfigRequest(profiles, groups, rules, settings.selectedProfileId, settings,
            ruleSetDir = app.ruleSetUpdater.directory.absolutePath,
            availableRuleSets = app.ruleSetUpdater.cachedTags(), workingDir = directory.absolutePath,
            platform = ConfigPlatform(isAndroid = false, tunAvailable = false, ipv6Available = false,
                lanDnsServers = ConnectionManager.lanDnsServers(app)))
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
        if (File(directory, "owned").exists()) command("block", "ROOT_BLOCKED", RootError.ROOT_RULE_INSTALL_FAILED)
        val selected = checkNotNull(spec)
        write(selected.configName, checkNotNull(config))
        if (selected.bridge) write(RootLaunchSpec.BRIDGE_CONFIG_NAME, selected.bridgeConfig)
        writePlan(checkNotNull(plan), selected)
        write("session.meta", selected.mode.name + "\n" + selected.engine.name + "\n")
        heartbeat()
    }
    private fun writePlan(plan: RootUidPlan, selected: RootLaunchSpec) {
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
            "OWNER_PID=" + Process.myPid(), "OWNER_START=" + ownerStart,
        ).joinToString("\n", postfix = "\n"))
    }
    override suspend fun install() { command("install", "ROOT_RULES_INSTALLED", RootError.ROOT_RULE_INSTALL_FAILED) }
    override suspend fun handoff() {
        if (ownVpnPresent()) {
            ConnectionManager.stopService(app)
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
        eventOffset = 0
        command("launch", "ROOT_LAUNCH_REQUESTED", RootError.ROOT_LISTENER_UNCONFIRMED)
    }
    override suspend fun confirm() {
        repeat(30) {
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
        if (File(directory, "owned").exists()) throw RootFailure(RootError.ROOT_CLEANUP_FAILED)
        if (File(directory, "claimed").exists() && !File(directory, "claimed").delete()) throw RootFailure(RootError.ROOT_STORAGE_FAILED)
        plan = null; config = null; spec = null
        for (name in listOf("config.json", "config.yaml", RootLaunchSpec.BRIDGE_CONFIG_NAME, "session.meta")) File(directory, name).delete()
    }
    private fun networkKey(): String {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return "none"
        val properties = cm.getLinkProperties(network)
        return network.toString() + ":" + properties?.interfaceName
    }
    private fun heartbeat() { write("heartbeat", (android.os.SystemClock.elapsedRealtime() / 1000).toString()) }
    suspend fun health(): RootError? {
        if (networkKey() != networkIdentity) return RootError.ROOT_NETWORK_CHANGED
        if (vpnPresent()) return RootError.ROOT_NETWORK_CHANGED
        if (File(directory, "fault").exists()) return RootError.ROOT_PROCESS_DIED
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
    private fun invocation(action: String, arguments: List<String> = emptyList()): String = "/system/bin/sh " + RootQuote.word(File(directory, "control.sh").absolutePath) +
        (listOf(directory.absolutePath, action) + arguments).joinToString(separator = " ", prefix = " ", transform = RootQuote::word)
    private suspend fun commandOrNull(action: String, expected: String): Boolean = runCatching {
        val result = shell.run(invocation(action))
        result.ok && result.output.lineSequence().any { it == expected }
    }.getOrDefault(false)
    private suspend fun command(action: String, expected: String, fallback: RootError, arguments: List<String> = emptyList()) {
        val result = shell.run(invocation(action, arguments))
        if (!result.ok || result.output.lineSequence().none { it == expected }) {
            throw RootFailure(result.output.lineSequence().mapNotNull { line -> RootError.entries.firstOrNull { it.name == line } }.firstOrNull() ?: fallback)
        }
    }
}
