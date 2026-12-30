package com.yuybox.app.ui.screens

import com.yuybox.app.system.GeoDataState
import com.yuybox.app.system.GeoDataStatus
import com.yuybox.app.system.GeoDataUpdateResult
import com.yuybox.app.ui.state.RoutingAssets
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.state.runGeoUpdate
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
