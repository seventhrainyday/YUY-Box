package com.yuybox.app.sub

import com.yuybox.core.model.ProxyProfile

/**
 * 1.0.16 #5b：后台（WorkManager / 无 UI）订阅更新把「当前选中节点」静默改选到 fallback 的兜底策略。
 *
 * 后台刷新会调用 `replaceSubscriptionProfiles`：当前选中节点被上游删掉时，引用清理会把它改成
 * 首个可用节点（fallback）。前台 UI 至少能看到提示，但后台 worker 里这次改选没有任何用户可见反馈，
 * 等于「静默改选」。本策略只做纯逻辑判定与文案生成（便于 JVM 单测），Android 层负责落日志与发通知。
 *
 * 判定：上一次选中的节点 id 非空、刷新后该节点已不存在、且当前选中项确实变了（改为 fallback 或清空）→
 * 必须通知 + 写日志；其它情况（选中节点仍在 / 本来就未选 / 选中项未变）返回 null，不打扰。
 *
 * 1.0.16 第三轮：订阅升级首刷会把同一节点的 id 从旧确定性 id 换成新 id（remap）。此时旧 id 已不在
 * profiles 里、selectedProfileId 也已改成新 id，但仍是同一节点——必须用 remap 后的新 id 与原选中 id
 * 比较，绝不能误弹「节点已删除已切换」通知；只有真正消失（remap 后仍不存在/没有映射）才通知。
 */
object BackgroundSelectionFallbackPolicy {
    /** 通知点击后打开的页面名（MainViewModel.handleIntent 的 screen 值）。 */
    const val TARGET_SCREEN = "profiles"

    data class Notice(
        /** 纯文本中文/英文兜底：用于日志与通知正文（日志一律中文，与 App 其它日志一致）。 */
        val title: String,
        val contentText: String,
        val bigText: String,
        val logMessage: String,
        val targetScreen: String = TARGET_SCREEN,
    )

    fun evaluate(
        source: String,
        previousSelectedId: String?,
        previousSelectedName: String?,
        previousStillExists: Boolean,
        currentSelectedId: String?,
        currentSelectedName: String?,
        /** 原选中 id 经订阅刷新 remap 后的新 id（同一节点）；null 表示没有映射。 */
        remappedPreviousId: String? = null,
    ): Notice? {
        val previous = previousSelectedId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (previousStillExists) return null
        val current = currentSelectedId?.trim()?.takeIf { it.isNotEmpty() }
        if (current == previous) return null
        // 1.0.16 第三轮：remap 后仍是同一节点（id 从旧变新）→ 不是被删改选，不通知。
        val remapped = remappedPreviousId?.trim()?.takeIf { it.isNotEmpty() }
        if (remapped != null && current == remapped) return null
        val fromName = previousSelectedName?.trim()?.takeIf { it.isNotEmpty() } ?: previous
        val toName = currentSelectedName?.trim()?.takeIf { it.isNotEmpty() }
        val toLabel = toName ?: currentSelectedId?.trim()?.takeIf { it.isNotEmpty() } ?: "无可用节点"
        val logMessage =
            "[BG] $source: selected profile was deleted; selection changed " +
                "from \"$fromName\"($previous) to \"$toLabel\" (${currentSelectedId ?: "null"}, fallback)"
        if (currentSelectedId.isNullOrBlank()) {
            return Notice(
                title = "当前节点已被订阅删除，选中项已清空",
                contentText = "「$fromName」已从订阅中删除，且没有其他可用节点，当前选中项已清空",
                bigText = "后台订阅更新删除了当前选中的节点「$fromName」，且没有其他可用节点，" +
                    "当前选中项已清空；连接不会自动改用其它节点。请到节点列表重新选择。",
                logMessage = logMessage,
            )
        }
        return Notice(
            title = "当前节点已被订阅删除，已切换到其他节点",
            contentText = "「$fromName」已删除，当前节点已切换到「$toLabel」",
            bigText = "后台订阅更新删除了当前选中的节点「$fromName」，已自动切换到「$toLabel」。" +
                "如不希望使用该节点，请到节点列表重新选择。",
            logMessage = logMessage,
        )
    }

    /** 从刷新后的节点快照解析「上一次选中节点是否还在」及当前选中节点名称。 */
    fun resolve(
        source: String,
        previousSelectedId: String?,
        previousSelectedName: String?,
        currentSelectedId: String?,
        profiles: List<ProxyProfile>,
        /** 旧 id → 新 id 的订阅刷新 remap 映射。 */
        idMap: Map<String, String> = emptyMap(),
    ): Notice? {
        val remappedPreviousId = previousSelectedId
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { idMap[it]?.trim()?.takeIf { mapped -> mapped.isNotEmpty() } }
        val previousStillExists = previousSelectedId != null &&
            profiles.any { it.id == previousSelectedId || (remappedPreviousId != null && it.id == remappedPreviousId) }
        val currentName = profiles.firstOrNull { it.id == currentSelectedId }?.name
        return evaluate(
            source = source,
            previousSelectedId = previousSelectedId,
            previousSelectedName = previousSelectedName,
            previousStillExists = previousStillExists,
            currentSelectedId = currentSelectedId,
            currentSelectedName = currentName,
            remappedPreviousId = remappedPreviousId,
        )
    }

    /**
     * 纯逻辑编排（便于 JVM 单测验证「必须通知 + 必须写日志」）：
     * - 命中「被删改选」→ 一定写 WARN 日志；通知开关开启时调用 [notify]；
     * - 通知被用户关闭 → 仍写日志并记一条 skip 日志（不静默）；
     * - 未命中 → 什么都不做，返回 false。
     */
    fun handle(
        source: String,
        previousSelectedId: String?,
        previousSelectedName: String?,
        currentSelectedId: String?,
        profiles: List<ProxyProfile>,
        notificationsEnabled: Boolean,
        log: (level: String, message: String) -> Unit,
        notify: (Notice) -> Unit,
        idMap: Map<String, String> = emptyMap(),
    ): Boolean {
        val notice = resolve(
            source = source,
            previousSelectedId = previousSelectedId,
            previousSelectedName = previousSelectedName,
            currentSelectedId = currentSelectedId,
            profiles = profiles,
            idMap = idMap,
        ) ?: return false
        log("WARN", notice.logMessage)
        if (notificationsEnabled) {
            notify(notice)
        } else {
            log("INFO", "[BG] $source: selection fallback notification skipped (notifications disabled)")
        }
        return true
    }
}
