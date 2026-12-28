package com.yuybox.core.model

/**
 * 订阅刷新后保留跨表引用：节点 id 由 [SubscriptionIds] 重新生成（确定性 id）时，
 * 把 CHAIN 组 members、分组 defaultMemberId、规则 `profile:<old>`、选中节点以及其他节点的
 * detourProfileId 从旧 id 同步映射到新 id。纯 JVM 函数，便于单测；repository 在落库事务内调用。
 *
 * 注意：`selectedProfileId` 若为 CHAIN 组 id 不能被节点映射覆盖（组 id 不随订阅刷新变化）。
 */
object SubscriptionRemap {
    /**
     * 凭据类字段（密码/UUID/PSK/私钥/username/pluginOpts 等）：上游轮换凭据时节点仍是同一服务器上的
     * 同一节点，不能因为凭据变化就把本地改名/禁用/分组/标签/链组引用/选中/traffic 全丢掉。
     * 连接身份按「协议 + 服务器 + 端口 + 非凭据 fields」判定；凭据字段不参与连接指纹。
     * 1.0.16 第六轮：服务端身份字段（publicKey/peerPublicKey/hostKey）**不是**凭据，见
     * [SERVER_IDENTITY_FIELDS_NORMALIZED]。
     */
    private val CREDENTIAL_FIELDS_NORMALIZED = setOf(
        "password", "passwd", "uuid", "psk", "key", "secret", "token", "auth",
        "obfspassword", "privatekey",
        "presharedkey", "sshprivatekey", "sshprivatekeypassphrase",
        "shortid",
        // 1.0.16 第六轮：username / pluginOpts（v2ray-plugin 等选项里常带 token/密码）也属客户端凭据，
        // 上游轮换后仍应识别为同一节点并迁移本地定制（旧实现把它们算作非凭据，轮换即丢定制）。
        "username", "pluginopts", "passphrase",
    )

    /**
     * 1.0.16 第六轮：服务端身份字段——**不是**客户端凭据，不能按「凭据轮换」静默迁移。
     * Reality publicKey / WireGuard peerPublicKey / SSH hostKey 变化意味着对端身份换了，
     * 上游变化时不得静默继承本地改名/禁用/分组等定制（宁可不迁移，并给出提示）。
     */
    private val SERVER_IDENTITY_FIELDS_NORMALIZED = setOf("publickey", "peerpublickey", "hostkey")

    private fun normalizeFieldKey(key: String): String =
        key.trim().lowercase().replace("_", "").replace("-", "")

    /** 字段键是否属于服务端身份（publicKey / peerPublicKey / hostKey）。 */
    fun isServerIdentityField(key: String): Boolean {
        val normalized = normalizeFieldKey(key)
        return normalized.isNotEmpty() && normalized in SERVER_IDENTITY_FIELDS_NORMALIZED
    }

    /** 字段键是否属于凭据（password/uuid/psk/private_key/key 等，忽略大小写与 `_`/`-`）。 */
    fun isCredentialField(key: String): Boolean {
        val normalized = normalizeFieldKey(key)
        if (normalized.isEmpty()) return false
        // 服务端身份字段先于 endsWith("key") 判定：publicKey/hostKey 不是客户端凭据。
        if (normalized in SERVER_IDENTITY_FIELDS_NORMALIZED) return false
        if (normalized in CREDENTIAL_FIELDS_NORMALIZED) return true
        return normalized.contains("password") ||
            normalized.contains("passwd") ||
            normalized.contains("passphrase") ||
            normalized.contains("secret") ||
            normalized.contains("token") ||
            normalized.contains("uuid") ||
            normalized.contains("psk") ||
            normalized.endsWith("key") ||
            normalized == "auth"
    }

    /** 非凭据字段（连接指纹的一部分）。 */
    fun nonCredentialFields(fields: Map<String, String>): Map<String, String> =
        fields.filterKeys { !isCredentialField(it) }

    /**
     * 1.0.16 第六轮：两个节点之间发生变化的服务端身份字段（原始键名）；无变化返回空。
     * 用于刷新后的 warning（[serverIdentityChangeHints]），提示本地定制没有静默继承。
     */
    fun serverIdentityChanges(old: ProxyProfile, new: ProxyProfile): List<String> {
        val keys = (old.fields.keys + new.fields.keys).filter { isServerIdentityField(it) }.sorted()
        return keys.filter { old.fields[it]?.trim() != new.fields[it]?.trim() }
    }

    /** 除服务端身份字段外的连接指纹（协议 + 服务器 + 端口 + 非凭据 fields 去掉服务端身份）是否一致。 */
    fun sameConnectionExceptServerIdentity(a: ProxyProfile, b: ProxyProfile): Boolean {
        fun rest(p: ProxyProfile): Map<String, String> =
            nonCredentialFields(p.fields).filterKeys { !isServerIdentityField(it) }
        return sameEndpoint(a, b) && rest(a) == rest(b)
    }

    /**
     * 1.0.16 第六轮：服务端身份（publicKey/hostKey 等）变化时的提示文案；没有变化返回 null。
     * 服务端身份字段不参与「凭据轮换迁移」，因此这类节点不会继承本地改名/禁用/分组等定制，
     * 必须显式告知用户，不能静默处理。
     */
    fun serverIdentityChangeHint(old: ProxyProfile, new: ProxyProfile): String? {
        val changed = serverIdentityChanges(old, new)
        if (changed.isEmpty()) return null
        val name = old.name.ifBlank { new.name }
        return "节点「$name」的服务端身份（${changed.joinToString("/")}）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
    }

    /**
     * 刷新后对「没有映射到旧节点、但同名同端点且仅服务端身份字段不同」的新节点产出提示，
     * 供 repository 写入 lastReferenceReport（UI 警告/日志）。
     */
    fun serverIdentityChangeHints(
        oldProfiles: List<ProxyProfile>,
        newProfiles: List<ProxyProfile>,
        idMap: Map<String, String>,
    ): List<String> {
        if (oldProfiles.isEmpty() || newProfiles.isEmpty()) return emptyList()
        val mappedNewIds = idMap.values.toSet()
        val hints = ArrayList<String>()
        for (remote in newProfiles) {
            if (remote.id in mappedNewIds) continue
            val old = oldProfiles.firstOrNull { old ->
                idMap[old.id] == null &&
                    old.name.isNotBlank() &&
                    old.name == remote.name &&
                    serverIdentityChanges(old, remote).isNotEmpty() &&
                    sameConnectionExceptServerIdentity(old, remote)
            } ?: continue
            serverIdentityChangeHint(old, remote)?.let { if (it !in hints) hints += it }
        }
        return hints
    }

    /**
     * 计算旧订阅节点 id → 新确定性 id 的映射。1.0.16 第五轮：按分级匹配，凭据轮换仍迁移本地定制。
     * 1. id 相同（内容未变）直接保持；
     * 2. 同名 + 完整连接指纹（协议 + 服务器 + 端口 + 全部 fields）唯一候选 → 映射；
     * 3. 同名 + 非凭据连接指纹（协议 + 服务器 + 端口 + 非凭据 fields）唯一候选 → 映射
     *    （上游轮换 password/uuid/psk 等凭据，名称未变）；
     * 4. 忽略名称 + 完整连接指纹唯一候选 → 映射（旧版 id 首刷 / 上游改名，凭据未变）；
     * 5. 忽略名称 + 非凭据连接指纹唯一候选 → 映射（上游改名且轮换凭据）；
     * 6. 任一阶段有多个候选（改名互换/同名不同服务器/同名重复节点）都宁可跳过不映射，避免错配。
     *    连接指纹不含凭据，但仍含协议 + 服务器 + 端口 + 非凭据 fields：同名不同服务器、改名互换
     *    （非凭据字段不同）仍然不会误配。
     * 7. 1.0.16 第六轮：同一非凭据连接指纹在同端点存在多个节点（彼此只靠凭据区分）时，
     *    第 3/5 阶段（按名称 + 非凭据指纹）不再可用——上游把两个节点改名互换会串配本地定制；
     *    此时宁可整批不迁移（凭据未变时仍由「完整连接指纹」阶段按凭据精确映射）。
     * 8. 1.0.16 第六轮：username / pluginOpts 计入凭据轮换字段；publicKey/peerPublicKey/hostKey
     *    是服务端身份（不是凭证），上游变化不走凭据迁移并产出提示（见 [serverIdentityChangeHints]）。
     */
    fun buildProfileIdMap(oldProfiles: List<ProxyProfile>, newProfiles: List<ProxyProfile>): Map<String, String> {
        if (oldProfiles.isEmpty() || newProfiles.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        val newById = newProfiles.associateBy { it.id }
        val claimedNewIds = HashSet<String>()
        var pending = ArrayList<ProxyProfile>()
        for (old in oldProfiles) {
            val same = newById[old.id]
            if (same != null) {
                result[old.id] = same.id
                claimedNewIds += same.id
            } else {
                pending += old
            }
        }
        val remainingNew = newProfiles.filter { it.id !in claimedNewIds }.toMutableList()

        // 1.0.16 第六轮：非凭据连接指纹（协议 + 服务器 + 端口 + 非凭据 fields）在同一端点出现多个节点时，
        // 这些节点仅靠凭据区分（例如两个同端点只差 UUID 的节点）。此时「按名称 + 非凭据指纹」无法判断
        // 谁是谁：上游把两个节点改名互换后会串配彼此的本地定制（改名/分组/禁用都挂错节点）。
        // 规则：该指纹两侧任一存在多个候选 → 本阶段不迁移（宁可不迁移，也绝不串配）。
        val oldFingerprintCounts = oldProfiles.groupingBy { nonCredentialFingerprintKey(it) }.eachCount()
        val newFingerprintCounts = newProfiles.groupingBy { nonCredentialFingerprintKey(it) }.eachCount()
        fun credentialOnlyAmbiguous(old: ProxyProfile): Boolean {
            val key = nonCredentialFingerprintKey(old)
            return (oldFingerprintCounts[key] ?: 0) > 1 || (newFingerprintCounts[key] ?: 0) > 1
        }

        fun claimUnique(
            olds: List<ProxyProfile>,
            matches: (old: ProxyProfile, new: ProxyProfile) -> Boolean,
        ): ArrayList<ProxyProfile> {
            val still = ArrayList<ProxyProfile>()
            // 先算本阶段每个旧节点的候选；只有「旧节点唯一候选且该新节点也只被这一个旧节点匹配」
            // 才迁移，避免多个旧节点争同一个新节点时按遍历顺序任意认领。
            val candidatesByOld = olds.associateWith { old -> remainingNew.filter { matches(old, it) } }
            val matchCountByNew = HashMap<String, Int>()
            for ((_, candidates) in candidatesByOld) {
                for (candidate in candidates) {
                    matchCountByNew[candidate.id] = (matchCountByNew[candidate.id] ?: 0) + 1
                }
            }
            val claimedInTier = HashSet<String>()
            for (old in olds) {
                val candidates = candidatesByOld[old].orEmpty().filter { it.id !in claimedInTier }
                val chosen = candidates.singleOrNull()
                if (chosen != null && matchCountByNew[chosen.id] == 1) {
                    result[old.id] = chosen.id
                    claimedInTier += chosen.id
                    remainingNew.remove(chosen)
                } else {
                    still += old
                }
            }
            return still
        }

        // 1. 同名 + 完整连接指纹（1.0.16 第四轮：避免改名互换/撞名错配到另一个节点）。
        pending = claimUnique(pending) { old, new ->
            new.name == old.name && new.name.isNotBlank() && sameFullConnectionIgnoringName(new, old)
        }
        // 2. 同名 + 非凭据连接指纹（上游轮换密码/UUID/PSK/username/pluginOpts 后仍是同一节点，必须迁移本地定制）。
        //    仅当该非凭据指纹在同端点唯一（两侧都唯一）时可用；同端点双节点仅凭据区分时跳过（见上）。
        pending = claimUnique(pending) { old, new ->
            new.name == old.name && new.name.isNotBlank() && sameConnectionIgnoringName(new, old) &&
                !credentialOnlyAmbiguous(old)
        }
        // 3. 忽略名称 + 完整连接指纹（旧版 id 升级首刷 / 上游改名，凭据未变）。
        pending = claimUnique(pending) { old, new -> sameFullConnectionIgnoringName(new, old) }
        // 4. 忽略名称 + 非凭据连接指纹（上游同时改名并轮换凭据）；仅唯一候选、且非凭据指纹不歧义才迁移。
        pending = claimUnique(pending) { old, new ->
            sameConnectionIgnoringName(new, old) && !credentialOnlyAmbiguous(old)
        }
        // 旧 id 与新 id 相同的条目无需改写，但保留映射以统一处理。
        return result
    }

    private fun sameEndpoint(a: ProxyProfile, b: ProxyProfile): Boolean =
        a.type.trim().lowercase() == b.type.trim().lowercase() &&
            a.server.trim().lowercase() == b.server.trim().lowercase() &&
            a.port == b.port

    /** 非凭据连接指纹的稳定键（用于判断「同端点仅凭据不同的多节点」歧义）。 */
    private fun nonCredentialFingerprintKey(p: ProxyProfile): String {
        val fields = nonCredentialFields(p.fields).toSortedMap()
            .entries.joinToString("\u0002") { "${it.key}\u0003${it.value}" }
        return "${p.type.trim().lowercase()}\u0001${p.server.trim().lowercase()}\u0001${p.port}\u0001$fields"
    }

    /** 完整连接指纹（含凭据）：协议 + 服务器 + 端口 + 全部 fields，忽略名称（凭据未变时使用）。 */
    fun sameFullConnectionIgnoringName(a: ProxyProfile, b: ProxyProfile): Boolean =
        sameEndpoint(a, b) && a.fields == b.fields

    /**
     * 连接指纹（不含凭据）：协议 + 服务器 + 端口 + 非凭据 fields，忽略名称与 password/uuid/psk 等凭据。
     * 1.0.16 第五轮：订阅轮换凭据后仍识别为同一节点并迁移本地定制（改名/禁用/分组/标签/链组引用/选中/traffic）。
     */
    fun sameConnectionIgnoringName(a: ProxyProfile, b: ProxyProfile): Boolean =
        sameEndpoint(a, b) && nonCredentialFields(a.fields) == nonCredentialFields(b.fields)

    /** [sameConnectionIgnoringName] 的显式别名（连接指纹不含凭据）。 */
    fun sameConnectionIgnoringNameAndCredentials(a: ProxyProfile, b: ProxyProfile): Boolean =
        sameConnectionIgnoringName(a, b)

    /**
     * 通过旧 id 映射 CHAIN 组的 members（保留 `profile:` / `group:` 前缀；组引用不变），
     * 并同步重映射各组的 defaultMemberId（SELECTOR / URL_TEST 的默认成员，见 [remapGroupDefaults]）。
     */
    fun remapChainGroups(groups: List<ProxyGroup>, idMap: Map<String, String>): List<ProxyGroup> {
        if (idMap.isEmpty()) return groups
        val withMembers = groups.map { group ->
            if (group.type != GroupType.CHAIN) {
                group
            } else {
                val mapped = group.members.map { remapChainMember(it, idMap) }
                if (mapped == group.members) group else group.copy(members = mapped)
            }
        }
        return remapGroupDefaults(withMembers, idMap)
    }

    /**
     * 重映射组上的 defaultMemberId（节点 id → 新 id），避免订阅刷新后默认成员留下悬空旧 id。
     * 未映射的 id 原样保留：节点已消失的情况由 [SubscriptionReferenceCleanup.clean] 清除。
     */
    fun remapGroupDefaults(groups: List<ProxyGroup>, idMap: Map<String, String>): List<ProxyGroup> {
        if (idMap.isEmpty()) return groups
        return groups.map { group ->
            val current = group.defaultMemberId
            val mapped = current?.trim()?.takeIf { it.isNotEmpty() }?.let { idMap[it] }
            if (mapped == null || mapped == current) group else group.copy(defaultMemberId = mapped)
        }
    }

    /** 重映射单个 CHAIN member：`group:` 前缀不动，`profile:` 前缀保留，裸 id 直接替换。 */
    fun remapChainMember(raw: String, idMap: Map<String, String>): String {
        if (idMap.isEmpty()) return raw
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("group:")) return raw
        if (trimmed.startsWith("profile:")) {
            val id = OutboundRefs.profileId(trimmed)
            val mapped = idMap[id] ?: return raw
            return OutboundRefs.profile(mapped)
        }
        val trimmedId = idMap[trimmed] ?: return raw
        return trimmedId
    }

    /** 重映射规则中 `profile:<old>` 出站；`group:` / 内置出站不变。 */
    fun remapRules(rules: List<RouteRule>, idMap: Map<String, String>): List<RouteRule> {
        if (idMap.isEmpty()) return rules
        return rules.map { rule ->
            if (!OutboundRefs.isProfile(rule.outbound)) {
                rule
            } else {
                val oldId = OutboundRefs.profileId(rule.outbound)
                val mapped = idMap[oldId]
                if (mapped == null) rule else rule.copy(outbound = OutboundRefs.profile(mapped))
            }
        }
    }

    /**
     * 选中节点重映射：
     * - 选中项等于旧节点 id 且存在映射 → 新 id；
     * - 选中项是被替换订阅的旧节点但已消失（无映射）→ [fallbackId]（与旧行为一致重置到首个新节点）；
     * - 选中项是 CHAIN 组 id / 其他节点 / 为空 → 保持不变。
     */
    fun remapSelected(
        selectedProfileId: String?,
        idMap: Map<String, String>,
        replacedOldIds: Set<String>,
        fallbackId: String?,
    ): String? {
        if (selectedProfileId == null) return null
        idMap[selectedProfileId]?.let { return it }
        if (selectedProfileId in replacedOldIds) return fallbackId
        return selectedProfileId
    }

    /** 其他节点（手动节点/其他订阅）的 detourProfileId 若指向被替换的旧订阅节点，也同步映射。 */
    fun remapProfileDetours(profiles: List<ProxyProfile>, idMap: Map<String, String>): List<ProxyProfile> {
        if (idMap.isEmpty()) return profiles
        return profiles.map { profile ->
            val oldDetour = profile.detourProfileId
            val mapped = oldDetour?.let { idMap[it] }
            // 1.0.16 第六轮：记录的上游 detour 若指向被替换的旧订阅节点，同步映射（避免「采用上游」指向旧 id）。
            val oldRemoteDetour = profile.lastRemoteDetourId
            val mappedRemoteDetour = oldRemoteDetour?.let { idMap[it] }
            val detourChanged = oldDetour != null && mapped != null && mapped != oldDetour
            val remoteChanged = oldRemoteDetour != null && mappedRemoteDetour != null && mappedRemoteDetour != oldRemoteDetour
            if (!detourChanged && !remoteChanged) {
                profile
            } else {
                profile.copy(
                    detourProfileId = if (detourChanged) mapped else oldDetour,
                    lastRemoteDetourId = if (remoteChanged) mappedRemoteDetour else oldRemoteDetour,
                )
            }
        }
    }
}
