package com.yuybox.app.system

import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class RestoreStateFilesTest {
    @Test fun stopPersistenceFailureDoesNotSkipLaterFences() {
        val root = Files.createTempDirectory("restore-stop").toFile()
        try {
            val failedTarget = root.resolve("marker").apply { mkdir() }
            failedTarget.resolve("keep").writeText("old")
            val request = root.resolve("request")
            var failures = 0
            val saved = RestoreStateFiles.persistAll(
                { RestoreStateFiles.write(failedTarget, "user-stop") },
                { RestoreStateFiles.write(request, "disabled") },
                onFailure = { failures++ },
            )
            assertFalse(saved)
            assertEquals(1, failures)
            assertEquals("disabled", request.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun successfulStopPersistenceReportsAllFencesSaved() {
        val root = Files.createTempDirectory("restore-stop").toFile()
        try {
            assertTrue(RestoreStateFiles.persistAll(
                { RestoreStateFiles.write(root.resolve("marker"), "user-stop") },
                { RestoreStateFiles.write(root.resolve("generation"), "aborted") },
                onFailure = { throw AssertionError(it) },
            ))
            assertEquals("user-stop", root.resolve("marker").readText())
            assertEquals("aborted", root.resolve("generation").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun replacementIsCompleteAndLeavesNoTemporaryFiles() {
        val root = Files.createTempDirectory("restore-state").toFile()
        try {
            val target = root.resolve("restore-status")
            RestoreStateFiles.write(target, "requested")
            RestoreStateFiles.write(target, "started")
            assertEquals("started", target.readText())
            assertEquals(listOf("restore-status"), root.listFiles()!!.map { it.name })
        } finally { root.deleteRecursively() }
    }

    @Test fun failedReplacementPropagatesAndPreservesExistingState() {
        val root = Files.createTempDirectory("restore-state").toFile()
        try {
            val target = root.resolve("restore-status").apply { mkdir() }
            val previous = target.resolve("previous").apply { writeText("keep") }
            assertThrows(Exception::class.java) { RestoreStateFiles.write(target, "started") }
            assertEquals("keep", previous.readText())
            assertEquals(listOf("restore-status"), root.listFiles()!!.map { it.name })
        } finally { root.deleteRecursively() }
    }

    @Test fun unwritableParentNeverReportsSuccessfulWrite() {
        val root = Files.createTempDirectory("restore-state").toFile()
        try {
            val parent = root.resolve("not-a-directory").apply { writeText("keep") }
            assertThrows(Exception::class.java) { RestoreStateFiles.write(parent.resolve("restore-status"), "started") }
            assertEquals("keep", parent.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun concurrentReadersNeverSeeMissingOrPartialReplacement() {
        val root = Files.createTempDirectory("restore-state").toFile()
        val running = AtomicBoolean(true)
        val reader = Executors.newSingleThreadExecutor()
        try {
            val target = root.resolve("restore-status")
            val states = listOf("a".repeat(16_384), "b".repeat(16_384))
            RestoreStateFiles.write(target, states[0])
            val reads = reader.submit<Int> {
                var count = 0
                do {
                    assertTrue("Reader observed a partial restore state", target.readText() in states)
                    count++
                } while (running.get())
                count
            }
            try { repeat(100) { RestoreStateFiles.write(target, states[it % 2]) } }
            finally { running.set(false) }
            assertTrue(reads.get() > 0)
        } finally {
            running.set(false)
            reader.shutdownNow()
            root.deleteRecursively()
        }
    }
}
