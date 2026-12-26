package com.yuybox.app.service

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import kotlinx.serialization.Serializable

/**
 * 写入 files/active/meta.json 的会话元数据，进程重建后用于把内核 tag 映射回节点，
 * 并记录当前生效的内核/格式/版本（运行中切内核依赖这里判断是否换引擎）。
 *
 * 兼容旧文件：新增字段都有默认值，旧 meta.json 缺少 engine/format/version 时解码为
 * SING_BOX / SING_BOX_JSON / ""；解码整体失败时服务端按 legacy 配置（config.json + sing-box）兜底。
 */
@Serializable
data class ActiveMeta(
    val profileTags: Map<String, String> = emptyMap(),
    val tagProfiles: Map<String, String> = emptyMap(),
    val groupTags: Map<String, String> = emptyMap(),
    val chainHopTags: Map<String, List<String>> = emptyMap(),
    val finalTag: String = "",
    val profileName: String = "",
    val mode: String = "VPN",
    val engine: KernelEngine = KernelEngine.SING_BOX,
    val format: ConfigFormat = ConfigFormat.SING_BOX_JSON,
    val version: String = "",
) {
    companion object {
        /** 旧安装只有 meta.json 无新字段/无 meta 时使用的兜底元数据。 */
        val LEGACY = ActiveMeta()

        /** 按内核格式对应的 active 配置文件名（Xray 与 sing-box 同为 JSON，共用 config.json）。 */
        fun configFileName(format: ConfigFormat): String = "config.${format.extension}"
    }
}
