package com.yuybox.app.service

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.GroupType
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class HealthSelectionPersistenceTest {
    private val original = ProxyGroup("pool", "Pool", GroupType.SELECTOR, defaultMemberId = "a", createdAt = 1)

    private class Store(initial: ProxyGroup?) {
        var group = initial
        var selected: String? = "a"
        var failSelected = false
        var cancelSelected = false
        var failDefault = false
        var failRestoreDefault = false
        var afterDefaultWrite: suspend () -> Unit = {}
        val defaultAttempts = mutableListOf<String?>()
        val selectedAttempts = mutableListOf<String?>()
        val persistence = HealthSelectionPersistence(
            setDefault = { expected, member ->
                defaultAttempts += member
                check(!failDefault) { "storage unavailable" }
                check(!failRestoreDefault || member != "a") { "default restore unavailable" }
                if (group != expected) false else {
                    group = expected.copy(defaultMemberId = member)
                    if (member == "b") afterDefaultWrite()
                    true
                }
            },
            setSelected = { expected, next ->
                selectedAttempts += next
                if (failSelected && next == "b") error("selection storage unavailable")
                if (selected != expected) false else {
                    selected = next
                    if (cancelSelected && next == "b") throw CancellationException("edit interrupted")
                    true
                }
            },
        )
    }

    @Test fun successfulSwitchSurvivesRegeneratingTheSelectorAfterReload() = runBlocking {
        val store = Store(original)
        store.persistence.save("a", "b", original)
        assertEquals("b", store.selected)
        assertEquals("b", store.group?.defaultMemberId)
        val members = listOf("a", "b").map {
            ProxyProfile(it, "socks", it, "$it.example", 1080, groupId = original.id)
        }
        for (engine in listOf(KernelEngine.SING_BOX, KernelEngine.MIHOMO)) {
            val result = EngineConfigs.generate(ConfigRequest(
                profiles = members, groups = listOf(store.group!!), rules = emptyList(),
                selectedProfileId = store.selected, settings = AppSettings(defaultEngine = engine),
            ), engine)
            assertTrue("$engine: $result", result is EngineConfigResult.Success)
            result as EngineConfigResult.Success
            val groupTag = result.groupTags.getValue(original.id)
            val memberTag = result.profileTags.getValue("b")
            if (engine == KernelEngine.SING_BOX) {
                val outbound = Json.parseToJsonElement(result.content).jsonObject.getValue("outbounds").jsonArray
                    .map { it.jsonObject }.single { it["tag"]?.jsonPrimitive?.content == groupTag }
                assertEquals(memberTag, outbound.getValue("default").jsonPrimitive.content)
            } else {
                // Mihomo initializes a selector to the first member in the emitted list.
                val group = result.content.lineSequence()
                    .dropWhile { it != "  - name: \"$groupTag\"" }.drop(1)
                    .takeWhile { it.startsWith("    ") }.toList()
                val firstMember = group.dropWhile { it.trim() != "proxies:" }.drop(1).firstOrNull()
                assertEquals(result.content, "      - \"$memberTag\"", firstMember)
            }
        }
    }

    @Test fun settingsFailureCompensatesTheGroupDefault() = runBlocking {
        val store = Store(original).apply { failSelected = true }
        assertTrue(runCatching { store.persistence.save("a", "b", original) }.isFailure)
        assertEquals(original, store.group)
        assertEquals("a", store.selected)
    }

    @Test fun defaultFailureDoesNotWriteTheSelection() = runBlocking {
        val store = Store(original).apply { failDefault = true }
        assertTrue(runCatching { store.persistence.save("a", "b", original) }.isFailure)
        assertEquals("a", store.selected)
        assertEquals(original, store.group)
    }

    @Test fun defaultFailureAfterCommitCompensatesWithoutTouchingTheSelection() = runBlocking {
        val failure = IllegalStateException("default acknowledgement lost")
        val store = Store(original).apply {
            selected = "b"
            afterDefaultWrite = { throw failure }
        }
        assertSame(failure, runCatching { store.persistence.save("a", "b", original) }.exceptionOrNull())
        assertEquals(original, store.group)
        assertEquals("b", store.selected)
        assertTrue(store.selectedAttempts.isEmpty())
        assertEquals(listOf("b", "a"), store.defaultAttempts)
    }

    @Test fun cancellationAfterDefaultCommitCompensatesInTheCancelledContext() = runBlocking {
        val job = Job()
        val store = Store(original).apply {
            afterDefaultWrite = {
                job.cancel(CancellationException("default edit interrupted"))
                yield()
            }
        }
        val failure = runCatching {
            withContext(job) { store.persistence.save("a", "b", original) }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(original, store.group)
        assertEquals("a", store.selected)
        assertTrue(store.selectedAttempts.isEmpty())
        assertEquals(listOf("b", "a"), store.defaultAttempts)
    }

    @Test fun rejectedDefaultCompareAndSetDoesNotRollBackAnotherWritersValue() = runBlocking {
        val concurrent = original.copy(defaultMemberId = "b")
        val store = Store(concurrent)
        assertTrue(runCatching { store.persistence.save("a", "b", original) }.isFailure)
        assertEquals(concurrent, store.group)
        assertEquals(listOf("b"), store.defaultAttempts)
        assertTrue(store.selectedAttempts.isEmpty())
    }

    @Test fun compensationAfterDefaultFailurePreservesConcurrentEditsAndDeletion() = runBlocking {
        for (replacement in listOf(original.copy(name = "Edited", defaultMemberId = "c"), null)) {
            val store = Store(original).apply {
                afterDefaultWrite = {
                    group = replacement
                    selected = "manual"
                    error("default acknowledgement lost")
                }
            }
            assertTrue(runCatching { store.persistence.save("a", "b", original) }.isFailure)
            assertEquals(replacement, store.group)
            assertEquals("manual", store.selected)
            assertTrue(store.selectedAttempts.isEmpty())
        }
    }

    @Test fun defaultCompensationFailureIsReportedWithTheOriginalCause() = runBlocking {
        val failure = IllegalStateException("default acknowledgement lost")
        val store = Store(original).apply {
            failRestoreDefault = true
            afterDefaultWrite = { throw failure }
        }
        val reported = runCatching { store.persistence.save("a", "b", original) }.exceptionOrNull()!!
        assertTrue(reported.message!!.contains("恢复"))
        assertSame(failure, reported.cause)
        assertEquals("default restore unavailable", reported.suppressed.single().message)
        assertEquals("b", store.group?.defaultMemberId)
        assertTrue(store.selectedAttempts.isEmpty())
    }

    @Test fun failedDefaultCompensationPreservesCancellationAndAddsTheFailure() = runBlocking {
        val cancellation = CancellationException("default edit interrupted")
        val store = Store(original).apply {
            failRestoreDefault = true
            afterDefaultWrite = { throw cancellation }
        }
        assertSame(cancellation, runCatching { store.persistence.save("a", "b", original) }.exceptionOrNull())
        assertEquals("default restore unavailable", cancellation.suppressed.single().message)
        assertTrue(store.selectedAttempts.isEmpty())
    }

    @Test fun failedReloadRestoresBothStores() = runBlocking {
        val store = Store(original)
        val change = store.persistence.save("a", "b", original)
        store.persistence.rollback(change)
        assertEquals(original, store.group)
        assertEquals("a", store.selected)
    }

    @Test fun rollbackPreservesConcurrentEditsAndDeletedGroups() = runBlocking {
        for (replacement in listOf(original.copy(name = "Edited", defaultMemberId = "c"), null)) {
            val store = Store(original)
            val change = store.persistence.save("a", "b", original)
            store.group = replacement
            store.selected = "manual"
            store.persistence.rollback(change)
            assertEquals(replacement, store.group)
            assertEquals("manual", store.selected)
        }
    }

    @Test fun staleSnapshotsDoNotOverwriteTheUsersChoice() = runBlocking {
        val store = Store(original)
        store.selected = "b"
        assertTrue(runCatching { store.persistence.save("a", "b", original) }.isFailure)
        assertEquals("b", store.selected)
        assertEquals(original, store.group)
        store.group = original.copy(name = "Edited")
        assertTrue(runCatching { store.persistence.save("b", "c", original) }.isFailure)
        assertEquals(original.copy(name = "Edited"), store.group)
        assertEquals("b", store.selected)
    }

    @Test fun cancelledEditCompensatesEvenAfterTheSelectionWasWritten() = runBlocking {
        val store = Store(original).apply { cancelSelected = true }
        assertTrue(runCatching { store.persistence.save("a", "b", original) }.exceptionOrNull() is CancellationException)
        assertEquals(original, store.group)
        assertEquals("a", store.selected)
    }

    @Test fun ungroupedOrXraySelectionDoesNotCreateAPinnedDefault() = runBlocking {
        val store = Store(original.copy(defaultMemberId = null))
        store.persistence.save("a", "b", null)
        assertNull(store.group?.defaultMemberId)
        assertEquals("b", store.selected)
    }
}
