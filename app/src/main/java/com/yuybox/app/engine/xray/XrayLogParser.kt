package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineLogLevel
import com.yuybox.app.logging.NetworkLogClassifier
import com.yuybox.core.config.LogRedactor
import java.util.regex.PatternSyntaxException

/** Compile log annotations independently of singleton initialization; preserve raw logs on failure. */
internal class XrayLogPatterns(compiler: (String, RegexOption) -> Regex = { pattern, option -> Regex(pattern, option) }) {
    val levelHeader: Regex? = try {
        compiler(
            """^\s*(?:\d{4}[/-]\d{1,2}[/-]\d{1,2}[ T]\d{1,2}:\d{1,2}:\d{1,2}(?:\.\d+)?\s+)?\[(Debug|Info|Warning|Warn|Error|Fatal|Panic)\]\s""",
            RegexOption.IGNORE_CASE,
        )
    } catch (_: PatternSyntaxException) {
        null
    }
}

/**
 * Xray access/error 源日志行解析。
 *
 * Xray-core 的 error 文件写的是 `log.GeneralMessage`：Go 日志时间戳后紧跟
 * `[Debug]` / `[Info]` / `[Warning]` / `[Error]`（见 common/log/log.go 与 log/severity.go）。
 * access 文件写的是 `log.AccessMessage`（`from ... accepted ... [in >> out]`），本身没有级别头，
 * 应按 INFO 处理。之前把整个 error 文件默认当 WARN，导致普通 `[Info]` 行也显示为 WARN。
 *
 * 出站失败（`failed to process outbound`）在 Xray 里常以 `[Info]` 打印，但属于需要用户注意的
 * 失败：若映射后的级别低于 WARN（INFO/DEBUG/TRACE），提升为 WARN；WARN/ERROR/FATAL/PANIC
 * 保持原级别。终因精确为本地 proxy/tun reset 的连接结束保留原生级别，避免把客户端
 * 关闭连接当成远端故障。匹配前移除 ANSI 转义，兼容彩色日志。
 */
internal object XrayLogParser {
    private val patterns by lazy { XrayLogPatterns() }

    /** 按日志头映射级别；没有可识别级别头时回退到 [defaultLevel]（access=INFO，error=WARN）。 */
    fun level(line: String, defaultLevel: EngineLogLevel): EngineLogLevel = level(line, defaultLevel, patterns)

    internal fun level(line: String, defaultLevel: EngineLogLevel, patterns: XrayLogPatterns): EngineLogLevel {
        val clean = LogRedactor.stripAnsi(line)
        val token = patterns.levelHeader?.find(clean)?.groupValues?.getOrNull(1)?.lowercase()
        val mapped = when (token) {
            null -> defaultLevel
            "debug" -> EngineLogLevel.DEBUG
            "info" -> EngineLogLevel.INFO
            "warn", "warning" -> EngineLogLevel.WARN
            "error" -> EngineLogLevel.ERROR
            "fatal" -> EngineLogLevel.FATAL
            "panic" -> EngineLogLevel.PANIC
            else -> defaultLevel
        }
        // EngineLogLevel 的 ordinal 越小级别越高（PANIC=0 .. TRACE=6）。
        // 仅提升 INFO/DEBUG/TRACE，绝不把 WARN/ERROR/FATAL/PANIC 降级。
        return if (
            NetworkLogClassifier.isXrayOutboundFailure(clean) &&
            !clean.trimEnd().endsWith("> proxy/tun: connection reset") &&
            mapped.ordinal > EngineLogLevel.WARN.ordinal
        ) {
            EngineLogLevel.WARN
        } else {
            mapped
        }
    }
}
