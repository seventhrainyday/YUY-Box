package com.yuybox.core.config

import com.yuybox.core.model.KernelEngine

/** Xray JSON 配置生成器（D 线实现，替换本桩）。 */
object XrayConfigGenerator : EngineConfigGenerator {
    override val engine: KernelEngine = KernelEngine.XRAY
    override val format: ConfigFormat = ConfigFormat.XRAY_JSON

    override fun generate(request: ConfigRequest): EngineConfigResult = EngineConfigResult.Failure(
        engine = engine,
        errors = listOf(
            ConfigMessage(
                code = "ENGINE_NOT_CONFIGURED",
                path = "engine",
                message = "Xray 配置生成器尚未接入",
                hint = "更新到包含 Xray 内核的版本",
            ),
        ),
    )
}
