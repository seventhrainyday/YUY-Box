package com.yuybox.app.ui.state

import com.yuybox.core.config.EngineCapabilities
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GeoDataMode
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RulePreflightAssetsTest {
    private val candidate = RouteRule("draft", RuleType.GEOSITE, "google, GFW")

    private fun errors(engine: KernelEngine, assets: RulePreflightAssets) = EngineCapabilities.errorsOf(
        EngineCapabilities.rulePreflight(engine, candidate, emptyList(), emptyList(), AppSettings(),
            availableRuleSets = assets.cachedSrs, geoDataAvailable = assets.missingDat.isEmpty()),
    ).map { it.code }

    @Test fun pendingDraftChecksTheActualIndexAndRequestsGfwOnlyForThisUpdate() {
        for (engine in listOf(KernelEngine.MIHOMO, KernelEngine.XRAY)) {
            val base = setOf("geosite-google", "geosite-cn", "geoip-cn")
            val missing = rulePreflightAssets(engine, candidate, { throw AssertionError("Unexpected SRS read") }) { base }
            assertEquals(setOf("geosite-gfw"), missing.missingDat)
            assertTrue(missing.includeGfw)
            assertTrue("ERROR_GEODATA_MISSING" in errors(engine, missing))
            val updated = rulePreflightAssets(engine, candidate, { false }) { base + "geosite-gfw" }
            assertTrue(updated.missingDat.isEmpty())
            assertTrue(errors(engine, updated).isEmpty())
            val changed = rulePreflightAssets(engine, candidate.copy(value = "google"), { false }) { base + "geosite-gfw" }
            assertFalse(changed.includeGfw)
            assertTrue(changed.missingDat.isEmpty())
            val broken = rulePreflightAssets(engine, candidate, { false }) { throw IOException() }
            assertEquals(setOf("geosite-google", "geosite-gfw"), broken.missingDat)
            assertTrue(broken.includeGfw)
        }
    }

    @Test fun singBoxOnlyChecksRequestedSrsAndCannotUseDatToPass() {
        val engine = KernelEngine.SING_BOX
        val reads = mutableListOf<String>()
        val assets = rulePreflightAssets(engine, candidate, { reads += it; it == "geosite-google" }) {
            throw AssertionError("Unexpected DAT read")
        }
        assertEquals(listOf("geosite-google", "geosite-gfw"), reads)
        assertFalse(assets.includeGfw)
        assertTrue("ERROR_RULESET_MISSING" in errors(engine, assets))
        val ready = rulePreflightAssets(engine, candidate, { true }) { throw AssertionError("Unexpected DAT read") }
        assertTrue(errors(engine, ready).isEmpty())
    }

    @Test fun disabledInvalidAndOrdinaryRulesNeverReadAnyAssets() {
        for (engine in KernelEngine.entries) {
            for (rule in listOf(candidate.copy(enabled = false), candidate.copy(type = RuleType.DOMAIN), candidate.copy(value = "../bad"))) {
                val result = rulePreflightAssets(engine, rule, { throw AssertionError("Unexpected SRS read") }) {
                    throw AssertionError("Unexpected DAT read")
                }
                assertEquals(RulePreflightAssets(), result)
            }
        }
        assertThrows(CancellationException::class.java) {
            rulePreflightAssets(KernelEngine.XRAY, candidate, { false }) { throw CancellationException() }
        }
    }

    @Test fun draftDownloadOnlyFetchesMissingCandidateTagsUsingTheSelectedRoute() = runBlocking {
        for (mode in GeoDataMode.entries) {
            val cached = mutableSetOf("geosite-google", "geosite-unrelated")
            val calls = mutableListOf<Pair<Set<String>, GeoDataMode>>()
            val result = fetchDraftSrs(candidate, mode, { true }, cached::contains) { tags, actual ->
                calls += tags to actual
                cached += tags
                emptyList()
            }
            assertEquals(DraftSrsResult.READY, result)
            assertEquals(listOf(setOf("geosite-gfw") to mode), calls)
        }
    }

    @Test fun staleOrLockedEditorStopsRequestsAndUnverifiedFilesCannotPass() = runBlocking {
        var current = false
        val requested = mutableListOf<String>()
        suspend fun attempt() = fetchDraftSrs(candidate, GeoDataMode.PROXY, { current }, { false }) { tags, _ ->
            requested += tags
            current = false
            emptyList()
        }
        assertEquals(DraftSrsResult.STALE, attempt())
        assertTrue(requested.isEmpty())
        current = true
        assertEquals(DraftSrsResult.STALE, attempt())
        assertEquals(listOf("geosite-google"), requested)
        assertEquals(DraftSrsResult.FAILED,
            fetchDraftSrs(candidate, GeoDataMode.DIRECT, { true }, { false }) { _, _ -> emptyList() })
        assertEquals(DraftSrsResult.FAILED,
            fetchDraftSrs(candidate, GeoDataMode.PROXY, { true }, { false }) { tags, mode ->
                assertEquals(GeoDataMode.PROXY, mode)
                tags.toList()
            })
    }

    @Test fun cancellingTheEditorCannotReportSuccessOrContinueTheBatch() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            runBlocking {
                fetchDraftSrs(candidate, GeoDataMode.AUTO, { true }, { false }) { _, _ ->
                    calls++
                    throw CancellationException()
                }
            }
        }
        assertEquals(1, calls)
    }
}
