package com.yuybox.core.config

import com.yuybox.core.model.KernelEngine

/** Mihomo YAML 配置生成器（C 线实现，替换本桩）。 */
object MihomoConfigGenerator : EngineConfigGenerator {
    override val engine: KernelEngine = KernelEngine.MIHOMO
    override val format: ConfigFormat = ConfigFormat.MIHOMO_YAML

    override fun generate(request: ConfigRequest): EngineConfigResult = EngineConfigResult.Failure(
        engine = engine,
        errors = listOf(
            ConfigMessage(
                code = "ENGINE_NOT_CONFIGURED",
                path = "engine",
                message = "Mihomo 配置生成器尚未接入",
                hint = "更新到包含 Mihomo 内核的版本",
            ),
        ),
    )
}
