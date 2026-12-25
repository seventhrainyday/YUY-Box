package com.yuybox.core.backup

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.PrettyJson
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/**
 * 恢复前预览使用的差异摘要。
 *
 * profiles/groups/subscriptions 按 **id** 对比，名称仅用于展示：
 * - 新增/变更使用 incoming 的名称，空名称回退为 id；
 * - 删除使用 current 的名称（空名称回退为 id；[BackupCodec.preview] 的
 *   `currentProfilesResolvedForName=false` 时直接用 id）。
 *
 * 规则按 id 对比并只统计数量；设置按顶层字段对比，变化字段名排序输出。
 * [totalAdded]/[totalRemoved]/[totalChanged] 汇总所有类别，设置的每个变化字段
 * 计为 1 个“变更”，因此只看设置变化时 [isEmpty] 也会是 false。
 */
data class RestoreDiff(
    val profilesAdded: List<String>,
    val profilesRemoved: List<String>,
    val profilesChanged: List<String>,
    val profilesUnchanged: Int,
    val groupsAdded: List<String>,
    val groupsRemoved: List<String>,
    val groupsChanged: List<String>,
    val rulesAdded: Int,
    val rulesRemoved: Int,
    val rulesChanged: Int,
    val subscriptionsAdded: List<String>,
    val subscriptionsRemoved: List<String>,
    val subscriptionsChanged: List<String>,
    val settingsChangedKeys: List<String>,
    val totalAdded: Int,
    val totalRemoved: Int,
    val totalChanged: Int,
) {
    val isEmpty: Boolean
        get() = totalAdded == 0 && totalRemoved == 0 && totalChanged == 0
}

/**
 * 备份文件编解码与恢复差异预览。
 *
 * 文件格式（本实现选择 **包装格式**，不直接输出裸加密信封）：
 *
 * 明文备份：
 * ```json
 * {"format":"yuybox-backup","version":1,"encrypted":false,"payload":{ ...BackupPayload... }}
 * ```
 * 加密备份（`encode` 传入口令时）：
 * ```json
 * {"format":"yuybox-backup","version":1,"encrypted":true,"envelope":{ ...BackupCrypto 信封... }}
 * ```
 * 加密时 `payload` 不会出现在文件中；`envelope` 是 [BackupCrypto.encrypt] 的输出对象，
 * **不会**是转义后的字符串。
 *
 * [decode] 兼容三种输入（便于旧文件/外部工具）：
 * 1. 上述明文包装；
 * 2. 上述加密包装（必须提供口令）；
 * 3. 直接把 [BackupCrypto] 加密信封作为文件内容（必须提供口令）。
 *
 * 不支持 `format` 不是 `yuybox-backup`/`yuybox-backup-envelope`、或包装 `version != 1` 的文件。
 * 空文本、非法 JSON、超过 [MAX_BACKUP_CHARS]（50 MB）的文本在入口直接拒绝。
 *
 * 敏感数据（订阅 URL 令牌、节点 fields、WebDAV 密码等）在本类中不打印、不写日志；
 * 异常消息不包含文件内容。真实的持久化/传输请始终带口令调用 [encode]。
 */
object BackupCodec {
    const val FORMAT = "yuybox-backup"
    const val VERSION = 1
    const val PAYLOAD_SCHEMA = "yuybox-backup-payload"
    const val PAYLOAD_FORMAT_VERSION = 1

    /** 允许解码的最大文本长度（按 UTF-16 char 计），约 50 MB。 */
    const val MAX_BACKUP_CHARS = 50 * 1024 * 1024

    const val INVALID_BACKUP = "INVALID_BACKUP"
    const val BACKUP_TOO_LARGE = "BACKUP_TOO_LARGE"
    const val PASSWORD_REQUIRED = "PASSWORD_REQUIRED"

    /**
     * 编码备份。
     *
     * @param password null → 明文包装；非 null → 加密包装（口令不得为空，否则抛
     * [BackupException] code=`PASSWORD_REQUIRED`）。
     * @param pretty 是否格式化 JSON（默认便于人工检查/差异工具）。
     */
    fun encode(payload: BackupPayload, password: CharArray? = null, pretty: Boolean = true): String {
        val json = if (pretty) PrettyJson else AppJson
        val fields = LinkedHashMap<String, JsonElement>()
        fields["format"] = JsonPrimitive(FORMAT)
        fields["version"] = JsonPrimitive(VERSION)
        fields["encrypted"] = JsonPrimitive(password != null)
        if (password == null) {
            fields["payload"] = json.encodeToJsonElement(BackupPayload.serializer(), payload)
        } else {
            // 这是唯一把载荷 JSON 交给加密器的位置；加密后只保留密文信封。
            val payloadJson = json.encodeToString(BackupPayload.serializer(), payload)
            fields["envelope"] = json.parseToJsonElement(BackupCrypto.encrypt(payloadJson, password))
        }
        return json.encodeToString(JsonObject.serializer(), JsonObject(fields))
    }

    /**
     * 解码备份文本。加密备份必须提供非空 [password]（口令错抛
     * [BackupException] code=`BAD_PASSWORD_OR_TAMPERED`）。
     *
     * @throws BackupException `INVALID_BACKUP`（格式/版本/JSON/载荷非法）、
     * `BACKUP_TOO_LARGE`、`PASSWORD_REQUIRED`，以及 [BackupCrypto.decrypt] 的错误码。
     */
    fun decode(text: String, password: CharArray? = null): BackupPayload {
        if (text.length > MAX_BACKUP_CHARS) {
            throw BackupException(
                BACKUP_TOO_LARGE,
                "Backup text is too large (limit: 50 MB).",
            )
        }
        if (text.isBlank()) {
            throw invalidBackup("Backup text is empty.")
        }
        val root = try {
            AppJson.parseToJsonElement(text.removePrefix("\uFEFF"))
        } catch (e: SerializationException) {
            throw invalidBackup("Backup is not valid JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw invalidBackup("Backup is not valid JSON.", e)
        }
        val obj = root as? JsonObject ?: throw invalidBackup("Backup must be a JSON object.")
        val format = obj.stringOrNull("format") ?: throw invalidBackup("Backup format is missing or invalid.")
        return when (format) {
            FORMAT -> decodeWrapper(obj, password)
            BackupCrypto.ENVELOPE_FORMAT -> decodeRawEnvelope(obj, password)
            else -> throw invalidBackup("Unsupported backup format.")
        }
    }

    /**
     * 计算恢复差异（不修改任何输入，也不写入）。
     *
     * 排序保持稳定：名称列表按 (展示名, id) 自然升序；[RestoreDiff.settingsChangedKeys]
     * 按字段名升序。用全量字段相等性判断 changed（仅名称相同但其他字段不同仍算 changed）。
     *
     * @param currentProfilesResolvedForName 为 false 时，删除的节点以 id 展示
     * （适用于当前节点名称尚未解析/不可用的场景）；默认 true 使用 current.name。
     */
    fun preview(
        current: BackupPayload,
        incoming: BackupPayload,
        currentProfilesResolvedForName: Boolean = true,
    ): RestoreDiff {
        val profiles = diffNamed(
            current = current.profiles,
            incoming = incoming.profiles,
            idOf = { it.id },
            currentName = { if (currentProfilesResolvedForName) it.name else "" },
            incomingName = { it.name },
        )
        val groups = diffNamed(
            current = current.groups,
            incoming = incoming.groups,
            idOf = { it.id },
            currentName = { it.name },
            incomingName = { it.name },
        )
        val subscriptions = diffNamed(
            current = current.subscriptions,
            incoming = incoming.subscriptions,
            idOf = { it.id },
            currentName = { it.name },
            incomingName = { it.name },
        )
        val rules = countDiff(
            current = current.rules,
            incoming = incoming.rules,
            idOf = { it.id },
        )
        val settingsChangedKeys = diffSettings(current.settings, incoming.settings)

        val rulesAdded = rules.first
        val rulesRemoved = rules.second
        val rulesChanged = rules.third

        return RestoreDiff(
            profilesAdded = profiles.added,
            profilesRemoved = profiles.removed,
            profilesChanged = profiles.changed,
            profilesUnchanged = profiles.unchanged,
            groupsAdded = groups.added,
            groupsRemoved = groups.removed,
            groupsChanged = groups.changed,
            rulesAdded = rulesAdded,
            rulesRemoved = rulesRemoved,
            rulesChanged = rulesChanged,
            subscriptionsAdded = subscriptions.added,
            subscriptionsRemoved = subscriptions.removed,
            subscriptionsChanged = subscriptions.changed,
            settingsChangedKeys = settingsChangedKeys,
            totalAdded = profiles.added.size + groups.added.size + rulesAdded + subscriptions.added.size,
            totalRemoved = profiles.removed.size + groups.removed.size + rulesRemoved + subscriptions.removed.size,
            totalChanged = profiles.changed.size + groups.changed.size + rulesChanged +
                subscriptions.changed.size + settingsChangedKeys.size,
        )
    }

    private fun decodeWrapper(obj: JsonObject, password: CharArray?): BackupPayload {
        val version = obj.intOrNull("version") ?: throw invalidBackup("Backup version is missing or invalid.")
        if (version != VERSION) throw invalidBackup("Unsupported backup version.")
        val encrypted = obj.booleanOrNull("encrypted")
            ?: throw invalidBackup("Backup 'encrypted' flag is missing or invalid.")
        if (!encrypted) {
            val payload = obj["payload"] as? JsonObject
                ?: throw invalidBackup("Plain backup is missing its payload object.")
            return decodePayload(payload)
        }
        val envelope = obj["envelope"] as? JsonObject
            ?: throw invalidBackup("Encrypted backup is missing its envelope object.")
        val pass = requirePassword(password)
        val envelopeJson = AppJson.encodeToString(JsonObject.serializer(), envelope)
        return parsePayloadText(BackupCrypto.decrypt(envelopeJson, pass))
    }

    private fun decodeRawEnvelope(obj: JsonObject, password: CharArray?): BackupPayload {
        val pass = requirePassword(password)
        val envelopeJson = AppJson.encodeToString(JsonObject.serializer(), obj)
        return parsePayloadText(BackupCrypto.decrypt(envelopeJson, pass))
    }

    private fun parsePayloadText(text: String): BackupPayload {
        val element = try {
            AppJson.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw invalidBackup("Backup payload is not valid JSON.", e)
        } catch (e: IllegalArgumentException) {
            throw invalidBackup("Backup payload is not valid JSON.", e)
        }
        val obj = element as? JsonObject ?: throw invalidBackup("Backup payload must be a JSON object.")
        return decodePayload(obj)
    }

    private fun decodePayload(obj: JsonObject): BackupPayload {
        val payload = try {
            AppJson.decodeFromJsonElement(BackupPayload.serializer(), obj)
        } catch (e: SerializationException) {
            throw invalidBackup("Backup payload is invalid.", e)
        } catch (e: IllegalArgumentException) {
            throw invalidBackup("Backup payload is invalid.", e)
        }
        if (payload.schema != PAYLOAD_SCHEMA) {
            throw invalidBackup("Unsupported backup payload schema.")
        }
        if (payload.formatVersion != PAYLOAD_FORMAT_VERSION) {
            throw invalidBackup("Unsupported backup payload version.")
        }
        return payload
    }

    private fun requirePassword(password: CharArray?): CharArray {
        if (password == null || password.isEmpty()) {
            throw BackupException(PASSWORD_REQUIRED, "This backup is encrypted; a password is required.")
        }
        return password
    }

    private fun diffSettings(current: AppSettings, incoming: AppSettings): List<String> {
        val currentElement = AppJson.encodeToJsonElement(AppSettings.serializer(), current)
        val incomingElement = AppJson.encodeToJsonElement(AppSettings.serializer(), incoming)
        val currentObj = currentElement as? JsonObject ?: return emptyList()
        val incomingObj = incomingElement as? JsonObject ?: return emptyList()
        val keys = (currentObj.keys + incomingObj.keys).sorted()
        return keys.filter { currentObj[it] != incomingObj[it] }
    }

    private fun <T> diffNamed(
        current: List<T>,
        incoming: List<T>,
        idOf: (T) -> String,
        currentName: (T) -> String,
        incomingName: (T) -> String,
    ): NamedDiff {
        val currentById = LinkedHashMap<String, T>()
        for (item in current) currentById[idOf(item)] = item
        val incomingById = LinkedHashMap<String, T>()
        for (item in incoming) incomingById[idOf(item)] = item

        val added = ArrayList<Pair<String, String>>()
        val removed = ArrayList<Pair<String, String>>()
        val changed = ArrayList<Pair<String, String>>()
        var unchanged = 0
        for ((id, inc) in incomingById) {
            val cur = currentById[id]
            if (cur == null) {
                added += displayName(incomingName(inc), id) to id
            } else if (cur != inc) {
                changed += displayName(incomingName(inc), id) to id
            } else {
                unchanged++
            }
        }
        for ((id, cur) in currentById) {
            if (!incomingById.containsKey(id)) {
                removed += displayName(currentName(cur), id) to id
            }
        }
        return NamedDiff(
            added = sortedNames(added),
            removed = sortedNames(removed),
            changed = sortedNames(changed),
            unchanged = unchanged,
        )
    }

    private fun <T> countDiff(
        current: List<T>,
        incoming: List<T>,
        idOf: (T) -> String,
    ): Triple<Int, Int, Int> {
        val currentById = current.associateBy(idOf)
        val incomingById = incoming.associateBy(idOf)
        var added = 0
        var removed = 0
        var changed = 0
        for ((id, inc) in incomingById) {
            val cur = currentById[id]
            if (cur == null) {
                added++
            } else if (cur != inc) {
                changed++
            }
        }
        for (id in currentById.keys) {
            if (!incomingById.containsKey(id)) removed++
        }
        return Triple(added, removed, changed)
    }

    private fun displayName(name: String, id: String): String = name.ifBlank { id }

    private fun sortedNames(entries: List<Pair<String, String>>): List<String> =
        entries
            .sortedWith(compareBy<Pair<String, String>> { it.first }.thenBy { it.second })
            .map { it.first }

    private fun JsonObject.stringOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.intOrNull(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.intOrNull
    }

    private fun JsonObject.booleanOrNull(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.booleanOrNull
    }

    private fun invalidBackup(message: String, cause: Throwable? = null): BackupException =
        BackupException(INVALID_BACKUP, message, cause)

    private data class NamedDiff(
        val added: List<String>,
        val removed: List<String>,
        val changed: List<String>,
        val unchanged: Int,
    )
}
