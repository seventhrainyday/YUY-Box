package com.yuybox.app.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

class RestartExitLockTest {
    private fun ctx(dir: File): android.content.Context =
        object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = dir
        }

    @Test
    fun lockHeldMeansOldProcessAliveAndReleaseMeansExited() {
        val dir = Files.createTempDirectory("restart-lock-test").toFile()
        val context = ctx(dir)
        try {
            assertTrue(RestartExitLock.hold(context))
            assertFalse("旧进程持锁时跳板必须等待", RestartExitLock.isReleased(context))
            RestartExitLock.releaseForTest()
            assertTrue("锁释放（进程退出）后跳板才能启动新进程", RestartExitLock.isReleased(context))
        } finally {
            RestartExitLock.releaseForTest()
        }
    }

    @Test
    fun holdIsNonBlockingWhenLockIsHeldElsewhereInSameJvm() {
        val dir = Files.createTempDirectory("restart-lock-test").toFile()
        val context = ctx(dir)
        val file = File(dir, "restart-old.lock")
        try {
            FileOutputStream(file, true).channel.use { channel ->
                val external = channel.lock()
                try {
                    // 只能用非阻塞 tryLock：主线程调用 hold 不能被已有锁卡住（ANR）。
                    assertFalse(RestartExitLock.hold(context))
                } finally {
                    external.release()
                }
            }
            // 外部锁释放后应能重新获取。
            assertTrue(RestartExitLock.hold(context))
            RestartExitLock.releaseForTest()
            assertTrue(RestartExitLock.isReleased(context))
        } finally {
            RestartExitLock.releaseForTest()
        }
    }

    @Test
    fun holdIsIdempotentAndReacquirableAfterAbortRelease() {
        val dir = Files.createTempDirectory("restart-lock-test").toFile()
        val context = ctx(dir)
        try {
            assertTrue(RestartExitLock.hold(context))
            assertTrue("已持锁时重复 hold 必须幂等成功", RestartExitLock.hold(context))
            // 取消切内核/跳板启动失败后释放锁，后续重试必须能重新建立握手。
            RestartExitLock.release()
            assertTrue(RestartExitLock.isReleased(context))
            assertTrue(RestartExitLock.hold(context))
            assertFalse(RestartExitLock.isReleased(context))
        } finally {
            RestartExitLock.releaseForTest()
        }
    }
}
