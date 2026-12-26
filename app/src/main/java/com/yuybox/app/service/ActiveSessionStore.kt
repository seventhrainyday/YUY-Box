package com.yuybox.app.service

import com.yuybox.core.model.AppJson
import java.io.File

/** 读取 active 会话的结果：损坏/缺失必须显式失败，不提供静默回退。 */
sealed interface ActiveLoadResult {
    data class Ready(val meta: ActiveMeta, val config: String) : ActiveLoadResult
    data class Unavailable(val message: String) : ActiveLoadResult
}

/**
 * files/active 目录的读写（meta.json + config.<ext>）。纯 JVM 可用（JUnit 临时目录），与引擎无关。
 * [load] 对缺失/损坏的 meta.json、缺失/为空的配置返回带原因的 [ActiveLoadResult.Unavailable]；
 * [write] 先写配置再写 meta（meta 是提交点），同时用于正常持久化与失败回滚。
 */
class ActiveSessionStore(private val dir: File) {
    fun metaFile(): File = File(dir, ConnectionManager.ACTIVE_META)

    fun configFile(meta: ActiveMeta): File = File(dir, ActiveMeta.configFileName(meta.format))

    fun load(): ActiveLoadResult {
        val metaFile = metaFile()
        if (!metaFile.isFile) {
            return ActiveLoadResult.Unavailable(
                "当前会话元数据 meta.json 缺失，无法确认内核与配置；已拒绝启动，请重新选择节点并连接。",
            )
        }
        val raw = runCatching { metaFile.readText() }.getOrElse { t ->
            return ActiveLoadResult.Unavailable(
                "无法读取会话元数据 meta.json：${t.message ?: t.javaClass.simpleName}；已拒绝启动。",
            )
        }
        val meta = runCatching { AppJson.decodeFromString(ActiveMeta.serializer(), raw) }.getOrElse { t ->
            return ActiveLoadResult.Unavailable(
                "会话元数据 meta.json 损坏（解析失败）：${t.message ?: t.javaClass.simpleName}；已拒绝启动，请重新选择节点并连接。",
            )
        }
        ActiveMeta.validate(meta)?.let { reason ->
            return ActiveLoadResult.Unavailable(
                "会话元数据 meta.json 不完整或不自洽：$reason；已拒绝启动，请重新选择节点并连接。",
            )
        }
        val configFile = configFile(meta)
        if (!configFile.isFile) {
            return ActiveLoadResult.Unavailable(
                "当前内核配置 ${configFile.name} 缺失（meta 指定 ${meta.engine.wire} / ${meta.format.wire}）；" +
                    "已拒绝启动，请重新选择节点并连接。",
            )
        }
        val config = runCatching { configFile.readText() }.getOrElse { t ->
            return ActiveLoadResult.Unavailable(
                "无法读取当前内核配置 ${configFile.name}：${t.message ?: t.javaClass.simpleName}；已拒绝启动。",
            )
        }
        if (config.isBlank()) {
            return ActiveLoadResult.Unavailable(
                "当前内核配置 ${configFile.name} 为空；已拒绝启动，请重新选择节点并连接。",
            )
        }
        return ActiveLoadResult.Ready(meta, config)
    }

    /** 先写配置再写 meta（meta 是提交点）；同时用于正常持久化与失败回滚。 */
    fun write(meta: ActiveMeta, config: String) {
        writeAtomic(configFile(meta), config)
        writeAtomic(metaFile(), AppJson.encodeToString(ActiveMeta.serializer(), meta))
    }

    private fun writeAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeText(content)
        try {
            java.nio.file.Files.move(
                tmp.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (t: Throwable) {
            java.nio.file.Files.move(tmp.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
