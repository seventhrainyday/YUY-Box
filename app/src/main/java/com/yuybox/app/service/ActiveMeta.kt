package com.yuybox.app.service

import kotlinx.serialization.Serializable

/** 写入 files/active/meta.json 的会话元数据，进程重建后用于把内核 tag 映射回节点。 */
@Serializable
data class ActiveMeta(
    val profileTags: Map<String, String> = emptyMap(),
    val tagProfiles: Map<String, String> = emptyMap(),
    val finalTag: String = "",
    val profileName: String = "",
    val mode: String = "VPN",
)
