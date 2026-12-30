package com.yuybox.app.service

import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.PerAppVpnMode
import com.yuybox.core.model.RouteRule
import com.yuybox.core.model.RuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppRouteHostTest {
    private val pkg = "com.example.probe"
    private val rule = RouteRule(id = "probe", type = RuleType.PACKAGE, value = pkg, outbound = "direct")
    private val bindings = mapOf(pkg to 10123)

    private fun resolve(settings: AppSettings = AppSettings(), names: List<String> = listOf(pkg)) =
        AppRouteHost.resolve(listOf(rule), settings, 10000, { true }, { bindings.getValue(it) }, { names })

    @Test
    fun usesUniqueReverseLookupAndChecksTheVpnFilter() {
        assertEquals(bindings, resolve().packageUids)
        assertTrue(resolve(names = listOf(pkg, "com.other")).packageUids.isEmpty())
        assertTrue(resolve(names = emptyList()).packageUids.isEmpty())
        val allow = AppSettings(perAppVpnEnabled = true, perAppVpnMode = PerAppVpnMode.ALLOWLIST, perAppVpnPackages = listOf(pkg))
        assertEquals(setOf(10000), resolve(allow).platform.excludedAppUids)
        assertTrue(10123 in resolve(allow.copy(perAppVpnMode = PerAppVpnMode.DENYLIST)).platform.excludedAppUids)
        assertTrue(10123 in resolve(allow.copy(perAppVpnPackages = listOf("com.other"))).platform.excludedAppUids)
    }

    @Test
    fun uidAndPackageResolutionAreIndependentAndPermissionErrorsAreNotGuessed() {
        val result = AppRouteHost.resolve(
            listOf(rule, rule.copy(type = RuleType.UID, value = "10124")), AppSettings(), null,
            { false }, { throw SecurityException() }, { emptyList() },
        )
        assertFalse(result.platform.androidProcessLookupAvailable)
        assertTrue(result.packageUids.isEmpty())
        assertEquals(10124, AppRouteHost.owner(10124, emptyList(), emptyMap())?.userId)
    }

    @Test
    fun packageChangesAndReusedUidsNeverAuthorizeAnotherApp() {
        assertNull(AppRouteHost.owner(-1, listOf(pkg), bindings))
        assertNull(AppRouteHost.owner(10123, emptyList(), bindings))
        assertNull(AppRouteHost.owner(10123, listOf(pkg, "com.other"), bindings))
        assertNull(AppRouteHost.owner(10123, listOf("com.other"), bindings))
        assertNull(AppRouteHost.owner(10124, listOf(pkg), bindings))
        assertEquals(10123, AppRouteHost.owner(10123, listOf(pkg), bindings)?.userId)
        assertEquals(10124, AppRouteHost.owner(10124, listOf("com.other"), bindings)?.userId)
    }
}
