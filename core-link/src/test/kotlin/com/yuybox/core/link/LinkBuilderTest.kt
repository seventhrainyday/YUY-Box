package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** LinkBuilder 往返测试：解析 -> 生成分享链接 -> 再解析，关键字段不得丢失。 */
class LinkBuilderTest {
    private val uuid = "11111111-2222-3333-4444-555555555555"

    private fun b64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun parse(line: String): ProxyProfile {
        val outcome = LinkParser.parseLink(line)
        assertTrue("expected success for <$line> but was $outcome", outcome is LinkOutcome.Success)
        return (outcome as LinkOutcome.Success).profile
    }

    private fun roundTrip(line: String): Pair<ProxyProfile, ProxyProfile> {
        val original = parse(line)
        val generated = LinkBuilder.toLink(original)
        assertNotNull("toLink returned null for <$line>", generated)
        val reparsed = parse(generated!!)
        return original to reparsed
    }

    @Test
    fun shadowsocksRoundTrip() {
        val line = "ss://${b64Url("aes-256-gcm:test-password")}@198.51.100.10:8388/" +
            "?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dexample.com#SS%20Node"
        val (original, reparsed) = roundTrip(line)
        assertEquals(original.server, reparsed.server)
        assertEquals(original.port, reparsed.port)
        assertEquals(original.name, reparsed.name)
        assertEquals("aes-256-gcm", reparsed.field(FieldKeys.METHOD))
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("obfs-local", reparsed.field(FieldKeys.PLUGIN))
        assertEquals("obfs=http;obfs-host=example.com", reparsed.field(FieldKeys.PLUGIN_OPTS))
        assertEquals(original.fields, reparsed.fields)
    }

    @Test
    fun vmessRoundTrip() {
        val json = """{"v":"2","ps":"中文 节点","add":"example.com","port":"443","id":"$uuid",""" +
            """"aid":"0","scy":"auto","net":"ws","type":"none","host":"example.com",""" +
            """"path":"/ws?ed=2048","tls":"tls","sni":"example.com","alpn":"h2,http/1.1","fp":"chrome"}"""
        val (original, reparsed) = roundTrip("vmess://${b64(json)}")
        assertEquals("中文 节点", reparsed.name)
        assertEquals(original.server, reparsed.server)
        assertEquals(original.port, reparsed.port)
        assertEquals(uuid, reparsed.field(FieldKeys.UUID))
        assertEquals("ws", reparsed.field(FieldKeys.NETWORK))
        assertEquals("example.com", reparsed.field(FieldKeys.HOST))
        assertEquals("/ws?ed=2048", reparsed.field(FieldKeys.PATH))
        assertEquals("true", reparsed.field(FieldKeys.TLS))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("h2,http/1.1", reparsed.field(FieldKeys.ALPN))
        assertEquals("chrome", reparsed.field(FieldKeys.FINGERPRINT))
    }

    @Test
    fun vlessRoundTripKeepsIpv6NameRealityAndTransport() {
        val line = "vless://$uuid@[2001:db8::1]:443?security=reality&sni=example.com&fp=chrome" +
            "&pbk=TEST-PUBLIC-KEY&sid=abcd&spx=%2Fcheck%3Fx%3D1&flow=xtls-rprx-vision&type=ws&host=example.com" +
            "&path=%2Fws%3Fed%3D2048&alpn=h2%2Chttp%2F1.1&allowInsecure=1" +
            "#Special%20%E4%B8%AD%E6%96%87%20%23%26"
        val (original, reparsed) = roundTrip(line)
        val generated = LinkBuilder.toLink(original)!!
        assertTrue(generated.contains("[2001:db8::1]:443"))
        assertEquals("2001:db8::1", reparsed.server)
        assertEquals(443, reparsed.port)
        assertEquals("Special 中文 #&", reparsed.name)
        assertEquals(uuid, reparsed.field(FieldKeys.UUID))
        assertEquals("reality", reparsed.field(FieldKeys.SECURITY))
        assertEquals("true", reparsed.field(FieldKeys.TLS))
        assertEquals("true", reparsed.field(FieldKeys.REALITY))
        assertEquals("TEST-PUBLIC-KEY", reparsed.field(FieldKeys.PUBLIC_KEY))
        assertEquals("abcd", reparsed.field(FieldKeys.SHORT_ID))
        assertEquals("/check?x=1", reparsed.field(FieldKeys.SPIDER_X))
        assertEquals("xtls-rprx-vision", reparsed.field(FieldKeys.FLOW))
        assertEquals("chrome", reparsed.field(FieldKeys.FINGERPRINT))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("h2,http/1.1", reparsed.field(FieldKeys.ALPN))
        assertEquals("ws", reparsed.field(FieldKeys.NETWORK))
        assertEquals("example.com", reparsed.field(FieldKeys.HOST))
        assertEquals("/ws?ed=2048", reparsed.field(FieldKeys.PATH))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
    }

    @Test
    fun vlessRoundTripKeepsXhttpFieldsAndUnsupportedReason() {
        val line = "vless://$uuid@example.com:443?security=tls&type=xhttp&host=example.com" +
            "&path=%2Fxhttp&mode=auto#XHTTP"
        val (_, reparsed) = roundTrip(line)
        assertEquals("xhttp", reparsed.field(FieldKeys.NETWORK))
        assertEquals("example.com", reparsed.field(FieldKeys.HOST))
        assertEquals("/xhttp", reparsed.field(FieldKeys.PATH))
        assertEquals("auto", reparsed.field(FieldKeys.MODE))
        val reason = reparsed.unsupportedReason
        assertNotNull(reason)
        assertTrue(reason!!.contains("XHTTP"))
    }

    @Test
    fun trojanRoundTrip() {
        val line = "trojan://p%3Ass%40word@example.com:443?security=tls&sni=example.com" +
            "&alpn=h2%2Chttp%2F1.1&fp=chrome&type=ws&host=example.com&path=%2Ftrojan" +
            "&allowInsecure=1#Trojan%20Node"
        val (original, reparsed) = roundTrip(line)
        assertEquals("p:ss@word", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("example.com", reparsed.server)
        assertEquals(original.port, reparsed.port)
        assertEquals("Trojan Node", reparsed.name)
        assertEquals("true", reparsed.field(FieldKeys.TLS))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("h2,http/1.1", reparsed.field(FieldKeys.ALPN))
        assertEquals("chrome", reparsed.field(FieldKeys.FINGERPRINT))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
        assertEquals("ws", reparsed.field(FieldKeys.NETWORK))
        assertEquals("example.com", reparsed.field(FieldKeys.HOST))
        assertEquals("/trojan", reparsed.field(FieldKeys.PATH))
    }

    @Test
    fun hysteriaRoundTrip() {
        val line = "hysteria://example.com:443?protocol=udp&auth=test-password&peer=example.com" +
            "&upmbps=10&downmbps=100&obfs=xplus&obfsParam=test-obfs&alpn=h3&insecure=1" +
            "&mport=20000-30000&hopInterval=30s#Hysteria"
        val (_, reparsed) = roundTrip(line)
        assertEquals(Protocols.HYSTERIA, reparsed.type)
        assertEquals("test-password", reparsed.field(FieldKeys.AUTH))
        assertEquals("xplus", reparsed.field(FieldKeys.OBFS))
        assertEquals("test-obfs", reparsed.field(FieldKeys.OBFS_PASSWORD))
        assertEquals("10", reparsed.field(FieldKeys.UP_MBPS))
        assertEquals("100", reparsed.field(FieldKeys.DOWN_MBPS))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
        assertEquals("20000-30000", reparsed.field(FieldKeys.SERVER_PORTS))
        assertEquals("30s", reparsed.field(FieldKeys.HOP_INTERVAL))
        assertEquals("Hysteria", reparsed.name)
    }

    @Test
    fun hysteria2RoundTrip() {
        val line = "hysteria2://test-password@example.com:443?sni=example.com&insecure=1" +
            "&obfs=salamander&obfs-password=test-obfs&up=10&down=100" +
            "&mport=443%2C1000-2000&hopInterval=30s&alpn=h3&fp=chrome#Hysteria2"
        val (_, reparsed) = roundTrip(line)
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
        assertEquals("salamander", reparsed.field(FieldKeys.OBFS))
        assertEquals("test-obfs", reparsed.field(FieldKeys.OBFS_PASSWORD))
        assertEquals("10", reparsed.field(FieldKeys.UP_MBPS))
        assertEquals("100", reparsed.field(FieldKeys.DOWN_MBPS))
        assertEquals("443,1000-2000", reparsed.field(FieldKeys.SERVER_PORTS))
        assertEquals("30s", reparsed.field(FieldKeys.HOP_INTERVAL))
        assertEquals("h3", reparsed.field(FieldKeys.ALPN))
        assertEquals("chrome", reparsed.field(FieldKeys.FINGERPRINT))
        assertEquals("Hysteria2", reparsed.name)
    }

    @Test
    fun tuicRoundTrip() {
        val line = "tuic://$uuid:test-password@example.com:443?congestion_control=bbr" +
            "&udp_relay_mode=native&alpn=h3&sni=example.com&allow_insecure=1" +
            "&zero_rtt_handshake=true#TUIC"
        val (_, reparsed) = roundTrip(line)
        assertEquals(uuid, reparsed.field(FieldKeys.UUID))
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("bbr", reparsed.field(FieldKeys.CONGESTION_CONTROL))
        assertEquals("native", reparsed.field(FieldKeys.UDP_RELAY_MODE))
        assertEquals("true", reparsed.field(FieldKeys.ZERO_RTT))
        assertEquals("h3", reparsed.field(FieldKeys.ALPN))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
    }

    @Test
    fun anytlsRoundTrip() {
        val line = "anytls://test-password@example.com:443?sni=example.com&insecure=1" +
            "&fp=chrome&alpn=h2%2Chttp%2F1.1#AnyTLS"
        val (_, reparsed) = roundTrip(line)
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
        assertEquals("chrome", reparsed.field(FieldKeys.FINGERPRINT))
        assertEquals("h2,http/1.1", reparsed.field(FieldKeys.ALPN))
        assertEquals("AnyTLS", reparsed.name)
    }

    @Test
    fun wireguardRoundTrip() {
        val line = "wireguard://dGVzdC1wcml2YXRlLWtleQ%3D%3D@198.51.100.10:51820" +
            "?publickey=dGVzdC1wdWJsaWMta2V5&address=10.0.0.2%2F32%2Cfd00%3A%3A2%2F128" +
            "&presharedkey=cHNr&mtu=1420&reserved=1%2C2%2C3&keepalive=25#WG%20Node"
        val (original, reparsed) = roundTrip(line)
        assertEquals(original.server, reparsed.server)
        assertEquals(original.port, reparsed.port)
        assertEquals(original.name, reparsed.name)
        assertEquals("dGVzdC1wcml2YXRlLWtleQ==", reparsed.field(FieldKeys.PRIVATE_KEY))
        assertEquals("dGVzdC1wdWJsaWMta2V5", reparsed.field(FieldKeys.PEER_PUBLIC_KEY))
        assertEquals("cHNr", reparsed.field(FieldKeys.PRE_SHARED_KEY))
        assertEquals("10.0.0.2/32,fd00::2/128", reparsed.field(FieldKeys.LOCAL_ADDRESS))
        assertEquals("1420", reparsed.field(FieldKeys.MTU))
        assertEquals("1,2,3", reparsed.field(FieldKeys.RESERVED))
        assertEquals("25", reparsed.field(FieldKeys.PERSISTENT_KEEPALIVE))
    }

    @Test
    fun socksRoundTrip() {
        val line = "socks5://test-user:test-password@example.com:1080#SOCKS%20Node"
        val (_, reparsed) = roundTrip(line)
        assertEquals(Protocols.SOCKS, reparsed.type)
        assertEquals("5", reparsed.field(FieldKeys.SOCKS_VERSION))
        assertEquals("test-user", reparsed.field(FieldKeys.USERNAME))
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("SOCKS Node", reparsed.name)
    }

    @Test
    fun httpRoundTrip() {
        val line = "https://test-user:test-password@example.com:443?sni=example.com&insecure=1" +
            "&path=%2Fcustom#HTTPS%20Proxy"
        val (_, reparsed) = roundTrip(line)
        assertEquals(Protocols.HTTP, reparsed.type)
        assertEquals("test-user", reparsed.field(FieldKeys.USERNAME))
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("true", reparsed.field(FieldKeys.TLS))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
        assertEquals("/custom", reparsed.field(FieldKeys.PATH))
        assertEquals("HTTPS Proxy", reparsed.name)
    }

    @Test
    fun sshRoundTrip() {
        val line = "ssh://test-user:test-password@example.com:22?privateKey=OPENSSH%20PRIVATE%20KEY" +
            "&privateKeyPassphrase=test-passphrase&hostKey=ssh-ed25519%20AAAA#SSH%20Node"
        val (_, reparsed) = roundTrip(line)
        assertEquals(Protocols.SSH, reparsed.type)
        assertEquals("test-user", reparsed.field(FieldKeys.USERNAME))
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("OPENSSH PRIVATE KEY", reparsed.field(FieldKeys.SSH_PRIVATE_KEY))
        assertEquals("test-passphrase", reparsed.field(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE))
        assertEquals("ssh-ed25519 AAAA", reparsed.field(FieldKeys.HOST_KEY))
        assertEquals("SSH Node", reparsed.name)
    }

    @Test
    fun naiveRoundTrip() {
        val line = "naive+https://test-user:test-password@example.com:443?sni=example.com&insecure=1#Naive%20Node"
        val (_, reparsed) = roundTrip(line)
        assertEquals(Protocols.NAIVE, reparsed.type)
        assertEquals("test-user", reparsed.field(FieldKeys.USERNAME))
        assertEquals("test-password", reparsed.field(FieldKeys.PASSWORD))
        assertEquals("false", reparsed.field(FieldKeys.QUIC))
        assertEquals("true", reparsed.field(FieldKeys.TLS))
        assertEquals("example.com", reparsed.field(FieldKeys.SNI))
        assertEquals("true", reparsed.field(FieldKeys.INSECURE))
    }

    @Test
    fun naiveQuicRoundTrip() {
        val line = "naive+quic://test-user:test-password@example.com:443?sni=example.com#NaiveQUIC"
        val (_, reparsed) = roundTrip(line)
        assertEquals("true", reparsed.field(FieldKeys.QUIC))
    }

    @Test
    fun toLinkRejectsUnsupportedOrIncompleteProfiles() {
        assertNull(LinkBuilder.toLink(ProxyProfile(id = "x", type = "unknown", server = "example.com", port = 443)))
        assertNull(LinkBuilder.toLink(ProxyProfile(id = "x", type = Protocols.DIRECT, server = "example.com", port = 443)))
        assertNull(LinkBuilder.toLink(ProxyProfile(id = "x", type = Protocols.TROJAN, server = "example.com", port = 443)))
        assertNull(LinkBuilder.toLink(ProxyProfile(id = "x", type = Protocols.TROJAN, server = "", port = 443)))
    }

    @Test
    fun auditLinkBuilderExportsCertPin() {
        val pin = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 0x11.toByte() })
        val vless = LinkSupport.newProfile(
            type = Protocols.VLESS,
            name = "V",
            server = "example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                FieldKeys.SECURITY to "tls",
                FieldKeys.CERT_PIN_SHA256 to pin,
            ),
        )
        val link = LinkBuilder.toLink(vless)!!
        assertTrue(link.contains("pinSHA256="))
        val reparsed = LinkParser.parseLink(link) as LinkOutcome.Success
        assertEquals(pin, reparsed.profile.field(FieldKeys.CERT_PIN_SHA256))

        val hy2 = LinkSupport.newProfile(
            type = Protocols.HYSTERIA2,
            name = "H",
            server = "example.com",
            port = 443,
            fields = mapOf(FieldKeys.PASSWORD to "test-password", FieldKeys.CERT_PIN_SHA256 to pin),
        )
        val hy2Link = LinkBuilder.toLink(hy2)!!
        assertTrue(hy2Link.contains("pinSHA256="))
        val hy2Parsed = LinkParser.parseLink(hy2Link) as LinkOutcome.Success
        assertEquals(pin, hy2Parsed.profile.field(FieldKeys.CERT_PIN_SHA256))

        val vmess = LinkSupport.newProfile(
            type = Protocols.VMESS,
            name = "M",
            server = "example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to "11111111-2222-3333-4444-555555555555",
                FieldKeys.TLS to "true",
                FieldKeys.CERT_PIN_SHA256 to pin,
            ),
        )
        val vmessLink = LinkBuilder.toLink(vmess)!!
        val vmessParsed = LinkParser.parseLink(vmessLink) as LinkOutcome.Success
        assertEquals(pin, vmessParsed.profile.field(FieldKeys.CERT_PIN_SHA256))
    }

    @Test
    fun auditLinkBuilderExportsCertPinForTuicAndAnyTls() {
        val pin = Base64.getEncoder().encodeToString(ByteArray(32) { 0x22.toByte() })
        val tuic = LinkSupport.newProfile(
            type = Protocols.TUIC,
            name = "T",
            server = "example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.UUID to uuid,
                FieldKeys.PASSWORD to "test-password",
                FieldKeys.SNI to "tuic.example.com",
                FieldKeys.FINGERPRINT to "chrome",
                FieldKeys.CERT_PIN_SHA256 to pin,
            ),
        )
        val tuicLink = LinkBuilder.toLink(tuic)!!
        assertTrue(tuicLink.contains("pinSHA256="))
        val tuicParsed = LinkParser.parseLink(tuicLink) as LinkOutcome.Success
        assertEquals(pin, tuicParsed.profile.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("chrome", tuicParsed.profile.field(FieldKeys.FINGERPRINT))

        val anytls = LinkSupport.newProfile(
            type = Protocols.ANYTLS,
            name = "A",
            server = "example.com",
            port = 443,
            fields = mapOf(
                FieldKeys.PASSWORD to "test-password",
                FieldKeys.SNI to "any.example.com",
                FieldKeys.FINGERPRINT to "firefox",
                FieldKeys.CERT_PIN_SHA256 to pin,
            ),
        )
        val anytlsLink = LinkBuilder.toLink(anytls)!!
        assertTrue(anytlsLink.contains("pinSHA256="))
        val anytlsParsed = LinkParser.parseLink(anytlsLink) as LinkOutcome.Success
        assertEquals(pin, anytlsParsed.profile.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("firefox", anytlsParsed.profile.field(FieldKeys.FINGERPRINT))
    }
}
