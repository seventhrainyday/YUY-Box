package com.yuybox.app.engine.xray

import java.io.File
import java.io.RandomAccessFile

/**
 * Xray access/error 源日志轮转与清空。
 *
 * Xray 以 O_APPEND 打开日志文件，因此原地截断（setLength(0)）后下一次写入仍从文件末尾（偏移 0）
 * 开始，不会留下空洞。单文件硬上限 1 MiB（1,048,576 字节）：一旦超过上限立即截断，即使 tail
 * 尚未追上（未读尾部按 droppedBytes 返回并写 WARN），access 与 error 合计最多约 2 MiB。
 *
 * 与内核追加写入并发时，检查长度和 setLength(0) 之间不是原子操作：极窄窗口内刚追加的行可能被
 * 这一次截断丢掉；截断后的后续行仍由 O_APPEND 正常追加，不会写到旧偏移形成空洞。
 */
internal object XrayLogFiles {
    const val MAX_BYTES = 1_048_576L

    data class Rotation(val offset: Long, val droppedBytes: Long = 0L)

    /**
     * 硬上限：源文件一旦超过 1 MiB，即使 tail 尚未追上也必须截断，绝不让源文件无限增长。
     * 未消费的尾部字节作为 droppedBytes 返回，由调用方写 WARN 日志（极端突发流量下的可见丢弃）。
     */
    fun rotateIfNeeded(file: File, offset: Long): Rotation {
        if (!file.isFile) return Rotation(offset)
        val length = file.length()
        if (length <= MAX_BYTES) return Rotation(offset)
        val dropped = (length - offset).coerceAtLeast(0L)
        return runCatching {
            RandomAccessFile(file, "rw").use { raf ->
                val currentLength = raf.length()
                if (currentLength <= MAX_BYTES) return@use Rotation(offset)
                val actuallyDropped = (currentLength - offset).coerceAtLeast(0L).coerceAtMost(currentLength)
                raf.setLength(0)
                Rotation(0L, actuallyDropped)
            }
        }.getOrDefault(Rotation(offset, 0L)) // 截断失败绝不能误报 dropped>0
    }

    fun clearAll(filesDir: File) {
        clear(File(filesDir, "xray-access.log"))
        clear(File(filesDir, "xray-error.log"))
    }

    fun clear(file: File) {
        if (!file.isFile) return
        runCatching { RandomAccessFile(file, "rw").use { it.setLength(0) } }
    }
}
