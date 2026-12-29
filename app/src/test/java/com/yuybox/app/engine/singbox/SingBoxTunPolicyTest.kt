package com.yuybox.app.engine.singbox

import com.yuybox.app.engine.singbox.SingBoxTunPolicy.Check
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 27：sing-box openTun 输入校验：空名单 / autoRoute=false / Android<13 exclude / MTU 不一致 /
 * getDNSMode 异常 / fd 校验一律 error，不静默降级。
 */
class SingBoxTunPolicyTest {
    private val ok = SingBoxTunPolicy.Inputs(
        ipv4AddressCount = 1,
        ipv6AddressCount = 1,
        autoRoute = true,
        requestedExcludeRouteCount = 0,
        sdkInt = 34,
        optionsMtu = 9000,
        settingsMtu = 9000,
    )

    private fun assertError(inputs: SingBoxTunPolicy.Inputs, contains: String) {
        val result = SingBoxTunPolicy.validateBuilderInputs(inputs)
        assertTrue("应返回 Error：$result", result is Check.Error)
        assertTrue(
            "错误信息应包含 '$contains'，实际：${(result as Check.Error).message}",
            result.message.contains(contains),
        )
    }

    @Test
    fun validInputsPass() {
        assertEquals(Check.Ok, SingBoxTunPolicy.validateBuilderInputs(ok))
    }

    @Test
    fun emptyAddressListIsError() {
        assertError(ok.copy(ipv4AddressCount = 0, ipv6AddressCount = 0), "地址名单为空")
        // 只有 IPv4 或只有 IPv6 都可以（IPv6 关闭时常见）
        assertEquals(Check.Ok, SingBoxTunPolicy.validateBuilderInputs(ok.copy(ipv6AddressCount = 0)))
        assertEquals(Check.Ok, SingBoxTunPolicy.validateBuilderInputs(ok.copy(ipv4AddressCount = 0)))
    }

    @Test
    fun autoRouteFalseIsErrorInsteadOfSilentDegrade() {
        assertError(ok.copy(autoRoute = false), "auto_route=true")
    }

    @Test
    fun excludeRouteOnAndroidBelow13IsError() {
        assertError(
            ok.copy(sdkInt = 32, requestedExcludeRouteCount = 2),
            "excludeRoute",
        )
        // Android 13+ 支持 excludeRoute
        assertEquals(Check.Ok, SingBoxTunPolicy.validateBuilderInputs(ok.copy(sdkInt = 33, requestedExcludeRouteCount = 2)))
        // 没有请求 exclude 路由时 Android<13 正常
        assertEquals(Check.Ok, SingBoxTunPolicy.validateBuilderInputs(ok.copy(sdkInt = 32, requestedExcludeRouteCount = 0)))
    }

    @Test
    fun mtuMismatchIsError() {
        assertError(ok.copy(optionsMtu = 1400, settingsMtu = 9000), "MTU 不一致")
        assertEquals(Check.Ok, SingBoxTunPolicy.validateBuilderInputs(ok.copy(optionsMtu = 1400, settingsMtu = 1400)))
    }

    @Test
    fun dnsModeReadExceptionIsErrorNotSilentDefault() {
        assertError(ok.copy(dnsModeError = "invalid argument"), "DNS 模式")
    }

    @Test
    fun failedProtectAbortsOnlyOneDialAndAllowsNextProtectedSocket() {
        val reported = mutableListOf<Boolean>()
        val failure = runCatching {
            SingBoxTunPolicy.requireProtected(42, false) { reported += it.fatal }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException && failure.message.orEmpty().contains("fd=42"))
        SingBoxTunPolicy.requireProtected(43, true) { reported += it.fatal }
        assertEquals(listOf(false), reported)
    }

    @Test
    fun invalidFdIsError() {
        assertTrue(SingBoxTunPolicy.validateFd(0) is Check.Error)
        assertTrue(SingBoxTunPolicy.validateFd(-1) is Check.Error)
        assertEquals(Check.Ok, SingBoxTunPolicy.validateFd(42))
        assertTrue(SingBoxTunPolicy.protectFailedMessage(42).contains("protect(fd=42)"))
    }
}
