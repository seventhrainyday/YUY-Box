package com.yuybox.app.engine.xray

import java.io.File
import java.io.RandomAccessFile

/**
 * Xray access/error 源日志轮转与清空。
 * Xray 以 O_APPEND 打开日志文件；只有在 tail 已完整消费到文件末尾（offset == length）时才原地
 * 截断，未消费的完整行/半行不会被丢掉。单文件上限 1 MiB（1,048,576 bytes），access 与 error 合计最多 2 MiB。
 */
internal object XrayLogFiles {
    const val MAX_BYTES = 1_048_576L

    /** 完整消费且超限时截断并返回新 offset=0；否则原样返回 offset。 */
    fun rotateIfNeeded(file: File, offset: Long): Long {
        if (!file.isFile) return offset
        val length = file.length()
        if (length <= MAX_BYTES || offset != length) return offset
        runCatching {
            RandomAccessFile(file, "rw").use { it.setLength(0) }
            return 0L
        }
        return offset
    }

    fun clear(file: File) {
        if (!file.isFile) return
        runCatching { RandomAccessFile(file, "rw").use { it.setLength(0) } }
    }
}
