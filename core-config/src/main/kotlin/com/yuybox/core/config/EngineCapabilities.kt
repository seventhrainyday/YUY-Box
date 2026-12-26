package com.yuybox.core.config

import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ProxyProfile
import com.yuybox.core.model.ProxyGroup
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.DnsSettings

/** 功能矩阵支持级别。 */
enum class CapabilityStatus { SUPPORTED, PARTIAL, UNSUPPORTED }

data class Capability(val status: CapabilityStatus, val detail: String = "")

/**
 * 三内核功能矩阵 + 生成前校验（契约，由 E 线填充实现）。
 * 各生成器必须在 build 之前调用 [validate]，把每条不支持组合变成带 path 的 ConfigMessage。
 */
object EngineCapabilities {
    fun protocol(engine: KernelEngine, type: String): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun transport(engine: KernelEngine, type: String, network: String): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun rule(engine: KernelEngine, type: RouteRule): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun dns(engine: KernelEngine, settings: DnsSettings): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun fakeIp(engine: KernelEngine): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun perApp(engine: KernelEngine): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun chain(engine: KernelEngine): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    fun urlTest(engine: KernelEngine): Capability =
        Capability(CapabilityStatus.SUPPORTED)

    /** 逐节点/逐规则生成前校验。必须覆盖当前选择、链式每跳、每条启用规则及其出站。 */
    fun validate(request: ConfigRequest, engine: KernelEngine): List<ConfigMessage> = emptyList()

    fun profile(engine: KernelEngine, profile: ProxyProfile): Capability = protocol(engine, profile.type)

    fun group(engine: KernelEngine, group: ProxyGroup): Capability = Capability(CapabilityStatus.SUPPORTED)
}
