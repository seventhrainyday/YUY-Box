package com.yuybox.app.engine.xray

import com.yuybox.app.engine.EngineLogLevel

/**
 * Xray access/error 源日志行解析。
 *
 * Xray-core 的 error 文件写的是 `log.GeneralMessage`：Go 日志时间戳后紧跟
 * `[Debug]` / `[Info]` / `[Warning]` / `[Error]`（见 common/log/log.go 与 log/severity.go）。
 * access 文件写的是 `log.AccessMessage`（`from ... accepted ... [in >> out]`），本身没有级别头，
 * 应按 INFO 处理。之前把整个 error 文件默认当 WARN，导致普通 `[Info]` 行也显示为 WARN。
 */
internal object XrayLogParser {
    private val levelHeader = Regex(
        """^\s*(?:\d{4}[/-]\d{1,2}[/-]\d{1,2}[ T]\d{1,2}:\d{1,2}:\d{1,2}(?:\.\d+)?\s+)?\[(Debug|Info|Warning|Warn|Error|Fatal|Panic)\]\s""",
        RegexOption.IGNORE_CASE,
    )

    /** 按日志头映射级别；没有可识别级别头时回退到 [defaultLevel]（access=INFO，error=WARN）。 */
    fun level(line: String, defaultLevel: EngineLogLevel): EngineLogLevel {
        val token = levelHeader.find(line)?.groupValues?.getOrNull(1)?.lowercase() ?: return defaultLevel
        return when (token) {
            "debug" -> EngineLogLevel.DEBUG
            "info" -> EngineLogLevel.INFO
            "warn", "warning" -> EngineLogLevel.WARN
            "error" -> EngineLogLevel.ERROR
            "fatal" -> EngineLogLevel.FATAL
            "panic" -> EngineLogLevel.PANIC
            else -> defaultLevel
        }
    }
}
