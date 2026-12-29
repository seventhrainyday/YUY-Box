package com.yuybox.app.logging

import java.io.File

internal object LogExports {
    const val TTL_MS = 15 * 60 * 1000L

    fun create(cacheDir: File): File {
        cleanup(cacheDir)
        val logs = File(cacheDir, "exports/logs").apply { mkdirs() }
        return File.createTempFile("yuybox-logs-", ".txt", logs)
    }

    fun cleanup(cacheDir: File, now: Long = System.currentTimeMillis()) {
        val root = File(cacheDir, "exports")
        // 旧版本直接写入 exports/；仅删除本应用生成的日志，不递归清空目录。
        for (dir in listOf(root, File(root, "logs"))) {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.startsWith("yuybox-logs-") && file.name.endsWith(".txt") &&
                    (dir == root || file.lastModified() !in (now - TTL_MS + 1)..now)
                ) file.delete()
            }
        }
    }
}
