package com.yuybox.app.engine

import com.yuybox.app.engine.mihomo.MihomoSession
import com.yuybox.app.engine.xray.buildXrayTunRequest
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.Ipv6Mode
import com.yuybox.core.model.PerAppVpnMode
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TunFingerprintTest {
    @Test
    fun mtuIpv6AndPerAppChangesAllAlterTunFingerprint() {
        val base = AppSettings()
        val baseMihomo = MihomoSession.buildTunRequest(base)!!.tunFingerprint()
        val baseXray = buildXrayTunRequest(base).tunFingerprint()
        val mtu = base.copy(tunMtu = 1400)
        val ipv6 = base.copy(ipv6Mode = Ipv6Mode.DISABLED)
        val perApp = base.copy(perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf("com.example.app"))
        for (changed in listOf(mtu, ipv6, perApp)) {
            assertNotEquals("Mihomo TUN 参数变化必须改变指纹", baseMihomo, MihomoSession.buildTunRequest(changed)!!.tunFingerprint())
            assertNotEquals("Xray TUN 参数变化必须改变指纹", baseXray, buildXrayTunRequest(changed).tunFingerprint())
        }
    }
}
