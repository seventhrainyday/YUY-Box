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

    @Synchronized
    fun hold(context: Context): Boolean {
        if (heldLock?.isValid == true) return true
        // 上一次失败/取消留下的句柄先释放，避免持有无效锁时重试永远失败。
        releaseInternal()
        return runCatching {
            val file = File(context.filesDir, FILE_NAME)
            val channel = FileOutputStream(file, true).channel
            // 使用非阻塞 tryLock：调用方可能在主线程，锁被子进程/异常状态占用时不能 ANR。
            val lock = try {
                channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                runCatching { channel.close() }
                false
            } else {
                heldChannel = channel
                heldLock = lock
                true
            }
        }.getOrElse { false }
    }

    /** 旧进程已退出（锁已释放）返回 true；旧进程仍持有锁返回 false。 */
    @Synchronized
    fun isReleased(context: Context): Boolean {
        // 本进程仍持锁时不能打开第二个 fd 去 tryLock（Linux fcntl 锁会因关闭任意 fd 被整体释放）。
        if (heldLock?.isValid == true) return false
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

    /** 取消切内核/启动失败时释放旧进程持有的握手锁。 */
    @Synchronized
    fun release() {
        releaseInternal()
    }

    private fun releaseInternal() {
        val lock = heldLock
        val channel = heldChannel
        heldLock = null
        heldChannel = null
        runCatching { lock?.release() }
        runCatching { channel?.close() }
    }

    internal fun releaseForTest() {
        release()
    }
}
