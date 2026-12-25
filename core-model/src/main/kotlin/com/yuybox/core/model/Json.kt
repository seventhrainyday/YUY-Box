package com.yuybox.core.model

import kotlinx.serialization.json.Json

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
