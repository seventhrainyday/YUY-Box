package com.yuybox.app.logging

import com.yuybox.app.engine.EngineLog
import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.engine.EngineLogSeqGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelLogSamplerTest {
    private fun dns(index: Int, level: EngineLogLevel = EngineLogLevel.DEBUG) =
        EngineLog(level, "DEBUG[0001] [$index 1ms] dns: lookup domain sample$index.example", seq = index.toLong())

    @Test fun repetitiveDebugKeepsRepresentativeSamplesAndExactCountsWithoutSensitiveSummaryText() {
        val sampler = KernelLogSampler()
        val output = (1..100).flatMap { sampler.sample(dns(it), "sing-box", 1_000L) }
        assertEquals(listOf(dns(1), dns(2)), output)
        val summary = sampler.drain(11_000L).single()
        assertEquals(EngineLogLevel.DEBUG, summary.level)
        assertTrue(summary.message.contains("engine=sing-box level=debug category=dns-query"))
        assertTrue(summary.message.contains("samples=2 suppressed=98"))
        assertFalse(summary.message.contains("sample" + "1.example"))
        assertTrue(sampler.drain(11_001L).isEmpty())
    }

    @Test fun engineAndSeverityHaveIndependentBudgets() {
        val sampler = KernelLogSampler()
        for (engine in listOf("sing-box", "mihomo", "xray")) {
            for (level in listOf(EngineLogLevel.DEBUG, EngineLogLevel.TRACE)) {
                assertEquals(2, (1..3).flatMap { sampler.sample(dns(it, level), engine, 1_000L) }.size)
            }
        }
        val summaries = sampler.drain(2_000L, force = true)
        assertEquals(6, summaries.size)
        assertEquals(setOf(EngineLogLevel.DEBUG, EngineLogLevel.TRACE), summaries.map { it.level }.toSet())
        for (entry in summaries) assertTrue(entry.message.contains("suppressed=1"))
    }

    @Test fun failuresPinnedApplicationRulesProbeEvidenceAndOutboundDecisionsAlwaysPass() {
        val sampler = KernelLogSampler()
        val critical = buildList {
            for (level in listOf(EngineLogLevel.WARN, EngineLogLevel.ERROR, EngineLogLevel.FATAL, EngineLogLevel.PANIC)) {
                add(dns(1, level))
            }
            add(dns(1).copy(pinned = true))
            add(EngineLog(EngineLogLevel.DEBUG, "[app-route] PACKAGE sample.app => proxy; dns: lookup domain sample.example"))
            add(EngineLog(EngineLogLevel.DEBUG, "router: match[1] package_name=sample.app => route(proxy)"))
            add(EngineLog(EngineLogLevel.DEBUG, "[route-probe] dns: lookup domain sample.example PASS"))
            add(EngineLog(EngineLogLevel.DEBUG, "[ENGINE] dns: lookup domain sample.example"))
            add(EngineLog(EngineLogLevel.INFO, "outbound/direct[direct]: outbound connection to sample.example"))
            add(EngineLog(EngineLogLevel.DEBUG, "router: match[2] => route(proxy)"))
            add(EngineLog(EngineLogLevel.DEBUG, "router: match[2] => reject"))
            for (stage in listOf("transport outcome=ready", "tls-client-payload outcome=sent", "tls-first-response outcome=received", "tls-first-response outcome=timeout")) {
                add(EngineLog(EngineLogLevel.INFO, "[proxy-stage] stage=$stage outbound=p_node destination=domain"))
            }
        }
        repeat(10) {
            assertEquals(critical, critical.flatMap { sampler.sample(it, "sing-box", 1_000L) })
        }
        assertEquals(0, sampler.bucketCount())
    }

    @Test fun unknownDebugMessagesAreNeverSilentlyDiscarded() {
        val sampler = KernelLogSampler()
        val unknown = EngineLog(EngineLogLevel.DEBUG, "unexpected protocol transition needs diagnosis")
        repeat(100) { assertEquals(listOf(unknown), sampler.sample(unknown, "xray", 1_000L)) }
        assertEquals(0, sampler.bucketCount())
    }

    @Test fun androidPackageLookupChatterIsSampledWithoutLosingApplicationRoutingDecisions() {
        val sampler = KernelLogSampler()
        for (label in listOf("found package name:", "found package names:")) {
            sampler.reset()
            val originals = (1..100).map {
                EngineLog(EngineLogLevel.INFO, "INFO[0000] [$it 1ms] router: $label sample.app$it")
            }
            assertEquals(originals.take(2), originals.flatMap { sampler.sample(it, "sing-box", 1_000L) })
            val decision = EngineLog(EngineLogLevel.INFO, "[app-route] PACKAGE sample.app1 uid=10123 => proxy")
            repeat(5) { assertEquals(listOf(decision), sampler.sample(decision, "sing-box", 1_000L)) }
            assertTrue(sampler.drain(11_000L).single().message.contains("category=owner-lookup samples=2 suppressed=98"))
        }
    }

    @Test fun failuresWithinRecognizedLowLevelTemplatesAlwaysPassAtInfoDebugAndTrace() {
        val sampler = KernelLogSampler()
        val failures = listOf(
            "dns: lookup domain sample.example: i/o timeout",
            "dns: exchanged sample.example NXDOMAIN",
            "dns: cached empty response for sample.example",
            "[DNS] lookup failed: SERVFAIL",
            "app/dns: no address found for sample.example",
            "router: found fakeip domain: missing record",
            "router: found package name: unavailable",
            "transport/internet: dialing to sample.example failed: EOF",
            "transport/internet/raw: dialing TCP to sample.example: connection refused",
            "REALITY Authentication: verification failed",
            "dns: lookup sample.example canceled",
        )
        for (level in listOf(EngineLogLevel.INFO, EngineLogLevel.DEBUG, EngineLogLevel.TRACE)) {
            val entries = failures.map { EngineLog(level, it) }
            repeat(10) { assertEquals(entries, entries.flatMap { sampler.sample(it, "xray", 1_000L) }) }
        }
        assertEquals(0, sampler.bucketCount())
    }

    @Test fun packetSniffBoilerplateUsesTheSameBoundedCategory() {
        val sampler = KernelLogSampler()
        val entries = (1..20).map {
            EngineLog(EngineLogLevel.DEBUG, "DEBUG[0001] [$it 1ms] router: sniffed packet protocol: quic sample.example")
        }
        assertEquals(entries.take(2), entries.flatMap { sampler.sample(it, "mihomo", 1_000L) })
        assertTrue(sampler.drain(11_000L).single().message.contains("category=sniff samples=2 suppressed=18"))
    }

    @Test fun infoTransportChatterIsSampledWhileActualRoutingOutcomeRemainsIntact() {
        val gate = EngineLogSeqGate()
        val input = (1..100).map {
            EngineLog(EngineLogLevel.INFO, "INFO[0000] [$it 1ms] router: found process path: sample.app", seq = it.toLong())
        } + EngineLog(EngineLogLevel.INFO, "INFO[0000] [101 1ms] outbound/direct[direct]: outbound connection to sample.example", seq = 101)
        val accepted = gate.filter(input, EngineLogLevel.INFO.ordinal, "sing-box", 1_000L)
        assertEquals(3, accepted.size)
        assertTrue(accepted.last().message.contains("outbound/direct[direct]"))
        assertTrue(gate.flushSamples(now = 2_000L).single().message.contains("category=owner-lookup samples=2 suppressed=98"))
    }

    @Test fun idleWindowSummaryIsEmittedOnNextUnrelatedVisibleLog() {
        val gate = EngineLogSeqGate()
        gate.filter((1..8).map(::dns), engine = "sing-box", now = 1_000L)
        val warning = EngineLog(EngineLogLevel.WARN, "a new connection failed", seq = 9)
        val next = gate.filter(listOf(warning), engine = "sing-box", now = 12_000L)
        assertEquals(2, next.size)
        assertTrue(next.first().message.contains("suppressed=6"))
        assertEquals(warning, next.last())
    }

    @Test fun backwardsClockEndsOldWindowAndStartsAFullNewBudget() {
        val sampler = KernelLogSampler()
        (1..5).forEach { sampler.sample(dns(it), "sing-box", 10_000L) }
        val next = sampler.sample(dns(6), "sing-box", 9_000L)
        assertEquals(2, next.size)
        assertTrue(next.first().message.contains("suppressed=3 windowMs=0"))
        assertEquals(dns(6), next.last())
        assertEquals(listOf(dns(7)), sampler.sample(dns(7), "sing-box", 9_000L))
    }

    @Test fun boundedBucketEvictionReportsCountsAndResetDropsOldWindow() {
        val sampler = KernelLogSampler(maxBuckets = 2)
        (1..4).forEach { sampler.sample(dns(it), "sing-box", 1_000L) }
        sampler.sample(dns(5), "mihomo", 1_000L)
        val evicted = sampler.sample(dns(6), "xray", 1_000L)
        assertEquals(2, sampler.bucketCount())
        assertTrue(evicted.first().message.contains("engine=sing-box"))
        assertTrue(evicted.first().message.contains("suppressed=2"))
        sampler.reset()
        assertEquals(0, sampler.bucketCount())
        assertTrue(sampler.drain(99_000L, force = true).isEmpty())
    }

    @Test fun thresholdAndReplayFilteringRunBeforeSampling() {
        val gate = EngineLogSeqGate()
        assertTrue(gate.filter((1..20).map(::dns), EngineLogLevel.INFO.ordinal, now = 1_000L).isEmpty())
        assertEquals(listOf(dns(21)), gate.filter(listOf(dns(21)), now = 1_000L))
        // Same connection replay is re-numbered, but it must not consume the second sample budget.
        assertTrue(gate.filter(listOf(dns(21).copy(seq = 22)), now = 1_000L).isEmpty())
        assertEquals(listOf(dns(23)), gate.filter(listOf(dns(23)), now = 1_000L))
        assertTrue(gate.filter(listOf(dns(24)), now = 1_000L).isEmpty())
        assertTrue(gate.flushSamples(now = 2_000L).single().message.contains("samples=2 suppressed=1"))
        gate.reset()
        assertEquals(listOf(dns(1)), gate.filter(listOf(dns(1)), now = 2_000L))
    }

    @Test fun loweringThresholdDoesNotResurfaceOldDebugSummaries() {
        val gate = EngineLogSeqGate()
        gate.filter((1..8).map(::dns), now = 1_000L)
        val warning = EngineLog(EngineLogLevel.WARN, "visible", seq = 9)
        assertEquals(listOf(warning), gate.filter(listOf(warning), EngineLogLevel.INFO.ordinal, now = 12_000L))
        assertTrue(gate.flushSamples(now = 13_000L).isEmpty())
    }
}
