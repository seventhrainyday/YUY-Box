package com.yuybox.app.service

import org.junit.Assert.*
import org.junit.Test

class HealthMonitorAvailabilityTest {
    @Test fun missingBindingsHaveDistinctReasonsAndNeverClaimAProbeSucceeded() {
        assertEquals(HealthMonitorGap.CURRENT_MEMBER_UNAVAILABLE, HealthMonitorGap.identify(false, false, false))
        assertEquals(HealthMonitorGap.SESSION_UNAVAILABLE, HealthMonitorGap.identify(true, false, false))
        assertEquals(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, HealthMonitorGap.identify(true, true, false))
        assertNull(HealthMonitorGap.identify(true, true, true))
        for (reason in HealthMonitorGap.entries) {
            val zh = reason.notice(true)
            assertTrue(zh, "已暂停" in zh && "不计节点失败" in zh && "不会自动切换" in zh && "重连" in zh)
            val en = reason.notice(false)
            assertTrue(en, "paused" in en && "No probe" in en && "reconnect" in en)
        }
        assertTrue("实际探测" in HealthMonitorGap.recoveredNotice(true))
        assertTrue("requires a successful probe" in HealthMonitorGap.recoveredNotice(false))
    }

    @Test fun repeatedMissingMembersDoNotFloodLogsOrNotifications() {
        var now = 0L
        val alerts = HealthMonitorAlertGate { now }
        val missing = HealthMonitorGap.CURRENT_MEMBER_UNAVAILABLE
        assertTrue(alerts.shouldNotify(missing, "pool"))
        repeat(9) {
            now += 60_000L
            assertFalse(alerts.shouldNotify(missing, "pool"))
        }
        now = HealthMonitorAlertGate.REPEAT_INTERVAL_MS
        assertTrue(alerts.shouldNotify(missing, "pool"))
        assertFalse(alerts.shouldNotify(missing, "pool"))
    }

    @Test fun aChangedSelectionOrReasonAlertsImmediatelyAndRecoveryResetsTheGate() {
        val alerts = HealthMonitorAlertGate { 10L }
        assertFalse(alerts.recovered())
        assertTrue(alerts.shouldNotify(HealthMonitorGap.CURRENT_MEMBER_UNAVAILABLE, "pool"))
        assertTrue(alerts.shouldNotify(HealthMonitorGap.SESSION_UNAVAILABLE, "pool"))
        assertTrue(alerts.shouldNotify(HealthMonitorGap.SESSION_UNAVAILABLE, "other"))
        assertTrue(alerts.recovered())
        assertFalse(alerts.recovered())
        assertTrue(alerts.shouldNotify(HealthMonitorGap.SESSION_UNAVAILABLE, "other"))
        alerts.reset()
        assertTrue(alerts.shouldNotify(HealthMonitorGap.SESSION_UNAVAILABLE, "other"))
    }

    @Test fun aBackwardClockCannotBypassTheNotificationLimit() {
        var now = 60_000L
        val alerts = HealthMonitorAlertGate { now }
        assertTrue(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
        now = 0L
        assertFalse(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
        now = 660_000L
        assertTrue(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
    }
}
