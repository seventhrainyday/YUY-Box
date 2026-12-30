package com.yuybox.app.service

import com.yuybox.app.engine.EngineRegistry
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.RouteMode

/** ServiceState 上与会话/内核相关的字段快照（成功才提交，失败完整回滚）。 */
data class SessionStateSnapshot(
    val engine: KernelEngine,
    val engineVersion: String,
    val profileTags: Map<String, String>,
    val tagProfiles: Map<String, String>,
    val groupTags: Map<String, String>,
    val chainHopTags: Map<String, List<String>>,
    val connectedProfileName: String,
    val connectedGroupName: String = "",
) {
    fun restore() {
        ServiceState.engine.value = engine
        ServiceState.engineVersion.value = engineVersion
        ServiceState.profileTags.value = profileTags
        ServiceState.tagProfiles.value = tagProfiles
        ServiceState.groupTags.value = groupTags
        ServiceState.chainHopTags.value = chainHopTags
        ServiceState.connectedProfileName.value = connectedProfileName
        ServiceState.connectedGroupName.value = connectedGroupName
    }

    companion object {
        fun capture(): SessionStateSnapshot = SessionStateSnapshot(
            engine = ServiceState.engine.value,
            engineVersion = ServiceState.engineVersion.value,
            profileTags = ServiceState.profileTags.value,
            tagProfiles = ServiceState.tagProfiles.value,
            groupTags = ServiceState.groupTags.value,
            chainHopTags = ServiceState.chainHopTags.value,
            connectedProfileName = ServiceState.connectedProfileName.value,
            connectedGroupName = ServiceState.connectedGroupName.value,
        )
    }
}

/** reload/切内核前的完整会话快照：内存运行配置 + ServiceState 字段；磁盘 active 用同一个 meta/config 回滚。 */
data class SessionRollbackSnapshot(
    val meta: ActiveMeta,
    val config: String,
    val settings: AppSettings,
    val configHash: String,
    val state: SessionStateSnapshot,
    /** 通知栏切模式时需随会话一起回滚的设置（默认值兼容旧测试/调用）。 */
    val routeMode: RouteMode = RouteMode.RULE,
    val bypassCn: Boolean = false,
    /** 25：服务已确认生效的 applied 配置（失败回滚时随旧会话一起恢复）。 */
    val appliedConfigHash: String = "",
    val appliedGeneration: Long = 0L,
)

/**
 * 会话入口策略：服务已在运行（存在当前引擎）时，ACTION_START/ACTION_RELOAD 都走热重载
 * （同引擎保留 TUN/旧会话；仅内核变化才拆建），只有未运行才冷启动。
 */
object SessionEntryPolicy {
    enum class Mode { COLD_START, HOT_RELOAD }

    fun mode(hasRunningEngine: Boolean): Mode = if (hasRunningEngine) Mode.HOT_RELOAD else Mode.COLD_START
}

/**
 * reload/切内核失败回滚的纯逻辑（便于单测）：
 * - [applyMetaToState] 仅在引擎启动/热重载成功后提交 ServiceState 元数据；
 * - [restoreDisk] 把磁盘 active meta/config 写回旧会话；
 * - [restoreState] 把 ServiceState 会话字段恢复到旧快照。
 */
object SessionRollback {
    fun applyMetaToState(meta: ActiveMeta) {
        ServiceState.profileTags.value = meta.profileTags
        ServiceState.tagProfiles.value = meta.tagProfiles
        ServiceState.groupTags.value = meta.groupTags
        ServiceState.chainHopTags.value = meta.chainHopTags
        ServiceState.connectedProfileName.value = meta.profileName
        ServiceState.connectedGroupName.value = meta.groupName
        ServiceState.engine.value = meta.engine
        ServiceState.engineVersion.value = meta.version.ifBlank { EngineRegistry.version(meta.engine) }
        ServiceState.exitIpChecks.clear()
    }

    /** 回滚磁盘 active（旧 meta + 旧 config）；成功返回 null，失败返回可读错误。 */
    fun restoreDisk(store: ActiveSessionStore, snapshot: SessionRollbackSnapshot): String? =
        runCatching { store.write(snapshot.meta, snapshot.config) }.fold(
            onSuccess = { null },
            onFailure = { t -> "回滚 active 元数据失败：${t.message ?: t.javaClass.simpleName}" },
        )

    /** 回滚 ServiceState 的 engine/engineVersion/tags/profileName 到旧快照。 */
    fun restoreState(snapshot: SessionRollbackSnapshot) {
        snapshot.state.restore()
        ServiceState.commitRouting(snapshot.settings, snapshot.meta)
        ServiceState.appliedConfigHash.value = snapshot.appliedConfigHash
        ServiceState.appliedGeneration.value = snapshot.appliedGeneration
    }
}
