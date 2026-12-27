package com.yuybox.app.logging

/** 引擎 start/stop/reload/switch 时序日志：同步落盘，native 调用前先写、返回后写返回值。 */
object EngineTrace {
    fun step(tag: String, step: String, detail: String = "") {
        PersistentLog.append("INFO", "[ENGINE][$tag] $step" + if (detail.isBlank()) "" else " $detail")
    }

    fun error(tag: String, step: String, detail: String = "") {
        PersistentLog.append("ERROR", "[ENGINE][$tag] $step" + if (detail.isBlank()) "" else " $detail")
    }
}
