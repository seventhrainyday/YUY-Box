package com.yuybox.app.system

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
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
}
