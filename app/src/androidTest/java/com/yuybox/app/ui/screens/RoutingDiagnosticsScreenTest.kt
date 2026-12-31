package com.yuybox.app.ui.screens

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import com.yuybox.app.test.RouteProbeLevel
import com.yuybox.app.test.RouteProbeSample
import com.yuybox.app.ui.state.CheckKind
import com.yuybox.app.ui.state.InstalledApp
import com.yuybox.app.ui.state.PROBE_IP_SCOPE
import com.yuybox.app.ui.state.PROBE_SCOPE
import com.yuybox.app.ui.state.RouteCheck
import com.yuybox.app.ui.state.RouteFix
import com.yuybox.app.ui.state.RouteReport
import com.yuybox.app.ui.state.RouteSimulation
import com.yuybox.app.ui.state.RouteTestMode
import com.yuybox.app.ui.state.UiState
import com.yuybox.core.config.RoutingMatch
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.OutboundRefs
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class RoutingDiagnosticsScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun appOnlySimulationAndLiveCheckUseDisjointInputsAndOfferExplicitRepair() {
        val app = InstalledApp("Fixture", "com.example.app", 10001)
        val rule = RouteRule("sample", RuleType.PACKAGE, app.packageName, outbound = OutboundRefs.DIRECT)
        val calls = mutableListOf<Triple<List<String>, String?, RouteTestMode>>()
        var repair: Pair<RouteFix, Int?>? = null
        compose.setContent {
            RoutingDiagnosticsScreen(
                UiState(rules = listOf(rule)), listOf(app), false, Modifier.fillMaxSize(),
                onRetryApps = {}, onDismiss = {}, onFix = { action, number -> repair = action to number },
                onTest = { targets, selected, mode ->
                    calls += Triple(targets, selected, mode)
                    if (mode == RouteTestMode.SELF_CHECK) {
                        RouteReport(KernelEngine.XRAY, checks = listOf(
                            RouteCheck(CheckKind.APP, RouteProbeLevel.FAILED, "UID changed", RouteFix.APP, 1),
                            RouteCheck(CheckKind.PROBE, RouteProbeLevel.PASS, "Probe", RouteFix.LOGS),
                        ))
                    } else {
                        val matches = KernelEngine.entries.map { RoutingMatch(it, 1, rule, null, OutboundRefs.DIRECT, "Matched") }
                        RouteReport(KernelEngine.XRAY, simulations = listOf(RouteSimulation("", matches)))
                    }
                },
            )
        }
        compose.onNodeWithTag("route-test-app").performClick()
        compose.onNodeWithText("Fixture").performClick()
        compose.onNodeWithTag("route-test-manual").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("route-test-results")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("三核一致").assertIsDisplayed()
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasText("xray · #1 · PACKAGE"))
        compose.onNodeWithText("xray · #1 · PACKAGE").assertIsDisplayed()
        compose.onNodeWithTag("route-test-back").performClick()
        compose.onNodeWithTag("route-test-input").performTextInput("local.example")
        compose.onNodeWithTag("route-test-form").performScrollToNode(hasTestTag("route-test-dns"))
        compose.onNodeWithTag("route-test-dns").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("route-test-results")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("route-test-back").performClick()
        compose.onNodeWithTag("route-test-form").performScrollToNode(hasTestTag("route-test-auto"))
        compose.onNodeWithTag("route-test-auto").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("route-test-results")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasText(PROBE_SCOPE))
        compose.onNodeWithText(PROBE_SCOPE).assertIsDisplayed()
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasText("UID changed"))
        compose.onNodeWithText("UID changed").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(Triple(listOf(""), app.packageName, RouteTestMode.OFFLINE),
                Triple(listOf("local.example"), app.packageName, RouteTestMode.SYSTEM_DNS),
                Triple(emptyList<String>(), null, RouteTestMode.SELF_CHECK)), calls)
            assertEquals(null, repair)
        }
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasText(RouteFix.APP.label, substring = true))
        compose.onNodeWithText(RouteFix.APP.label, substring = true).performClick()
        compose.runOnIdle { assertEquals(RouteFix.APP to 1, repair) }
    }

    @Test fun probeCardsShowObservedNamesAndLimitTheIpToItsOwnSample() {
        val report = RouteReport(KernelEngine.XRAY, checks = listOf(
            RouteCheck(CheckKind.PROBE, RouteProbeLevel.PASS, "HTTPS reachable", RouteFix.LOGS,
                sample = RouteProbeSample.EXIT, exitIp = "192.0.2.10", actualOutbound = "节点 · Fixture A"),
            RouteCheck(CheckKind.PROBE, RouteProbeLevel.PASS, "HTTPS reachable", RouteFix.LOGS,
                sample = RouteProbeSample.TELEGRAM, exitIp = "192.0.2.20", actualOutbound = "节点 · Fixture B"),
            RouteCheck(CheckKind.PROBE, RouteProbeLevel.WARNING, "No evidence", RouteFix.CONNECT,
                sample = RouteProbeSample.GOOGLE),
        ))
        compose.setContent {
            RoutingDiagnosticsScreen(
                UiState(), emptyList(), false, Modifier.fillMaxSize(),
                onRetryApps = {}, onDismiss = {}, onFix = { _, _ -> },
                onTest = { _, _, _ -> report },
            )
        }
        compose.onNodeWithTag("route-test-form").performScrollToNode(hasTestTag("route-test-auto"))
        compose.onNodeWithTag("route-test-auto").performClick()
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("route-test-results")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasText(PROBE_IP_SCOPE))
        compose.onNodeWithText(PROBE_IP_SCOPE).assertIsDisplayed()
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasTestTag("route-probe-outbound-EXIT"))
        compose.onNodeWithTag("route-probe-outbound-EXIT").assertTextEquals("实测出站 · 节点 · Fixture A")
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasTestTag("route-probe-exit-ip"))
        compose.onNodeWithTag("route-probe-exit-ip").assertTextEquals("本项出口 IP · 192.0.2.10")
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasTestTag("route-probe-outbound-TELEGRAM"))
        compose.onNodeWithTag("route-probe-outbound-TELEGRAM").assertTextEquals("实测出站 · 节点 · Fixture B")
        compose.onNodeWithText("192.0.2.20", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("route-test-results").performScrollToNode(hasTestTag("route-probe-outbound-GOOGLE"))
        compose.onNodeWithTag("route-probe-outbound-GOOGLE").assertTextEquals("实测出站 · 未确认")
    }

    @Test fun cancellingInterruptsTheRunnerAndDoesNotPublishAReport() {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        compose.setContent {
            RoutingDiagnosticsScreen(
                UiState(), emptyList(), false, Modifier.fillMaxSize(),
                onRetryApps = {}, onDismiss = {}, onFix = { _, _ -> },
                onTest = { _, _, _ ->
                    started.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                },
            )
        }
        compose.onNodeWithTag("route-test-form").performScrollToNode(hasTestTag("route-test-auto"))
        compose.onNodeWithTag("route-test-auto").performClick()
        compose.waitUntil(10_000) { started.isCompleted }
        compose.onNodeWithTag("route-test-back").performClick()
        compose.waitUntil(10_000) { stopped.isCompleted }
        compose.onNodeWithTag("route-test-form").assertIsDisplayed()
        compose.onNodeWithTag("route-test-results").assertDoesNotExist()
    }
}
