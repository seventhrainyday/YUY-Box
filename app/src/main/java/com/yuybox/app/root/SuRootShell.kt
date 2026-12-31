package com.yuybox.app.root

import com.yuybox.core.config.root.RootError
import com.yuybox.core.config.root.RootFailure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** RKSU/KernelSU/Magisk and generic su share the explicit su -c protocol. */
internal class SuRootShell : RootShell {
    private var executable: String? = null
    suspend fun probe() {
        var found = false
        for (candidate in listOf("su", "/system/bin/su", "/system/xbin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su", "/data/adb/rksu/bin/su")) {
            val result = try { execute(candidate, "id -u") } catch (failure: RootFailure) {
                if (failure.code == RootError.ROOT_SU_UNAVAILABLE) continue
                throw failure
            }
            found = true
            if (result.ok && result.output.trim() == "0") { executable = candidate; return }
            // An existing manager refusing permission is authoritative. Do not seek an authorization bypass.
            throw RootFailure(RootError.ROOT_PERMISSION_DENIED)
        }
        throw RootFailure(if (found) RootError.ROOT_PERMISSION_DENIED else RootError.ROOT_SU_UNAVAILABLE)
    }
    override suspend fun run(script: String): RootResult = execute(
        executable ?: throw RootFailure(RootError.ROOT_PERMISSION_DENIED), script,
    )
    private suspend fun execute(su: String, script: String): RootResult = withContext(Dispatchers.IO) {
        val process = try { ProcessBuilder(su, "-c", "/system/bin/sh").redirectErrorStream(true).start() }
        catch (_: Exception) { throw RootFailure(RootError.ROOT_SU_UNAVAILABLE) }
        val buffer = StringBuilder()
        val reader = thread(isDaemon = true, name = "root-output") {
            runCatching { process.inputStream.bufferedReader().use { input ->
                val chars = CharArray(1024)
                while (true) {
                    val count = input.read(chars)
                    if (count < 0) break
                    synchronized(buffer) { if (buffer.length < 65536) buffer.append(chars, 0, minOf(count, 65536 - buffer.length)) }
                }
            } }
        }
        try {
            process.outputStream.bufferedWriter().use { it.write(script); it.write("\n") }
            if (!process.waitFor(25, TimeUnit.SECONDS)) throw RootFailure(RootError.ROOT_SU_TIMEOUT)
            reader.join(1000)
            RootResult(process.exitValue(), synchronized(buffer) { buffer.toString() })
        } catch (failure: RootFailure) {
            throw failure
        } catch (_: Exception) {
            throw RootFailure(RootError.ROOT_PERMISSION_DENIED)
        } finally {
            process.destroy()
            if (process.isAlive) process.destroyForcibly()
            runCatching { process.inputStream.close() }
        }
    }
}
