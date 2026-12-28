package com.yuybox.core.model

/** 1.0.16 第五轮：存量 LEGACY detour 的一键迁移动作；见 [SubscriptionRefreshPolicy.migrateLegacyDetour]。 */
enum class LegacyDetourAction {
    /**
     * 采用上游：之后刷新跟随订阅下发的 detour（含上游清除）。
     * 1.0.16 第七轮：只有已观察过上游 detour（[ProxyProfile.lastRemoteDetourKnown]）时才立即生效；
     * 从未刷新过订阅时原样返回（不翻来源标记），并用 [SubscriptionRefreshPolicy.followUpstreamBlockedReason]
     * 提示「需先刷新订阅再采用上游」。
     * 1.0.16 第八轮：只看 [ProxyProfile.lastRemoteDetourKnown]，残留的旧
     * [ProxyProfile.lastRemoteDetourId]（known=false）不得当远端值使用。
     */
    FOLLOW_UPSTREAM,
    /** 标记为本地手动：保留当前链目标，刷新不被远端覆盖。 */
    MARK_LOCAL,
    /** 清除链目标：刷新后不复活。 */
    CLEAR,
}

/**
 * 订阅刷新（SubscriptionManager / YuyRepository）的纯逻辑规则，便于单测：
 * - 响应大小上限与 HTTPS→HTTP 重定向降级拦截；
 * - 解析数量骤降阈值（不许用 1 个节点全量替换旧列表）；
 * - 本地定制字段保留（groupId/enabled/tags/engineOverride/改名/detour/sortOrder），只合并远端字段；
 * - 并发更新版本校验（fetch 期间订阅被改动则放弃本次结果）。
 */
object SubscriptionRefreshPolicy {
    /** 单次订阅响应体上限（8 MiB）：超过直接失败并保留旧节点，防止 OOM/恶意超大响应。 */
    const val MAX_RESPONSE_BYTES: Long = 8L * 1024 * 1024

    /** 响应数量骤降阈值：旧节点 >= [COUNT_DROP_MIN_OLD] 且新数量 <= 旧数量 / [COUNT_DROP_DIVISOR] 视为异常。 */
    const val COUNT_DROP_MIN_OLD: Int = 4
    const val COUNT_DROP_DIVISOR: Int = 4

    /** Content-Length 声明值超过上限时的错误；未声明（-1/0）或未超限返回 null。 */
    fun declaredSizeError(contentLength: Long?): String? {
        if (contentLength != null && contentLength > MAX_RESPONSE_BYTES) {
            return "订阅响应过大（${contentLength} 字节，上限 $MAX_RESPONSE_BYTES 字节），已拒绝并保留旧节点"
        }
        return null
    }

    /** 读取过程中超过上限时的错误；未超限返回 null。 */
    fun readSizeError(bytesRead: Long): String? =
        if (bytesRead > MAX_RESPONSE_BYTES) {
            "订阅响应超过 ${MAX_RESPONSE_BYTES} 字节上限，已中止并保留旧节点"
        } else {
            null
        }

    /**
     * 重定向降级拦截：原始订阅是 https 且最终请求落到 http（明文）视为降级，必须拒绝。
     * 同协议重定向（https→https / http→http）与升级（http→https）允许。
     */
    fun isRedirectDowngrade(originalUrl: String, finalUrl: String): Boolean {
        val originalScheme = schemeOf(originalUrl)
        val finalScheme = schemeOf(finalUrl)
        return originalScheme == "https" && finalScheme == "http"
    }

    /** 跨主机重定向（用于日志/提示；不拦截）。 */
    fun isCrossHostRedirect(originalUrl: String, finalUrl: String): Boolean {
        val a = hostOf(originalUrl) ?: return false
        val b = hostOf(finalUrl) ?: return false
        return !a.equals(b, ignoreCase = true)
    }

    private fun schemeOf(url: String): String? =
        runCatching { java.net.URI(url.trim()).scheme?.lowercase() }.getOrNull()

    private fun hostOf(url: String): String? =
        runCatching { java.net.URI(url.trim()).host?.lowercase() }.getOrNull()

    /**
     * 解析数量骤降阈值：新解析数量相对旧数量骤降（可能出现订阅返回错误页/被截断）时拒绝整批替换。
     * - 旧数量 < [COUNT_DROP_MIN_OLD] 时不判定（小订阅允许变化）；
     * - 新数量为 0 由调用方按「解析失败/空内容」处理，这里只处理「解析出 1..N 个但不该全量替换」；
     * - 新数量 <= 旧数量 / 4 时拒绝。
     */
    fun shouldRejectCountDrop(oldCount: Int, newCount: Int): Boolean {
        if (newCount <= 0) return false
        if (oldCount < COUNT_DROP_MIN_OLD) return false
        return newCount * COUNT_DROP_DIVISOR <= oldCount
    }

    fun countDropMessage(oldCount: Int, newCount: Int): String =
        "订阅节点数骤降（旧 $oldCount → 新 $newCount），已拒绝替换并保留旧节点；如确认订阅确实变更，可先删除旧节点后重新添加订阅"

    /**
     * 合并本地定制与远端节点：
     * - 保留本地：name（用户改名/避免 UI 名称跳变）、enabled（用户禁用不复活）、
     *   tags、engineOverride、groupId（远端没有分组时）、sortOrder、createdAt、subscriptionId/source；
     * - 远端优先：type/server/port/fields/unsupportedReason；
     * - detour：按 [ProxyProfile.detourSource] 区分来源（1.0.16 第四轮）：
     *   - [DetourSource.UPSTREAM]（订阅下发）：跟随上游，远端 detour 变化（含上游清除）直接更新；
     *   - [DetourSource.LOCAL]（用户手动设置）：保留本地目标并随 [idMap] 迁移；
     *     目标确实是本次订阅被删的旧节点（[removedIds]）时回落到远端 detour（不留下悬空引用）；
     *     指向手动节点/其他订阅（既不在 [newIds] 也不在 [removedIds]）时原样保留，绝不清除或改写；
     *   - [DetourSource.CLEARED]（用户显式清空）：刷新后保持为空，不复活；
     *   - [DetourSource.LEGACY]（旧数据/无历史）：保守规则——已有本地 detour 沿用 1.0.16 第三轮
     *     的处理（保留了就不被远端覆盖，目标被删才回落远端），没有 detour 才采用远端并转为 UPSTREAM。
     * - 新建节点（old == null）：detour 来自上游 → 标记 UPSTREAM（之后跟随上游更新）。
     */
    fun mergeLocalCustomization(
        remote: ProxyProfile,
        old: ProxyProfile?,
        idMap: Map<String, String> = emptyMap(),
        newIds: Set<String> = emptySet(),
        /** 本次刷新中从该订阅消失的旧节点 id（真正被删除的目标，才允许清除 detour）。 */
        removedIds: Set<String> = emptySet(),
    ): ProxyProfile {
        val remoteDetour = remote.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
        if (old == null) {
            return remote.copy(
                detourProfileId = remoteDetour,
                detourSource = if (remoteDetour != null) DetourSource.UPSTREAM else remote.detourSource,
                // 1.0.16 第六轮：记录本次刷新观察到的上游 detour（含「上游没有 detour」= 已知空值），
                // 编辑页「采用上游」据此即时生效，不必等下一次刷新。
                lastRemoteDetourId = remoteDetour,
                lastRemoteDetourKnown = true,
            )
        }
        val oldDetour = old.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
        val remappedOldDetour = oldDetour?.let { idMap[it] ?: it }
        // 采用远端 detour 后即视为「跟随上游」；远端也没有则保持保守来源。
        val remoteFollowSource = if (remoteDetour != null) DetourSource.UPSTREAM else DetourSource.LEGACY
        val (detour, detourSource) = when (old.detourSource) {
            // 用户显式清空：刷新绝不复活。
            DetourSource.CLEARED -> null to DetourSource.CLEARED
            // 订阅下发：跟随上游（远端变化/清空直接生效）。
            DetourSource.UPSTREAM -> remoteDetour to DetourSource.UPSTREAM
            // 用户手动设置：保留本地目标（随 idMap 迁移）；目标被删才回落远端。
            DetourSource.LOCAL -> when {
                remappedOldDetour == null -> null to DetourSource.LOCAL
                remappedOldDetour in newIds -> remappedOldDetour to DetourSource.LOCAL
                remappedOldDetour in removedIds ->
                    remoteDetour to (if (remoteDetour != null) DetourSource.UPSTREAM else DetourSource.LOCAL)
                // 指向手动节点/其他订阅（非本订阅节点）：原样保留，不得清除或改写。
                else -> remappedOldDetour to DetourSource.LOCAL
            }
            // 旧数据/来源未知：保守——已设置的 detour 保留（目标被删才回落远端），没有才采用远端。
            DetourSource.LEGACY -> when {
                oldDetour == null -> remoteDetour to remoteFollowSource
                remappedOldDetour == null -> remoteDetour to remoteFollowSource
                // 本地 detour 指向本订阅仍存在的节点 → 保留本地设置，远端 detour 不得无条件覆盖。
                remappedOldDetour in newIds -> remappedOldDetour to DetourSource.LEGACY
                // 本地 detour 目标本次确实被删 → 才允许回落到远端 detour（或清空，避免悬空引用）。
                remappedOldDetour in removedIds -> remoteDetour to remoteFollowSource
                // 1.0.16 #5a：指向手动节点/其他订阅（或任何非本订阅节点）→ 原样保留。
                else -> remappedOldDetour to DetourSource.LEGACY
            }
        }
        return remote.copy(
            name = old.name.ifBlank { remote.name },
            enabled = old.enabled,
            groupId = remote.groupId ?: old.groupId,
            tags = if (old.tags.isNotEmpty()) old.tags else remote.tags,
            engineOverride = old.engineOverride ?: remote.engineOverride,
            detourProfileId = detour,
            detourSource = detourSource,
            // 1.0.16 第六轮：最近观察到的上游 detour（已映射到本地 id）。上游清除时这里为空但 known=true。
            lastRemoteDetourId = remoteDetour,
            lastRemoteDetourKnown = true,
            sortOrder = old.sortOrder,
            createdAt = old.createdAt,
            subscriptionId = old.subscriptionId,
            source = old.source,
        )
    }

    /**
     * 1.0.16 第八轮：编辑页「链式代理」下拉框选择（ProfilesScreen）的纯逻辑，便于行为测试：
     * - 重选同一目标（含「保持为空」）→ 草稿原样返回（不得仅打开编辑页点保存就改来源）；
     *   唯一例外：草稿是「采用上游」后的 UPSTREAM + null（上游已清除）时手动选空必须改为
     *   [DetourSource.LOCAL] + null（本地手动选「无」），否则下次刷新上游重新下发 detour 时会复活。
     * - 选了/换了目标 → [DetourSource.LOCAL]（本地手动，刷新保留）；
     * - 手动选空（下拉选空）→ [DetourSource.LOCAL] + detourProfileId=null：
     *   即使草稿当前是 UPSTREAM + 远端目标，手动选空也必须落 LOCAL + null，
     *   [detourSourceAfterUserEdit] 对显式 editedSource=LOCAL + null 返回 LOCAL，
     *   [mergeLocalCustomization] 对 LOCAL + null 永远保持 null——下次刷新不复活。
     */
    fun applyDetourSelection(draft: ProxyProfile, selectedId: String?): ProxyProfile {
        val target = selectedId?.trim()?.takeIf { it.isNotEmpty() }
        if (target == null) {
            // 重选同一目标（含保持为空）不得改来源；唯一例外是 UPSTREAM + null（上游已清除）：
            // 用户手动选空必须落 LOCAL + null，否则下次刷新上游重新下发 detour 时会复活。
            return if (draft.detourProfileId == null && draft.detourSource != DetourSource.UPSTREAM) {
                draft
            } else {
                draft.copy(detourProfileId = null, detourSource = DetourSource.LOCAL)
            }
        }
        if (target == draft.detourProfileId) return draft
        return draft.copy(
            detourProfileId = target,
            detourSource = DetourSource.LOCAL,
        )
    }

    /**
     * 用户在编辑页保存节点后，按编辑前后 detour 的变化更新 [ProxyProfile.detourSource]：
     * - 选了/换了 detour 目标 → [DetourSource.LOCAL]（本地手动，刷新保留）；
     * - 清空 detour → [DetourSource.CLEARED]（用户显式清空，刷新不复活）；
     * - detour 未变 → 保持原来源（不改订阅下发的 UPSTREAM 语义）。
     * - 1.0.16 第五/六轮：用户通过「采用上游 / 标记为本地 / 清除」一键迁移显式改变了来源
     *   （[editedSource] 与 [existingSource] 不同）→ 以用户选择为准（「采用上游」会立即把 detour
     *   改成远端值或上游已清除的空值并置 UPSTREAM）；否则目标改变按上面的规则。
     * - 1.0.16 第七轮：用户手动清空永远优先——保存时即使同一会话里点过「采用上游」（草稿来源
     *   UPSTREAM）也必须落空值 + 非 UPSTREAM 来源，否则下次刷新会被远端 detour 覆盖（复活）。
     * - 1.0.16 第八轮：编辑页下拉选空统一落 [DetourSource.LOCAL] + null（本地手动选「无」）——
     *   显式 editedSource=LOCAL 且 edited=null 时返回 LOCAL，刷新时 LOCAL + null 保持 null 不复活。
     */
    fun detourSourceAfterUserEdit(
        existingDetourId: String?,
        existingSource: DetourSource,
        editedDetourId: String?,
        editedSource: DetourSource? = null,
    ): DetourSource {
        val previous = existingDetourId?.trim()?.takeIf { it.isNotEmpty() }
        val edited = editedDetourId?.trim()?.takeIf { it.isNotEmpty() }
        // 1.0.16 第七轮：用户显式清空（UI 下拉选空 → 草稿来源 CLEARED）优先于一切。
        // 「先点采用上游（草稿 UPSTREAM + 远端目标）再手动清空」这种路径若沿用「显式来源」分支，
        // 会存成 UPSTREAM + null，下次刷新又按上游值复活——必须记 CLEARED。
        if (editedSource == DetourSource.CLEARED && edited == null) return DetourSource.CLEARED
        // 1.0.16 第八轮：UI 下拉选空统一记 LOCAL + null（本地手动「无」），保存时保持 LOCAL。
        if (editedSource == DetourSource.LOCAL && edited == null) return DetourSource.LOCAL
        // 1.0.16 第六轮：编辑页显式改变来源（一键「采用上游 / 标记为本地 / 清除」）优先于目标变化判定。
        // 「采用上游」会立即把 detour 设为远端值（含上游已清除的空值）并置 UPSTREAM，
        // 保存时不得因为「目标变了」又被改回 LOCAL。
        if (editedSource != null && editedSource != existingSource) return editedSource
        if (edited != previous) {
            return if (edited == null) DetourSource.CLEARED else DetourSource.LOCAL
        }
        return existingSource
    }

    /**
     * 1.0.16 第五轮：存量 LEGACY detour 解冻路径（最小可用）。
     * LEGACY 表示旧数据/来源未知，刷新时保守冻结（远端改链不生效）。用户可在编辑页一键迁移：
     * - [LegacyDetourAction.FOLLOW_UPSTREAM]：采用上游（source=UPSTREAM），若已知远端目标则一并采用；
     * - [LegacyDetourAction.MARK_LOCAL]：把当前链目标标记为本地手动（source=LOCAL，刷新保留）；
     * - [LegacyDetourAction.CLEAR]：清除链目标（source=CLEARED，刷新不复活）。
     * - 1.0.16 第七轮：远端 detour 从未观察过（[ProxyProfile.lastRemoteDetourKnown] 为 false，例如升级后
     *   还没刷新过订阅的存量节点）时，「采用上游」**不做任何事**（不翻来源、不改 detour）——
     *   绝不能只翻标记不改目标造成「假生效」；UI 必须先用 [followUpstreamBlockedReason] 提示
     *   「需先刷新订阅再采用上游」。
     * - 1.0.16 第八轮：只信任 [remoteDetourKnown]（= [ProxyProfile.lastRemoteDetourKnown]）。
     *   known=false 时即使 [remoteDetourId]（残留的旧 lastRemoteDetourId）非空也不采用，
     *   过期记录不是上游当前值。
     */
    fun migrateLegacyDetour(
        profile: ProxyProfile,
        action: LegacyDetourAction,
        remoteDetourId: String? = null,
        /**
         * true 表示调用方确定 [remoteDetourId] 就是上游当前值（含 null = 上游已清除）；
         * false（默认）表示远端未知：此时 FOLLOW_UPSTREAM 不生效（原样返回，见 [followUpstreamBlockedReason]），
         * 即便传入了非空的 [remoteDetourId] 也不会被当作远端值。
         */
        remoteDetourKnown: Boolean = false,
    ): ProxyProfile = when (action) {
        LegacyDetourAction.FOLLOW_UPSTREAM -> {
            if (!remoteDetourKnown) {
                // 1.0.16 第七/八轮：远端未知（从未刷新过订阅，或只有过期的 lastRemoteDetourId）→
                // 不翻来源、不改 detour（拒绝假生效），由 UI 提示「需先刷新订阅再采用上游」。
                profile
            } else {
                val remote = remoteDetourId?.trim()?.takeIf { it.isNotEmpty() }
                if (remote != null) {
                    profile.copy(
                        detourProfileId = remote,
                        detourSource = DetourSource.UPSTREAM,
                    )
                } else {
                    // 上游已明确没有 detour：采用上游空值，立即清除本地链目标（不再等刷新）。
                    profile.copy(
                        detourProfileId = null,
                        detourSource = DetourSource.UPSTREAM,
                    )
                }
            }
        }
        LegacyDetourAction.MARK_LOCAL -> profile.copy(detourSource = DetourSource.LOCAL)
        LegacyDetourAction.CLEAR -> profile.copy(detourProfileId = null, detourSource = DetourSource.CLEARED)
    }

    /**
     * 1.0.16 第七轮：「采用上游」现在能否立即生效；从未观察过上游 detour
     * （[ProxyProfile.lastRemoteDetourKnown] 为 false，升级后还没刷新过订阅）时返回给用户看的原因，
     * 已观察过上游 detour（含「上游已清除」= known=true 且 id 为空）时返回 null。
     * 1.0.16 第八轮：只认 [ProxyProfile.lastRemoteDetourKnown]——只有残留的旧 lastRemoteDetourId
     * 但 known=false 不算已知（过期记录不能当远端值）。
     */
    fun followUpstreamBlockedReason(profile: ProxyProfile): String? =
        if (profile.lastRemoteDetourKnown) {
            null
        } else {
            "尚未刷新过该订阅，未知上游的链式代理设置：请先刷新订阅，再点「采用上游」"
        }

    /** 是否需要展示「旧版本地链可迁移」提示。 */
    fun legacyDetourNeedsMigration(profile: ProxyProfile): Boolean =
        profile.detourSource == DetourSource.LEGACY &&
            !profile.detourProfileId.isNullOrBlank()

    /**
     * 刷新时检测：本地 LEGACY detour 仍指向本订阅存在节点，但上游本次下发的 detour 已经不同
     * （含上游已清除 detour；上游改链因 LEGACY 冻结而未生效）→ 返回可迁移提示；否则 null（不打扰）。
     */
    fun legacyDetourMigrationHint(
        old: ProxyProfile,
        remote: ProxyProfile,
        idMap: Map<String, String> = emptyMap(),
        newIds: Set<String> = emptySet(),
    ): String? {
        if (old.detourSource != DetourSource.LEGACY) return null
        val oldDetour = old.detourProfileId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val remappedOld = idMap[oldDetour] ?: oldDetour
        // 本地链指向订阅外手动节点/其他订阅：远端 detour 与本地无关，不提示。
        if (remappedOld !in newIds) return null
        val remoteDetour = remote.detourProfileId?.trim()?.takeIf { it.isNotEmpty() }
        if (remoteDetour == null) {
            // 1.0.16 第六轮：上游已清除 detour（本地 LEGACY 仍有 detour）也要提示可清除/采用上游空值。
            val name = old.name.ifBlank { remote.name }
            return "节点「$name」的上游已清除链式代理，当前仍按旧版本地设置固定；" +
                "可在编辑页选择「采用上游（清除）/ 标记为本地 / 清除」"
        }
        if (remoteDetour == remappedOld) return null
        val name = old.name.ifBlank { remote.name }
        return "节点「$name」的上游链式代理已更新，当前仍按旧版本地设置固定；" +
            "可在编辑页选择「采用上游 / 标记为本地 / 清除」"
    }

    /** fetch 前后用于并发版本校验的快照（URL/ETag/Last-Modified/更新时间）；任一变化说明期间被改动。 */
    data class UpdateToken(
        val url: String,
        val etag: String?,
        val lastModified: String?,
        val lastUpdatedAt: Long,
        val lastAttemptAt: Long,
    ) {
        companion object {
            fun of(subscription: Subscription): UpdateToken = UpdateToken(
                url = subscription.url.trim(),
                etag = subscription.etag,
                lastModified = subscription.lastModified,
                lastUpdatedAt = subscription.lastUpdatedAt,
                lastAttemptAt = subscription.lastAttemptAt,
            )
        }
    }

    /** URL 变化时必须清掉条件请求缓存（旧 ETag/Last-Modified 对新地址无效，可能拿到 304 掩盖）。 */
    fun clearedConditionalCacheOnUrlChange(oldUrl: String, newSubscription: Subscription): Subscription =
        if (oldUrl.trim() != newSubscription.url.trim()) {
            newSubscription.copy(etag = null, lastModified = null)
        } else {
            newSubscription
        }
}

/**
 * 节点消失/删除后的引用清理（纯函数）：事务内扫描规则、链式组 members/defaultMemberId、
 * 其他节点 detour、选中项，改指/移除并产出可报告的文案，避免留下悬空引用导致整条连接无法生成。
 */
object SubscriptionReferenceCleanup {
    data class Result(
        val groups: List<ProxyGroup>,
        val rules: List<RouteRule>,
        val profiles: List<ProxyProfile>,
        val selectedProfileId: String?,
        val selectedChanged: Boolean,
        val reports: List<String>,
    )

    fun clean(
        removedProfileIds: Set<String>,
        groups: List<ProxyGroup>,
        rules: List<RouteRule>,
        profiles: List<ProxyProfile>,
        selectedProfileId: String?,
    ): Result {
        if (removedProfileIds.isEmpty()) {
            return Result(groups, rules, profiles, selectedProfileId, false, emptyList())
        }
        val reports = ArrayList<String>()

        val cleanedGroups = groups.map { group ->
            var updated = group
            if (group.type == GroupType.CHAIN) {
                val kept = group.members.filterNot { raw -> chainMemberProfileId(raw) in removedProfileIds }
                if (kept.size != group.members.size) {
                    val removedCount = group.members.size - kept.size
                    reports += "链式分组「${group.name}」移除了 $removedCount 个已删除节点的跳"
                    updated = updated.copy(members = kept)
                }
            }
            val defaultMember = updated.defaultMemberId?.trim()
            if (!defaultMember.isNullOrEmpty() && defaultMember in removedProfileIds) {
                reports += "分组「${group.name}」的默认成员已删除，已清除默认成员设置"
                updated = updated.copy(defaultMemberId = null)
            }
            updated
        }

        val cleanedRules = rules.map { rule ->
            if (OutboundRefs.isProfile(rule.outbound) && OutboundRefs.profileId(rule.outbound) in removedProfileIds) {
                reports += "规则（${rule.type} ${rule.value.take(24)}）引用的节点已删除，已改指当前节点（proxy）"
                rule.copy(outbound = OutboundRefs.PROXY)
            } else {
                rule
            }
        }

        val cleanedProfiles = profiles.map { profile ->
            val detour = profile.detourProfileId?.trim()
            var updated = profile
            if (!detour.isNullOrEmpty() && detour in removedProfileIds) {
                reports += "节点「${profile.name}」的链式代理目标已删除，已清除该设置"
                updated = updated.copy(detourProfileId = null)
            }
            // 1.0.16 第六轮：上游 detour 记录指向已删除节点时一并清掉，避免「采用上游」指向不存在的节点。
            val remoteDetour = updated.lastRemoteDetourId?.trim()
            if (!remoteDetour.isNullOrEmpty() && remoteDetour in removedProfileIds) {
                updated = updated.copy(lastRemoteDetourId = null)
            }
            updated
        }

        var newSelected = selectedProfileId
        var selectedChanged = false
        if (selectedProfileId != null && selectedProfileId in removedProfileIds) {
            val fallback = cleanedProfiles.firstOrNull { it.enabled && it.id !in removedProfileIds }?.id
                ?: cleanedProfiles.firstOrNull { it.id !in removedProfileIds }?.id
            newSelected = fallback
            selectedChanged = true
            reports += if (fallback == null) {
                "当前选中的节点已删除且没有其他可用节点，已清空选中项"
            } else {
                "当前选中的节点已删除，已切换到「${cleanedProfiles.first { it.id == fallback }.name}」"
            }
        }

        return Result(cleanedGroups, cleanedRules, cleanedProfiles, newSelected, selectedChanged, reports)
    }

    /** 取 CHAIN member 指向的节点 id；`group:` 前缀（组引用）返回 null。 */
    fun chainMemberProfileId(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("group:")) return null
        if (trimmed.startsWith("profile:")) return OutboundRefs.profileId(trimmed)
        return trimmed
    }

    /** 从 CHAIN members 中移除指向 [removedGroupIds] 的组跳（`group:` 前缀或裸组 id）。 */
    fun removeGroupRefs(
        groups: List<ProxyGroup>,
        removedGroupIds: Set<String>,
    ): Pair<List<ProxyGroup>, List<String>> {
        if (removedGroupIds.isEmpty()) return groups to emptyList()
        val reports = ArrayList<String>()
        val updated = groups.map { group ->
            if (group.type != GroupType.CHAIN) return@map group
            val kept = group.members.filterNot { raw ->
                val trimmed = raw.trim()
                val refId = when {
                    trimmed.startsWith("group:") -> OutboundRefs.groupId(trimmed)
                    trimmed.startsWith("profile:") -> null
                    else -> trimmed.takeIf { it in removedGroupIds }
                }
                refId != null && refId in removedGroupIds
            }
            if (kept.size != group.members.size) {
                reports += "链式分组「${group.name}」移除了 ${group.members.size - kept.size} 个已删除分组的跳"
                group.copy(members = kept)
            } else {
                group
            }
        }
        return updated to reports
    }
}
