package com.yuybox.app.logging

import android.content.Context
import android.os.Build
import android.os.Process
import com.yuybox.app.BuildConfig
import com.yuybox.core.config.LogRedactor
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 实时落盘日志（files/logs/）：
 * - 1.0.14 #5：内存缓冲批量落盘（攒到 [batchBytes] 或由外层每 1s / 停止 / 崩溃时 flush），
 *   避免每条日志一次 write+flush 的 I/O 唤醒；FATAL 行立即落盘，未写出的缓冲在 flush 失败时保留重试；
 * - 按天/大小轮转，仅保留最近 [maxFiles] 份文件；
 * - 每个进程启动写 PROCESS START 边界，导出时按文件时间拼接历史进程日志；
 * - Java 未捕获异常由 [installUncaughtExceptionHandler] 写入 FATAL 堆栈后再交给默认处理器退出。
 *
 * 不依赖 Android Context 的 [PersistentLogCore] 可直接在 JVM 单测中验证轮转/保留/导出。
 */
class PersistentLogCore(
    private val dir: File,
    private val maxFiles: Int = MAX_FILES,
    private val maxBytes: Long = MAX_FILE_BYTES,
    private val redact: (String) -> String = { it },
    private val batchBytes: Int = DEFAULT_BATCH_BYTES,
) {
    private data class PendingLine(val time: Long, val entry: String, val bytes: Int)

    private val lock = Any()
    private var out: FileOutputStream? = null
    private var currentFile: File? = null
    private var currentDay: String = ""
    private var currentSize: Long = 0L
    private var fileCounter: Int = 0
    private var processContext: String? = null
    /** 批量日志缓冲：未达到 batchBytes 且未到 flush 周期时先留在内存，顺序与写入顺序一致。 */
    private val pending = ArrayDeque<PendingLine>()
    private var pendingBytes: Int = 0
    /** 落盘侧重放去重：内核重连清空内存日志后重放同连接 ID 同内容，导出文件中只保留一次。 */
    private val replayDedup = LogReplayDeduplicator()

    fun start(
        pid: Long,
        version: String,
        device: String,
        now: Long = System.currentTimeMillis(),
        buildIdentity: String = BuildIdentity.describe("unknown", false, "unknown"),
    ) {
        synchronized(lock) {
            // Retention can remove PROCESS START; repeat its source identity on rotation.
            processContext = "pid=$pid version=$version $buildIdentity"
            dir.mkdirs()
            val existing = logFilesLocked()
            val day = dayKey(now)
            val latest = existing.lastOrNull()
            if (latest != null && latest.name.startsWith("yuybox-$day-") && latest.length() < maxBytes) {
                openAppendLocked(latest, day)
            } else {
                openNewFileLocked(now, day)
            }
            writeRawLocked(
                formatTime(now) +
                    " ===== PROCESS START $processContext device=$device previousLogFiles=${existing.size} =====",
            )
            pruneLocked()
        }
    }

    fun append(level: String, message: String, time: Long = System.currentTimeMillis()) {
        // 落盘前统一去掉 ANSI 控制序列（FATAL 彩色码等），避免导出文件带终端转义；
        // 先移除再脱敏，防止颜色码夹在凭据键值中间导致脱敏规则漏匹配。
        // 1.0.16 #34：脱敏只走 LogRedactor.redact（→ ConfigRedactor.redactText 唯一实现），
        // 这里不再维护第二套正则，避免两处 Bearer/键值规则漂移。
        val safe = redact(LogRedactor.stripAnsi(message))
        synchronized(lock) {
            if (out == null) openNewFileLocked(time, dayKey(time))
            val isFatal = level.equals("FATAL", ignoreCase = true)
            for (line in safe.split('\n', '\r')) {
                if (line.isEmpty()) continue
                if (!replayDedup.accept(line)) continue
                val entry = formatTime(time) + " [" + level.lowercase(Locale.US) + "] " + line
                val bytes = entry.toByteArray(Charsets.UTF_8).size + 1
                pending.addLast(PendingLine(time, entry, bytes))
                pendingBytes += bytes
            }
            // 达到批大小或 FATAL（崩溃/致命错误）立即落盘；其余等外层 1s 调度或停止时 flush。
            if (pendingBytes >= batchBytes || (isFatal && pending.isNotEmpty())) {
                flushLocked()
            }
            // flush 失败（如磁盘满）时不让缓冲无限增长：只保留最新 MAX_PENDING_BYTES，旧的按顺序丢弃。
            val maxPendingBytes = batchBytes.coerceAtLeast(1) * 4
            while (pending.isNotEmpty() && pendingBytes > maxPendingBytes) {
                val dropped = pending.removeFirst()
                pendingBytes = (pendingBytes - dropped.bytes).coerceAtLeast(0)
            }
        }
    }

    fun appendThrowable(tag: String, throwable: Throwable, time: Long = System.currentTimeMillis()) {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        append("FATAL", "$tag: ${throwable.javaClass.name}: ${throwable.message}", time)
        for (line in sw.toString().split('\n')) {
            if (line.isNotBlank()) append("FATAL", "  $line", time)
        }
    }

    fun flush() {
        synchronized(lock) {
            flushLocked()
        }
    }

    fun exportText(): String {
        synchronized(lock) {
            flushLocked()
            val files = logFilesLocked()
            if (files.isEmpty()) return ""
            val builder = StringBuilder()
            for (file in files) {
                builder.append("===== LOG FILE: ").append(file.name).append(" =====\n")
                // 1.0.16 #7：导出做二次脱敏——即使旧日志文件是升级前写的/落盘侧漏了，
                // 导出文本也统一再过一遍 LogRedactor.redact（→ ConfigRedactor.redactText 唯一实现，
                // 同时剥离 ANSI）。唯一实现，不再另写正则。
                runCatching { builder.append(redact(LogRedactor.redact(file.readText()))) }
                    .onFailure { builder.append("<unreadable: ").append(it.javaClass.simpleName).append(">\n") }
                if (builder.isNotEmpty() && builder.last() != '\n') builder.append('\n')
            }
            return builder.toString()
        }
    }

    fun clear() {
        synchronized(lock) {
            runCatching { out?.close() }
            out = null
            currentFile = null
            currentSize = 0L
            pending.clear()
            pendingBytes = 0
            replayDedup.reset()
            for (file in logFilesLocked()) runCatching { file.delete() }
        }
    }

    /** 切换内核/新建会话时清空重放去重表：新连接即使复用了旧连接 ID 也是不同连接。 */
    fun resetReplayDedup() {
        synchronized(lock) { replayDedup.reset() }
    }

    internal fun currentFileForTest(): File? = currentFile

    internal fun logFilesForTest(): List<File> = synchronized(lock) { logFilesLocked() }

    internal fun hasPending(): Boolean = synchronized(lock) { pending.isNotEmpty() }

    internal fun pendingBytesForTest(): Int = synchronized(lock) { pendingBytes }

    /**
     * 把内存缓冲按顺序落盘：逐条判断跨天/超过 maxBytes 需要换文件；
     * 写失败时保留尚未写出的条目，下一次 flush 重试（不因磁盘异常抛给调用方）。
     */
    private fun flushLocked() {
        try {
            if (out == null && pending.isNotEmpty()) {
                val first = pending.first()
                openNewFileLocked(first.time, dayKey(first.time))
            }
            while (pending.isNotEmpty()) {
                val item = pending.first()
                val day = dayKey(item.time)
                if (day != currentDay || currentSize + item.bytes > maxBytes) {
                    openNewFileLocked(item.time, day)
                }
                val stream = out ?: break
                stream.write(item.entry.toByteArray(Charsets.UTF_8))
                stream.write('\n'.code)
                currentSize += item.bytes
                pending.removeFirst()
                pendingBytes = (pendingBytes - item.bytes).coerceAtLeast(0)
            }
            out?.flush()
        } catch (_: Throwable) {
            // 保留未写出的 pending，下一次 flush 重试；日志路径不能拖垮调用方。
            runCatching { out?.flush() }
        }
    }

    private fun openAppendLocked(file: File, day: String) {
        runCatching { out?.close() }
        out = FileOutputStream(file, true)
        currentFile = file
        currentDay = day
        currentSize = file.length()
    }

    private fun openNewFileLocked(now: Long, day: String) {
        runCatching { out?.close() }
        dir.mkdirs()
        var candidate: File
        do {
            fileCounter += 1
            candidate = File(dir, "yuybox-$day-$now-$fileCounter.log")
        } while (candidate.exists())
        out = FileOutputStream(candidate, true)
        currentFile = candidate
        currentDay = day
        currentSize = 0L
        processContext?.let { writeRawLocked(formatTime(now) + " ===== LOG CONTEXT $it =====") }
        pruneLocked()
    }

    private fun writeRawLocked(line: String) {
        val stream = out ?: return
        runCatching {
            stream.write((line + "\n").toByteArray(Charsets.UTF_8))
            stream.flush()
            currentSize += line.toByteArray(Charsets.UTF_8).size + 1
        }
    }

    private fun pruneLocked() {
        val files = logFilesLocked()
        if (files.size <= maxFiles) return
        files.dropLast(maxFiles).forEach { file ->
            if (file != currentFile) runCatching { file.delete() }
        }
    }

    private fun logFilesLocked(): List<File> =
        (dir.listFiles() ?: emptyArray())
            .filter { it.isFile && it.name.startsWith("yuybox-") && it.name.endsWith(".log") }
            .sortedBy { it.name }

    private fun formatTime(time: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(time))

    private fun dayKey(time: Long): String =
        SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(time))

    companion object {
        const val MAX_FILES = 3
        const val MAX_FILE_BYTES = 2L * 1024 * 1024
        /** 一批 64KB：达到后立即落盘，避免大流量日志长时间滞留内存。 */
        const val DEFAULT_BATCH_BYTES = 64 * 1024
    }
}

object PersistentLog {
    @Volatile
    private var core: PersistentLogCore? = null
    /** 批量日志定时 flush：首条缓冲日志后 1s 触发一次（不是常驻每秒 tick，空闲时零唤醒）。 */
    private const val FLUSH_INTERVAL_MS = 1_000L
    private val flushExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "yuybox-log-flush").apply { isDaemon = true }
    }
    private val flushScheduled = AtomicBoolean(false)

    fun init(context: Context) {
        runCatching { core?.flush() }
        flushScheduled.set(false)
        val dir = File(context.filesDir, "logs").apply { mkdirs() }
        // 1.0.14 #4：生产路径必须脱敏（密码/token/私钥不落盘）；appendThrowable/未捕获异常也走同一 append→redact。
        val c = PersistentLogCore(dir = dir, redact = { LogRedactor.redact(it) })
        c.start(
            pid = Process.myPid().toLong(),
            version = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            buildIdentity = BuildIdentity.current,
            device = "${Build.MANUFACTURER} ${Build.MODEL}, Android SDK ${Build.VERSION.SDK_INT}",
        )
        core = c
    }

    internal fun initForTest(dir: File, maxFiles: Int = PersistentLogCore.MAX_FILES, maxBytes: Long = PersistentLogCore.MAX_FILE_BYTES) {
        runCatching { core?.flush() }
        flushScheduled.set(false)
        val c = PersistentLogCore(dir = dir, maxFiles = maxFiles, maxBytes = maxBytes, redact = { LogRedactor.redact(it) })
        c.start(1L, "test", "jvm")
        core = c
    }

    fun append(level: String, message: String, time: Long = System.currentTimeMillis()) {
        val c = core ?: return
        c.append(level, message, time)
        scheduleFlush(c)
    }

    /**
     * 只在有未落盘缓冲时安排一次 1s 后的 flush（AtomicBoolean 合并，多次 append 只排一次）；
     * 达到 64KB 或 FATAL 时 [PersistentLogCore.append] 已同步落盘，外层调度只是兜底时间上限。
     */
    private fun scheduleFlush(c: PersistentLogCore) {
        if (!c.hasPending()) return
        if (!flushScheduled.compareAndSet(false, true)) return
        runCatching {
            flushExecutor.schedule(
                {
                    flushScheduled.set(false)
                    runCatching { c.flush() }
                },
                FLUSH_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }.onFailure {
            flushScheduled.set(false)
        }
    }

    fun appendThrowable(tag: String, throwable: Throwable) {
        core?.appendThrowable(tag, throwable)
    }

    fun flush() {
        core?.flush()
    }

    fun exportText(): String = core?.exportText().orEmpty()

    fun clear() {
        flushScheduled.set(false)
        core?.clear()
    }

    fun resetReplayDedup() {
        core?.resetReplayDedup()
    }

    /**
     * 安装 Java 未捕获异常处理器：先同步写入 FATAL 堆栈并 flush，再交给上一个处理器（通常是
     * Android 默认崩溃处理器）终止进程。native 崩溃不会走这里，依赖 native 调用前的时序日志。
     */
    fun installUncaughtExceptionHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                core?.appendThrowable(
                    "UncaughtException thread=${thread.name}",
                    throwable,
                )
                core?.append("FATAL", "===== PROCESS CRASH pid=${Process.myPid()} thread=${thread.name} =====")
                core?.flush()
            }
            if (previous != null) {
                previous.uncaughtException(thread, throwable)
            } else {
                Process.killProcess(Process.myPid())
                kotlin.system.exitProcess(10)
            }
        }
    }
}
