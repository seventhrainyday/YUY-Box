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
     * 1.0.16 第七轮：pluginOpts 不能整个算凭据——它里面既有凭据项（token/password/secret…）也有连接参数
     * （host/mode/path/tls/mux…）。见 [pluginOptsConnectionPart] 与 [nonCredentialFields]：只有纯凭据项
     * 被剔除，连接参数仍参与连接指纹（上游改 host/path/mode 就是换了连接路径，不得静默继承本地定制）。
     */
    private val CREDENTIAL_FIELDS_NORMALIZED = setOf(
        "password", "passwd", "uuid", "psk", "key", "secret", "token", "auth",
        "obfspassword", "privatekey",
        "presharedkey", "sshprivatekey", "sshprivatekeypassphrase",
        "shortid",
        // 1.0.16 第六轮：username / pluginOpts（v2ray-plugin 等选项里常带 token/密码）也属客户端凭据，
        // 上游轮换后仍应识别为同一节点并迁移本地定制（旧实现把它们算作非凭据，轮换即丢定制）。
        // 1.0.16 第七轮：pluginOpts 的「连接参数（host/mode/path…）变化不算凭据轮换」由
        // [nonCredentialFields] + [pluginOptsConnectionPart] 按值细化（键名级 API 仍返回 true）。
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

    /**
     * 1.0.16 第七轮：pluginOpts（SIP003 选项串 `key=value;flag;...`）的细化——
     * 上游对 pluginOpts 的修改并不都是「凭据轮换」：
     * - host / mode / path / tls / mux / obfs-host 等是连接参数，改了就是换了连接路径，必须视为连接变化
     *   （不继承本地定制）；
     * - token / password / secret / key / user 等才是纯凭据，轮换后仍应识别为同一节点并迁移本地定制。
     * 返回去掉纯凭据项后的「连接部分」（排序归一，便于比较）；两侧结果相同才视为同一连接。
     */
    fun pluginOptsConnectionPart(raw: String): String {
        if (raw.isBlank()) return ""
        val parts = raw.split(';', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
        val kept = parts.filterNot { part ->
            val name = part.substringBefore('=').trim().trim('"', '\'')
            pluginOptionIsCredential(name)
        }
        return kept.sorted().joinToString(";")
    }

    /** pluginOpts 里纯凭据类的选项名（决定是否从连接指纹剔除）；其余（host/mode/path/tls…）都算连接参数。 */
    private fun pluginOptionIsCredential(name: String): Boolean {
        val normalized = normalizeFieldKey(name)
        if (normalized.isEmpty()) return false
        if (normalized in PLUGIN_CREDENTIAL_OPTION_NAMES) return true
        return isCredentialField(name)
    }

    /** pluginOpts 中属于纯凭据（轮换不影响连接身份）的选项名（已归一：小写、去 `_`/`-`）。 */
    private val PLUGIN_CREDENTIAL_OPTION_NAMES = setOf(
        "user", "username", "pass", "uid", "apikey", "apikeyid", "clientid",
    )

    /**
     * 非凭据字段（连接指纹的一部分）。1.0.16 第七轮：pluginOpts 只取「连接部分」
     * （[pluginOptsConnectionPart]，纯凭据项剔除）——host/mode/path 变化仍体现在指纹里。
     */
    fun nonCredentialFields(fields: Map<String, String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((key, value) in fields) {
            if (normalizeFieldKey(key) == "pluginopts") {
                // 键名归一（pluginOpts / plugin_opts 视为同一字段），避免仅键名写法不同就判成不同连接。
                out["pluginopts"] = pluginOptsConnectionPart(value)
            } else if (!isCredentialField(key)) {
                out[key] = value
            }
        }
        return out
    }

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
     * 1.0.16 第七轮：上游同时改名 + 换服务端身份时也提示（文案带出新旧名称）。
     */
    fun serverIdentityChangeHint(old: ProxyProfile, new: ProxyProfile): String? {
        val changed = serverIdentityChanges(old, new)
        if (changed.isEmpty()) return null
        val name = old.name.ifBlank { new.name }
        val renamed = old.name.isNotBlank() && new.name.isNotBlank() && old.name != new.name
        val label = if (renamed) "「$name」（上游改名为「${new.name}」）" else "「$name」"
        return "节点${label}的服务端身份（${changed.joinToString("/")}）已变化，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
    }

    /**
     * 刷新后对「没有映射到旧节点、但同端点且仅服务端身份字段不同」的新节点产出提示，
     * 供 repository 写入 lastReferenceReport（UI 警告/日志）。
     * 1.0.16 第七轮：不再要求「同名」——上游同时改名 + 更换 publicKey/hostKey 也必须提示。
     * 1.0.16 第八轮：只有候选唯一时才配对并给单节点提示（含改名提示）；多候选（同端点有多个
     * 旧节点都换了服务端身份 / 同名多候选 / 争抢落败）无法唯一配对时不再静默，也不再只挑
     * 同名那一个——统一产出「无法唯一对应、未继承本地定制」的 warning。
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
            val candidates = oldProfiles.filter { old ->
                idMap[old.id] == null &&
                    serverIdentityChanges(old, remote).isNotEmpty() &&
                    sameConnectionExceptServerIdentity(old, remote)
            }
            if (candidates.isEmpty()) continue
            val old = candidates.singleOrNull()
            if (old != null) {
                serverIdentityChangeHint(old, remote)?.let { if (it !in hints) hints += it }
            } else {
                // 1.0.16 第八轮：多个候选（同端点多个旧节点都换了服务端身份 / 同名多候选 / 争抢落败）
                // 无法唯一确定对应旧节点：即使其中有同名候选，其余候选的本地定制同样不会继承，
                // 不得只提示同名那一个而静默丢掉其他旧节点的定制——统一给「无法唯一对应」warning。
                val names = candidates.map { it.name.ifBlank { it.id } }.distinct().joinToString("、")
                val changed = candidates.flatMap { serverIdentityChanges(it, remote) }.distinct().sorted()
                val fields = changed.ifEmpty { listOf("serverIdentity") }.joinToString("/")
                val label = remote.name.ifBlank { remote.id }
                val hint = "节点「$label」的服务端身份（$fields）已变化，同端点有多个旧候选（$names）" +
                    "无法唯一对应，未继承本地改名/禁用/分组等定制；请确认是否仍是同一服务器"
                if (hint !in hints) hints += hint
            }
        }
        return hints
    }

    /**
     * 1.0.16 第七轮：把「看起来还是同一节点（同端点 + 同非凭据连接指纹）却没能映射」的旧节点报告出来。
     * 典型来源是 [buildProfileIdMap] 的歧义拒绝（同端点多个仅凭据不同的节点 / 多个旧节点争同一新节点）：
     * 此时本地改名/禁用/分组/标签/链组引用等定制不会继承——必须给 warning（repository 写
     * referenceReports → subscription.lastError / UI 警告），不许静默丢。
     * 没有被任何新节点「接住」的旧节点（订阅里确实删掉了）不报。
     */
    fun unmappedSimilarNodeHints(
        oldProfiles: List<ProxyProfile>,
        newProfiles: List<ProxyProfile>,
        idMap: Map<String, String>,
    ): List<String> {
        if (oldProfiles.isEmpty() || newProfiles.isEmpty()) return emptyList()
        val mappedNewIds = idMap.values.toSet()
        val newByFingerprint = newProfiles.groupBy { nonCredentialFingerprintKey(it) }
        val hints = ArrayList<String>()
        for (old in oldProfiles) {
            if (old.id in idMap) continue
            val candidates = newByFingerprint[nonCredentialFingerprintKey(old)].orEmpty()
                .filter { it.id !in mappedNewIds }
            if (candidates.isEmpty()) continue
            val name = old.name.ifBlank { candidates.first().name }
            hints += "节点「$name」的上游节点无法唯一对应（同端点有多个仅凭据不同的候选），" +
                "未继承本地改名/禁用/分组/标签等定制；请在节点列表确认后手动设置"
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
     * 9. 1.0.16 第七轮：pluginOpts 按值细化——只剔除纯凭据项（token/password…），host/mode/path 等
     *    连接参数仍计入连接指纹（见 [pluginOptsConnectionPart]）；因歧义拒绝映射而丢失本地定制时
     *    由 [unmappedSimilarNodeHints] 产出 warning。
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
