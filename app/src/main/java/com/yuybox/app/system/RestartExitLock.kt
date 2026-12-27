package com.yuybox.app.system

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException

/**
 * 进程退出握手：旧主进程在重启前对 files/restart-old.lock 持有文件锁。
 * 文件锁由内核在进程死亡（包括 kill -9）时确定性释放；跳板 Activity 只有成功拿到锁
 * 才启动新进程，避免 /proc PID 轮询的 PID 复用/时序竞态。
 */
object RestartExitLock {
    private const val FILE_NAME = "restart-old.lock"
    private var heldChannel: FileChannel? = null
    private var heldLock: FileLock? = null

    fun hold(context: Context): Boolean {
        if (heldLock?.isValid == true) return true
        return runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val channel = FileOutputStream(file, true).channel
            val lock = channel.lock()
            heldChannel = channel
            heldLock = lock
            true
        }.getOrElse { false }
    }

    /** 旧进程已退出（锁已释放）返回 true；旧进程仍持有锁返回 false。 */
    fun isReleased(context: Context): Boolean {
        val file = File(context.filesDir, FILE_NAME)
        return runCatching {
            FileOutputStream(file, true).use { out ->
                val channel = out.channel
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } ?: return@runCatching false
                runCatching { lock.release() }
                true
            }
        }.getOrElse { false }
    }

    internal fun releaseForTest() {
        runCatching { heldLock?.release() }
        runCatching { heldChannel?.close() }
        heldLock = null
        heldChannel = null
    }
}
