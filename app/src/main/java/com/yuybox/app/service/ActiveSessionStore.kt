package com.yuybox.app.service

import com.yuybox.app.util.Hashes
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

    /** 25：与 meta.json 分开保存的发布代次标记（两文件 + 标记三者一致才算同一代 active）。 */
    fun generationFile(): File = File(dir, GENERATION_FILE)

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
        // 25：config hash / generation 校验，防止 meta.json 与 config 文件新旧混搭（例如失败回滚只写了其中一个）。
        if (meta.configHash.isNotBlank() && meta.configHash != Hashes.sha256Hex(config)) {
            return ActiveLoadResult.Unavailable(
                "当前内核配置与 meta.json 的 config hash 不一致（疑似新旧文件混搭）；已拒绝启动，请重新选择节点并连接。",
            )
        }
        if (meta.generation > 0L) {
            val recorded = runCatching { generationFile().readText().trim().toLongOrNull() }.getOrNull()
            if (recorded == null || recorded != meta.generation) {
                return ActiveLoadResult.Unavailable(
                    "当前 active 文件 generation 校验失败（meta=${meta.generation}, marker=${recorded ?: "missing"}，" +
                        "疑似新旧文件混搭）；已拒绝启动，请重新选择节点并连接。",
                )
            }
        }
        return ActiveLoadResult.Ready(meta, config)
    }

    /** 先写配置再写 meta（meta 是提交点）；同时用于正常持久化与失败回滚。 */
    fun write(meta: ActiveMeta, config: String) {
        writeAtomic(configFile(meta), config)
        if (meta.generation > 0L) writeAtomic(generationFile(), meta.generation.toString())
        writeAtomic(metaFile(), AppJson.encodeToString(ActiveMeta.serializer(), meta))
    }

    /**
     * 25：两阶段发布 active：先写配置（pending 侧），写 generation 标记，最后写 meta（唯一提交点）。
     * 返回实际落盘的 meta（含 configHash/generation）；任何一步失败会抛异常，由调用方明确报错。
     */
    fun writeCommitted(
        meta: ActiveMeta,
        config: String,
        generation: Long = 0L,
    ): ActiveMeta {
        val effectiveGeneration = if (generation > 0L) generation else System.currentTimeMillis() + nextPublishSeq()
        val committed = meta.copy(
            configHash = Hashes.sha256Hex(config),
            generation = effectiveGeneration,
        )
        writeAtomic(configFile(committed), config)
        writeAtomic(generationFile(), effectiveGeneration.toString())
        writeAtomic(metaFile(), AppJson.encodeToString(ActiveMeta.serializer(), committed))
        return committed
    }

    /** 同进程密集发布时避免同一毫秒 generation 相同（仍单调递增）。 */
    private fun nextPublishSeq(): Long = seq.incrementAndGet()

    /**
     * 只更新 meta（不改写配置/generation）：用于运行中 selectOutbound 成功后同步选中的成员 tag。
     * meta 缺失/损坏时返回 null（不静默创建半截 meta）；conflict 字段（configHash/generation）保持不变。
     */
    fun rewriteMeta(transform: (ActiveMeta) -> ActiveMeta): ActiveMeta? {
        val ready = load() as? ActiveLoadResult.Ready ?: return null
        val updated = transform(ready.meta)
        if (updated == ready.meta) return updated
        writeAtomic(metaFile(), AppJson.encodeToString(ActiveMeta.serializer(), updated))
        return updated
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

    companion object {
        const val GENERATION_FILE = "active.generation"
        private val seq = java.util.concurrent.atomic.AtomicLong(0L)
    }
}
