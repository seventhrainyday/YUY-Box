package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** RKSU/KernelSU/Magisk and generic su share the explicit su -c protocol. */
internal class SuRootShell(
    private val onFailure: (command: String, result: RootResult, error: RootError) -> Unit = { _, _, _ -> },
    private val startProcess: (List<String>) -> Process = { ProcessBuilder(it).start() },
    private val timeoutMillis: Long = 25_000,
) : RootShell {
    init { require(timeoutMillis > 0) }

    private var executable: String? = null
    suspend fun probe() {
        executable = null
        for (candidate in listOf("su", "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/rksu/bin/su")) {
            val result = try { execute(candidate, "id -u") } catch (failure: RootFailure) {
                if (failure.code == RootError.ROOT_SU_UNAVAILABLE) continue
                throw failure
            }
            if (result.ok && result.output.trim() == "0") { executable = candidate; return }
            // An existing manager refusing permission is authoritative. Do not seek an authorization bypass.
            reject(invocation(candidate, "id -u"), result, RootError.ROOT_PERMISSION_DENIED)
        }
        throw RootFailure(RootError.ROOT_SU_UNAVAILABLE)
    }
    override suspend fun run(script: String): RootResult = execute(
        executable ?: reject(invocation("<unselected-su>", script), RootResult(126), RootError.ROOT_PERMISSION_DENIED), script,
    )

    private fun invocation(su: String, script: String) = su + " -c /system/bin/sh [stdin: " + script + "]"

    private fun reject(command: String, result: RootResult, error: RootError): Nothing {
        // The owner applies its diagnostic redactor. Never log privileged output or attach it to an exception here.
        runCatching { onFailure(command, result, error) }
        throw RootFailure(error)
    }

    private suspend fun execute(su: String, script: String): RootResult = withContext(Dispatchers.IO) {
        val process = try { startProcess(listOf(su, "-c", "/system/bin/sh")) }
        catch (failure: Exception) {
            reject(invocation(su, script), RootResult(127, stderr = failure.javaClass.simpleName), RootError.ROOT_SU_UNAVAILABLE)
        }
        val output = Capture()
        val errors = Capture()
        val outputReader = thread(isDaemon = true, name = "root-output") { output.drain(process.inputStream) }
        val errorReader = thread(isDaemon = true, name = "root-errors") { errors.drain(process.errorStream) }
        var error: RootError? = null
        val exit = try {
            process.outputStream.bufferedWriter().use { it.write(script); it.write("\n") }
            if (process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) process.exitValue() else {
                error = RootError.ROOT_SU_TIMEOUT
                124
            }
        } catch (_: Exception) {
            error = RootError.ROOT_PERMISSION_DENIED
            125
        } finally {
            // On normal exit allow both pipes to drain; on timeout close them promptly. A child
            // retaining a pipe must not keep a reader alive after the command has been rejected.
            if (error == null) {
                runCatching { outputReader.join(1000) }
                runCatching { errorReader.join(1000) }
            }
            runCatching { process.destroy() }
            runCatching { if (process.isAlive) process.destroyForcibly() }
            runCatching { process.waitFor(250, TimeUnit.MILLISECONDS) }
            output.stop()
            errors.stop()
            runCatching { process.outputStream.close() }
            runCatching { process.inputStream.close() }
            runCatching { process.errorStream.close() }
            runCatching { outputReader.join(250) }
            runCatching { errorReader.join(250) }
            if (outputReader.isAlive) outputReader.interrupt()
            if (errorReader.isAlive) errorReader.interrupt()
        }
        val result = RootResult(exit, output.text(), errors.text())
        error?.let { reject(invocation(su, script), result, it) }
        result
    }

    /** Keep each stream bounded while continuing to drain it so a verbose child cannot deadlock. */
    private class Capture {
        private val bytes = ByteArrayOutputStream()
        private var truncated = false
        @Volatile private var stopped = false
        fun stop() { stopped = true }
        fun drain(input: InputStream) {
            runCatching { input.use { stream ->
                val chunk = ByteArray(1024)
                while (!stopped) {
                    val count = stream.read(chunk)
                    if (count < 0) break
                    if (stopped) break
                    synchronized(this) {
                        val kept = minOf(count, OUTPUT_LIMIT - bytes.size())
                        bytes.write(chunk, 0, kept)
                        if (kept < count) truncated = true
                    }
                }
            } }
        }
        @Synchronized fun text(): String {
            val value = bytes.toString(Charsets.UTF_8.name())
            return if (truncated) value.take(OUTPUT_LIMIT - TRUNCATED.length) + TRUNCATED else value
        }
    }
    private companion object {
        const val OUTPUT_LIMIT = 65_536
        const val TRUNCATED = "\n<output truncated>"
    }
}
