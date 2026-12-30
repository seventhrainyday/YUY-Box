package com.yuybox.app.ui.screens

import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataFailure
import com.yuybox.app.system.GeoDataPath
import com.yuybox.app.system.GeoDataIssue
import com.yuybox.app.system.GeoDataStatus
import com.yuybox.app.system.GeoDataUpdateResult
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.runGeoUpdate
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsRuleType
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RoutingGeoStatusTest {
    private val tags = setOf("geosite-cn", "geoip-cn")
    private val status = GeoDataStatus(GeoDataState.READY, updatedAtMs = 123456L)
    private val valid = RoutingAssets(tags, emptySet(), status)

    @Test fun gfwIndicatorFollowsDraftAndSavedReferencesAcrossSwitchAndUndo() {
        val plain = UiState()
        val gfwTags = setOf("geosite-gfw")
        assertEquals(gfwTags, geoRefreshTags(plain, gfwTags))
        assertEquals(tags, geoRefreshTags(plain, tags))
        val rule = RouteRule("route", RuleType.GEOSITE, "GFW")
        val active = plain.copy(rules = listOf(rule))
        val current = geoRefreshTags(active, tags)
        assertEquals(tags + gfwTags, current)
        assertEquals(GeoPhase.INCOMPLETE, geoPhase(active, valid, current))
        val dns = DnsRule("dns", DnsRuleType.GEOSITE, "apple, gfw")
        val retained = plain.copy(settings = plain.settings.copy(dns = plain.settings.dns.copy(rules = listOf(dns))))
        assertEquals(current, geoRefreshTags(retained, tags))
        val disabled = plain.copy(rules = listOf(rule.copy(enabled = false)))
        assertEquals(tags, geoRefreshTags(disabled, tags))
        assertEquals(GeoPhase.READY, geoPhase(plain, valid, geoRefreshTags(plain, tags)))
    }

    @Test fun onlyVerifiedTagsEnableReadyAndUnrelatedFailuresStaySeparate() {
        val ui = UiState(actionError = "some other error")
        val missing = RoutingAssets(emptySet(), emptySet())
        assertEquals(GeoPhase.READING, geoPhase(ui, null, tags))
        assertEquals(GeoPhase.UPDATING, geoPhase(ui.copy(geodataBusy = true), valid, tags))
        assertEquals(GeoPhase.NOT_INSTALLED, geoPhase(ui, missing, tags))
        assertEquals(GeoPhase.INVALID, geoPhase(ui.copy(geodataStatus = status), missing, tags))
        assertEquals(GeoPhase.INVALID, geoPhase(ui, missing.copy(geoStatus = status.copy(state = GeoDataState.INVALID)), tags))
        assertEquals(GeoPhase.INCOMPLETE, geoPhase(ui, valid, tags + "geosite-gfw"))
        assertEquals(GeoPhase.READY, geoPhase(ui, valid, tags))
    }

    @Test fun failedRefreshIsRedactedEvenWithOldDataAndFastRetryInvalidatesTheIndex() = runBlocking {
        val ui = MutableStateFlow(UiState(actionError = "unrelated", busy = true))
        ui.runGeoUpdate { GeoDataUpdateResult(false, message = "EPERM token=private-test-value") to status }
        val failure = requireNotNull(ui.value.geodataUpdateError)
        assertTrue(failure.contains("EPERM"))
        assertFalse(failure.contains("private-test-value"))
        assertEquals(GeoPhase.FAILED, geoPhase(ui.value, valid, tags))
        assertEquals(GeoPhase.FAILED, geoPhase(ui.value, RoutingAssets(emptySet(), emptySet()), tags))
        assertEquals(status.updatedAtMs, ui.value.geodataStatus.updatedAtMs)
        assertEquals(1L, ui.value.geodataRevision)
        ui.runGeoUpdate {
            assertTrue(ui.value.geodataBusy)
            assertNull(ui.value.geodataUpdateError)
            assertNull(ui.runGeoUpdate { error("Duplicate update") })
            GeoDataUpdateResult(true) to status
        }
        assertEquals(GeoPhase.READY, geoPhase(ui.value, valid, tags))
        assertEquals(2L, ui.value.geodataRevision)
        assertFalse(ui.value.geodataBusy)
        assertEquals("unrelated", ui.value.actionError)
        assertTrue(ui.value.busy)
    }

    @Test fun geoChecksWaitForSrsAndTemplateWritesWithoutClearingPriorErrors() = runBlocking {
        val idle = UiState(geodataUpdateError = "retry", geodataRevision = 3)
        val ui = MutableStateFlow(idle)
        for (busy in listOf(idle.copy(ruleSetsBusy = true), idle.copy(ruleBatchSaving = true))) {
            ui.value = busy
            assertTrue(busy.ruleDataBusy)
            assertNull(ui.runGeoUpdate { throw AssertionError("Concurrent Geo update") })
            assertEquals(busy, ui.value)
        }
        ui.value = idle
        assertTrue(requireNotNull(ui.runGeoUpdate {
            assertTrue(ui.value.ruleDataBusy)
            GeoDataUpdateResult(true) to status
        }).success)
        assertFalse(ui.value.ruleDataBusy)
        assertEquals(4L, ui.value.geodataRevision)
    }

    @Test fun compactErrorsDistinguishBothChannelsAndClearOnRetry() = runBlocking {
        val ui = MutableStateFlow(UiState())
        val failure = GeoDataFailure(GeoDataPath.SYSTEM_THEN_PROXY, GeoDataIssue.NETWORK, 504, 502)
        ui.runGeoUpdate { GeoDataUpdateResult(false, message = "EPERM", failure = failure) to status }
        val label = geoFailureText(ui.value.geodataFailure, english = false)
        assertEquals("系统网络 · HTTP 502\n代理 · HTTP 504", label)
        assertFalse(label.contains("EPERM"))
        assertEquals("System network · HTTP 502\nProxy · HTTP 504", geoFailureText(failure, english = true))
        assertTrue(geoFailureText(failure.copy(issue = GeoDataIssue.INBOUND), false).contains("入站"))
        assertTrue(geoFailureText(GeoDataFailure(GeoDataPath.PROXY, GeoDataIssue.DISCONNECTED), false).contains("先连接"))
        ui.runGeoUpdate {
            assertNull(ui.value.geodataFailure)
            GeoDataUpdateResult(true) to status
        }
        assertNull(ui.value.geodataUpdateError)
        assertNull(ui.value.geodataFailure)
    }

    @Test fun failedVerificationAndExceptionsCannotReportSuccessOrLeaveTheButtonBusy() = runBlocking {
        val ui = MutableStateFlow(UiState())
        val result = ui.runGeoUpdate { GeoDataUpdateResult(true, changed = true) to GeoDataStatus(GeoDataState.INVALID) }
        assertFalse(requireNotNull(result).success)
        assertEquals(GeoPhase.FAILED, geoPhase(ui.value, valid, tags))
        ui.runGeoUpdate { throw IllegalStateException("EPERM token=sensitive-example") }
        assertFalse(requireNotNull(ui.value.geodataUpdateError).contains("sensitive-example"))
        assertFalse(ui.value.geodataBusy)
        val cancel = CancellationException()
        assertEquals(cancel, runCatching { ui.runGeoUpdate { throw cancel } }.exceptionOrNull())
        assertFalse(ui.value.geodataBusy)
        assertNull(ui.value.geodataUpdateError)
    }
}
