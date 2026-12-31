package com.yuybox.app.service

import com.yuybox.app.data.SecretCipher
import com.yuybox.app.util.Hashes
import com.yuybox.core.model.AppJson
import com.yuybox.core.config.RouteProbeListener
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
class ActiveSessionStore internal constructor(
    private val dir: File,
    private val encrypt: (String) -> String,
    private val decrypt: (String) -> String,
) {
    constructor(dir: File, cipher: SecretCipher) : this(dir, cipher::encrypt, cipher::decrypt)

    // 前缀放在加密内容内部，避免 SecretCipher 将以 enc1: 开头的输入误判为已有密文。
    private fun seal(config: String, meta: ActiveMeta? = null): String {
        val probe = meta?.routeProbe
        val header = if (probe == null) CONFIG_DOMAIN else {
            require(probe.password in config) { "Missing probe credentials in configuration" }
            PROBE_DOMAIN + probe.port + ":" + probe.password + ":"
        }
        val networkHeader = meta?.network?.let { network ->
            NETWORK_DOMAIN + meta.generation + ":" + AppJson.encodeToString(SessionNetwork.serializer(), network) + "\n"
        }.orEmpty()
        return encrypt(networkHeader + header + config).also {
            check(it.startsWith("enc1:")) { "Active configuration encryption failed" }
        }
    }

    private fun unseal(stored: String, meta: ActiveMeta): ActiveLoadResult.Ready {
        val plain = decrypt(stored)
        // v1/v2 configurations can still start. They have no trusted network snapshot for a probe.
        val network = if (plain.startsWith(NETWORK_DOMAIN)) {
            val header = plain.substringBefore('\n').removePrefix(NETWORK_DOMAIN)
            check(header.substringBefore(':').toLong() == meta.generation)
            AppJson.decodeFromString(SessionNetwork.serializer(), header.substringAfter(':'))
        } else null
        val payload = if (network == null) plain else plain.substringAfter('\n')
        if (payload.startsWith(CONFIG_DOMAIN)) {
            return ActiveLoadResult.Ready(meta.copy(network = network), payload.removePrefix(CONFIG_DOMAIN))
        }
        check(payload.startsWith(PROBE_DOMAIN))
        val parts = payload.removePrefix(PROBE_DOMAIN).split(':', limit = 3)
        val probe = RouteProbeListener(parts[0].toInt(), parts[1])
        check(probe.password in parts[2])
        return ActiveLoadResult.Ready(meta.copy(network = network, routeProbe = probe), parts[2])
    }

    /** 升级时同时处理两种格式的旧文件及中断写入遗留的临时文件。 */
    fun migrateLegacyConfigs() = synchronized(diskLock) {
        for (name in listOf("config.json", "config.yaml")) {
            val file = File(dir, name)
            File(dir, "$name.tmp").delete()
            if (!file.isFile) continue
            val stored = file.readText()
            if (!stored.startsWith("enc1:")) writeAtomic(file, seal(stored))
        }
    }
    fun metaFile(): File = File(dir, ConnectionManager.ACTIVE_META)

    /** 25：与 meta.json 分开保存的发布代次标记（两文件 + 标记三者一致才算同一代 active）。 */
    fun generationFile(): File = File(dir, GENERATION_FILE)

    fun configFile(meta: ActiveMeta): File = File(dir, ActiveMeta.configFileName(meta.format))

    fun load(): ActiveLoadResult = synchronized(diskLock) { loadLocked() }

    private fun loadLocked(): ActiveLoadResult {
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
        val ready = runCatching {
            val stored = configFile.readText()
            if (stored.startsWith("enc1:")) {
                unseal(stored, meta)
            } else {
                // 可能先于启动迁移任务读取旧包；只在密文已原子替换后返回配置。
                writeAtomic(configFile, seal(stored))
                ActiveLoadResult.Ready(meta, stored)
            }
        }.getOrElse { t ->
            return ActiveLoadResult.Unavailable(
                "无法读取当前内核配置 ${configFile.name}：${t.javaClass.simpleName}；已拒绝启动。",
            )
        }
        val config = ready.config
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
        return ready
    }

    /** 先写配置再写 meta（meta 是提交点）；同时用于正常持久化与失败回滚。 */
    fun write(meta: ActiveMeta, config: String) = synchronized(diskLock) {
        writeAtomic(configFile(meta), seal(config, meta))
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
        write(committed, config)
        return committed
    }

    internal data class Publication(val previous: ActiveLoadResult.Ready, val published: ActiveLoadResult.Ready)

    /** Publish and validate under the same disk lock; even a partial write must restore the running session. */
    internal fun publishRollbackable(previous: ActiveLoadResult.Ready, publish: () -> Unit): Publication =
        synchronized(diskLock) {
            val before = loadLocked()
            check(before is ActiveLoadResult.Ready && samePublication(before, previous)) {
                "活动配置已变化，已放弃发布健康切换"
            }
            try {
                publish()
                val ready = loadLocked()
                check(ready is ActiveLoadResult.Ready) {
                    (ready as ActiveLoadResult.Unavailable).message
                }
                check(ready.meta.generation > 0L) { "活动配置缺少已提交代次" }
                Publication(previous, ready)
            } catch (failure: Throwable) {
                try {
                    write(previous.meta, previous.config)
                } catch (rollbackFailure: Throwable) {
                    if (failure is kotlinx.coroutines.CancellationException) {
                        failure.addSuppressed(rollbackFailure)
                        throw failure
                    }
                    throw IllegalStateException(
                        "发布活动配置失败且恢复旧活动配置失败", failure,
                    ).also { it.addSuppressed(rollbackFailure) }
                }
                throw failure
            }
        }

    /** Never replace a newer publication made by a user while the health reload was running. */
    internal fun rollback(publication: Publication) = synchronized(diskLock) {
        val current = loadLocked()
        when {
            current is ActiveLoadResult.Ready && samePublication(current, publication.previous) -> Unit
            current is ActiveLoadResult.Ready && current.meta.generation == publication.published.meta.generation ->
                write(publication.previous.meta, publication.previous.config)
            current is ActiveLoadResult.Ready -> Unit // A later valid publication owns the disk now.
            else -> {
                // Our committed marker still owns a damaged candidate; an unknown generation is an error.
                val generation = runCatching { generationFile().readText().trim().toLongOrNull() }.getOrNull()
                check(generation != null && generation > 0 && generation == publication.published.meta.generation) {
                    "无法确认待回滚活动配置的代次，已保留磁盘内容并拒绝报告回滚成功"
                }
                write(publication.previous.meta, publication.previous.config)
            }
        }
    }

    private fun samePublication(a: ActiveLoadResult.Ready, b: ActiveLoadResult.Ready): Boolean =
        a.config == b.config && a.meta.copy(routeProbe = null) == b.meta.copy(routeProbe = null) &&
            a.meta.routeProbe?.port == b.meta.routeProbe?.port &&
            a.meta.routeProbe?.password == b.meta.routeProbe?.password

    /** 同进程密集发布时避免同一毫秒 generation 相同（仍单调递增）。 */
    private fun nextPublishSeq(): Long = seq.incrementAndGet()

    /**
     * 只更新 meta（不改写配置/generation）：用于运行中 selectOutbound 成功后同步选中的成员 tag。
     * meta 缺失/损坏时返回 null（不静默创建半截 meta）；conflict 字段（configHash/generation）保持不变。
     */
    fun rewriteMeta(transform: (ActiveMeta) -> ActiveMeta): ActiveMeta? = synchronized(diskLock) {
        val ready = loadLocked() as? ActiveLoadResult.Ready ?: return@synchronized null
        val updated = transform(ready.meta)
        if (updated == ready.meta) return@synchronized updated
        writeAtomic(metaFile(), AppJson.encodeToString(ActiveMeta.serializer(), updated))
        updated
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
        private val diskLock = Any()
        private const val CONFIG_DOMAIN = "yuybox-active:v1:"
        private const val PROBE_DOMAIN = "yuybox-active:probe:v2:"
        private const val NETWORK_DOMAIN = "yuybox-active:network:v3:"
        const val GENERATION_FILE = "active.generation"
        private val seq = java.util.concurrent.atomic.AtomicLong(0L)
    }
}
