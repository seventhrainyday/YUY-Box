package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * 链接解析测试。全部使用假地址/假凭据（example.com、198.51.100.10、
 * UUID 11111111-2222-3333-4444-555555555555、密码 test-password）。
 */
class LinkParserTest {
    private val uuid = "11111111-2222-3333-4444-555555555555"

    private fun success(line: String, lineNumber: Int = 1): com.yuybox.core.model.ProxyProfile {
        val outcome = LinkParser.parseLink(line, lineNumber)
        assertTrue("expected success for <$line> but was $outcome", outcome is LinkOutcome.Success)
        return (outcome as LinkOutcome.Success).profile
    }

    private fun failure(line: String, lineNumber: Int = 1): ParseError {
        val outcome = LinkParser.parseLink(line, lineNumber)
        assertTrue("expected failure for <$line> but was $outcome", outcome is LinkOutcome.Failure)
        return (outcome as LinkOutcome.Failure).error
    }

    private fun b64Url(text: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))

    private fun b64(text: String): String =
        Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))

    private val validSs: String = "ss://${b64Url("aes-256-gcm:test-password")}@198.51.100.10:8388#ok1"

    // ------------------------------------------------------------ shadowsocks

    @Test
    fun shadowsocksSip002() {
        val profile = success("ss://${b64Url("aes-256-gcm:test-password")}@198.51.100.10:8388#My%20SS")
        assertEquals(Protocols.SHADOWSOCKS, profile.type)
        assertEquals("198.51.100.10", profile.server)
        assertEquals(8388, profile.port)
        assertEquals("aes-256-gcm", profile.field(FieldKeys.METHOD))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("My SS", profile.name)
        assertEquals(ProfileSource.MANUAL, profile.source)
        assertTrue(profile.id.isNotBlank())
        assertTrue(profile.createdAt > 0L)
        assertTrue(profile.updatedAt > 0L)
    }

    @Test
    fun shadowsocksWholeBase64() {
        val body = b64("aes-256-gcm:test-password@198.51.100.10:8388")
        val profile = success("ss://$body#Legacy%20SS")
        assertEquals(Protocols.SHADOWSOCKS, profile.type)
        assertEquals("198.51.100.10", profile.server)
        assertEquals(8388, profile.port)
        assertEquals("aes-256-gcm", profile.field(FieldKeys.METHOD))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("Legacy SS", profile.name)
    }

    @Test
    fun shadowsocks2022Method() {
        val line = "ss://2022-blake3-aes-128-gcm:dGVzdC1wYXNzd29yZA%3D%3D@198.51.100.10:8388#SS2022"
        val profile = success(line)
        assertEquals("2022-blake3-aes-128-gcm", profile.field(FieldKeys.METHOD))
        assertEquals("dGVzdC1wYXNzd29yZA==", profile.field(FieldKeys.PASSWORD))
        assertEquals("198.51.100.10", profile.server)
        assertEquals(8388, profile.port)
    }

    @Test
    fun shadowsocksPlugin() {
        val line = "ss://${b64Url("aes-256-gcm:test-password")}@198.51.100.10:8388/" +
            "?plugin=obfs-local%3Bobfs%3Dhttp%3Bobfs-host%3Dexample.com#Plugin"
        val profile = success(line)
        assertEquals("obfs-local", profile.field(FieldKeys.PLUGIN))
        assertEquals("obfs=http;obfs-host=example.com", profile.field(FieldKeys.PLUGIN_OPTS))
        assertEquals("Plugin", profile.name)
    }

    // ------------------------------------------------------------ vmess

    @Test
    fun vmessBase64JsonWithChineseAndSpaceName() {
        val json = """{"v":"2","ps":"中文 节点","add":"example.com","port":"443","id":"$uuid",""" +
            """"aid":"0","scy":"auto","net":"ws","type":"none","host":"example.com",""" +
            """"path":"/ws?ed=2048","tls":"tls","sni":"example.com","alpn":"h2,http/1.1","fp":"chrome"}"""
        val profile = success("vmess://${b64(json)}")
        assertEquals(Protocols.VMESS, profile.type)
        assertEquals("中文 节点", profile.name)
        assertEquals("example.com", profile.server)
        assertEquals(443, profile.port)
        assertEquals(uuid, profile.field(FieldKeys.UUID))
        assertEquals("auto", profile.field(FieldKeys.SECURITY))
        assertEquals("ws", profile.field(FieldKeys.NETWORK))
        assertEquals("example.com", profile.field(FieldKeys.HOST))
        assertEquals("/ws?ed=2048", profile.field(FieldKeys.PATH))
        assertEquals("true", profile.field(FieldKeys.TLS))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("h2,http/1.1", profile.field(FieldKeys.ALPN))
        assertEquals("chrome", profile.field(FieldKeys.FINGERPRINT))
    }

    @Test
    fun vmessUrlSafeBase64WithoutPadding() {
        val json = """{"v":"2","ps":"节点","add":"198.51.100.10","port":8443,"id":"$uuid",""" +
            """"net":"grpc","path":"svc","type":"multi","tls":"tls"}"""
        val profile = success("vmess://${b64Url(json)}")
        assertEquals("节点", profile.name)
        assertEquals(8443, profile.port)
        assertEquals("grpc", profile.field(FieldKeys.NETWORK))
        assertEquals("svc", profile.field(FieldKeys.SERVICE_NAME))
        assertEquals("multi", profile.field(FieldKeys.MODE))
    }

    @Test
    fun vmessInvalidPayloadIsError() {
        val error = failure("vmess://not-base64!!")
        assertEquals("link", error.field)
    }

    // ------------------------------------------------------------ vless

    @Test
    fun vlessRealityChromeWithVisionFlow() {
        val line = "vless://$uuid@198.51.100.10:443?encryption=none&security=reality&sni=example.com" +
            "&fp=chrome&pbk=TEST-PUBLIC-KEY&sid=abcd&flow=xtls-rprx-vision&type=tcp#Reality%20Chrome"
        val profile = success(line)
        assertEquals(Protocols.VLESS, profile.type)
        assertEquals(uuid, profile.field(FieldKeys.UUID))
        assertEquals("198.51.100.10", profile.server)
        assertEquals("reality", profile.field(FieldKeys.SECURITY))
        assertEquals("true", profile.field(FieldKeys.TLS))
        assertEquals("true", profile.field(FieldKeys.REALITY))
        assertEquals("TEST-PUBLIC-KEY", profile.field(FieldKeys.PUBLIC_KEY))
        assertEquals("abcd", profile.field(FieldKeys.SHORT_ID))
        assertEquals("chrome", profile.field(FieldKeys.FINGERPRINT))
        assertEquals("xtls-rprx-vision", profile.field(FieldKeys.FLOW))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("tcp", profile.field(FieldKeys.NETWORK))
        assertEquals("Reality Chrome", profile.name)
    }

    @Test
    fun vlessRealityFirefoxWebSocket() {
        val line = "vless://$uuid@example.com:443?security=reality&fp=firefox&pbk=TEST-PUBLIC-KEY" +
            "&type=ws&host=example.com&path=%2Fws%3Fed%3D2048&sni=example.com" +
            "&alpn=h2%2Chttp%2F1.1#WS"
        val profile = success(line)
        assertEquals("firefox", profile.field(FieldKeys.FINGERPRINT))
        assertEquals("ws", profile.field(FieldKeys.NETWORK))
        assertEquals("example.com", profile.field(FieldKeys.HOST))
        assertEquals("/ws?ed=2048", profile.field(FieldKeys.PATH))
        assertEquals("h2,http/1.1", profile.field(FieldKeys.ALPN))
        assertEquals("reality", profile.field(FieldKeys.SECURITY))
    }

    @Test
    fun vlessSafariGrpc() {
        val line = "vless://$uuid@example.com:443?security=reality&fp=safari&pbk=TEST-PUBLIC-KEY" +
            "&type=grpc&serviceName=mygrpc&mode=multi#gRPC"
        val profile = success(line)
        assertEquals("safari", profile.field(FieldKeys.FINGERPRINT))
        assertEquals("grpc", profile.field(FieldKeys.NETWORK))
        assertEquals("mygrpc", profile.field(FieldKeys.SERVICE_NAME))
        assertEquals("multi", profile.field(FieldKeys.MODE))
    }

    @Test
    fun vlessHttpUpgrade() {
        val line = "vless://$uuid@example.com:443?security=tls&type=httpupgrade&host=example.com&path=%2Fup#HTTPUpgrade"
        val profile = success(line)
        assertEquals("tls", profile.field(FieldKeys.SECURITY))
        assertEquals("true", profile.field(FieldKeys.TLS))
        assertEquals("httpupgrade", profile.field(FieldKeys.NETWORK))
        assertEquals("example.com", profile.field(FieldKeys.HOST))
        assertEquals("/up", profile.field(FieldKeys.PATH))
    }

    @Test
    fun vlessXhttpKeepsFieldsAndMarksUnsupported() {
        val line = "vless://$uuid@example.com:443?security=tls&type=xhttp&host=example.com" +
            "&path=%2Fxhttp&mode=auto#XHTTP"
        val profile = success(line)
        assertEquals("xhttp", profile.field(FieldKeys.NETWORK))
        assertEquals("example.com", profile.field(FieldKeys.HOST))
        assertEquals("/xhttp", profile.field(FieldKeys.PATH))
        assertEquals("auto", profile.field(FieldKeys.MODE))
        val reason = profile.unsupportedReason
        assertNotNull(reason)
        assertTrue(reason!!.contains("XHTTP"))
        assertFalse(profile.usable)
    }

    @Test
    fun vlessPublicKeyAutoDetectsReality() {
        val line = "vless://$uuid@example.com:443?security=tls&pbk=TEST-PUBLIC-KEY&type=tcp#AutoReality"
        val profile = success(line)
        assertEquals("reality", profile.field(FieldKeys.SECURITY))
        assertEquals("true", profile.field(FieldKeys.REALITY))
        assertEquals("true", profile.field(FieldKeys.TLS))
    }

    @Test
    fun vlessRealityWithoutPublicKeyFails() {
        val error = failure("vless://$uuid@example.com:443?security=reality&sni=example.com#MissingPbk")
        assertEquals(FieldKeys.PUBLIC_KEY, error.field)
    }

    @Test
    fun vlessMissingUuidFails() {
        val error = failure("vless://example.com:443?security=tls#MissingUuid")
        assertEquals(FieldKeys.UUID, error.field)
    }

    // ------------------------------------------------------------ trojan

    @Test
    fun trojanWithTransportFields() {
        val line = "trojan://test-password@example.com:443?sni=example.com&alpn=h2%2Chttp%2F1.1" +
            "&fp=chrome&type=ws&host=example.com&path=%2Ftrojan&allowInsecure=1#Trojan%20Node"
        val profile = success(line)
        assertEquals(Protocols.TROJAN, profile.type)
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("true", profile.field(FieldKeys.TLS))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("h2,http/1.1", profile.field(FieldKeys.ALPN))
        assertEquals("chrome", profile.field(FieldKeys.FINGERPRINT))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
        assertEquals("ws", profile.field(FieldKeys.NETWORK))
        assertEquals("example.com", profile.field(FieldKeys.HOST))
        assertEquals("/trojan", profile.field(FieldKeys.PATH))
        assertEquals("Trojan Node", profile.name)
    }

    @Test
    fun trojanPasswordWithColonAndAt() {
        val rawColon = success("trojan://p:ss@example.com:443#colon")
        assertEquals("p:ss", rawColon.field(FieldKeys.PASSWORD))
        assertEquals("example.com", rawColon.server)

        val encodedColon = success("trojan://p%3Ass@example.com:443#encoded-colon")
        assertEquals("p:ss", encodedColon.field(FieldKeys.PASSWORD))

        val encodedAt = success("trojan://p%40ss@example.com:443#encoded-at")
        assertEquals("p@ss", encodedAt.field(FieldKeys.PASSWORD))

        val rawAt = success("trojan://p@ss@example.com:443#raw-at")
        assertEquals("p@ss", rawAt.field(FieldKeys.PASSWORD))
        assertEquals("example.com", rawAt.server)
    }

    @Test
    fun trojanMissingPasswordFails() {
        val error = failure("trojan://example.com:443#MissingPassword")
        assertEquals(FieldKeys.PASSWORD, error.field)
    }

    // ------------------------------------------------------------ hysteria / hysteria2

    @Test
    fun hysteriaV1() {
        val line = "hysteria://example.com:443?protocol=udp&auth=test-password&peer=example.com" +
            "&upmbps=10&downmbps=100&obfs=xplus&obfsParam=test-obfs&alpn=h3&insecure=1" +
            "&mport=20000-30000&hopInterval=30s#Hysteria"
        val profile = success(line)
        assertEquals(Protocols.HYSTERIA, profile.type)
        assertEquals("test-password", profile.field(FieldKeys.AUTH))
        assertEquals("xplus", profile.field(FieldKeys.OBFS))
        assertEquals("test-obfs", profile.field(FieldKeys.OBFS_PASSWORD))
        assertEquals("10", profile.field(FieldKeys.UP_MBPS))
        assertEquals("100", profile.field(FieldKeys.DOWN_MBPS))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
        assertEquals("20000-30000", profile.field(FieldKeys.SERVER_PORTS))
        assertEquals("30s", profile.field(FieldKeys.HOP_INTERVAL))
    }

    @Test
    fun hysteriaV1PasswordUserInfo() {
        val profile = success("hysteria://test-password@example.com:443?sni=example.com#HysteriaPw")
        assertEquals(Protocols.HYSTERIA, profile.type)
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
    }

    @Test
    fun hysteria2WithObfsAndPorts() {
        val line = "hysteria2://test-password@example.com:443?sni=example.com&insecure=1" +
            "&obfs=salamander&obfs-password=test-obfs&up=10&down=100&mport=443%2C1000-2000" +
            "&hopInterval=30s&alpn=h3#Hysteria2"
        val profile = success(line)
        assertEquals(Protocols.HYSTERIA2, profile.type)
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
        assertEquals("salamander", profile.field(FieldKeys.OBFS))
        assertEquals("test-obfs", profile.field(FieldKeys.OBFS_PASSWORD))
        assertEquals("10", profile.field(FieldKeys.UP_MBPS))
        assertEquals("100", profile.field(FieldKeys.DOWN_MBPS))
        assertEquals("443,1000-2000", profile.field(FieldKeys.SERVER_PORTS))
        assertEquals("30s", profile.field(FieldKeys.HOP_INTERVAL))
        assertEquals("h3", profile.field(FieldKeys.ALPN))
    }

    @Test
    fun hysteria2Hy2Alias() {
        val profile = success("hy2://test-password@198.51.100.10:8443#HY2")
        assertEquals(Protocols.HYSTERIA2, profile.type)
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("198.51.100.10", profile.server)
        assertEquals(8443, profile.port)
        assertEquals("HY2", profile.name)
    }

    @Test
    fun hysteria2MissingPasswordFails() {
        val error = failure("hy2://example.com:443#MissingPassword")
        assertEquals(FieldKeys.PASSWORD, error.field)
    }

    // ------------------------------------------------------------ tuic / anytls

    @Test
    fun tuicUuidPassword() {
        val line = "tuic://$uuid:test-password@example.com:443?congestion_control=bbr" +
            "&udp_relay_mode=native&alpn=h3&sni=example.com&allow_insecure=1" +
            "&zero_rtt_handshake=true#TUIC"
        val profile = success(line)
        assertEquals(Protocols.TUIC, profile.type)
        assertEquals(uuid, profile.field(FieldKeys.UUID))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("bbr", profile.field(FieldKeys.CONGESTION_CONTROL))
        assertEquals("native", profile.field(FieldKeys.UDP_RELAY_MODE))
        assertEquals("h3", profile.field(FieldKeys.ALPN))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
        assertEquals("true", profile.field(FieldKeys.ZERO_RTT))
    }

    @Test
    fun tuicPasswordMayContainColon() {
        val profile = success("tuic://$uuid:p:ss@example.com:443#TUICColon")
        assertEquals(uuid, profile.field(FieldKeys.UUID))
        assertEquals("p:ss", profile.field(FieldKeys.PASSWORD))
    }

    @Test
    fun tuicMissingPasswordOrUuidFails() {
        assertEquals(FieldKeys.PASSWORD, failure("tuic://$uuid@example.com:443#NoPassword").field)
        assertEquals(FieldKeys.UUID, failure("tuic://:test-password@example.com:443#NoUuid").field)
    }

    @Test
    fun anytls() {
        val line = "anytls://test-password@example.com:443?sni=example.com&insecure=1" +
            "&fp=chrome&alpn=h2%2Chttp%2F1.1#AnyTLS"
        val profile = success(line)
        assertEquals(Protocols.ANYTLS, profile.type)
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
        assertEquals("chrome", profile.field(FieldKeys.FINGERPRINT))
        assertEquals("h2,http/1.1", profile.field(FieldKeys.ALPN))
        assertEquals("true", profile.field(FieldKeys.TLS))
    }

    // ------------------------------------------------------------ wireguard

    @Test
    fun wireguard() {
        val line = "wireguard://dGVzdC1wcml2YXRlLWtleQ%3D%3D@198.51.100.10:51820" +
            "?publickey=dGVzdC1wdWJsaWMta2V5&address=10.0.0.2%2F32%2Cfd00%3A%3A2%2F128" +
            "&presharedkey=cHNr&mtu=1420&reserved=1%2C2%2C3&keepalive=25#WG%20Node"
        val profile = success(line)
        assertEquals(Protocols.WIREGUARD, profile.type)
        assertEquals("198.51.100.10", profile.server)
        assertEquals(51820, profile.port)
        assertEquals("dGVzdC1wcml2YXRlLWtleQ==", profile.field(FieldKeys.PRIVATE_KEY))
        assertEquals("dGVzdC1wdWJsaWMta2V5", profile.field(FieldKeys.PEER_PUBLIC_KEY))
        assertEquals("cHNr", profile.field(FieldKeys.PRE_SHARED_KEY))
        assertEquals("10.0.0.2/32,fd00::2/128", profile.field(FieldKeys.LOCAL_ADDRESS))
        assertEquals("1420", profile.field(FieldKeys.MTU))
        assertEquals("1,2,3", profile.field(FieldKeys.RESERVED))
        assertEquals("25", profile.field(FieldKeys.PERSISTENT_KEEPALIVE))
        assertEquals("WG Node", profile.name)
    }

    @Test
    fun wireguardWgAlias() {
        val profile = success("wg://dGVzdC1rZXk@example.com:51820?publickey=dGVzdC1wdWI#WG")
        assertEquals(Protocols.WIREGUARD, profile.type)
        assertEquals("example.com", profile.server)
        assertEquals(51820, profile.port)
    }

    @Test
    fun wireguardMissingPeerKeyFails() {
        val error = failure("wireguard://dGVzdC1rZXk@example.com:51820#NoPeer")
        assertEquals(FieldKeys.PEER_PUBLIC_KEY, error.field)
    }

    // ------------------------------------------------------------ naive / ssh

    @Test
    fun naiveHttps() {
        val line = "naive+https://test-user:test-password@example.com:443?sni=example.com&insecure=1#NaiveHTTPS"
        val profile = success(line)
        assertEquals(Protocols.NAIVE, profile.type)
        assertEquals("test-user", profile.field(FieldKeys.USERNAME))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("false", profile.field(FieldKeys.QUIC))
        assertEquals("true", profile.field(FieldKeys.TLS))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
    }

    @Test
    fun naiveQuic() {
        val line = "naive+quic://test-user:test-password@example.com:443?sni=example.com#NaiveQUIC"
        val profile = success(line)
        assertEquals(Protocols.NAIVE, profile.type)
        assertEquals("true", profile.field(FieldKeys.QUIC))
        assertEquals("NaiveQUIC", profile.name)
    }

    @Test
    fun sshPassword() {
        val profile = success("ssh://test-user:test-password@example.com:22#SSH%20Node")
        assertEquals(Protocols.SSH, profile.type)
        assertEquals("test-user", profile.field(FieldKeys.USERNAME))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals(22, profile.port)
        assertEquals("SSH Node", profile.name)
    }

    @Test
    fun sshPrivateKey() {
        val line = "ssh://test-user@example.com:22?privateKey=OPENSSH%20PRIVATE%20KEY" +
            "&privateKeyPassphrase=test-passphrase&hostKey=ssh-ed25519%20AAAA#SSHKey"
        val profile = success(line)
        assertEquals("test-user", profile.field(FieldKeys.USERNAME))
        assertEquals("OPENSSH PRIVATE KEY", profile.field(FieldKeys.SSH_PRIVATE_KEY))
        assertEquals("test-passphrase", profile.field(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE))
        assertEquals("ssh-ed25519 AAAA", profile.field(FieldKeys.HOST_KEY))
        assertTrue(profile.field(FieldKeys.PASSWORD).isEmpty())
    }

    @Test
    fun sshMissingCredentialFails() {
        val error = failure("ssh://test-user@example.com:22#NoCredential")
        assertEquals(FieldKeys.PASSWORD, error.field)
        assertEquals(FieldKeys.USERNAME, failure("ssh://:test-password@example.com:22#NoUser").field)
    }

    // ------------------------------------------------------------ socks / http

    @Test
    fun socks5WithAuth() {
        val profile = success("socks5://test-user:test-password@example.com:1080#SOCKS5")
        assertEquals(Protocols.SOCKS, profile.type)
        assertEquals("5", profile.field(FieldKeys.SOCKS_VERSION))
        assertEquals("test-user", profile.field(FieldKeys.USERNAME))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals(1080, profile.port)
    }

    @Test
    fun socksAliasAndVersions() {
        val socks = success("socks://example.com:1080#SOCKS")
        assertEquals(Protocols.SOCKS, socks.type)
        assertEquals("5", socks.field(FieldKeys.SOCKS_VERSION))
        assertEquals("", socks.field(FieldKeys.USERNAME))
        assertEquals("4", success("socks4://example.com:1080#S4").field(FieldKeys.SOCKS_VERSION))
        assertEquals("4a", success("socks4a://example.com:1080#S4A").field(FieldKeys.SOCKS_VERSION))
        assertEquals("test-user", success("socks5://test-user@example.com:1080#UserOnly").field(FieldKeys.USERNAME))
    }

    @Test
    fun httpProxy() {
        val profile = success(
            "http://test-user:test-password@example.com:8080?path=%2Fproxy&sni=example.com#HTTP%20Proxy",
        )
        assertEquals(Protocols.HTTP, profile.type)
        assertEquals("test-user", profile.field(FieldKeys.USERNAME))
        assertEquals("test-password", profile.field(FieldKeys.PASSWORD))
        assertEquals("false", profile.field(FieldKeys.TLS))
        assertEquals("/proxy", profile.field(FieldKeys.PATH))
        assertEquals("example.com", profile.field(FieldKeys.SNI))
        assertEquals("HTTP Proxy", profile.name)
    }

    @Test
    fun httpsProxyTlsAndInsecure() {
        val profile = success(
            "https://test-user:test-password@example.com:443?sni=example.com&insecure=1&path=%2Fcustom#HTTPS%20Proxy",
        )
        assertEquals(Protocols.HTTP, profile.type)
        assertEquals("true", profile.field(FieldKeys.TLS))
        assertEquals("true", profile.field(FieldKeys.INSECURE))
        assertEquals("/custom", profile.field(FieldKeys.PATH))
        assertEquals("HTTPS Proxy", profile.name)
    }

    @Test
    fun httpPasswordWithColonAndMissingAuth() {
        val profile = success("http://user:p:ss@example.com:8080#Colon")
        assertEquals("user", profile.field(FieldKeys.USERNAME))
        assertEquals("p:ss", profile.field(FieldKeys.PASSWORD))
        val noAuth = success("http://example.com:8080#NoAuth")
        assertEquals("", noAuth.field(FieldKeys.USERNAME))
        assertEquals("false", noAuth.field(FieldKeys.TLS))
    }

    // ------------------------------------------------------------ 编码 / IPv6 / 特殊名字

    @Test
    fun percentEncodedNodeNameWithSpaceChineseHashAndAmpersand() {
        val line = "trojan://test-password@example.com:443" +
            "#My%20%E4%B8%AD%E6%96%87%20%23tag%20%26node"
        val profile = success(line)
        assertEquals("My 中文 #tag &node", profile.name)
        assertEquals("example.com", profile.server)
    }

    @Test
    fun ipv6Literal() {
        val trojan = success("trojan://test-password@[2001:db8::1]:443#IPv6%20Node")
        assertEquals("2001:db8::1", trojan.server)
        assertEquals(443, trojan.port)
        assertEquals("IPv6 Node", trojan.name)

        val vless = success("vless://$uuid@[2001:db8::1]:8443?security=tls&sni=example.com#V6")
        assertEquals("2001:db8::1", vless.server)
        assertEquals(8443, vless.port)
    }

    @Test
    fun hostnameWithHyphen() {
        val profile = success("https://example-node.example.com:443#Dash")
        assertEquals("example-node.example.com", profile.server)
        assertEquals(Protocols.HTTP, profile.type)
    }

    @Test
    fun queryPlusIsNotSpace() {
        val line = "vless://$uuid@example.com:443?security=tls&type=ws" +
            "&path=%2Fpath+plus&host=example.com&alpn=h2#Name+Plus"
        val profile = success(line)
        assertEquals("/path+plus", profile.field(FieldKeys.PATH))
        assertEquals("Name+Plus", profile.name)
        assertEquals("h2", profile.field(FieldKeys.ALPN))
    }

    @Test
    fun pathAndQueryPercentEncoding() {
        val line = "vless://$uuid@example.com:443?security=tls&type=ws" +
            "&path=%2Fws%3Fed%3D2048%26a%3Db%23c&host=example.com&alpn=h2%2Chttp%2F1.1#Encoded"
        val profile = success(line)
        assertEquals("/ws?ed=2048&a=b#c", profile.field(FieldKeys.PATH))
        assertEquals("h2,http/1.1", profile.field(FieldKeys.ALPN))
    }

    // ------------------------------------------------------------ 错误与批量解析

    @Test
    fun missingPortFails() {
        val error = failure("vless://$uuid@example.com?security=tls#NoPort")
        assertEquals("port", error.field)
        assertEquals(1, error.line)
        assertTrue(error.message.contains("端口"))
    }

    @Test
    fun illegalPortFails() {
        assertEquals("port", failure("trojan://test-password@example.com:99999#TooLarge").field)
        assertEquals("port", failure("trojan://test-password@example.com:abc#NotANumber").field)
    }

    @Test
    fun unknownSchemeFails() {
        val error = failure("foo://bar")
        assertEquals("scheme", error.field)
        assertTrue(error.message.contains("foo"))
    }

    @Test
    fun missingSchemeFails() {
        val error = failure("not-a-link")
        assertEquals("scheme", error.field)
    }

    @Test
    fun errorLineNumberIsForwarded() {
        val error = failure("vless://example.com:443#x", lineNumber = 42)
        assertEquals(42, error.line)
        assertEquals(FieldKeys.UUID, error.field)
    }

    @Test
    fun parseLinesSkipsBlankAndCommentsAndReportsAllErrors() {
        val text = listOf(
            "# comment line",
            "",
            validSs,
            "bad-link",
            "vless://example.com:443#missingUuid",
            "hysteria2://test-password@example.com:443#ok2",
            "foo://bar",
        ).joinToString("\n")
        val result = LinkParser.parseLines(text)
        assertEquals(2, result.profiles.size)
        assertEquals(listOf("ok1", "ok2"), result.profiles.map { it.name })
        assertEquals(3, result.errors.size)
        assertEquals(4, result.errors[0].line)
        assertEquals("scheme", result.errors[0].field)
        assertEquals("bad-link", result.errors[0].input)
        assertEquals(5, result.errors[1].line)
        assertEquals(FieldKeys.UUID, result.errors[1].field)
        assertEquals(7, result.errors[2].line)
        assertEquals("scheme", result.errors[2].field)
        assertEquals("foo://bar", result.errors[2].input)
    }

    @Test
    fun parseLinesGeneratesUniqueIds() {
        val text = validSs + "\n" + "hysteria2://test-password@example.com:443#ok2"
        val result = LinkParser.parseLines(text)
        assertEquals(2, result.profiles.size)
        assertNotEquals(result.profiles[0].id, result.profiles[1].id)
        assertTrue(result.profiles.all { it.id.isNotBlank() })
    }

    @Test
    fun parseLinesEmptyText() {
        val result = LinkParser.parseLines("")
        assertTrue(result.profiles.isEmpty())
        assertTrue(result.errors.isEmpty())
    }

    @Test
    fun auditHysteria2PinSha256IsCertPinNotUtlsFingerprint() {
        val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val outcome = LinkParser.parseLink("hysteria2://test-password@example.com:443?pinSHA256=$pin&fp=chrome#hy2", 1)
        val profile = (outcome as LinkOutcome.Success).profile
        assertEquals(pin, profile.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("chrome", profile.field(FieldKeys.FINGERPRINT))
    }

    @Test
    fun auditXrayVmessPcsIsCertPin() {
        val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val vmessJson = """{"v":"2","ps":"vm","add":"example.com","port":"443","id":"11111111-2222-3333-4444-555555555555","aid":"0","scy":"auto","net":"tcp","type":"none","host":"","path":"","tls":"tls","sni":"example.com","pcs":"$pin","fp":"chrome"}"""
        val encoded = java.util.Base64.getEncoder().encodeToString(vmessJson.toByteArray(Charsets.UTF_8))
        val profile = (LinkParser.parseLink("vmess://$encoded", 1) as LinkOutcome.Success).profile
        assertEquals(pin, profile.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("chrome", profile.field(FieldKeys.FINGERPRINT))
    }

    @Test
    fun auditHopIntervalPreservesUnits() {
        assertEquals("30s", LinkSupport.normalizeHopInterval("30"))
        assertEquals("30s", LinkSupport.normalizeHopInterval("30s"))
        assertEquals("30s", LinkSupport.normalizeHopInterval(" 30 S "))
        assertEquals("500ms", LinkSupport.normalizeHopInterval("500ms"))
        assertEquals("2m", LinkSupport.normalizeHopInterval("2m"))
        assertEquals("1h", LinkSupport.normalizeHopInterval("1h"))
        assertEquals("1.5s", LinkSupport.normalizeHopInterval("1.50s"))
        assertNull(LinkSupport.normalizeHopInterval("abc"))
        assertNull(LinkSupport.normalizeHopInterval(""))
    }

    @Test
    fun auditHeaderTypeHttpAndVlessEncryptionMarkedUnsupported() {
        val vless = success(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443" +
                "?security=tls&type=tcp&headerType=http&encryption=mlkem768x25519plus#V",
        )
        assertEquals("http", vless.field(FieldKeys.HEADER_TYPE))
        assertNotNull(vless.unsupportedReason)
        assertTrue(vless.unsupportedReason!!.contains("headerType=http"))
        assertTrue(vless.unsupportedReason!!.contains("encryption=mlkem768x25519plus"))
        assertEquals("mlkem768x25519plus", vless.field(FieldKeys.ENCRYPTION))

        val plain = success("vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&encryption=none#V")
        assertNull(plain.unsupportedReason)
    }

    @Test
    fun auditCertPinHexAndColonConvertedToBase64() {
        val hex = "a".repeat(64)
        val expected = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { 0xaa.toByte() })
        val fromHex = success(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls&pinSHA256=$hex#V",
        )
        assertEquals(expected, fromHex.field(FieldKeys.CERT_PIN_SHA256))

        val colon = "aa:" + "AA:".repeat(30) + "AA"
        val fromColon = success(
            "trojan://test-password@example.com:443?security=tls&pinSHA256=${java.net.URLEncoder.encode(colon, "UTF-8")}#T",
        )
        assertEquals(expected, fromColon.field(FieldKeys.CERT_PIN_SHA256))
    }

    @Test
    fun auditTuicAndAnyTlsCertPinParsedLikeVlessTrojan() {
        val pin = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        val tuic = success(
            "tuic://$uuid:test-password@example.com:443" +
                "?sni=example.com&alpn=h3&fp=chrome&pinSHA256=${java.net.URLEncoder.encode(pin, "UTF-8")}#TUIC",
        )
        assertEquals(Protocols.TUIC, tuic.type)
        assertEquals(pin, tuic.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("chrome", tuic.field(FieldKeys.FINGERPRINT))
        assertEquals("example.com", tuic.field(FieldKeys.SNI))

        // Xray 分享链接的 pcs 别名同样按证书 pin 解析，不能当 uTLS 指纹。
        val anytls = success(
            "anytls://test-password@example.com:443" +
                "?sni=example.com&fp=firefox&pcs=${java.net.URLEncoder.encode(pin, "UTF-8")}#AnyTLS",
        )
        assertEquals(Protocols.ANYTLS, anytls.type)
        assertEquals(pin, anytls.field(FieldKeys.CERT_PIN_SHA256))
        assertEquals("firefox", anytls.field(FieldKeys.FINGERPRINT))

        // hex / 冒号格式的 SHA-256 同样转换为 base64 SPKI。
        val hex = "a".repeat(64)
        val expected = Base64.getEncoder().encodeToString(ByteArray(32) { 0xaa.toByte() })
        val fromHex = success(
            "tuic://$uuid:test-password@example.com:443?pinSHA256=$hex#T",
        )
        assertEquals(expected, fromHex.field(FieldKeys.CERT_PIN_SHA256))
        val colon = "aa:" + "AA:".repeat(30) + "AA"
        val fromColon = success(
            "anytls://test-password@example.com:443" +
                "?pinSHA256=${java.net.URLEncoder.encode(colon, "UTF-8")}#A",
        )
        assertEquals(expected, fromColon.field(FieldKeys.CERT_PIN_SHA256))
    }
}
