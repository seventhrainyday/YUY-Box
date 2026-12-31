package com.yuybox.app.service

import com.yuybox.core.config.RouteProbeListener
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.ProxyGroup
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class HealthReloadTransactionTest {
    private lateinit var dir: File
    private lateinit var store: ActiveSessionStore
    private lateinit var previous: ActiveLoadResult.Ready
    private val originalGroup = ProxyGroup(
        "pool", "Pool", GroupType.SELECTOR, defaultMemberId = "a", createdAt = 1,
    )
    private var group: ProxyGroup? = originalGroup
    private var selected: String? = "a"
    private var afterSelection: () -> Unit = {}
    private val probe = RouteProbeListener(20001, "a".repeat(64))
    private val candidate = ActiveMeta(
        profileTags = mapOf("b" to "p_b"), tagProfiles = mapOf("p_b" to "b"), finalTag = "p_b",
        routeProbe = probe, network = SessionNetwork(false, emptyList()),
    )
    private val config = "candidate: ${probe.password}"

    @Before fun setUp() {
        dir = Files.createTempDirectory("health-reload-transaction").toFile()
        store = testActiveStore(dir)
        store.writeCommitted(candidate.copy(
            profileTags = mapOf("a" to "p_a"), tagProfiles = mapOf("p_a" to "a"), finalTag = "p_a",
        ), "previous: ${probe.password}")
        previous = store.load() as ActiveLoadResult.Ready
    }

    @After fun tearDown() { dir.deleteRecursively() }

    private suspend fun switch(
        publish: () -> Unit = { store.writeCommitted(candidate, config) },
        reload: suspend (ActiveLoadResult.Ready) -> Boolean,
    ): Boolean = HealthReloadTransaction(HealthSelectionPersistence(
        setDefault = { expected, member ->
            if (group != expected) false else {
                group = expected.copy(defaultMemberId = member)
                true
            }
        },
        setSelected = { expected, next ->
            currentCoroutineContext().ensureActive()
            if (selected != expected) false else {
                selected = next
                if (next == "b") afterSelection()
                true
            }
        },
    ), store).run(
        previousSelected = "a", candidateId = "b", selector = originalGroup, previousActive = previous,
        publish = publish, reload = reload, applied = { it },
    )

    private fun assertRestored() {
        val loaded = testActiveStore(dir).load() as ActiveLoadResult.Ready
        assertEquals(previous.config, loaded.config)
        assertEquals(previous.meta.copy(routeProbe = null), loaded.meta.copy(routeProbe = null))
        assertEquals(probe.password, loaded.meta.routeProbe?.password)
        assertEquals(originalGroup, group)
        assertEquals("a", selected)
        assertFalse(store.configFile(loaded.meta).readText().contains(probe.password))
    }

    @Test fun confirmedReloadCommitsAllThreeStoresAcrossReopening() = runBlocking {
        assertTrue(switch { ready ->
            assertEquals("b", selected)
            assertEquals("b", group?.defaultMemberId)
            assertEquals(config, ready.config)
            true
        })
        assertEquals(config, (testActiveStore(dir).load() as ActiveLoadResult.Ready).config)
        assertEquals("b", selected)
        assertEquals("b", group?.defaultMemberId)
    }

    @Test fun reloadReturningWithoutApplyingRestoresAllThreeStores() = runBlocking {
        assertFalse(switch { false })
        assertRestored()
    }

    @Test fun throwingAfterPublishingStillRestoresTheRunningConfiguration() = runBlocking {
        val failure = runCatching { switch(publish = {
            store.writeCommitted(candidate, config)
            error("publish interrupted")
        }) { error("must not reload") } }.exceptionOrNull()
        assertEquals("publish interrupted", failure?.message)
        assertRestored()
    }

    @Test fun partialWriteAndInvalidReadBothRestoreBeforeReloading() = runBlocking {
        for (throws in listOf(true, false)) {
            var reloaded = false
            val failure = runCatching { switch(publish = {
                store.writeCommitted(candidate, config)
                store.generationFile().writeText("invalid")
                store.configFile(candidate).writeText("enc1:broken")
                if (throws) error("partial write")
            }) { reloaded = true; true } }.exceptionOrNull()
            assertNotNull(failure)
            assertFalse(reloaded)
            assertRestored()
        }
    }

    @Test fun cancellationAfterPublicationCompensatesUnderNonCancellable() = runBlocking {
        val job = Job()
        val failure = runCatching { withContext(job) {
            switch {
                job.cancel(CancellationException("reload cancelled"))
                currentCoroutineContext().ensureActive()
                true
            }
        } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertRestored()
    }

    @Test fun aNewerUserPublicationAndSelectionSurviveCompensation() = runBlocking {
        assertFalse(switch {
            store.writeCommitted(candidate.copy(finalTag = "manual"), "manual: ${probe.password}")
            group = originalGroup.copy(name = "Edited", defaultMemberId = "manual")
            selected = "manual"
            false
        })
        assertEquals("manual: ${probe.password}", (store.load() as ActiveLoadResult.Ready).config)
        assertEquals("manual", selected)
        assertEquals("Edited", group?.name)
    }

    @Test fun innerReloadRollbackAndOuterCompensationBothPreserveANewerUserPublication() = runBlocking {
        assertFalse(switch { ready ->
            testActiveStore(dir).writeCommitted(candidate.copy(finalTag = "manual"), "manual: ${probe.password}")
            store.rollback(ActiveSessionStore.Publication(previous, ready))
            false
        })
        assertEquals("manual: ${probe.password}", (testActiveStore(dir).load() as ActiveLoadResult.Ready).config)
        assertEquals("a", selected)
        assertEquals(originalGroup, group)
    }

    @Test fun aUserPublicationDuringTheSuspendingSavePreventsHealthPublishing() = runBlocking {
        afterSelection = { store.writeCommitted(candidate.copy(finalTag = "manual"), "manual: ${probe.password}") }
        var published = false
        val failure = runCatching { switch(publish = { published = true }) { true } }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("活动配置已变化"))
        assertFalse(published)
        assertEquals("manual: ${probe.password}", (store.load() as ActiveLoadResult.Ready).config)
        assertEquals("a", selected)
        assertEquals(originalGroup, group)
    }

    @Test fun reloadAlreadyRestoredTheProbeSessionIsNotWrittenAgain() = runBlocking {
        assertFalse(switch {
            store.write(previous.meta, previous.config)
            // A needless second rollback would fail at this path.
            File(dir, "meta.json.tmp").mkdir()
            false
        })
        assertRestored()
    }

    @Test fun aDamagedCandidateWithItsOwnGenerationCanBeRestored() = runBlocking {
        assertFalse(switch {
            store.configFile(candidate).writeText("enc1:broken")
            false
        })
        assertRestored()
    }

    @Test fun candidateMetadataUpdatesDoNotMakeTheFailedConfigurationEscapeRollback() = runBlocking {
        assertFalse(switch {
            store.rewriteMeta { it.copy(profileName = "renamed") }
            false
        })
        assertRestored()
    }

    @Test fun anUnknownCorruptGenerationReportsFailureButStillRestoresTheOtherStores() = runBlocking {
        val failure = runCatching { switch {
            store.configFile(candidate).writeText("enc1:broken")
            store.generationFile().writeText("unknown")
            false
        } }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("恢复活动配置或选中项失败"))
        assertTrue(store.load() is ActiveLoadResult.Unavailable)
        assertEquals("a", selected)
        assertEquals(originalGroup, group)
    }

    @Test fun diskRestoreFailureDoesNotPreventSelectionCompensation() = runBlocking {
        val failure = runCatching { switch {
            File(dir, "meta.json.tmp").mkdir()
            error("engine rejected candidate")
        } }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().contains("恢复活动配置或选中项失败"))
        assertEquals("engine rejected candidate", failure?.cause?.message)
        assertEquals("a", selected)
        assertEquals(originalGroup, group)
    }
}
