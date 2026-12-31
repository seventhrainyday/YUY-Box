package com.yuybox.app.ui.screens

import androidx.compose.ui.graphics.Color
import com.yuybox.app.data.LatencyRecord
import com.yuybox.app.service.DelayInfo
import com.yuybox.app.ui.state.UiState
import com.yuybox.app.ui.theme.AppearancePalette
import com.yuybox.app.ui.theme.DEFAULT_GLASS_OPACITY
import com.yuybox.app.ui.theme.GlassTokens
import com.yuybox.app.ui.theme.contrastRatio
import com.yuybox.app.ui.theme.customAccents
import com.yuybox.app.ui.theme.latencyColor
import com.yuybox.app.ui.theme.presetColorScheme
import com.yuybox.app.ui.theme.withAccents
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NodePresentationTest {
    @Test fun deletionCountsOtherGroupsAndSearchExclusionsOnceEvenForDisabledNodes() {
        val base = ProxyProfile("work", Protocols.VLESS, "Desk", groupId = "work")
        val profiles = listOf(base, base.copy(id = "hidden", name = "Phone", enabled = false),
            base.copy(id = "home", groupId = "home"), base.copy(id = "free", name = "Tablet", groupId = null))
        val selection = profiles.associate { it.id to it.latencyGeneration }
        fun check(group: NodeGroup?, query: String, outside: Int, hidden: Int) {
            val rows = NodeMatches(profiles, query).rows(group)
            val plan = checkNotNull(rows.deletion(rows.filter, selection))
            assertEquals(selection.keys, plan.confirmed.ids)
            assertEquals(outside, plan.otherGroups)
            assertEquals(hidden, plan.hiddenBySearch)
        }
        check(NodeGroup("work"), "desk", outside = 2, hidden = 1)
        check(UNGROUPED, "desk", outside = 3, hidden = 1)
        check(null, "desk", outside = 0, hidden = 2)
        check(null, "", outside = 0, hidden = 0)
    }

    @Test fun deletionRejectsStaleResultsAndTracksOnlyTheConfirmedProfiles() {
        val chosen = ProxyProfile("chosen", Protocols.VLESS, latencyGeneration = 5)
        val unrelated = chosen.copy(id = "other")
        val rows = NodeMatches(listOf(chosen, unrelated), "").rows(null)
        val current = rows.filter
        val selected = mutableMapOf(chosen.id to chosen.latencyGeneration)
        assertNull(rows.deletion(current.copy(query = "pending"), selected))
        assertNull(rows.deletion(current.copy(group = UNGROUPED), selected))
        assertNull(rows.deletion(current.copy(profiles = listOf(chosen)), selected))
        assertNull(rows.deletion(current, emptyMap()))
        assertNull(rows.deletion(current, selected + ("missing" to 1L)))
        assertNull(rows.deletion(current, mapOf(chosen.id to 4L)))
        val snapshot = checkNotNull(rows.deletion(current, selected)).confirmed
        selected[unrelated.id] = unrelated.latencyGeneration
        assertEquals(setOf(chosen.id), snapshot.ids)
        assertTrue(snapshot.matches(listOf(unrelated.copy(name = "new"), chosen)))
        assertFalse(snapshot.matches(listOf(unrelated)))
        assertFalse(snapshot.matches(listOf(chosen.copy(groupId = "work"))))
        assertFalse(snapshot.matches(listOf(chosen.copy(latencyGeneration = 6))))
    }

    @Test fun staleEngineSampleCannotRestoreAnInvalidatedMeasurement() {
        val cleared = LatencyRecord("a", null, null, 50_321, listOf(40), failedAt = 50_321)
        val delay = DelayInfo("p_a", "url", 30, 50)
        val state = UiState(profileTags = mapOf("a" to delay.tag), latencies = mapOf("a" to cleared),
            outboundDelays = mapOf(delay.tag to delay))
        assertNull(nodeMeasuredLatency(state, "a"))
        val tcp = cleared.copy(tcpMs = 17)
        assertEquals(17, nodeMeasuredLatency(state.copy(latencies = mapOf("a" to tcp)), "a"))
        assertEquals(30, nodeMeasuredLatency(state.copy(latencies = mapOf("a" to tcp.copy(failedAt = 0))), "a"))
        val fresh = state.copy(outboundDelays = mapOf(delay.tag to delay.copy(timeSeconds = 51)))
        assertEquals(30, nodeMeasuredLatency(fresh, "a"))
    }

    @Test fun compactPreferenceTightensPreferredAndRegularRowsWithoutShrinkingTheSelectionSlot() {
        val glass = GlassTokens(DEFAULT_GLASS_OPACITY, dark = false)
        val normal = glass.nodeDensity
        val compact = glass.copy(compactNodes = true).nodeDensity
        assertEquals(NodeCardDensity.COMFORTABLE, normal)
        assertEquals(NodeCardDensity.COMPACT, compact)
        assertTrue(compact.listGap < normal.listGap)
        assertTrue(compact.preferredGap < normal.preferredGap)
        assertTrue(compact.verticalPadding < normal.verticalPadding)
        assertTrue(compact.horizontalPadding < normal.horizontalPadding)
        assertTrue(compact.contentGap < normal.contentGap)
        assertTrue(compact.flagSize(false) < normal.flagSize(false))
        assertEquals(normal.flagSize(true), compact.flagSize(true))
    }

    @Test fun selectionAndMetadataStayReadableOnPhotosWithEveryPresetAndExtremeUserColors() {
        for (palette in AppearancePalette.entries) for (dark in listOf(false, true)) {
            for (accent in listOf(null, Color.Black, Color.White, Color.Yellow, Color.Blue)) {
                val scheme = presetColorScheme(palette, dark).withAccents(palette, dark, accent?.let(::customAccents))
                val at = "$palette dark=$dark accent=$accent"
                val fill = nodeAccentFill(scheme)
                assertEquals(scheme.primary, fill.first())
                for (color in fill) assertTrue(at, contrastRatio(scheme.onPrimary, color) >= 4.5f)
                val badges = listOf(Protocols.HYSTERIA2, Protocols.VLESS, Protocols.VMESS).map { nodeProtocolInk(it, dark) } +
                    listOf(null, 80, 320, 500).map { latencyColor(it, dark) } + scheme.primary
                for (ink in badges) {
                    val background = nodeBadgeSurface(ink, scheme)
                    assertEquals(1f, background.alpha, 0f)
                    assertTrue("$at ink=$ink", contrastRatio(ink, background) >= 4.5f)
                }
            }
        }
    }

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

    @Test fun draggingUsesActualRowIndicesAndLeavesOtherGroupsInPlace() {
        val all = listOf("hidden", "a", "other", "b", "c")
        val visible = listOf("a", "b", "c")
        assertEquals(listOf("hidden", "c", "other", "a", "b"), reorderVisibleNodes(all, visible, 2, 0))
        assertEquals(listOf("hidden", "b", "other", "c", "a"), reorderVisibleNodes(all, visible, 0, 2))
        assertEquals(all, reorderVisibleNodes(all, visible, 0, 3))
        assertEquals(all, reorderVisibleNodes(all, visible.reversed(), 2, 0))
        assertEquals(all, reorderVisibleNodes(all, visible, 2, -1))
    }
}
