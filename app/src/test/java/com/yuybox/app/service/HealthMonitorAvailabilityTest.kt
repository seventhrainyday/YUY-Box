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

    @Test fun aNewConnectionGetsGraceAndAnUnannouncedGapNeverEmitsRecovery() {
        var now = 0L
        val alerts = HealthMonitorAlertGate { now }
        val missing = HealthMonitorGap.CURRENT_MEMBER_UNAVAILABLE
        alerts.beginSession(1)
        assertFalse(alerts.shouldNotify(missing, "pool"))
        now = HealthMonitorAlertGate.SESSION_GRACE_MS - 1
        alerts.beginSession(1) // Polling the same connection must not extend its grace period.
        assertFalse(alerts.shouldNotify(missing, "pool"))
        assertFalse(alerts.recovered())
        now += 1
        assertFalse(alerts.shouldNotify(missing, "pool"))
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertTrue(alerts.shouldNotify(missing, "pool"))
    }

    @Test fun aPersistentGapAlertsAfterGraceAndRepeatsAtMostEveryTenMinutes() {
        var now = 0L
        val alerts = HealthMonitorAlertGate { now }
        val missing = HealthMonitorGap.CURRENT_MEMBER_UNAVAILABLE
        alerts.beginSession(1)
        assertFalse(alerts.shouldNotify(missing, "pool"))
        now = HealthMonitorAlertGate.SESSION_GRACE_MS
        assertTrue(alerts.shouldNotify(missing, "pool"))
        val firstAlertAt = now
        repeat(9) {
            now += 60_000L
            assertFalse(alerts.shouldNotify(missing, "pool"))
        }
        now = firstAlertAt + HealthMonitorAlertGate.REPEAT_INTERVAL_MS
        assertTrue(alerts.shouldNotify(missing, "pool"))
        assertFalse(alerts.shouldNotify(missing, "pool"))
    }

    @Test fun changingTheReasonAndSelectionCannotCreateANotificationStormOrHideASustainedGap() {
        var now = 0L
        val alerts = HealthMonitorAlertGate { now }
        val reasons = HealthMonitorGap.entries
        assertFalse(alerts.shouldNotify(reasons[0], "pool"))
        now = HealthMonitorAlertGate.BINDING_DEBOUNCE_MS - 1
        assertFalse(alerts.shouldNotify(reasons[1], "other"))
        now += 1
        assertTrue(alerts.shouldNotify(reasons[2], null))
        repeat(20) { index ->
            now += 1_000L
            assertFalse(alerts.shouldNotify(reasons[index % reasons.size], "pool-$index"))
        }
        now = HealthMonitorAlertGate.BINDING_DEBOUNCE_MS + HealthMonitorAlertGate.REPEAT_INTERVAL_MS
        assertTrue(alerts.shouldNotify(reasons[0], "last"))
    }

    @Test fun briefRecoveryFlapsDoNotAnnounceRecoveryOrResetTheOutageBudget() {
        var now = 0L
        val alerts = HealthMonitorAlertGate { now }
        val missing = HealthMonitorGap.SESSION_UNAVAILABLE
        assertFalse(alerts.recovered())
        assertFalse(alerts.shouldNotify(missing, "pool"))
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertTrue(alerts.shouldNotify(missing, "pool"))
        assertFalse(alerts.recovered())
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS - 1
        assertFalse(alerts.recovered())
        assertFalse(alerts.shouldNotify(missing, "other"))
        now += HealthMonitorAlertGate.MIN_NOTIFICATION_INTERVAL_MS
        assertFalse(alerts.recovered())
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertTrue(alerts.recovered())
        assertFalse(alerts.recovered())
        assertFalse(alerts.shouldNotify(missing, "other"))
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertFalse(alerts.shouldNotify(missing, "other"))
        now += HealthMonitorAlertGate.MIN_NOTIFICATION_INTERVAL_MS - HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertTrue(alerts.shouldNotify(missing, "other"))
    }

    @Test fun aNewGenerationAndResetBothGrantFreshGraceWithoutResettingTheNotificationBudget() {
        var now = 0L
        val alerts = HealthMonitorAlertGate { now }
        val missing = HealthMonitorGap.PROBE_TAG_UNAVAILABLE
        alerts.beginSession(1)
        assertFalse(alerts.shouldNotify(missing, null))
        now = HealthMonitorAlertGate.SESSION_GRACE_MS
        assertTrue(alerts.shouldNotify(missing, null))
        now += 1
        alerts.beginSession(2)
        assertFalse(alerts.recovered()) // A new connection is not recovery evidence for the old one.
        assertFalse(alerts.shouldNotify(missing, null))
        now += HealthMonitorAlertGate.SESSION_GRACE_MS - 1
        assertFalse(alerts.shouldNotify(missing, null))
        now += 1
        assertTrue(alerts.shouldNotify(missing, null))
        alerts.reset()
        assertFalse(alerts.shouldNotify(missing, null))
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertFalse(alerts.shouldNotify(missing, null))
        now += HealthMonitorAlertGate.MIN_NOTIFICATION_INTERVAL_MS - HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertTrue(alerts.shouldNotify(missing, null))
    }

    @Test fun aBackwardClockCannotBypassTheNotificationLimit() {
        var now = 60_000L
        val alerts = HealthMonitorAlertGate { now }
        assertFalse(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
        now += HealthMonitorAlertGate.BINDING_DEBOUNCE_MS
        assertTrue(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
        now = 0L
        assertFalse(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
        now = 70_000L + HealthMonitorAlertGate.REPEAT_INTERVAL_MS
        assertTrue(alerts.shouldNotify(HealthMonitorGap.PROBE_TAG_UNAVAILABLE, null))
    }
}
