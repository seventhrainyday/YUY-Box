package com.yuybox.app.ui.state

import java.net.UnknownHostException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteSimulationDnsTest {
    @Test fun offlineSelfCheckLanAndLiteralInputsNeverUseTheResolver() = runBlocking {
        for (mode in listOf(RouteTestMode.OFFLINE, RouteTestMode.SELF_CHECK)) {
            assertTrue(routeDnsAnswers(mode, listOf("web.example")) { throw AssertionError() }.isEmpty())
        }
        val names = listOf("", "router", "printer.local", "nas.lan", "localhost", "home.arpa", "aa.onion",
            "example.internal", "192.0.2.10", "[2001:db8::1]", "https://example.org")
        assertTrue(routeDnsAnswers(RouteTestMode.SYSTEM_DNS, names) { throw AssertionError() }.isEmpty())
    }

    @Test fun explicitLookupNormalizesOnceAndKeepsEveryAddressOrNone() = runBlocking {
        val calls = ConcurrentLinkedQueue<String>()
        val answers = routeDnsAnswers(RouteTestMode.SYSTEM_DNS,
            listOf("Web.Example.", "web.example", "bad.example", "fake.example", "many.example")) { name ->
            calls.add(name)
            when (name) {
                "web.example" -> listOf("192.0.2.10", "2001:db8::2", "192.0.2.10")
                "bad.example" -> throw UnknownHostException()
                "fake.example" -> listOf("192.0.2.10", "198.18.1.2")
                else -> (1..33).map { "192.0.2.$it" }
            }
        }
        assertEquals(4, calls.size)
        assertEquals(listOf("192.0.2.10", "2001:db8::2"), answers.getValue("web.example"))
        for (name in listOf("bad.example", "fake.example", "many.example")) assertTrue(answers.getValue(name).isEmpty())
    }

    @Test fun timeoutYieldsNoAddress() = runBlocking {
        val answers = routeDnsAnswers(RouteTestMode.SYSTEM_DNS, listOf("web.example"), timeoutMs = 10) {
            Thread.sleep(150)
            listOf("192.0.2.10")
        }
        assertTrue(answers.getValue("web.example").isEmpty())
    }
}
