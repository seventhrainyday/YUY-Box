package com.yuybox.app.ui.state

import com.yuybox.core.config.ConfigRequest
import com.yuybox.core.config.EngineConfigResult
import com.yuybox.core.config.EngineConfigs
import com.yuybox.core.model.AppSettings
import com.yuybox.core.model.DnsRule
import com.yuybox.core.model.DnsSettings
import com.yuybox.core.model.KernelEngine
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsRuleOrderTest {
    private val dns = DnsSettings(rules = listOf(
        DnsRule("z", value = "first.example.org"),
        DnsRule("m", value = "off.example.org", enabled = false),
        DnsRule("a", value = "second.example.org"),
        DnsRule("b", value = "earlier.example.org", sortOrder = -1),
    ))

    @Test fun tiedRulesKeepInputOrderBeforeAndAfterMovingInTheEditor() {
        assertOrder(dns, listOf("b", "z", "m", "a"))
        val moved = dns.moveRule("z", up = true)
        assertOrder(moved, listOf("z", "b", "m", "a"))
        assertEquals(listOf(0, 1, 2, 3), moved.rules.map { it.sortOrder })
        assertOrder(moved.moveRule("z", up = false), listOf("b", "z", "m", "a"))
        assertSame(dns, dns.moveRule("missing", up = false))
        assertSame(dns, dns.moveRule("b", up = true))
        assertSame(dns, dns.moveRule("a", up = false))
    }

    private fun assertOrder(settings: DnsSettings, ids: List<String>) {
        val displayed = settings.orderedRules()
        assertEquals(ids, displayed.map { it.id })
        val node = ProxyProfile("node", Protocols.SOCKS, "Node", "node.example.org", 443)
        val request = ConfigRequest(listOf(node), emptyList(), emptyList(), node.id,
            AppSettings(selectedProfileId = node.id, dns = settings, bypassCn = false))
        for (engine in KernelEngine.entries) {
            val config = EngineConfigs.generate(request, engine) as EngineConfigResult.Success
            var previous = -1
            for (rule in displayed) {
                val index = config.content.indexOf(rule.value)
                if (rule.enabled) {
                    assertTrue("$engine rule ${rule.id}", index > previous)
                    previous = index
                } else assertFalse(rule.value in config.content)
            }
        }
    }
}
