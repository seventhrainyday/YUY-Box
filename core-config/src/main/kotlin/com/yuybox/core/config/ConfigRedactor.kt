package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import com.yuybox.core.model.PrettyJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 脱敏工具：
 * - [redactJson] 用于「配置预览」，保留结构但把凭据替换为 ***；
 * - [redactText] 用于日志/导出文本，覆盖 UUID、分享链接、订阅链接、Bearer/Basic 凭据、令牌与长 base64 串。
 *
 * 宁可多打码，不可漏凭据。日志出口（含 PersistentLog 落盘/导出）统一调用 [LogRedactor.redact]，
 * 它直接委托 [ConfigRedactor.redactText]——**只有这一份文本脱敏实现**，不要在别处再写一套正则。
 */
object ConfigRedactor {
    private val SENSITIVE_KEYS = setOf(
        "password", "passwd", "pass", "uuid", "private_key", "private_key_passphrase",
        "pre_shared_key", "public_key", "peer_public_key",
        "auth", "auth_str", "token", "secret", "authorization", "proxy-authorization",
        "cookie", "set-cookie", "plugin_opts", "api_key", "apikey", "access_token",
        "refresh_token", "session", "session_id", "authentication",
        // 1.0.16 第四轮追加审计 (a)：Xray/Sing-box JSON 配置使用 camelCase 键名（publicKey/privateKey/
        // accessToken…），`key.lowercase()` 后不带下划线，旧集合漏脱敏；短名 key 也补齐。
        "key", "publickey", "privatekey", "privatekeypassphrase", "presharedkey",
        "peerpublickey", "authstr", "pluginopts", "accesstoken", "refreshtoken", "sessionid",
    )
    private val SENSITIVE_HEADER_KEYS = setOf(
        "authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "authentication",
        // 1.0.16 第五轮追加审计 (b)：常见自定义鉴权头补齐（X-Auth-Token / X-Access-Token / X-Api-Token…）。
        // isSensitiveKey 也参与判断，`-key`/`-token`/`-secret`/`-session` 结尾的头名一并覆盖。
        "x-auth-token", "x-access-token", "x-session-token", "x-api-token", "api-key",
        "x-goog-api-key", "x-amz-security-token", "x-csrf-token",
    )

    /** headers 对象里的头名：显式敏感头 ∪ 与敏感键名同规则（x-api-key / x-auth-token / token…）。 */
    private fun isSensitiveHeader(lower: String): Boolean =
        lower in SENSITIVE_HEADER_KEYS || isSensitiveKey(lower)

    /**
     * 1.0.16 第四轮追加审计 (a)：JSON 结构脱敏也认带下划线/连字符前缀的变量名
     * （ssh_private_key / my_api_key / auth_token …），不只认整个键名完全相等。
     */
    private fun isSensitiveKey(lower: String): Boolean =
        lower in SENSITIVE_KEYS ||
            SENSITIVE_KEYS.any { key -> lower.endsWith("_$key") || lower.endsWith("-$key") }

    fun redactJson(json: String): String {
        val root = try {
            AppJson.parseToJsonElement(json)
        } catch (t: Throwable) {
            // 非法 JSON 兜底：按文本规则脱敏，至少不会把凭据原样展示。
            return redactText(json)
        }
        return try {
            PrettyJson.encodeToString(JsonElement.serializer(), redactElement(root))
        } catch (t: Throwable) {
            redactText(json)
        }
    }

    private fun redactElement(element: JsonElement, parentKey: String = ""): JsonElement {
        return when (element) {
            is JsonObject -> {
                val out = LinkedHashMap<String, JsonElement>()
                for ((key, value) in element) {
                    val lower = key.lowercase()
                    when {
                        parentKey == "headers" || parentKey == "extra_headers" ->
                            if (isSensitiveHeader(lower)) out[key] = JsonPrimitive("***")
                            else out[key] = redactElement(value, lower)
                        // 1.0.16 #4：Mihomo/Clash 入站的 authentication 是 `user:pass` 列表（可来自订阅/手写配置），
                        // 逐项打码但保留列表结构，避免整段凭据出现在预览/导出里。
                        lower == "authentication" -> out[key] = redactAuthenticationValue(value)
                        isSensitiveKey(lower) -> out[key] = JsonPrimitive("***")
                        else -> out[key] = redactElement(value, lower)
                    }
                }
                JsonObject(out)
            }
            is JsonArray -> JsonArray(element.map { redactElement(it, parentKey) })
            else -> element
        }
    }

    private fun redactAuthenticationValue(value: JsonElement): JsonElement = when (value) {
        is JsonArray -> JsonArray(value.map { JsonPrimitive("***") })
        else -> JsonPrimitive("***")
    }

    private val UUID_REGEX =
        Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
    private val LINK_REGEX = Regex(
        """(?i)\b(ss|ssr|vmess|vless|trojan|hysteria2?|hy2|tuic|anytls|wireguard|wg|socks5?|http|https|ssh|naive\+https|naive\+quic)://[^\s"'<>]+""",
    )
    // 1.0.16 第四轮追加审计 (a)：文本规则的敏感键名必须覆盖下划线/连字符变量名与短名 key
    // （旧版 SubscriptionUpdatePolicy.redactSecrets 覆盖的 token/key/secret/password/passwd/auth/uuid/
    // access_token/apikey/api_key 一个都不能少；LogRedactor→ConfigRedactor 是唯一实现）。
    // 长名在前，避免 `auth` 抢先匹配 `auth_str` 前缀。
    private const val TEXT_SECRET_KEYS =
        "(?:[A-Za-z0-9]+[_-])*(?:" +
            "password|passwd|pass|private[-_]?key[-_]?passphrase|private[-_]?key|" +
            "pre[-_]?shared[-_]?key|peer[-_]?public[-_]?key|public[-_]?key|" +
            "access[-_]?token|refresh[-_]?token|auth[-_]?str|authorization|proxy-authorization|" +
            "set-cookie|cookie|plugin[-_]?opts|session[-_]?id|session|api[-_]?key|apikey|" +
            "uuid|token|secret|auth|key)"
    private val JSON_KV_REGEX = Regex(
        """(?i)(["]?\b(?:$TEXT_SECRET_KEYS)\b["']?[ \t]*[:=][ \t]*)(["'])([^\r\n]*?)\2""",
    )
    // 1.0.16 第五轮追加审计 (b)(c)：冒号形式（HTTP 头/日志）不能整行吃到行尾：
    // - Authorization / Proxy-Authorization 只打码凭据本身（Bearer/Basic 后单 token、裸 token 或引号串），
    //   同行后续字段（X-Api-Key/URL/正常文本）保留；
    // - Cookie / Set-Cookie 未加引号时值可含 `a=b; c=d` 与空格，仍打到行尾；JSON 引号形态只到闭合引号。
    private val AUTH_HEADER_REGEX = Regex(
        """(?i)\b(authorization|proxy-authorization)[ \t]*:[ \t]*("[^"\r\n]*"|'[^'\r\n]*'|(?:bearer|basic)\s+[^\s,;]+|[^\s,;]+)""",
    )
    private val COOKIE_HEADER_REGEX = Regex(
        """(?i)\b(cookie|set-cookie)[ \t]*:[ \t]*("[^"\r\n]*"|'[^'\r\n]*'|[^\r\n]+)""",
    )

    private fun maskHeaderValue(match: MatchResult): String {
        val raw = match.groupValues[2]
        val masked = when {
            raw.startsWith("\"") && raw.endsWith("\"") -> "\"***\""
            raw.startsWith("'") && raw.endsWith("'") -> "'***'"
            else -> "***"
        }
        return "${match.groupValues[1]}: $masked"
    }
    // YAML 配置（Mihomo）的 `password: xxx` / `private-key: xxx` 等冒号键值形式（键名可带引号、可带列表 "- " 前缀）。
    private val YAML_KV_REGEX = Regex(
        """(?mi)^([ \t]*-?[ \t]*["']?(?:$TEXT_SECRET_KEYS)["']?[ \t]*:[ \t]*)(.+)$""",
    )
    // 1.0.16 第四轮追加审计 (a)：行中冒号形与等号形的裸参数（旧规则只认行首 YAML 冒号与等号，
    // `WARN upstream password: xxx` 这类行中冒号形态会整段漏出；`key=` / `access_token=` / `api_key=`
    // 等也不在旧 KV 列表里）。键名可带引号，值可为引号串或到空白/& 为止；保留键名与分隔符，只替换值。
    //
    // 1.0.16 第五轮追加审计 (c)：上一轮 N3 的冒号分支 `([^\r\n]+)` 会把行中 `password: xxx` 之后的
    // 整行内容（同行后续字段/正常文本）一起打掉；现在冒号与等号都只打码到该 token/值结束（引号串
    // 到闭合引号，裸值到空白/&），同一行多个 key=value 只替换敏感值，行尾正常内容保持可读。
    private const val KV_VALUE_PATTERN = """["][^"\r\n]*["]|['][^'\r\n]*[']|[^\s"'&]+"""
    private val PARAM_KV_REGEX = Regex(
        """(?i)\b($TEXT_SECRET_KEYS)(?:(["']?[ \t]*=[ \t]*)($KV_VALUE_PATTERN)|(["']?[ \t]*:[ \t]*)($KV_VALUE_PATTERN))""",
    )
    // Reality / WireGuard 裸密钥：单行 32/43/44 字符 base64（含 URL-safe）或 64 位 hex，
    // 出现在 private_key/public_key/peer_public_key/private_key_passphrase 等键后面时由 KV 规则处理；
    // 这里兜底独立出现的 WireGuard/Reality 风格密钥（43+ 字符 base64 且非普通长串）。
    private val BARE_KEY_REGEX = Regex(
        """(?i)\b(?:private[_ -]?key|public[_ -]?key|peer[_ -]?public[_ -]?key|pre[_ -]?shared[_ -]?key|reality[_ -]?(?:private|public)[_ -]?key|short[_ -]?id)\b\s*[:=]\s*([A-Za-z0-9+/=_-]{15,})""",
    )
    private val BEARER_REGEX = Regex("""(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+""")
    // 1.0.16 #7：Basic 凭据（Base64 的 user:pass）。必须与 BEARER 一样先于键值/冒号规则处理，
    // 否则 `authorization=Basic <base64>` 会被 KV 规则先吃成 `authorization=*** <base64>` 而漏出真凭据。
    // 只匹配「基本像 base64 令牌」的串（8 位以上且含数字 / + / =，或大小写混合），
    // 避免把 "Basic authentication needed" 这类普通英文误伤成 `Basic ***`。
    private val BASIC_REGEX = Regex("""(?i:\bbasic)\s+([A-Za-z0-9._~+/=-]{8,})""")
    private val LONG_BLOB_REGEX = Regex("""[A-Za-z0-9+/=_-]{64,}""")
    // 1.0.16 #4：Mihomo/Clash 的 `authentication` 字段（`user:pass` 列表）脱敏：
    // - 内联形式：`authentication: ["user:pass"]`、JSON `"authentication": ["u:p"]`、`authentication = "u:p"`；
    // - 日志行：`authentication=user:pass`；
    // - 键名可带引号，内联数组/对象可跨行（`[^\]]*` 允许换行）。
    private val AUTH_INLINE_REGEX = Regex(
        """(?i)(["']?\bauthentication\b["']?[ \t]*[:=][ \t]*)(\[[^\]]*]|\{[^}\r\n]*}|-[ \t]*[^\r\n]*|"[^"\r\n]*"|'[^'\r\n]*'|[^\s\r\n]+)""",
    )
    // YAML 块列表形式（Mihomo 生成器实际输出的形态）：
    //   authentication:
    //     - "user:pass"
    private val AUTH_YAML_BLOCK_REGEX = Regex(
        """(?mi)^([ \t]*["']?\bauthentication\b["']?[ \t]*:[ \t]*)(\r?\n)((?:[ \t]*-[ \t]*[^\r\n]*(?:\r?\n|$))+)""",
    )
    private val AUTH_YAML_ITEM_REGEX = Regex("""(?m)^([ \t]*-)[^\r\n]*""")

    // ANSI 控制序列：CSI（SGR 颜色 / 256 色 / 嵌套）、OSC（窗口标题 / 超链接）、
    // 其他 ESC 两字节序列，以及 8 位 CSI。只匹配带 ESC（或 8 位 CSI）的序列，
    // 不会改动普通方括号文本（例如 "[31m"）。
    private val ANSI_OSC = Regex("""\u001B\](?:[^\u0007\u001B]|\u001B(?!\\))*(?:\u0007|\u001B\\)""")
    private val ANSI_CSI = Regex("""(?:\u001B\[|\u009B)[0-?]*[ -/]*[@-~]""")
    private val ANSI_ESC = Regex("""\u001B[ -/]*[0-~]""")

    /** 移除 ANSI 转义序列；没有控制字符时原样返回（不触碰中文、换行与普通文本）。 */
    fun stripAnsi(text: String): String {
        if (text.isEmpty()) return text
        if (text.indexOf('\u001B') < 0 && text.indexOf('\u009B') < 0) return text
        var out = ANSI_OSC.replace(text, "")
        out = ANSI_CSI.replace(out, "")
        out = ANSI_ESC.replace(out, "")
        return out.replace("\u001B", "")
    }

    fun redactText(text: String): String {
        if (text.isEmpty()) return text
        // 先移除 ANSI 再脱敏：颜色码夹在凭据键值中间时也要能被后续规则识别；
        // 同时保证所有日志/导出出口都不会把终端彩色码带出去。
        var out = stripAnsi(text)
        out = UUID_REGEX.replace(out, "[REDACTED-UUID]")
        out = LINK_REGEX.replace(out) { match ->
            val full = match.value
            val scheme = full.substringBefore("://")
            "$scheme://[REDACTED]"
        }
        // 1.0.16 #34：Bearer 令牌必须先于键值/冒号规则脱敏。
        // 反例（修复前）：`authorization=Bearer <token>` 先被 KV_REGEX 吃成 `authorization=*** <token>`，
        // 之后 BEARER_REGEX 已看不到 "Bearer"，真 token 原样漏出；`Authorization: Bearer <token>`
        // 在多行/非冒号形式下也同理。现在先整段把 `Bearer <token>` 换成 `Bearer ***`，后续键值规则
        // 再把 `authorization=...` / `Authorization: ...` 的值打到 `***`，不会残留 token。
        out = BEARER_REGEX.replace(out, "Bearer ***")
        // 1.0.16 #7：Basic 凭据同样整段替换为 `Basic ***`（裸形式和 `authorization=Basic ...` 都覆盖）。
        out = BASIC_REGEX.replace(out) { m ->
            val token = m.groupValues[1]
            val looksLikeBase64 = token.any { it.isDigit() || it == '+' || it == '/' || it == '=' } ||
                (token.any { it.isUpperCase() } && token.any { it.isLowerCase() })
            if (looksLikeBase64) "Basic ***" else m.value
        }
        // 1.0.16 #4：authentication 必须在 JSON/键值规则之前整体打码（原值 `user:pass` 里带冒号，
        // 后面的冒号/键值规则会把 `user:pass` 切碎而漏出密码）。块列表与内联数组两种形态都覆盖。
        out = AUTH_YAML_BLOCK_REGEX.replace(out) { m ->
            val masked = AUTH_YAML_ITEM_REGEX.replace(m.groupValues[3]) { item -> item.groupValues[1] + " ***" }
            m.groupValues[1] + m.groupValues[2] + masked
        }
        out = AUTH_INLINE_REGEX.replace(out) { m ->
            val raw = m.groupValues[2]
            val masked = when {
                raw.startsWith("[") -> "[***]"
                raw.startsWith("{") -> "{***}"
                else -> "***"
            }
            m.groupValues[1] + masked
        }
        out = JSON_KV_REGEX.replace(out) { match ->
            val prefix = match.groupValues[1]
            val quote = match.groupValues[2]
            "$prefix$quote***$quote"
        }
        out = AUTH_HEADER_REGEX.replace(out) { maskHeaderValue(it) }
        out = COOKIE_HEADER_REGEX.replace(out) { maskHeaderValue(it) }
        out = YAML_KV_REGEX.replace(out) { m -> "${m.groupValues[1]}***" }
        out = PARAM_KV_REGEX.replace(out) { m ->
            val key = m.groupValues[1]
            val eqSep = m.groupValues[2]
            val isEquals = eqSep.isNotEmpty()
            val sep = if (isEquals) eqSep else m.groupValues[4]
            val value = if (isEquals) m.groupValues[3] else m.groupValues[5]
            // 引号串保留原有引号形态（JSON/文本里的 `"password":"xxx"` → `"password":"***"`），只替换值。
            val quote = when {
                value.startsWith("\"") && value.endsWith("\"") -> "\""
                value.startsWith("'") && value.endsWith("'") -> "'"
                else -> ""
            }
            "$key$sep$quote***$quote"
        }
        out = BARE_KEY_REGEX.replace(out) { m -> m.value.replace(m.groupValues[1], "***") }
        out = LONG_BLOB_REGEX.replace(out, "[REDACTED-BLOB]")
        return out
    }
}

object LogRedactor {
    /** 日志/诊断/通知文本脱敏的唯一入口；实现见 [ConfigRedactor.redactText]。 */
    fun redact(line: String): String = ConfigRedactor.redactText(line)

    /**
     * 1.0.16 第五轮追加审计 (d)：logcat 异常出口统一用这个——只保留异常类名与脱敏后的 message，
     * 绝不输出 stack trace（Throwable 直接传给 Log.e 会把 message/堆栈原样打到 logcat）。
     */
    fun redactThrowable(throwable: Throwable): String {
        val message = throwable.message
        return if (message.isNullOrBlank()) throwable.javaClass.simpleName
        else "${throwable.javaClass.simpleName}: ${redact(message)}"
    }

    /** 日志导出/入口兜底：只移除 ANSI 转义序列，不改动其他文本（脱敏由 [redact] 负责）。 */
    fun stripAnsi(text: String): String = ConfigRedactor.stripAnsi(text)
}
