package com.yuybox.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePresentationTest {
    @Test fun absentOrFailedProbesNeverProduceOnlineLatency() {
        assertNull(measuredNodeLatency(null, null, null))
        assertNull(measuredNodeLatency(-1, 0, -2))
    }

    @Test fun measuredLatencyPrefersLiveThenApplicationThenTcp() {
        assertEquals(38, measuredNodeLatency(38, 42, 50))
        assertEquals(42, measuredNodeLatency(-1, 42, 50))
        assertEquals(50, measuredNodeLatency(null, -1, 50))
    }

    @Test fun flagsComeFromImportedNameAndUnknownLocationsStayUnknown() {
        assertEquals("🇭🇰", explicitNodeFlag("Premium 🇭🇰 HK node"))
        assertEquals("◎", explicitNodeFlag("unlocated.example"))
        assertEquals("◎", explicitNodeFlag("🇭"))
    }

    @Test fun onlyExplicitFlagsAddSearchTermsAndExistingMatchesRemainAvailable() {
        val profile = ProxyProfile("a", Protocols.HYSTERIA2, "🇯🇵 East", "node.example", tags = listOf("fast"))
        for (term in listOf(" jp ", "日本", "Japan", "EAST", "node.example", "hysteria", "FAST", "")) {
            assertTrue(term, matchesNodeSearch(profile, term))
        }
        assertFalse(matchesNodeSearch(profile.copy(name = "East"), "Japan"))
        assertFalse(matchesNodeSearch(profile, "Singapore"))
    }

    @Test fun protocolSearchAndBadgeOnlyShowExplicitReality() {
        val plain = ProxyProfile("a", Protocols.VLESS)
        assertEquals("VLESS", nodeProtocolLabel(plain))
        assertFalse(matchesNodeSearch(plain, "reality"))
        for (field in listOf(FieldKeys.REALITY to "on", FieldKeys.SECURITY to "REALITY")) {
            val secured = plain.copy(fields = mapOf(field))
            assertEquals("VLESS · Reality", nodeProtocolLabel(secured))
            assertTrue(matchesNodeSearch(secured, "reality"))
            assertFalse(matchesNodeSearch(secured.copy(type = Protocols.WIREGUARD), "reality"))
        }
    }

    @Test fun missingExpiryIsUnknownAndPartialDaysRoundUp() {
        assertNull(subscriptionRemainingDays(null, 1_000))
        assertNull(subscriptionRemainingDays(0, 1_000))
        assertEquals(0L, subscriptionRemainingDays(1, 2_000))
        assertEquals(1L, subscriptionRemainingDays(2, 1_000))
        assertEquals(2L, subscriptionRemainingDays(86_402, 1_000))
    }

    @Test fun barsStayEmptyWithoutASuccessfulProbeAndRespectLatencyBoundaries() {
        assertEquals(listOf(0, 0, 0, 3, 3, 2, 2, 1),
            listOf(null, -1, 0, 1, 150, 151, 400, 401).map(::nodeLatencyBars))
    }

    @Test fun avatarRemovesOnlyTheImportedFlagAndNeverEmptiesTheTitle() {
        assertEquals("HK-01", nodeDisplayName("🇭🇰 HK-01", "🇭🇰"))
        assertEquals("🇭🇰", nodeDisplayName("🇭🇰", "🇭🇰"))
        assertEquals("◎ node", nodeDisplayName("◎ node", "◎"))
    }

    @Test fun expiryDateAndCountdownRejectOutOfRangeTimestampsTogether() {
        assertEquals(42_000L, subscriptionExpiryMillis(42L))
        for (invalid in listOf(null, -1L, 0L, Long.MAX_VALUE)) {
            assertNull(subscriptionExpiryMillis(invalid))
            assertNull(subscriptionRemainingDays(invalid, 1_000L))
        }
    }

    @Test fun droppingOnEitherHeaderMovesToFirstVisibleSlotAndLeavesOtherGroupsInPlace() {
        val all = listOf("hidden", "a", "other", "b", "c")
        val visible = listOf("a", "b", "c")
        for (target in 0..2) {
            assertEquals(listOf("hidden", "c", "other", "a", "b"), reorderVisibleNodes(all, visible, 4, target))
        }
        assertEquals(all, reorderVisibleNodes(all, visible, 0, 3))
        assertEquals(all, reorderVisibleNodes(all, visible.reversed(), 4, 0))
        assertEquals(all, reorderVisibleNodes(all, visible, 4, -1))
    }
}
