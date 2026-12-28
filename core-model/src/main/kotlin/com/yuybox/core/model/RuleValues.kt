package com.yuybox.core.model

/**
 * 路由规则 value 的统一切分、规范化与格式校验（编辑器、EngineValidator、三内核生成器共用）。
 *
 * 约定：
 * - 普通规则按英文逗号/换行/回车切分并 trim；DOMAIN_REGEX 只按换行切分（正则内的逗号如
 *   `a{1,3}` 不能被拆碎），保存时每条正则一行；
 * - 保存时规范化：去重、域名小写、去首尾点（DOMAIN / DOMAIN_SUFFIX）；
 * - DOMAIN_REGEX 只接受 RE2 子集，环视/反向引用/占有量词等直接拒绝并提示。
 */
object RuleValues {
    private val PACKAGE_REGEX = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
    private val DOMAIN_LABEL = Regex("""^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$""")
    private val KEYWORD_REGEX = Regex("""^[A-Za-z0-9._-]+$""")
    private val INBOUND_LABELS = setOf("tun-in", "mixed-in")

    private val RE2_UNSUPPORTED: List<Pair<Regex, String>> = listOf(
        Regex("""\(\?(?:[=!]|<[=!])""") to "RE2 不支持环视（lookahead / lookbehind）",
        Regex("""\(\?>""") to "RE2 不支持原子分组",
        Regex("""\\[1-9]""") to "RE2 不支持反向引用",
        Regex("""\\k<""") to "RE2 不支持命名反向引用",
        Regex("""(?:[*+?]|\{\d+(?:,\d*)?\})\+""") to "RE2 不支持占有量词",
        Regex("""\(\?#""") to "RE2 不支持注释分组",
    )

    /** 按规则类型切分 value；DOMAIN_REGEX 不按逗号拆。 */
    fun split(type: RuleType, raw: String): List<String> =
        if (type == RuleType.DOMAIN_REGEX) {
            raw.split('\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            raw.split(',', '\n', '\r').map { it.trim() }.filter { it.isNotEmpty() }
        }

    /** 保存前规范化：去重 + 域名小写 + 去首尾点；DOMAIN_REGEX 保持一行一条。 */
    fun normalize(type: RuleType, raw: String): String {
        val tokens = split(type, raw).map { normalizeToken(type, it) }.filter { it.isNotEmpty() }.distinct()
        return if (type == RuleType.DOMAIN_REGEX) tokens.joinToString("\n") else tokens.joinToString(", ")
    }

    fun normalizeToken(type: RuleType, token: String): String {
        val t = token.trim()
        return when (type) {
            RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX -> t.lowercase().trimStart('.').trimEnd('.')
            RuleType.DOMAIN_KEYWORD -> t.lowercase().trimEnd('.')
            else -> t
        }
    }

    /** 逐值格式校验：返回错误说明，合法返回 null。 */
    fun formatError(type: RuleType, value: String): String? {
        val v = value.trim()
        if (v.isEmpty()) return "规则值为空"
        return when (type) {
            RuleType.DOMAIN, RuleType.DOMAIN_SUFFIX ->
                if (isValidDomain(v)) null else "域名格式非法（LDH：仅字母/数字/连字符，标签 1..63 位且不能以连字符开头结尾）：$v"
            RuleType.DOMAIN_KEYWORD ->
                if (KEYWORD_REGEX.matches(v)) null else "域名关键词只能包含字母、数字、点与连字符：$v"
            RuleType.DOMAIN_REGEX -> regexError(v)
            RuleType.PACKAGE ->
                if (PACKAGE_REGEX.matches(v)) null else "包名格式非法（示例：com.example.app）：$v"
            RuleType.INBOUND ->
                if (v in INBOUND_LABELS) null else "入站标签只允许 tun-in / mixed-in：$v"
            RuleType.PORT -> portError(v)
            else -> null
        }
    }

    fun isValidDomain(raw: String): Boolean {
        var d = raw.trim()
        if (d.startsWith("*.")) d = d.substring(2)
        if (d.isEmpty() || d.length > 253) return false
        if (d.startsWith('.') || d.endsWith('.')) return false
        val labels = d.split('.')
        return labels.all { it.isNotEmpty() && it.length <= 63 && DOMAIN_LABEL.matches(it) }
    }

    fun portError(token: String): String? {
        val t = token.trim()
        if (t.isEmpty()) return "端口值为空"
        val sep = t.indexOfFirst { it == '-' || it == ':' }
        return if (sep > 0) {
            val start = t.substring(0, sep).trim().toIntOrNull()
            val end = t.substring(sep + 1).trim().toIntOrNull()
            if (start == null || end == null || start !in 1..65535 || end !in 1..65535 || start > end) {
                "端口范围格式非法（1..65535，且起始不大于结束）：$t"
            } else null
        } else {
            val port = t.toIntOrNull()
            if (port == null || port !in 1..65535) "端口必须是 1..65535 的整数：$t" else null
        }
    }

    /** RE2 子集校验：拒绝 RE2 不支持的构造，并做基础语法编译检查。 */
    fun regexError(pattern: String): String? {
        val p = pattern.trim()
        if (p.isEmpty()) return "正则表达式为空"
        for ((regex, message) in RE2_UNSUPPORTED) {
            if (regex.containsMatchIn(p)) return "$message（RE2 子集）：$p"
        }
        return try {
            Regex(p)
            null
        } catch (t: Throwable) {
            "正则表达式非法：$p"
        }
    }
}
