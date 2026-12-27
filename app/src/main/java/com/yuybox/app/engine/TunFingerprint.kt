package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.MihomoSession
import com.yuybox.app.engine.xray.buildXrayTunRequest
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.ServiceMode

/**
 * 供 UI/service 幂等去重使用的 TUN 参数指纹：必须与各引擎 reload 检查的指纹语义一致。
 * 所有建 TUN 时决定的参数（MTU、IPv6、allowBypass、per-app、DNS 策略/fakeIP 等）变化时，
 * hash 必须变化，绝不能被「配置文本相同」静默吞掉。
 */
object TunFingerprint {
    fun of(engine: KernelEngine, settings: AppSettings): String {
        if (settings.serviceMode != ServiceMode.VPN) return "no-tun"
        return when (engine) {
            KernelEngine.MIHOMO -> MihomoSession.buildTunRequest(settings)?.tunFingerprint() ?: "no-tun"
            KernelEngine.XRAY -> buildXrayTunRequest(settings).tunFingerprint()
            KernelEngine.SING_BOX -> singBox(settings)
        }
    }

    /** sing-box 的 TUN 选项来自 libbox 回调，使用所有影响 TUN 的 AppSettings 字段做保守指纹。 */
    fun singBox(settings: AppSettings): String {
        if (settings.serviceMode != ServiceMode.VPN) return "no-tun"
        return listOf(
            settings.serviceMode.name,
            settings.tunMtu.toString(),
            settings.ipv6Mode.name,
            settings.allowBypass.toString(),
            settings.perAppVpnEnabled.toString(),
            settings.perAppVpnMode.name,
            settings.perAppVpnPackages.filter { it.isNotBlank() }.sorted().joinToString(","),
            settings.dns.fakeIp.toString(),
            settings.dns.strategy.name,
        ).joinToString("|")
    }
}
