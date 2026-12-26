package com.yuybox.core.config

/**
 * 极简、确定性的 YAML 输出器（仅支持本仓库生成器用到的类型：Map / List / String / Int / Long / Boolean / null）。
 *
 * 安全约定：所有字符串一律用双引号标量输出并转义（\\、\"、\n、\r、\t 与控制字符），
 * 不使用手写拼接，也不依赖 SnakeYAML 的默认输出（默认会输出 !! 标签、非确定性缩进等）。
 * Mihomo 配置里的节点名、密码、UUID、路径、正则都可能包含 YAML 元字符，这里统一转义。
 */
internal object MihomoYaml {
    fun encode(root: Map<String, Any?>): String {
        val sb = StringBuilder()
        writeMap(sb, root, 0)
        return sb.toString()
    }

    private fun quote(value: String): String {
        val sb = StringBuilder(value.length + 2)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\u0000' -> sb.append("\\0")
                else -> {
                    when {
                        ch.code < 0x20 || ch.code == 0x7f -> {
                            sb.append("\\x")
                            sb.append(ch.code.toString(16).padStart(2, '0'))
                        }
                        // YAML 双引号内允许非 ASCII，但 U+0085/U+2028/U+2029 会被部分解析器当作换行。
                        ch == '\u0085' || ch == '\u2028' || ch == '\u2029' -> {
                            sb.append("\\u")
                            sb.append(ch.code.toString(16).padStart(4, '0'))
                        }
                        else -> sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun keyText(key: String): String =
        if (PLAIN_KEY.matches(key) && key.lowercase() !in RESERVED_WORDS) key else quote(key)

    private fun scalar(value: Any?): String = when (value) {
        null -> "null"
        is Boolean -> value.toString()
        is Int, is Long -> value.toString()
        is String -> quote(value)
        else -> quote(value.toString())
    }

    private fun isNested(value: Any?): Boolean = value is Map<*, *> || value is List<*>

    private fun writeMap(sb: StringBuilder, map: Map<String, Any?>, indent: Int) {
        for ((key, value) in map) {
            sb.append(" ".repeat(indent))
            writeEntry(sb, key, value, indent)
        }
    }

    /** 写一行 `key: ...`（调用方已按 [indent] 缩进或已写入列表前缀）。 */
    private fun writeEntry(sb: StringBuilder, key: String, value: Any?, indent: Int) {
        sb.append(keyText(key)).append(':')
        when (value) {
            is Map<*, *> -> {
                if (value.isEmpty()) {
                    sb.append(" {}\n")
                } else {
                    sb.append('\n')
                    @Suppress("UNCHECKED_CAST")
                    writeMap(sb, value as Map<String, Any?>, indent + 2)
                }
            }
            is List<*> -> {
                if (value.isEmpty()) {
                    sb.append(" []\n")
                } else {
                    sb.append('\n')
                    writeList(sb, value, indent + 2)
                }
            }
            else -> sb.append(' ').append(scalar(value)).append('\n')
        }
    }

    private fun writeList(sb: StringBuilder, list: List<*>, indent: Int) {
        for (item in list) {
            sb.append(" ".repeat(indent))
            when (item) {
                is Map<*, *> -> {
                    if (item.isEmpty()) {
                        sb.append("- {}\n")
                        continue
                    }
                    val entries = item.entries.toList()
                    val first = entries.first()
                    sb.append("- ")
                    // 第一个键与 `- ` 同行，其子级按“键列 = indent + 2”缩进。
                    writeEntry(sb, first.key.toString(), first.value, indent + 2)
                    for (entry in entries.drop(1)) {
                        sb.append(" ".repeat(indent + 2))
                        writeEntry(sb, entry.key.toString(), entry.value, indent + 2)
                    }
                }
                is List<*> -> {
                    if (item.isEmpty()) {
                        sb.append("- []\n")
                    } else {
                        sb.append("-\n")
                        writeList(sb, item, indent + 2)
                    }
                }
                else -> {
                    sb.append("- ").append(scalar(item)).append('\n')
                }
            }
        }
    }

    private val PLAIN_KEY = Regex("^[A-Za-z_][A-Za-z0-9_-]*$")
    private val RESERVED_WORDS = setOf("true", "false", "null", "yes", "no", "on", "off", "y", "n")
}
