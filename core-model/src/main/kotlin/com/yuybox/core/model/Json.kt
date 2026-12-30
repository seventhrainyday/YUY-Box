package com.yuybox.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/** 全项目统一 JSON 配置：容错未知字段，避免升级后备份/订阅无法读取。 */
val AppJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    isLenient = false
    prettyPrint = false
}

val PrettyJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
}

/** 旧版会将默认开启写入设置和备份。反序列化的默认版本号不能替代原始记录中的确认标记。 */
fun AppSettings.migrateMixedConsent(stored: JsonObject): AppSettings {
    if ("localMixedConsentVersion" in stored && localMixedConsentVersion >= 1) return this
    return copy(
        localMixedEnabled = false,
        localMixedConsentVersion = 1,
        localMixedMigrationNotice = localMixedEnabled || localMixedMigrationNotice,
    )
}
