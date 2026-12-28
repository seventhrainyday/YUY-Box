package com.yuybox.app.service

import com.yuybox.core.config.ConfigFormat
import com.yuybox.core.model.KernelEngine
import kotlinx.serialization.Serializable

/**
 * 写入 files/active/meta.json 的会话元数据，进程重建后用于把内核 tag 映射回节点，
 * 并记录当前生效的内核/格式/版本（运行中切内核依赖这里判断是否换引擎）。
 *
 * 兼容旧文件：新增字段都有默认值，旧 meta.json 缺少 engine/format/version 时解码为
 * SING_BOX / SING_BOX_JSON / ""（[validate] 视为合法旧格式）；但 meta.json 解析失败、
 * 缺少 finalTag 或 engine 与 format 不一致属于损坏，服务端必须明确报错，不得静默回退到
 * 旧 profile_name 或默认配置。
 */
@Serializable
data class ActiveMeta(
    val profileTags: Map<String, String> = emptyMap(),
    val tagProfiles: Map<String, String> = emptyMap(),
    val groupTags: Map<String, String> = emptyMap(),
    val chainHopTags: Map<String, List<String>> = emptyMap(),
    val chainHopProfiles: Map<String, List<String>> = emptyMap(),
    val finalTag: String = "",
    val profileName: String = "",
    /** 通知标题分组名（「[分组] 节点名」）；旧 meta 缺省为空，不影响兼容。 */
    val groupName: String = "",
    val mode: String = "VPN",
    val engine: KernelEngine = KernelEngine.SING_BOX,
    val format: ConfigFormat = ConfigFormat.SING_BOX_JSON,
    val version: String = "",
    /** 用户设置的 IPv6 模式（AUTO/ENABLED/DISABLED/PROXY_ONLY）。 */
    val configuredIpv6Mode: String? = null,
    /** 当前会话实际生效的 IPv6 模式（AUTO 按网络能力解析后的 ENABLED/DISABLED）。 */
    val effectiveIpv6Mode: String? = null,
) {
    companion object {
        /** 旧安装只有 meta.json 无新字段/无 meta 时使用的兜底元数据。 */
        val LEGACY = ActiveMeta()

        /** 按内核格式对应的 active 配置文件名（Xray 与 sing-box 同为 JSON，共用 config.json）。 */
        fun configFileName(format: ConfigFormat): String = "config.${format.extension}"

        /** 内核对应的唯一配置格式。 */
        fun expectedFormat(engine: KernelEngine): ConfigFormat = when (engine) {
            KernelEngine.SING_BOX -> ConfigFormat.SING_BOX_JSON
            KernelEngine.MIHOMO -> ConfigFormat.MIHOMO_YAML
            KernelEngine.XRAY -> ConfigFormat.XRAY_JSON
        }

        /**
         * 校验解码后的 meta 是否自洽；返回错误原因或 null。
         * - finalTag 为空：无法确认当前会话（旧版正常 meta 也一定有 finalTag）；
         * - engine 与 format 不匹配：说明只写了其中一个新字段（缺关键字段）或文件被改写。
         */
        fun validate(meta: ActiveMeta): String? {
            if (meta.finalTag.isBlank()) return "缺少 finalTag，无法确认当前会话"
            val expected = expectedFormat(meta.engine)
            if (meta.format != expected) {
                return "engine=${meta.engine.wire} 与 format=${meta.format.wire} 不一致（应为 ${expected.wire}）"
            }
            return null
        }
    }
}
