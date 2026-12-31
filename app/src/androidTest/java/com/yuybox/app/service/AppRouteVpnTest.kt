package com.yuybox.app.service

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.YuyBoxApp
import com.yuybox.app.system.ForegroundRestoreSource
import com.yuybox.app.system.ProcessRestart
import com.yuybox.app.system.RestoreHandoffPolicy
import com.yuybox.app.test.ProbeLoopbackSockets
import com.yuybox.core.config.RouteProbeSource
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetSocketAddress
import java.util.UUID

/** Run once per process by scripts/app-route/run.sh after installing two independent probe APKs. */
@RunWith(AndroidJUnit4::class)
class AppRouteVpnTest {
    private val app = ApplicationProvider.getApplicationContext<YuyBoxApp>()
    private val args = InstrumentationRegistry.getArguments()
    private val selectedApp = "com.yuybox.probe.selected"
    private val controlApp = "com.yuybox.probe.control"
    private val evidence by lazy { File(app.filesDir, "app-route.txt") }

    private suspend fun await(stage: String, done: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (!done()) {
            check(ServiceState.status.value != ConnectionStatus.FAILED && SystemClock.elapsedRealtime() < deadline) {
                "$stage failed, state=" + ServiceState.status.value + " error=" + ServiceState.error.value +
                    " logs=" + ServiceState.logs.value.takeLast(12).map { it.message }
            }
            delay(100)
        }
    }

    // Exercise the production verifier against the current Go listener, both after startup
    // and after reload. Close before CONNECT so this check never needs an external endpoint.
    private fun verifyProbeListener(engine: KernelEngine, scenario: String) {
        val session = checkNotNull(ServiceState.activeRouting())
        check(session.engine == engine)
        val listener = checkNotNull(session.routeProbe)
        val sockets = ProbeLoopbackSockets(RouteProbeSource.newAddress()) { ServiceState.activeRouting() === session }
        try {
            sockets.createSocket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", listener.port), 3_000)
                check(socket.isConnected && !socket.isClosed)
            }
        } catch (error: Exception) {
            throw AssertionError("$engine $scenario probe listener check failed (${error.javaClass.simpleName})")
        }
        evidence.appendText("engine=${engine.wire} case=$scenario probe-peer=accepted mixed=off\n")
    }

    private suspend fun probe(engine: KernelEngine, pkg: String, uid: Int, scenario: String, expected: String) {
        val before = ServiceState.logs.value.lastOrNull()?.id ?: 0
        val sni = scenario == "sni"
        val challenge = "route-" + UUID.randomUUID()
        val response = checkNotNull(app.contentResolver.call(
            Uri.parse("content://$pkg"), "probe", args.getString("direct"), Bundle().apply {
                putString("challenge", challenge)
                putBoolean("sni", sni)
            },
        ))
        check(response.getInt("uid") == uid)
        val reply = response.getString("reply")
        val expectedReply = when {
            expected == "block" -> null
            sni -> "domain $challenge"
            else -> "$expected $challenge"
        }
        check(reply == expectedReply) {
            "$engine $scenario $pkg expected $expected, received " + reply?.substringBefore(' ') +
                " error=" + response.getString("error") + " logs=" + ServiceState.logs.value.takeLast(10).map { it.message }
        }
        val marker = "[app-route] engine=${engine.wire} package=$pkg uid=$uid rule="
        fun log() = ServiceState.logs.value.firstOrNull { line ->
            line.id > before && marker in line.message && " outbound=" in line.message && " status=dial_failed" !in line.message &&
                (!sni || " destination=domain" in line.message)
        }?.message
        await("$engine $scenario $pkg peer=$expected, waiting for route decision") { log() != null }
        val line = checkNotNull(log()).substringAfter("[app-route] ")
        val rule = line.substringAfter(" rule=").substringBefore(' ')
        val outbound = line.substringAfter(" outbound=").substringBefore(' ')
        val isAppRule = rule.startsWith("PACKAGE") || rule.startsWith("UID")
        check(isAppRule == (pkg == selectedApp)) { line }
        val normalized = if (outbound == "REJECT") "block" else outbound.lowercase()
        check(normalized == expected) { line }
        val peer = reply?.substringBefore(' ') ?: "blocked"
        // Copy the decision fields from the observed log, never from the test inputs.
        val decision = line.substringBefore(" outbound=") + " outbound=$outbound"
        evidence.appendText(decision.replaceFirst(" package=", " case=$scenario package=") + " peer=$peer\n")
    }

    // Enter at the pending handoff left by a missing trampoline delivery. Killing the
    // instrumented process itself would also kill the runner, so test its timing on JVM.
    private suspend fun restoreMihomoFromMain(result: ConnectionManager.BuildOutcome.Success) {
        val token = RestoreHandoffPolicy.newRestoreToken()
        ConnectionManager.persistActive(app, result)
        ProcessRestart.beginRestoreRound(app, token)
        ProcessRestart.markAutoConnect(app, true, result.engine.wire, token)
        check(ProcessRestart.launchMainActivity(app))
        await("Mihomo pending restore from MainActivity") {
            ProcessRestart.readRestoreStatus(app) == RestoreHandoffPolicy.STATUS_STARTED
        }
        fun deliveries() = ServiceState.logs.value.map { it.message }.filter { "foreground restore source=" in it }
        check(deliveries().single().let { "source=MAIN" in it && "accepted=true" in it })
        check(!ProcessRestart.peekAutoConnect(app))
        val late = Intent(app, YuyVpnService::class.java)
            .setAction(YuyVpnService.ACTION_START)
            .putExtra(ProcessRestart.EXTRA_RESTORE_AFTER_SWITCH, true)
            .putExtra(ProcessRestart.EXTRA_TARGET_ENGINE, result.engine.wire)
            .putExtra(ProcessRestart.EXTRA_RESTART_GENERATION, token)
            .putExtra(ProcessRestart.EXTRA_RESTORE_SOURCE, ForegroundRestoreSource.TRAMPOLINE.name)
            .putExtra(ProcessRestart.EXTRA_RESTORE_SENT_AT, SystemClock.elapsedRealtime())
        checkNotNull(ContextCompat.startForegroundService(app, late))
        await("late trampoline delivery") { deliveries().size >= 2 }
        check(deliveries().last().let { "source=TRAMPOLINE" in it && "accepted=false" in it })
        check(ProcessRestart.readRestoreStatus(app) == RestoreHandoffPolicy.STATUS_STARTED)
        check(ServiceState.logs.value.count { "auto-restore ACTION_START received" in it.message } == 1)
    }

    @Test
    fun routeTwoRealPackagesThroughVpn() = runBlocking {
        val engine = checkNotNull(KernelEngine.fromWire(args.getString("engine")))
        val selectedUid = app.packageManager.getPackageUid(selectedApp, 0)
        val controlUid = app.packageManager.getPackageUid(controlApp, 0)
        check(selectedUid > 0 && controlUid > 0 && selectedUid != controlUid)
        check(VpnService.prepare(app) == null) { "Disposable emulator VPN consent not prepared" }
        evidence.writeText("")
        fun node(id: String) = ProxyProfile(id = id, name = id, type = Protocols.SOCKS,
            server = "10.0.2.2", port = checkNotNull(args.getString(id)).toInt())
        app.repository.insertProfiles(listOf(node("default"), node("selected")))
        app.settingsRepository.update {
            AppSettings(
                selectedProfileId = "default", defaultEngine = engine, bypassLan = false, sniffEnabled = true,
                nodeHealthCheckEnabled = false, autoReconnect = false, localMixedEnabled = false, perAppVpnEnabled = true,
                perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf(selectedApp, controlApp),
            )
        }
        val rule = RouteRule(id = "app", type = RuleType.PACKAGE, value = selectedApp)
        app.repository.saveRule(rule.copy(outbound = OutboundRefs.profile("missing")))
        val invalid = ConnectionManager.build(app, ensureRuleSets = false)
        check(invalid is ConnectionManager.BuildOutcome.Failure && invalid.errors.any {
            it.path == "rules[0].outbound" && it.code.endsWith("MISSING_OUTBOUND")
        }) { "$engine did not reject missing outbound" }
        evidence.appendText("engine=" + engine.wire + " missing-outbound=rejected\n")
        var reload = false
        var primaryFailure: Throwable? = null
        try {
            for ((scenario, ref) in listOf(
                "node" to OutboundRefs.profile("selected"), "direct" to OutboundRefs.DIRECT, "block" to OutboundRefs.BLOCK,
            )) {
                app.repository.saveRule(rule.copy(outbound = ref))
                val result = ConnectionManager.build(app, ensureRuleSets = false)
                check(result is ConnectionManager.BuildOutcome.Success) {
                    (result as ConnectionManager.BuildOutcome.Failure).errors.toString()
                }
                check(result.engine == engine && result.appRouteUids[selectedApp] == selectedUid)
                check(!result.settings.localMixedEnabled && result.routeProbe != null)
                val oldHash = ServiceState.appliedConfigHash.value
                if (!reload && engine == KernelEngine.MIHOMO) {
                    restoreMihomoFromMain(result)
                } else {
                    ConnectionManager.startService(app, result, reload = reload)
                }
                await("$engine $scenario VPN") {
                    ServiceState.status.value == ConnectionStatus.STARTED && ServiceState.engine.value == engine &&
                        ServiceState.appliedConfigHash.value != oldHash
                }
                reload = true
                // Allow the kernel's control channel to finish replaying its initial log buffer.
                delay(1200)
                verifyProbeListener(engine, scenario)
                probe(engine, selectedApp, selectedUid, scenario, if (scenario == "node") "p_selected" else scenario)
                probe(engine, controlApp, controlUid, scenario, "p_default")
                if (scenario == "node") probe(engine, selectedApp, selectedUid, "sni", "p_selected")
            }
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            // Guard teardown after a failed start must not mask the original failure.
            try {
                ConnectionManager.stopService(app)
                await("$engine stop") { ServiceState.status.value == ConnectionStatus.STOPPED }
            } catch (stopFailure: Throwable) {
                primaryFailure?.addSuppressed(stopFailure) ?: throw stopFailure
            }
        }
    }
}
