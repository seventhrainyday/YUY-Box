package com.yuybox.app.root

import com.yuybox.core.config.LogRedactor
import com.yuybox.core.config.root.RootError

/** Privileged output stays in memory until this boundary has redacted it. */
internal object RootCommandDiagnostics {
    private val failure = Regex("ROOT_PROBE_FAILURE step=([a-z0-9_]{1,64}) code=(ROOT_[A-Z0-9_]+) exit=([0-9]{1,3})")
    private val actionName = Regex("[a-z_]{1,32}")
    private val ipv4 = Regex("(?<![A-Za-z0-9_])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]{1,5})?")
    private val ipv6 = Regex("(?<![A-Za-z0-9_])\\[?(?:[0-9A-Fa-f]{0,4}:){2,}[0-9A-Fa-f:.]*(?:%[A-Za-z0-9_.-]+)?\\]?(?::[0-9]{1,5})?")
    private val privatePath = Regex("/data/(?:app|user(?:_de)?/[0-9]+|data)/[^\\s'\":]+")
    private val operationalAddresses = setOf("127.0.0.1", "0.0.0.0", "172.19.0.1", "172.19.0.2")
    private val invisible = setOf(Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt())
    private const val MAX_LINES = 48
    private const val MAX_LINE = 1024

    // Accept only the fixed stdout protocol, never arbitrary stderr or interface addresses.
    private val localBypassNotice = Regex("ROOT_LOCAL_BYPASS_FALLBACK family=(iptables|ip6tables) table=(filter|mangle|nat) strategy=interface_addresses")
    private val selectedRuleNotice = Regex("ROOT_RULE_SELECTED mark=([0-9]{1,10}) connmark=([0-9]{1,10}) table=([0-9]{1,10}) priority=([0-9]{1,5}) fallback_priority=([0-9]{1,5})")
    private val recoveredRuleNotice = Regex("ROOT_RULE_RECOVERED source=(journal|signature)")
    private val avoidedRuleNotice = Regex("ROOT_RULE_AVOIDED kind=(mark|connmark|priority|table) value=([0-9]{1,10})")

    fun notices(result: RootResult): List<String> = result.output.lineSequence()
        .mapNotNull { line ->
            when {
                localBypassNotice.matches(line) ->
                    "[ROOT] $line：addrtype 不可用，已使用回环、逐个本机接口地址与本地保留目的地址绕过；普通局域网网段继续受管"
                recoveredRuleNotice.matches(line) ->
                    "[ROOT] $line：已确认本 App 残留规则归属，自动清理并重建"
                validSelectedRuleNotice(line) ->
                    "[ROOT] $line：本次会话使用以上共存资源，停止时按记录精确清理"
                validAvoidedRuleNotice(line) ->
                    "[ROOT] $line：该资源已被占用，已自动避让"
                else -> null
            }
        }.distinct().take(24)
        .toList()

    private fun validSelectedRuleNotice(line: String): Boolean {
        val match = selectedRuleNotice.matchEntire(line) ?: return false
        val values = match.groupValues.drop(1).map { it.toLongOrNull() ?: return false }
        val (mark, connmark, table, priority, fallbackPriority) = values
        return mark in 1L..0xffffffffL && (mark and (mark - 1)) == 0L &&
            connmark in 1L..0xffffffffL && table in 1L..0xffffffffL &&
            priority in 1L..32765L && fallbackPriority in 1L..32765L && priority < fallbackPriority
    }

    private fun validAvoidedRuleNotice(line: String): Boolean {
        val value = avoidedRuleNotice.matchEntire(line)?.groupValues?.get(2)?.toLongOrNull() ?: return false
        return value in 1L..0xffffffffL
    }

    class Report(val error: RootError, val lines: List<String>)

    fun report(
        action: String,
        command: String,
        result: RootResult,
        fallback: RootError,
        privatePaths: Map<String, String> = emptyMap(),
    ): Report {
        val safeAction = action.takeIf(actionName::matches) ?: "unknown"
        val headers = result.output.lineSequence().mapNotNull { line ->
            failure.matchEntire(line)?.takeIf { it.groupValues[3].toInt() in 0..255 }
        }.toList()
        // The first failed operation remains the cause even if its cleanup also fails.
        val code = headers.firstOrNull()?.groupValues?.get(2)?.let(::error)
            ?: result.output.lineSequence().mapNotNull(::error).firstOrNull() ?: fallback
        val lines = ArrayList<String>()
        var truncated = false
        fun add(message: String) {
            if (lines.size >= MAX_LINES) { truncated = true; return }
            // Redact a complete field before truncation, so a cut cannot expose half a credential.
            val safe = sanitize(message, privatePaths).replace("\n", "\\n")
            lines.add("[ROOT] " + safe.take(MAX_LINE) + if (safe.length > MAX_LINE) " <truncated>" else "")
        }
        add("ROOT_COMMAND_FAILED action=$safeAction code=${code.name} exit=${result.exitCode}")
        if (headers.isNotEmpty()) {
            var step: String? = null
            val stderr = ArrayList<String>()
            fun flushStderr() {
                // Preserve YAML/header continuation context for the common credential redactor.
                val safe = sanitize(stderr.joinToString("\n"), privatePaths)
                if (stderr.isNotEmpty()) safe.lineSequence().forEach {
                    add("ROOT_PROBE_STDERR step=$step stderr=$it")
                }
                stderr.clear()
            }
            for (line in result.output.lineSequence()) {
                val header = failure.matchEntire(line)
                when {
                    header != null && header.groupValues[3].toInt() in 0..255 -> {
                        flushStderr()
                        step = header.groupValues[1]
                        add("${header.value} action=$safeAction")
                    }
                    step != null && line.startsWith("ROOT_PROBE_COMMAND ") ->
                        add("ROOT_PROBE_COMMAND step=$step command=" + line.removePrefix("ROOT_PROBE_COMMAND "))
                    step != null && line.startsWith("ROOT_PROBE_STDERR ") ->
                        stderr.add(line.removePrefix("ROOT_PROBE_STDERR "))
                }
            }
            flushStderr()
        } else {
            add("ROOT_COMMAND action=$safeAction command=$command")
            val safeOutput = sanitize(result.output, privatePaths)
            if (safeOutput.isNotBlank()) safeOutput.lineSequence().forEach {
                add("ROOT_COMMAND_STDOUT action=$safeAction stdout=$it")
            }
        }
        val safeStderr = sanitize(result.stderr, privatePaths)
        if (safeStderr.isBlank() && headers.isEmpty()) {
            add("ROOT_COMMAND_STDERR action=$safeAction stderr=<empty>")
        } else if (safeStderr.isNotBlank()) {
            safeStderr.lineSequence().forEach { add("ROOT_COMMAND_STDERR action=$safeAction stderr=$it") }
        }
        if (truncated) lines.add("[ROOT] ROOT_COMMAND_DIAGNOSTICS_TRUNCATED action=$safeAction")
        return Report(code, lines)
    }

    private fun error(value: String): RootError? = RootError.entries.firstOrNull { it.name == value }

    private fun sanitize(value: String, paths: Map<String, String>): String {
        // Remove control characters before the common credential redactor sees the text.
        var safe = LogRedactor.stripAnsi(value).filter {
            it == '\n' || it == '\t' || (!it.isISOControl() && Character.getType(it) !in invisible)
        }
        safe = LogRedactor.redact(safe)
        for ((path, replacement) in paths.entries.sortedByDescending { it.key.length }) {
            if (path.isNotEmpty()) safe = safe.replace(path, replacement)
        }
        safe = privatePath.replace(safe, "<private-path>")
        safe = ipv4.replace(safe) {
            if (it.value.substringBefore(':') in operationalAddresses) it.value else "<address>"
        }
        return ipv6.replace(safe, "<address>")
    }
}
