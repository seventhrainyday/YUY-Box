package com.yuybox.core.backup

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.Subscription
import kotlinx.serialization.Serializable

/**
 * 备份载荷：节点、分组、规则、订阅与设置的完整快照。
 *
 * 该对象包含敏感数据（节点凭据、订阅 URL、WebDAV 密码等），
 * 序列化结果只能写入本地私有文件或经由 [BackupCrypto] 加密后传输，
 * 不得直接写日志或明文上传。真实备份请使用 [BackupCodec.encode]（支持口令加密）。
 */
@Serializable
data class BackupPayload(
    val schema: String = "yuybox-backup-payload",
    val formatVersion: Int = 1,
    val appVersion: String = "1.0.0",
    val kernelVersion: String = "1.14.11",
    val createdAt: Long = 0L,
    val device: String = "",
    val profiles: List<ProxyProfile> = emptyList(),
    val groups: List<ProxyGroup> = emptyList(),
    val rules: List<RouteRule> = emptyList(),
    val subscriptions: List<Subscription> = emptyList(),
    val settings: AppSettings = AppSettings(),
)
