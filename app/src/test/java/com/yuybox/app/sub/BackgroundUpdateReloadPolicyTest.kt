package com.yuybox.app.sub

import com.yuybox.app.service.ConnectionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F 线 31：后台数据更新（订阅/规则集/geodata）成功后是否触发 reload 的决策。 */
class BackgroundUpdateReloadPolicyTest {
    @Test
    fun onlyDataChangeWhileConnectedRequestsReload() {
        assertEquals(
            BackgroundUpdateReloadPolicy.Decision.RELOAD,
            BackgroundUpdateReloadPolicy.decide(dataChanged = true, connected = true),
        )
        assertEquals(
            BackgroundUpdateReloadPolicy.Decision.WRITE_ONLY_NOT_CONNECTED,
            BackgroundUpdateReloadPolicy.decide(dataChanged = true, connected = false),
        )
        assertEquals(
            BackgroundUpdateReloadPolicy.Decision.NOTHING_CHANGED,
            BackgroundUpdateReloadPolicy.decide(dataChanged = false, connected = true),
        )
        assertEquals(
            BackgroundUpdateReloadPolicy.Decision.NOTHING_CHANGED,
            BackgroundUpdateReloadPolicy.decide(dataChanged = false, connected = false),
        )
    }

    @Test
    fun connectedStatusMatchesViewModelReloadRule() {
        assertTrue(BackgroundUpdateReloadPolicy.isConnected(ConnectionStatus.STARTED))
        assertTrue(BackgroundUpdateReloadPolicy.isConnected(ConnectionStatus.STARTING))
        assertFalse(BackgroundUpdateReloadPolicy.isConnected(ConnectionStatus.STOPPED))
        assertFalse(BackgroundUpdateReloadPolicy.isConnected(ConnectionStatus.STOPPING))
        assertFalse(BackgroundUpdateReloadPolicy.isConnected(ConnectionStatus.FAILED))
        assertFalse(BackgroundUpdateReloadPolicy.isConnected(null))
    }

    @Test
    fun logMessagesAreDistinctAndCarrySource() {
        val lines = BackgroundUpdateReloadPolicy.Decision.values().map {
            BackgroundUpdateReloadPolicy.logMessage("subscription-worker", it)
        }
        assertTrue(lines.all { it.contains("subscription-worker") })
        assertEquals(3, lines.toSet().size)
        assertTrue(
            BackgroundUpdateReloadPolicy
                .logMessage("x", BackgroundUpdateReloadPolicy.Decision.WRITE_ONLY_NOT_CONNECTED)
                .contains("written to disk only"),
        )
    }

    @Test
    fun userStopMarkerSkipsBackgroundReloadToPreventResurrection() {
        assertTrue(BackgroundUpdateReloadPolicy.shouldSkipForUserStop(userStopMarker = true))
        assertFalse(BackgroundUpdateReloadPolicy.shouldSkipForUserStop(userStopMarker = false))
    }
}
