package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SuRootShellTest {
    private class Diagnostic(val command: String, val result: RootResult, val error: RootError)

    private fun process(script: String): Process = ProcessBuilder("/bin/sh", "-c", script).start()

    private fun authorized(
        diagnostics: MutableList<Diagnostic> = mutableListOf(),
        timeoutMillis: Long = 5000,
        processes: MutableList<Process> = mutableListOf(),
    ): SuRootShell {
        var first = true
        return SuRootShell(
            onFailure = { command, result, error -> diagnostics += Diagnostic(command, result, error) },
            startProcess = { command ->
                assertEquals(listOf("su", "-c", "/system/bin/sh"), command)
                (if (first) {
                    first = false
                    // The fixture manager emits an informational stderr message alongside a valid identity.
                    process("cat >/dev/null; printf '0\\n'; printf 'manager warning' >&2")
                } else ProcessBuilder("/bin/sh").start()).also(processes::add)
            },
            timeoutMillis = timeoutMillis,
        )
    }

    @Test fun validIdentityIgnoresManagerStderrAndRunKeepsStreamsSeparate() = runTest {
        val diagnostics = mutableListOf<Diagnostic>()
        val shell = authorized(diagnostics)
        shell.probe()
        val result = shell.run("printf 'standard output'; printf 'standard error' >&2; exit 17")
        assertEquals(17, result.exitCode)
        assertEquals("standard output", result.output)
        assertEquals("standard error", result.stderr)
        assertTrue(diagnostics.isEmpty()) // The owner interprets ordinary command exits.
        assertEquals("RootResult(exitCode=17)", result.toString())
        assertFalse(result.toString().contains("standard"))
    }

    @Test fun bothOversizedPipesAreDrainedWithoutDeadlockAndStayBounded() = runTest {
        val shell = authorized()
        shell.probe()
        val result = shell.run("(head -c 100000 /dev/zero | tr '\\000' x) & (head -c 100000 /dev/zero | tr '\\000' y >&2) & wait")
        assertTrue(result.ok)
        assertTrue(result.output.startsWith("xxxxxxxx"))
        assertTrue(result.stderr.startsWith("yyyyyyyy"))
        assertTrue(result.output.endsWith("<output truncated>"))
        assertTrue(result.stderr.endsWith("<output truncated>"))
        assertTrue(result.output.length <= 65_536)
        assertTrue(result.stderr.length <= 65_536)
    }

    @Test fun refusalKeepsExitAndStderrAndNeverTriesAnotherManager() = runTest {
        val diagnostics = mutableListOf<Diagnostic>()
        var starts = 0
        val shell = SuRootShell(
            onFailure = { command, result, error -> diagnostics += Diagnostic(command, result, error) },
            startProcess = { starts++; process("cat >/dev/null; printf 'fixture refusal' >&2; exit 13") },
        )
        val failure = try { shell.probe(); fail("authorization should fail"); null } catch (failure: RootFailure) { failure }
        assertEquals(RootError.ROOT_PERMISSION_DENIED, failure?.code)
        assertEquals(1, starts)
        val diagnostic = diagnostics.single()
        assertEquals("su -c /system/bin/sh [stdin: id -u]", diagnostic.command)
        assertEquals(13, diagnostic.result.exitCode)
        assertEquals("fixture refusal", diagnostic.result.stderr)
        assertFalse(failure.toString().contains("fixture refusal"))
    }

    @Test fun nonRootIdentityIsRefusedEvenWithSuccessfulExit() = runTest {
        val diagnostics = mutableListOf<Diagnostic>()
        var starts = 0
        val shell = SuRootShell(
            onFailure = { command, result, error -> diagnostics += Diagnostic(command, result, error) },
            startProcess = { starts++; process("cat >/dev/null; printf '2000\\n'") },
        )
        try { shell.probe(); fail("non-root identity should fail") } catch (failure: RootFailure) {
            assertEquals(RootError.ROOT_PERMISSION_DENIED, failure.code)
        }
        assertEquals(1, starts)
        assertEquals(0, diagnostics.single().result.exitCode)
        assertEquals("2000\n", diagnostics.single().result.output)
    }

    @Test fun missingExecutablesReportCandidateAndExceptionTypeWithoutExceptionMessage() = runTest {
        val diagnostics = mutableListOf<Diagnostic>()
        val candidates = mutableListOf<String>()
        val shell = SuRootShell(
            onFailure = { command, result, error -> diagnostics += Diagnostic(command, result, error) },
            startProcess = { command -> candidates += command.first(); throw IOException("fixture sensitive launch message") },
        )
        try { shell.probe(); fail("missing su should fail") } catch (failure: RootFailure) {
            assertEquals(RootError.ROOT_SU_UNAVAILABLE, failure.code)
            assertFalse(failure.toString().contains("fixture sensitive"))
        }
        assertEquals(6, diagnostics.size)
        diagnostics.zip(candidates).forEach { (diagnostic, candidate) ->
            assertEquals(candidate + " -c /system/bin/sh [stdin: id -u]", diagnostic.command)
            assertEquals(127, diagnostic.result.exitCode)
            assertEquals("IOException", diagnostic.result.stderr)
            assertEquals(RootError.ROOT_SU_UNAVAILABLE, diagnostic.error)
        }
    }

    @Test fun timeoutRetainsPartialStreamsAndDestroysProcessBeforeReporting() = runTest {
        val diagnostics = mutableListOf<Diagnostic>()
        val processes = mutableListOf<Process>()
        val shell = authorized(diagnostics, timeoutMillis = 500, processes = processes)
        shell.probe()
        val script = "printf 'partial output'; printf 'partial error' >&2; while :; do :; done"
        try { shell.run(script); fail("command should time out") } catch (failure: RootFailure) {
            assertEquals(RootError.ROOT_SU_TIMEOUT, failure.code)
            assertFalse(failure.toString().contains("partial"))
        }
        val diagnostic = diagnostics.single()
        assertEquals(124, diagnostic.result.exitCode)
        assertEquals("partial output", diagnostic.result.output)
        assertEquals("partial error", diagnostic.result.stderr)
        assertEquals("su -c /system/bin/sh [stdin: " + script + "]", diagnostic.command)
        processes.forEach { assertFalse(it.isAlive) }
    }

    @Test fun diagnosticSinkFailureCannotReplaceAuthorizationError() = runTest {
        val shell = SuRootShell(
            onFailure = { _, _, _ -> throw IllegalArgumentException("fixture sensitive callback") },
            startProcess = { process("cat >/dev/null; exit 13") },
        )
        try { shell.probe(); fail("authorization should fail") } catch (failure: RootFailure) {
            assertEquals(RootError.ROOT_PERMISSION_DENIED, failure.code)
            assertFalse(failure.toString().contains("fixture sensitive"))
        }
    }
}
