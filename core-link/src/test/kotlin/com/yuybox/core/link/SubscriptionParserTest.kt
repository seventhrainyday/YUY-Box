package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/** 订阅解析测试：plain / base64 / Clash YAML / sing-box JSON / SIP008。 */
class SubscriptionParserTest {
    private val uuid = "11111111-2222-3333-4444-555555555555"

    private fun b64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private val ssLink = "ss://${b64Url("aes-256-gcm:test-password")}@198.51.100.10:8388#ok1"
    private val hy2Link = "hysteria2://test-password@example.com:443#ok2"

    private fun profilesByName(result: ParseResult): Map<String, com.yuybox.core.model.ProxyProfile> =
        result.profiles.associateBy { it.name }

    private fun profilesByName(result: SubscriptionParseResult): Map<String, com.yuybox.core.model.ProxyProfile> =
        result.profiles.associateBy { it.name }

    // ------------------------------------------------------------ plain / base64

    @Test
    fun plainLinkText() {
        val result = SubscriptionParser.parse(ssLink + "\n" + hy2Link)
        assertEquals("plain", result.format)
        assertEquals(2, result.profiles.size)
        assertTrue(result.errors.isEmpty())
        assertEquals(listOf("ok1", "ok2"), result.profiles.map { it.name })
        assertTrue(result.profiles.all { it.source == ProfileSource.SUBSCRIPTION })
    }

    @Test
    fun standardBase64Content() {
        val decoded = ssLink + "\n" + hy2Link
        val content = Base64.getEncoder().encodeToString(decoded.toByteArray(Charsets.UTF_8))
        val result = SubscriptionParser.parse(content)
        assertEquals("base64", result.format)
        assertEquals(2, result.profiles.size)
        assertTrue(result.errors.isEmpty())
        assertTrue(result.profiles.all { it.source == ProfileSource.SUBSCRIPTION })
    }

    @Test
    fun urlSafeBase64WithoutPadding() {
        val decoded = ssLink + "\n" + hy2Link
        val content = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded.toByteArray(Charsets.UTF_8))
        val result = SubscriptionParser.parse(content)
        assertEquals("base64", result.format)
        assertEquals(2, result.profiles.size)
    }

    @Test
    fun mimeBase64WithLineBreaks() {
        val decoded = ssLink + "\n" + hy2Link
        val content = Base64.getMimeEncoder(60, "\n".toByteArray(Charsets.UTF_8))
            .encodeToString(decoded.toByteArray(Charsets.UTF_8))
        val result = SubscriptionParser.parse(content)
        assertEquals("base64", result.format)
        assertEquals(2, result.profiles.size)
    }

    @Test
    fun plainTextKeepsInvalidLinesAsErrors() {
        val result = SubscriptionParser.parse("$ssLink\nfoo://bar\n$hy2Link")
        assertEquals("plain", result.format)
        assertEquals(2, result.profiles.size)
        assertEquals(1, result.errors.size)
        assertEquals(2, result.errors[0].line)
        assertEquals("scheme", result.errors[0].field)
    }

    @Test
    fun htmlResponseProducesErrorWithUserAgent() {
        val result = SubscriptionParser.parse("<!DOCTYPE html><html><body>login</body></html>", "TestAgent/1.0")
        assertEquals("plain", result.format)
        assertTrue(result.profiles.isEmpty())
        assertEquals(1, result.errors.size)
        assertTrue(result.errors[0].message.contains("TestAgent/1.0"))
    }

    @Test
    fun emptyContentProducesError() {
        val result = SubscriptionParser.parse("   ")
        assertTrue(result.profiles.isEmpty())
        assertEquals(1, result.errors.size)
    }

    // ------------------------------------------------------------ Clash YAML

    private val clashYaml = """
        proxies:
          - name: "SS Node"
            type: ss
            server: 198.51.100.10
            port: 8388
            cipher: aes-256-gcm
            password: test-password
            plugin: obfs
            plugin-opts:
              mode: tls
              host: example.com
          - name: VMess WS
            type: vmess
            server: example.com
            port: 443
            uuid: $uuid
            alterId: 0
            cipher: auto
            tls: true
            servername: example.com
            skip-cert-verify: true
            network: ws
            ws-opts:
              path: /ws
              headers:
                Host: example.com
            client-fingerprint: chrome
            alpn:
              - h2
              - http/1.1
          - name: VLESS Reality
            type: vless
            server: example.com
            port: 443
            uuid: $uuid
            tls: true
            flow: xtls-rprx-vision
            servername: example.com
            client-fingerprint: firefox
            reality-opts:
              public-key: TEST-PUBLIC-KEY
              short-id: abcd
            network: tcp
          - name: VLESS gRPC
            type: vless
            server: example.com
            port: 443
            uuid: $uuid
            tls: true
            network: grpc
            grpc-opts:
              grpc-service-name: mygrpc
          - name: Trojan WS
            type: trojan
            server: example.com
            port: 443
            password: test-password
            sni: example.com
            skip-cert-verify: true
            network: ws
            ws-opts:
              path: /trojan
              headers:
                Host: example.com
          - name: Hysteria2 Node
            type: hysteria2
            server: example.com
            port: 443
            password: test-password
            sni: example.com
            skip-cert-verify: true
            obfs: salamander
            obfs-password: test-obfs
            up: 10
            down: 100
            ports: 443,1000-2000
            alpn:
              - h3
          - name: TUIC Node
            type: tuic
            server: example.com
            port: 443
            uuid: $uuid
            password: test-password
            congestion-controller: bbr
            udp-relay-mode: native
            reduce-rtt: true
            sni: example.com
            skip-cert-verify: true
            alpn:
              - h3
          - name: WireGuard Node
            type: wireguard
            server: 198.51.100.10
            port: 51820
            ip: 10.0.0.2/32
            ipv6: fd00::2/128
            private-key: dGVzdC1wcml2YXRlLWtleQ==
            public-key: dGVzdC1wdWJsaWMta2V5
            pre-shared-key: cHNr
            reserved:
              - 1
              - 2
              - 3
            mtu: 1420
          - name: AnyTLS Node
            type: anytls
            server: example.com
            port: 443
            password: test-password
            sni: example.com
            skip-cert-verify: true
            client-fingerprint: chrome
    """.trimIndent()

    @Test
    fun clashYamlAllSupportedTypes() {
        val result = SubscriptionParser.parse(clashYaml)
        assertEquals("clash", result.format)
        assertEquals(9, result.profiles.size)
        assertTrue(result.errors.isEmpty())
        assertTrue(result.profiles.all { it.source == ProfileSource.SUBSCRIPTION })
        val byName = profilesByName(result)

        val ss = byName.getValue("SS Node")
        assertEquals(Protocols.SHADOWSOCKS, ss.type)
        assertEquals("aes-256-gcm", ss.field(FieldKeys.METHOD))
        assertEquals("test-password", ss.field(FieldKeys.PASSWORD))
        assertEquals("obfs-local", ss.field(FieldKeys.PLUGIN))
        assertEquals("mode=tls;host=example.com", ss.field(FieldKeys.PLUGIN_OPTS))

        val vmess = byName.getValue("VMess WS")
        assertEquals(Protocols.VMESS, vmess.type)
        assertEquals(uuid, vmess.field(FieldKeys.UUID))
        assertEquals("auto", vmess.field(FieldKeys.SECURITY))
        assertEquals("ws", vmess.field(FieldKeys.NETWORK))
        assertEquals("/ws", vmess.field(FieldKeys.PATH))
        assertEquals("example.com", vmess.field(FieldKeys.HOST))
        assertEquals("true", vmess.field(FieldKeys.TLS))
        assertEquals("example.com", vmess.field(FieldKeys.SNI))
        assertEquals("true", vmess.field(FieldKeys.INSECURE))
        assertEquals("chrome", vmess.field(FieldKeys.FINGERPRINT))
        assertEquals("h2,http/1.1", vmess.field(FieldKeys.ALPN))

        val vless = byName.getValue("VLESS Reality")
        assertEquals(Protocols.VLESS, vless.type)
        assertEquals("reality", vless.field(FieldKeys.SECURITY))
        assertEquals("true", vless.field(FieldKeys.TLS))
        assertEquals("true", vless.field(FieldKeys.REALITY))
        assertEquals("TEST-PUBLIC-KEY", vless.field(FieldKeys.PUBLIC_KEY))
        assertEquals("abcd", vless.field(FieldKeys.SHORT_ID))
        assertEquals("xtls-rprx-vision", vless.field(FieldKeys.FLOW))
        assertEquals("example.com", vless.field(FieldKeys.SNI))
        assertEquals("firefox", vless.field(FieldKeys.FINGERPRINT))
        assertEquals("tcp", vless.field(FieldKeys.NETWORK))

        val grpc = byName.getValue("VLESS gRPC")
        assertEquals("grpc", grpc.field(FieldKeys.NETWORK))
        assertEquals("mygrpc", grpc.field(FieldKeys.SERVICE_NAME))

        val trojan = byName.getValue("Trojan WS")
        assertEquals(Protocols.TROJAN, trojan.type)
        assertEquals("test-password", trojan.field(FieldKeys.PASSWORD))
        assertEquals("true", trojan.field(FieldKeys.TLS))
        assertEquals("example.com", trojan.field(FieldKeys.SNI))
        assertEquals("true", trojan.field(FieldKeys.INSECURE))
        assertEquals("ws", trojan.field(FieldKeys.NETWORK))
        assertEquals("/trojan", trojan.field(FieldKeys.PATH))
        assertEquals("example.com", trojan.field(FieldKeys.HOST))

        val hy2 = byName.getValue("Hysteria2 Node")
        assertEquals(Protocols.HYSTERIA2, hy2.type)
        assertEquals("test-password", hy2.field(FieldKeys.PASSWORD))
        assertEquals("salamander", hy2.field(FieldKeys.OBFS))
        assertEquals("test-obfs", hy2.field(FieldKeys.OBFS_PASSWORD))
        assertEquals("10", hy2.field(FieldKeys.UP_MBPS))
        assertEquals("100", hy2.field(FieldKeys.DOWN_MBPS))
        assertEquals("443,1000-2000", hy2.field(FieldKeys.SERVER_PORTS))
        assertEquals("h3", hy2.field(FieldKeys.ALPN))
        assertEquals("true", hy2.field(FieldKeys.INSECURE))

        val tuic = byName.getValue("TUIC Node")
        assertEquals(Protocols.TUIC, tuic.type)
        assertEquals(uuid, tuic.field(FieldKeys.UUID))
        assertEquals("test-password", tuic.field(FieldKeys.PASSWORD))
        assertEquals("bbr", tuic.field(FieldKeys.CONGESTION_CONTROL))
        assertEquals("native", tuic.field(FieldKeys.UDP_RELAY_MODE))
        assertEquals("true", tuic.field(FieldKeys.ZERO_RTT))
        assertEquals("true", tuic.field(FieldKeys.INSECURE))

        val wg = byName.getValue("WireGuard Node")
        assertEquals(Protocols.WIREGUARD, wg.type)
        assertEquals("198.51.100.10", wg.server)
        assertEquals(51820, wg.port)
        assertEquals("dGVzdC1wcml2YXRlLWtleQ==", wg.field(FieldKeys.PRIVATE_KEY))
        assertEquals("dGVzdC1wdWJsaWMta2V5", wg.field(FieldKeys.PEER_PUBLIC_KEY))
        assertEquals("cHNr", wg.field(FieldKeys.PRE_SHARED_KEY))
        assertEquals("10.0.0.2/32,fd00::2/128", wg.field(FieldKeys.LOCAL_ADDRESS))
        assertEquals("1,2,3", wg.field(FieldKeys.RESERVED))
        assertEquals("1420", wg.field(FieldKeys.MTU))

        val anytls = byName.getValue("AnyTLS Node")
        assertEquals(Protocols.ANYTLS, anytls.type)
        assertEquals("test-password", anytls.field(FieldKeys.PASSWORD))
        assertEquals("example.com", anytls.field(FieldKeys.SNI))
        assertEquals("true", anytls.field(FieldKeys.INSECURE))
        assertEquals("chrome", anytls.field(FieldKeys.FINGERPRINT))
    }

    @Test
    fun clashUnsupportedTypeProducesError() {
        val yaml = """
            proxies:
              - name: OK
                type: ss
                server: 198.51.100.10
                port: 8388
                cipher: aes-256-gcm
                password: test-password
              - name: Snell
                type: snell
                server: example.com
                port: 443
                psk: test-password
        """.trimIndent()
        val result = SubscriptionParser.parseClashYaml(yaml)
        assertEquals(1, result.profiles.size)
        assertEquals(1, result.errors.size)
        assertEquals("type", result.errors[0].field)
        assertEquals("Snell", result.errors[0].input)
        assertTrue(result.errors[0].message.contains("snell"))
    }

    @Test
    fun clashXhttpIsMarkedUnsupported() {
        val yaml = """
            proxies:
              - name: XHTTP
                type: vless
                server: example.com
                port: 443
                uuid: $uuid
                tls: true
                network: xhttp
                xhttp-opts:
                  path: /x
                  host: example.com
                  mode: auto
        """.trimIndent()
        val result = SubscriptionParser.parseClashYaml(yaml)
        assertEquals(1, result.profiles.size)
        assertTrue(result.errors.isEmpty())
        val profile = result.profiles[0]
        assertEquals("xhttp", profile.field(FieldKeys.NETWORK))
        assertEquals("example.com", profile.field(FieldKeys.HOST))
        assertEquals("/x", profile.field(FieldKeys.PATH))
        assertEquals("auto", profile.field(FieldKeys.MODE))
        assertNotNull(profile.unsupportedReason)
        assertTrue(profile.unsupportedReason!!.contains("XHTTP"))
    }

    // ------------------------------------------------------------ sing-box JSON

    private val singboxJson = """
        {
          "outbounds": [
            {"type": "selector", "tag": "select", "outbounds": ["ss"]},
            {"type": "urltest", "tag": "auto", "outbounds": ["ss"]},
            {"type": "direct", "tag": "direct"},
            {"type": "block", "tag": "block"},
            {"type": "dns", "tag": "dns-out"},
            {
              "type": "shadowsocks", "tag": "ss", "server": "198.51.100.10", "server_port": 8388,
              "method": "aes-256-gcm", "password": "test-password",
              "plugin": "obfs-local", "plugin_opts": "obfs=http"
            },
            {
              "type": "vmess", "tag": "vmess", "server": "example.com", "server_port": 443,
              "uuid": "$uuid", "security": "auto", "alter_id": 0,
              "tls": {
                "enabled": true, "server_name": "example.com", "insecure": true,
                "alpn": ["h2", "http/1.1"],
                "utls": {"enabled": true, "fingerprint": "chrome"}
              },
              "transport": {"type": "ws", "path": "/ws", "headers": {"Host": "example.com"}}
            },
            {
              "type": "vless", "tag": "vless", "server": "example.com", "server_port": 443,
              "uuid": "$uuid", "flow": "xtls-rprx-vision",
              "tls": {
                "enabled": true, "server_name": "example.com",
                "utls": {"enabled": true, "fingerprint": "chrome"},
                "reality": {"enabled": true, "public_key": "TEST-PUBLIC-KEY", "short_id": "abcd"}
              },
              "transport": {"type": "ws", "path": "/vless", "headers": {"Host": "example.com"}}
            },
            {
              "type": "trojan", "tag": "trojan", "server": "example.com", "server_port": 443,
              "password": "test-password",
              "tls": {"enabled": true, "server_name": "example.com"},
              "transport": {"type": "grpc", "service_name": "mygrpc"}
            },
            {
              "type": "hysteria", "tag": "hysteria", "server": "example.com", "server_port": 443,
              "auth_str": "test-password", "up_mbps": 10, "down_mbps": 100, "obfs": "xplus",
              "server_ports": ["20000:30000"], "hop_interval": "30s",
              "tls": {"enabled": true, "server_name": "example.com", "insecure": true}
            },
            {
              "type": "hysteria2", "tag": "hysteria2", "server": "example.com", "server_port": 443,
              "password": "test-password",
              "obfs": {"type": "salamander", "password": "test-obfs"},
              "up_mbps": 10, "down_mbps": 100, "server_ports": ["443:1000"], "hop_interval": "30s",
              "tls": {"enabled": true, "server_name": "example.com", "insecure": true}
            },
            {
              "type": "tuic", "tag": "tuic", "server": "example.com", "server_port": 443,
              "uuid": "$uuid", "password": "test-password",
              "congestion_control": "bbr", "udp_relay_mode": "native", "zero_rtt_handshake": true,
              "tls": {"enabled": true, "server_name": "example.com", "insecure": true, "alpn": ["h3"]}
            },
            {
              "type": "anytls", "tag": "anytls", "server": "example.com", "server_port": 443,
              "password": "test-password",
              "tls": {
                "enabled": true, "server_name": "example.com", "insecure": true,
                "utls": {"enabled": true, "fingerprint": "chrome"}
              }
            },
            {
              "type": "naive", "tag": "naive", "server": "example.com", "server_port": 443,
              "username": "test-user", "password": "test-password", "quic": true,
              "tls": {"enabled": true, "server_name": "example.com", "insecure": true}
            },
            {
              "type": "ssh", "tag": "ssh", "server": "example.com", "server_port": 22,
              "user": "test-user", "password": "test-password"
            },
            {
              "type": "socks", "tag": "socks", "server": "example.com", "server_port": 1080,
              "version": "5", "username": "test-user", "password": "test-password"
            },
            {
              "type": "http", "tag": "http", "server": "example.com", "server_port": 443,
              "username": "test-user", "password": "test-password", "path": "/custom",
              "tls": {"enabled": true, "server_name": "example.com", "insecure": true}
            },
            {
              "type": "snell", "tag": "snell", "server": "example.com", "server_port": 443,
              "psk": "test-password"
            },
            {
              "type": "vless", "tag": "bad-reality", "server": "example.com", "server_port": 443,
              "uuid": "$uuid",
              "tls": {"enabled": true, "reality": {"enabled": true}}
            }
          ],
          "endpoints": [
            {
              "type": "wireguard", "tag": "wg", "mtu": 1420,
              "address": ["10.0.0.2/32", "fd00::2/128"],
              "private_key": "dGVzdC1wcml2YXRlLWtleQ==",
              "peers": [
                {
                  "address": "198.51.100.10", "port": 51820,
                  "public_key": "dGVzdC1wdWJsaWMta2V5", "pre_shared_key": "cHNr",
                  "reserved": [1, 2, 3], "persistent_keepalive": 25
                }
              ]
            }
          ]
        }
    """.trimIndent()

    @Test
    fun singboxJsonOutboundsAndEndpoints() {
        val result = SubscriptionParser.parse(singboxJson)
        assertEquals("singbox-json", result.format)
        assertEquals(13, result.profiles.size)
        assertEquals(2, result.errors.size)
        assertTrue(result.profiles.all { it.source == ProfileSource.SUBSCRIPTION })
        val byName = profilesByName(result)

        val ss = byName.getValue("ss")
        assertEquals(Protocols.SHADOWSOCKS, ss.type)
        assertEquals("aes-256-gcm", ss.field(FieldKeys.METHOD))
        assertEquals("test-password", ss.field(FieldKeys.PASSWORD))
        assertEquals("obfs-local", ss.field(FieldKeys.PLUGIN))
        assertEquals("obfs=http", ss.field(FieldKeys.PLUGIN_OPTS))

        val vmess = byName.getValue("vmess")
        assertEquals("ws", vmess.field(FieldKeys.NETWORK))
        assertEquals("example.com", vmess.field(FieldKeys.HOST))
        assertEquals("/ws", vmess.field(FieldKeys.PATH))
        assertEquals("true", vmess.field(FieldKeys.TLS))
        assertEquals("example.com", vmess.field(FieldKeys.SNI))
        assertEquals("true", vmess.field(FieldKeys.INSECURE))
        assertEquals("h2,http/1.1", vmess.field(FieldKeys.ALPN))
        assertEquals("chrome", vmess.field(FieldKeys.FINGERPRINT))

        val vless = byName.getValue("vless")
        assertEquals("reality", vless.field(FieldKeys.SECURITY))
        assertEquals("true", vless.field(FieldKeys.TLS))
        assertEquals("true", vless.field(FieldKeys.REALITY))
        assertEquals("TEST-PUBLIC-KEY", vless.field(FieldKeys.PUBLIC_KEY))
        assertEquals("abcd", vless.field(FieldKeys.SHORT_ID))
        assertEquals("xtls-rprx-vision", vless.field(FieldKeys.FLOW))
        assertEquals("ws", vless.field(FieldKeys.NETWORK))
        assertEquals("example.com", vless.field(FieldKeys.HOST))
        assertEquals("/vless", vless.field(FieldKeys.PATH))
        assertEquals("chrome", vless.field(FieldKeys.FINGERPRINT))

        val trojan = byName.getValue("trojan")
        assertEquals("grpc", trojan.field(FieldKeys.NETWORK))
        assertEquals("mygrpc", trojan.field(FieldKeys.SERVICE_NAME))
        assertEquals("true", trojan.field(FieldKeys.TLS))
        assertEquals("example.com", trojan.field(FieldKeys.SNI))

        val hysteria = byName.getValue("hysteria")
        assertEquals("test-password", hysteria.field(FieldKeys.AUTH))
        assertEquals("10", hysteria.field(FieldKeys.UP_MBPS))
        assertEquals("100", hysteria.field(FieldKeys.DOWN_MBPS))
        assertEquals("xplus", hysteria.field(FieldKeys.OBFS))
        assertEquals("20000:30000", hysteria.field(FieldKeys.SERVER_PORTS))
        assertEquals("30s", hysteria.field(FieldKeys.HOP_INTERVAL))
        assertEquals("true", hysteria.field(FieldKeys.INSECURE))

        val hy2 = byName.getValue("hysteria2")
        assertEquals("test-password", hy2.field(FieldKeys.PASSWORD))
        assertEquals("salamander", hy2.field(FieldKeys.OBFS))
        assertEquals("test-obfs", hy2.field(FieldKeys.OBFS_PASSWORD))
        assertEquals("10", hy2.field(FieldKeys.UP_MBPS))
        assertEquals("100", hy2.field(FieldKeys.DOWN_MBPS))
        assertEquals("443:1000", hy2.field(FieldKeys.SERVER_PORTS))
        assertEquals("30s", hy2.field(FieldKeys.HOP_INTERVAL))
        assertEquals("true", hy2.field(FieldKeys.INSECURE))

        val tuic = byName.getValue("tuic")
        assertEquals(uuid, tuic.field(FieldKeys.UUID))
        assertEquals("test-password", tuic.field(FieldKeys.PASSWORD))
        assertEquals("bbr", tuic.field(FieldKeys.CONGESTION_CONTROL))
        assertEquals("native", tuic.field(FieldKeys.UDP_RELAY_MODE))
        assertEquals("true", tuic.field(FieldKeys.ZERO_RTT))
        assertEquals("h3", tuic.field(FieldKeys.ALPN))
        assertEquals("true", tuic.field(FieldKeys.INSECURE))

        val anytls = byName.getValue("anytls")
        assertEquals("test-password", anytls.field(FieldKeys.PASSWORD))
        assertEquals("example.com", anytls.field(FieldKeys.SNI))
        assertEquals("true", anytls.field(FieldKeys.INSECURE))
        assertEquals("chrome", anytls.field(FieldKeys.FINGERPRINT))

        val naive = byName.getValue("naive")
        assertEquals("test-user", naive.field(FieldKeys.USERNAME))
        assertEquals("test-password", naive.field(FieldKeys.PASSWORD))
        assertEquals("true", naive.field(FieldKeys.QUIC))
        assertEquals("true", naive.field(FieldKeys.TLS))
        assertEquals("example.com", naive.field(FieldKeys.SNI))
        assertEquals("true", naive.field(FieldKeys.INSECURE))

        val ssh = byName.getValue("ssh")
        assertEquals("test-user", ssh.field(FieldKeys.USERNAME))
        assertEquals("test-password", ssh.field(FieldKeys.PASSWORD))

        val socks = byName.getValue("socks")
        assertEquals("5", socks.field(FieldKeys.SOCKS_VERSION))
        assertEquals("test-user", socks.field(FieldKeys.USERNAME))
        assertEquals("test-password", socks.field(FieldKeys.PASSWORD))

        val http = byName.getValue("http")
        assertEquals("test-user", http.field(FieldKeys.USERNAME))
        assertEquals("test-password", http.field(FieldKeys.PASSWORD))
        assertEquals("true", http.field(FieldKeys.TLS))
        assertEquals("example.com", http.field(FieldKeys.SNI))
        assertEquals("true", http.field(FieldKeys.INSECURE))
        assertEquals("/custom", http.field(FieldKeys.PATH))

        val wg = byName.getValue("wg")
        assertEquals(Protocols.WIREGUARD, wg.type)
        assertEquals("198.51.100.10", wg.server)
        assertEquals(51820, wg.port)
        assertEquals("dGVzdC1wcml2YXRlLWtleQ==", wg.field(FieldKeys.PRIVATE_KEY))
        assertEquals("dGVzdC1wdWJsaWMta2V5", wg.field(FieldKeys.PEER_PUBLIC_KEY))
        assertEquals("cHNr", wg.field(FieldKeys.PRE_SHARED_KEY))
        assertEquals("10.0.0.2/32,fd00::2/128", wg.field(FieldKeys.LOCAL_ADDRESS))
        assertEquals("1420", wg.field(FieldKeys.MTU))
        assertEquals("1,2,3", wg.field(FieldKeys.RESERVED))
        assertEquals("25", wg.field(FieldKeys.PERSISTENT_KEEPALIVE))

        assertTrue(result.errors.any { it.field == "type" && it.message.contains("snell") })
        assertTrue(result.errors.any { it.field == FieldKeys.PUBLIC_KEY && it.input == "bad-reality" })
    }

    @Test
    fun singboxJsonSelectorAndDirectOnlySkipCleanly() {
        val json = """{"outbounds":[{"type":"selector","tag":"select","outbounds":[]},{"type":"direct","tag":"direct"}]}"""
        val result = SubscriptionParser.parseSingboxJson(json)
        assertTrue(result.profiles.isEmpty())
        assertTrue(result.errors.isEmpty())
    }

    // ------------------------------------------------------------ SIP008

    @Test
    fun sip008Json() {
        val json = """
            {
              "version": 1,
              "servers": [
                {
                  "id": "s1", "remarks": "SIP008 SS", "server": "198.51.100.10", "server_port": 8388,
                  "method": "aes-256-gcm", "password": "test-password",
                  "plugin": "obfs-local", "plugin_opts": "obfs=http"
                },
                {"id": "s2", "remarks": "Bad", "server": "example.com"}
              ]
            }
        """.trimIndent()
        val result = SubscriptionParser.parse(json)
        assertEquals("sip008", result.format)
        assertEquals(1, result.profiles.size)
        assertEquals(1, result.errors.size)
        assertEquals("port", result.errors[0].field)
        val profile = result.profiles[0]
        assertEquals(Protocols.SHADOWSOCKS, profile.type)
        assertEquals("SIP008 SS", profile.name)
        assertEquals("198.51.100.10", profile.server)
        assertEquals(8388, profile.port)
        assertEquals("aes-256-gcm", profile.field(FieldKeys.METHOD))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("obfs-local", profile.field(FieldKeys.PLUGIN))
        assertEquals("obfs=http", profile.field(FieldKeys.PLUGIN_OPTS))
        assertEquals(ProfileSource.SUBSCRIPTION, profile.source)
    }

    @Test
    fun parseBase64OrListDirect() {
        val decoded = ssLink + "\n" + hy2Link
        val content = Base64.getUrlEncoder().withoutPadding().encodeToString(decoded.toByteArray(Charsets.UTF_8))
        val result = SubscriptionParser.parseBase64OrList(content)
        assertEquals(2, result.profiles.size)
        assertTrue(result.errors.isEmpty())
        assertTrue(result.profiles.all { it.source == ProfileSource.SUBSCRIPTION })
        assertNotNull(result.profiles[0].id)
    }

    // ------------------------------------------------------------ 审计回归（2026-12 全仓审计）
    @Test
    fun auditClashFingerprintIsCertPinAndClientFingerprintIsUtls() {
        val yaml = """
            proxies:
              - name: PinNode
                type: hysteria2
                server: example.com
                port: 443
                password: test-password
                fingerprint: AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=
                client-fingerprint: chrome
              - name: VmessNode
                type: vmess
                server: example.com
                port: 443
                uuid: $uuid
                alterId: 0
                cipher: aes-128-gcm
                security: tls
                tls: true
                servername: example.com
        """.trimIndent()
        val result = SubscriptionParser.parseClashYaml(yaml)
        assertTrue(result.errors.isEmpty())
        val pin = result.profiles.first { it.name == "PinNode" }
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", pin.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("chrome", pin.field(FieldKeys.FINGERPRINT))
        val vmess = result.profiles.first { it.name == "VmessNode" }
        assertEquals("aes-128-gcm", vmess.field("cipher"))
        assertEquals("tls", vmess.field(FieldKeys.SECURITY))
        assertEquals("true", vmess.field(FieldKeys.TLS))
    }

    @Test
    fun auditSingboxCertPinEchArrayDisableSniAndSshKeyArray() {
        val json = """
            {"outbounds":[
              {"type":"hysteria2","tag":"hy","server":"example.com","server_port":443,"password":"test-password",
               "tls":{"enabled":true,"server_name":"example.com",
                      "certificate_public_key_sha256":["AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="],
                      "disable_sni":true,
                      "ech":{"enabled":true,"config":["-----BEGIN ECH CONFIGS-----","AAAA","-----END ECH CONFIGS-----"]}}},
              {"type":"ssh","tag":"s","server":"example.com","server_port":22,"user":"tester",
               "private_key":["line1","line2"],"host_key":["host1","host2"]}
            ]}
        """.trimIndent()
        val result = SubscriptionParser.parseSingboxJson(json)
        assertTrue(result.errors.isEmpty())
        val hy = result.profiles.first { it.name == "hy" }
        assertEquals("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=", hy.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("true", hy.field("disableSni"))
        assertEquals("-----BEGIN ECH CONFIGS-----\nAAAA\n-----END ECH CONFIGS-----", hy.field(FieldKeys.ECH_CONFIG))
        val ssh = result.profiles.first { it.name == "s" }
        assertEquals("line1\nline2", ssh.field(FieldKeys.SSH_PRIVATE_KEY))
        assertEquals("host1\nhost2", ssh.field(FieldKeys.HOST_KEY))
    }

    @Test
    fun auditDialerProxyAndDetourBackfillToProfileIds() {
        val yaml = """
            proxies:
              - name: Front
                type: socks5
                server: front.example.com
                port: 1080
              - name: Back
                type: ss
                server: back.example.com
                port: 8388
                cipher: aes-256-gcm
                password: test-password
                dialer-proxy: Front
              - name: BackMissing
                type: ss
                server: back2.example.com
                port: 8388
                cipher: aes-256-gcm
                password: test-password
                dialer-proxy: NoSuchNode
        """.trimIndent()
        val clash = SubscriptionParser.parseClashYaml(yaml)
        assertTrue(clash.errors.isEmpty())
        val byName = clash.profiles.associateBy { it.name }
        assertEquals(byName.getValue("Front").id, byName.getValue("Back").detourProfileId)
        assertTrue(byName.getValue("BackMissing").detourProfileId == null)
        assertNotNull(byName.getValue("BackMissing").unsupportedReason)
        assertTrue(byName.getValue("BackMissing").unsupportedReason!!.contains("NoSuchNode"))

        val json = """
            {"outbounds":[
              {"type":"socks","tag":"front","server":"front.example.com","server_port":1080},
              {"type":"trojan","tag":"back","server":"back.example.com","server_port":443,"password":"test-password","detour":"front"},
              {"type":"trojan","tag":"lost","server":"lost.example.com","server_port":443,"password":"test-password","detour":"missing-tag"}
            ]}
        """.trimIndent()
        val sb = SubscriptionParser.parseSingboxJson(json)
        assertTrue(sb.errors.isEmpty())
        val sbByName = sb.profiles.associateBy { it.name }
        assertEquals(sbByName.getValue("front").id, sbByName.getValue("back").detourProfileId)
        assertTrue(sbByName.getValue("lost").unsupportedReason!!.contains("missing-tag"))
    }

    @Test
    fun auditClashFingerprintHexConvertedToBase64SpkiPin() {
        val yaml = """
            proxies:
              - name: pin
                type: trojan
                server: pin.example.com
                port: 443
                password: test-password
                sni: pin.example.com
                fingerprint: AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA:AA
        """.trimIndent()
        val res = SubscriptionParser.parseClashYaml(yaml)
        assertTrue(res.errors.isEmpty())
        val pin = res.profiles.single().field(FieldKeys.CERT_PIN_SHA256)
        val expected = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 0xaa.toByte() })
        assertEquals(expected, pin)
        // 不能再误写成 uTLS 指纹
        assertTrue(res.profiles.single().field(FieldKeys.FINGERPRINT).isBlank())
    }

    @Test
    fun auditChainSubscriptionRemapKeepsDetourTargetValid() {
        val yaml = """
            proxies:
              - name: Front
                type: socks5
                server: front.example.com
                port: 1080
              - name: Back
                type: ss
                server: back.example.com
                port: 8388
                cipher: aes-256-gcm
                password: test-password
                dialer-proxy: Front
        """.trimIndent()
        val parsed = SubscriptionParser.parseClashYaml(yaml)
        val frontOld = parsed.profiles.first { it.name == "Front" }
        val backOld = parsed.profiles.first { it.name == "Back" }
        assertEquals(frontOld.id, backOld.detourProfileId)

        val remapped = com.yuybox.core.model.SubscriptionIds.remapForSubscription("sub-1", parsed.profiles)
        val front = remapped.first { it.name == "Front" }
        val back = remapped.first { it.name == "Back" }
        assertEquals(front.id, back.detourProfileId)
        assertNotEquals(frontOld.id, front.id)
        assertNotEquals(backOld.id, back.id)
        // 幂等：同一批节点重复重映射 id 不变
        val again = com.yuybox.core.model.SubscriptionIds.remapForSubscription("sub-1", remapped)
        assertEquals(front.id, again.first { it.name == "Front" }.id)
        assertEquals(back.id, again.first { it.name == "Back" }.id)
        assertEquals(front.id, again.first { it.name == "Back" }.detourProfileId)
    }

    @Test
    fun auditClashDuplicateNameDialerProxyIsReportedInsteadOfBindingFirst() {
        val yaml = """
            proxies:
              - name: Front
                type: socks5
                server: front1.example.com
                port: 1080
              - name: Front
                type: socks5
                server: front2.example.com
                port: 1080
              - name: Back
                type: ss
                server: back.example.com
                port: 8388
                cipher: aes-256-gcm
                password: test-password
                dialer-proxy: Front
        """.trimIndent()
        val parsed = SubscriptionParser.parseClashYaml(yaml)
        // 同名节点必须报告，不能静默按首个匹配绑定 dialer-proxy
        assertTrue(parsed.errors.any { it.field == "name" })
        val back = parsed.profiles.first { it.name == "Back" }
        assertNull(back.detourProfileId)
        assertTrue(back.unsupportedReason?.contains("匹配到多个节点") == true)
        assertEquals(2, parsed.profiles.count { it.name == "Front" })
    }
}
