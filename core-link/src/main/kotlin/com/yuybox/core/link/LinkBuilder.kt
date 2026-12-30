package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.util.Locale

/**
 * 把 [ProxyProfile] 重新导出为可再次被 [LinkParser.parseLink] 解析的分享链接，
 * 供二维码、文本分享使用。不支持的协议/缺少必需字段时返回 null。
 */
object LinkBuilder {
    /** 生成分享链接；无法表示时返回 null。 */
    fun toLink(profile: ProxyProfile): String? {
        val server = profile.server.trim()
        if (server.isEmpty() || profile.port !in 1..65535) return null
        val authority = authority(server, profile.port)
        return when (profile.type.trim().lowercase(Locale.ROOT)) {
            Protocols.SHADOWSOCKS -> buildShadowsocks(profile, authority)
            Protocols.VMESS -> buildVmess(profile)
            Protocols.VLESS -> buildVless(profile, authority)
            Protocols.TROJAN -> buildTrojan(profile, authority)
            Protocols.HYSTERIA -> buildHysteria(profile, authority)
            Protocols.HYSTERIA2 -> buildHysteria2(profile, authority)
            Protocols.TUIC -> buildTuic(profile, authority)
            Protocols.ANYTLS -> buildAnytls(profile, authority)
            Protocols.WIREGUARD -> buildWireguard(profile, authority)
            Protocols.NAIVE -> buildNaive(profile, authority)
            Protocols.SSH -> buildSsh(profile, authority)
            Protocols.SOCKS -> buildSocks(profile, authority)
            Protocols.HTTP -> buildHttp(profile, authority)
            else -> null
        }
    }

    private fun buildShadowsocks(profile: ProxyProfile, authority: String): String? {
        val method = profile.field(FieldKeys.METHOD)
        val password = profile.field(FieldKeys.PASSWORD)
        if (method.isBlank() || password.isEmpty()) return null
        val plugin = profile.field(FieldKeys.PLUGIN)
        val pluginOpts = profile.field(FieldKeys.PLUGIN_OPTS)
        if (plugin.isBlank() && pluginOpts.isNotBlank()) return null
        val pluginValue = if (plugin.isNotBlank() && pluginOpts.isNotBlank()) "$plugin;$pluginOpts" else plugin
        val query = buildQuery(listOf("plugin" to pluginValue))
        val userInfo = UrlCodec.base64UrlEncodeNoPadding("$method:$password")
        val base = "ss://$userInfo@$authority" + if (query.isNotEmpty()) "/?$query" else ""
        return base + fragment(profile.name)
    }

    private fun buildVmess(profile: ProxyProfile): String? {
        val uuid = profile.field(FieldKeys.UUID).trim()
        if (uuid.isEmpty()) return null
        val network = LinkSupport.normalizeNetwork(profile.field(FieldKeys.NETWORK).ifBlank { "tcp" })
        val reality = profile.fieldBool(FieldKeys.REALITY) || profile.field(FieldKeys.SECURITY) == "reality"
        if (reality && profile.field(FieldKeys.PUBLIC_KEY).isBlank()) return null
        val tls = profile.fieldBool(FieldKeys.TLS) || reality
        val tlsValue = when {
            reality -> "reality"
            tls -> "tls"
            else -> ""
        }
        val mode = profile.field(FieldKeys.MODE)
        val headerType = profile.field(FieldKeys.HEADER_TYPE)
        val typeValue = if (network == "grpc" || network == "xhttp") mode.ifBlank { headerType } else headerType
        val json = buildJsonObject {
            put("v", JsonPrimitive("2"))
            put("ps", JsonPrimitive(profile.name))
            put("add", JsonPrimitive(profile.server))
            put("port", JsonPrimitive(profile.port.toString()))
            put("id", JsonPrimitive(uuid))
            put("aid", JsonPrimitive(profile.field(FieldKeys.ALTER_ID, "0")))
            put("scy", JsonPrimitive(profile.field(FieldKeys.SECURITY, "auto")))
            put("net", JsonPrimitive(network))
            put("type", JsonPrimitive(typeValue))
            put("host", JsonPrimitive(profile.field(FieldKeys.HOST)))
            put("path", JsonPrimitive(profile.field(FieldKeys.PATH)))
            put("tls", JsonPrimitive(tlsValue))
            if (profile.field(FieldKeys.SNI).isNotBlank()) put("sni", JsonPrimitive(profile.field(FieldKeys.SNI)))
            if (profile.field(FieldKeys.ALPN).isNotBlank()) put("alpn", JsonPrimitive(profile.field(FieldKeys.ALPN)))
            if (profile.field(FieldKeys.FINGERPRINT).isNotBlank()) {
                put("fp", JsonPrimitive(profile.field(FieldKeys.FINGERPRINT)))
            }
            if (profile.field(FieldKeys.SERVICE_NAME).isNotBlank()) {
                put("serviceName", JsonPrimitive(profile.field(FieldKeys.SERVICE_NAME)))
            }
            if (mode.isNotBlank()) put("mode", JsonPrimitive(mode))
            if (profile.field(FieldKeys.PACKET_ENCODING).isNotBlank()) {
                put("packetEncoding", JsonPrimitive(profile.field(FieldKeys.PACKET_ENCODING)))
            }
            if (profile.fieldBool(FieldKeys.INSECURE)) put("insecure", JsonPrimitive("true"))
            if (profile.field(FieldKeys.CERT_PIN_SHA256).isNotBlank()) {
                put("pcs", JsonPrimitive(profile.field(FieldKeys.CERT_PIN_SHA256)))
            }
            if (reality) {
                put("pbk", JsonPrimitive(profile.field(FieldKeys.PUBLIC_KEY)))
                profile.field(FieldKeys.SPIDER_X).takeIf { it.isNotBlank() }?.let { put("spx", JsonPrimitive(it)) }
                if (profile.field(FieldKeys.SHORT_ID).isNotBlank()) {
                    put("sid", JsonPrimitive(profile.field(FieldKeys.SHORT_ID)))
                }
            }
        }
        return "vmess://" + UrlCodec.base64Encode(json.toString())
    }

    private fun buildVless(profile: ProxyProfile, authority: String): String? {
        val uuid = profile.field(FieldKeys.UUID).trim()
        if (uuid.isEmpty()) return null
        val network = LinkSupport.normalizeNetwork(profile.field(FieldKeys.NETWORK).ifBlank { "tcp" })
        val reality = profile.fieldBool(FieldKeys.REALITY) || profile.field(FieldKeys.SECURITY) == "reality"
        val tls = profile.fieldBool(FieldKeys.TLS) || reality || profile.field(FieldKeys.SECURITY) == "tls"
        val params = ArrayList<Pair<String, String>>()
        params.add("encryption" to profile.field(FieldKeys.ENCRYPTION, "none").ifBlank { "none" })
        params.add("flow" to profile.field(FieldKeys.FLOW))
        params.add("security" to if (reality) "reality" else if (tls) "tls" else "none")
        if (reality) {
            val publicKey = profile.field(FieldKeys.PUBLIC_KEY)
            if (publicKey.isBlank()) return null
            params.add("pbk" to publicKey)
            params.add("sid" to profile.field(FieldKeys.SHORT_ID))
            params.add("spx" to profile.field(FieldKeys.SPIDER_X))
        }
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        params.add("fp" to profile.field(FieldKeys.FINGERPRINT))
        params.add("ech" to profile.field(FieldKeys.ECH_CONFIG))
        params.add("type" to network)
        params.add("host" to profile.field(FieldKeys.HOST))
        params.add("path" to profile.field(FieldKeys.PATH))
        params.add("serviceName" to profile.field(FieldKeys.SERVICE_NAME))
        params.add("mode" to profile.field(FieldKeys.MODE))
        params.add("headerType" to profile.field(FieldKeys.HEADER_TYPE))
        params.add("packetEncoding" to profile.field(FieldKeys.PACKET_ENCODING))
        params.add("mux" to profile.field(FieldKeys.MUX))
        params.add("muxMaxStreams" to profile.field(FieldKeys.MUX_MAX_STREAMS))
        params.add("muxMinStreams" to profile.field(FieldKeys.MUX_MIN_STREAMS))
        params.add("muxPadding" to profile.field(FieldKeys.MUX_PADDING))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("allowInsecure" to "1")
        params.add("pinSHA256" to profile.field(FieldKeys.CERT_PIN_SHA256))
        val base = "vless://${UrlCodec.percentEncode(uuid)}@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildTrojan(profile: ProxyProfile, authority: String): String? {
        val password = profile.field(FieldKeys.PASSWORD)
        if (password.isEmpty()) return null
        val reality = profile.fieldBool(FieldKeys.REALITY)
        val tls = if (profile.fields.containsKey(FieldKeys.TLS)) {
            profile.fieldBool(FieldKeys.TLS) || reality
        } else {
            true
        }
        val params = ArrayList<Pair<String, String>>()
        params.add(
            "security" to when {
                reality -> "reality"
                tls -> "tls"
                else -> "none"
            },
        )
        if (reality) {
            val publicKey = profile.field(FieldKeys.PUBLIC_KEY)
            if (publicKey.isBlank()) return null
            params.add("pbk" to publicKey)
            params.add("sid" to profile.field(FieldKeys.SHORT_ID))
            params.add("spx" to profile.field(FieldKeys.SPIDER_X))
        }
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        params.add("fp" to profile.field(FieldKeys.FINGERPRINT))
        params.add("type" to LinkSupport.normalizeNetwork(profile.field(FieldKeys.NETWORK).ifBlank { "tcp" }))
        params.add("host" to profile.field(FieldKeys.HOST))
        params.add("path" to profile.field(FieldKeys.PATH))
        params.add("serviceName" to profile.field(FieldKeys.SERVICE_NAME))
        params.add("mode" to profile.field(FieldKeys.MODE))
        params.add("headerType" to profile.field(FieldKeys.HEADER_TYPE))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("allowInsecure" to "1")
        params.add("pinSHA256" to profile.field(FieldKeys.CERT_PIN_SHA256))
        val base = "trojan://${UrlCodec.percentEncode(password)}@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildHysteria(profile: ProxyProfile, authority: String): String? {
        val auth = profile.field(FieldKeys.AUTH)
        val password = profile.field(FieldKeys.PASSWORD)
        if (auth.isBlank() && password.isBlank()) return null
        val params = ArrayList<Pair<String, String>>()
        if (auth.isNotBlank()) params.add("auth" to auth) else params.add("password" to password)
        params.add("peer" to profile.field(FieldKeys.SNI))
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("upmbps" to profile.field(FieldKeys.UP_MBPS))
        params.add("downmbps" to profile.field(FieldKeys.DOWN_MBPS))
        params.add("obfs" to profile.field(FieldKeys.OBFS))
        params.add("obfsParam" to profile.field(FieldKeys.OBFS_PASSWORD))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        params.add("mport" to profile.field(FieldKeys.SERVER_PORTS))
        params.add("hopInterval" to profile.field(FieldKeys.HOP_INTERVAL))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("insecure" to "1")
        params.add("pinSHA256" to profile.field(FieldKeys.CERT_PIN_SHA256))
        return assemble("hysteria://$authority", buildQuery(params), fragment(profile.name))
    }

    private fun buildHysteria2(profile: ProxyProfile, authority: String): String? {
        val password = profile.field(FieldKeys.PASSWORD)
        if (password.isEmpty()) return null
        val params = ArrayList<Pair<String, String>>()
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("obfs" to profile.field(FieldKeys.OBFS))
        params.add("obfs-password" to profile.field(FieldKeys.OBFS_PASSWORD))
        params.add("up" to profile.field(FieldKeys.UP_MBPS))
        params.add("down" to profile.field(FieldKeys.DOWN_MBPS))
        params.add("mport" to profile.field(FieldKeys.SERVER_PORTS))
        params.add("hopInterval" to profile.field(FieldKeys.HOP_INTERVAL))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        params.add("fp" to profile.field(FieldKeys.FINGERPRINT))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("insecure" to "1")
        params.add("pinSHA256" to profile.field(FieldKeys.CERT_PIN_SHA256))
        val base = "hysteria2://${UrlCodec.percentEncode(password)}@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildTuic(profile: ProxyProfile, authority: String): String? {
        val uuid = profile.field(FieldKeys.UUID).trim()
        val password = profile.field(FieldKeys.PASSWORD)
        if (uuid.isEmpty() || password.isEmpty()) return null
        val params = ArrayList<Pair<String, String>>()
        params.add("congestion_control" to profile.field(FieldKeys.CONGESTION_CONTROL))
        params.add("udp_relay_mode" to profile.field(FieldKeys.UDP_RELAY_MODE))
        params.add("zero_rtt_handshake" to profile.field(FieldKeys.ZERO_RTT))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("fp" to profile.field(FieldKeys.FINGERPRINT))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("allow_insecure" to "1")
        params.add("pinSHA256" to profile.field(FieldKeys.CERT_PIN_SHA256))
        val userInfo = UrlCodec.percentEncode(uuid) + ":" + UrlCodec.percentEncode(password)
        val base = "tuic://$userInfo@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildAnytls(profile: ProxyProfile, authority: String): String? {
        val password = profile.field(FieldKeys.PASSWORD)
        if (password.isEmpty()) return null
        val params = ArrayList<Pair<String, String>>()
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("fp" to profile.field(FieldKeys.FINGERPRINT))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("insecure" to "1")
        params.add("pinSHA256" to profile.field(FieldKeys.CERT_PIN_SHA256))
        val base = "anytls://${UrlCodec.percentEncode(password)}@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildWireguard(profile: ProxyProfile, authority: String): String? {
        val privateKey = profile.field(FieldKeys.PRIVATE_KEY)
        val peerPublicKey = profile.field(FieldKeys.PEER_PUBLIC_KEY)
        if (privateKey.isEmpty() || peerPublicKey.isEmpty()) return null
        val params = ArrayList<Pair<String, String>>()
        params.add("publickey" to peerPublicKey)
        params.add("address" to profile.field(FieldKeys.LOCAL_ADDRESS))
        params.add("presharedkey" to profile.field(FieldKeys.PRE_SHARED_KEY))
        params.add("mtu" to profile.field(FieldKeys.MTU))
        params.add("reserved" to profile.field(FieldKeys.RESERVED))
        params.add("keepalive" to profile.field(FieldKeys.PERSISTENT_KEEPALIVE))
        val base = "wireguard://${UrlCodec.percentEncode(privateKey)}@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildNaive(profile: ProxyProfile, authority: String): String? {
        val username = profile.field(FieldKeys.USERNAME)
        val password = profile.field(FieldKeys.PASSWORD)
        if (username.isEmpty() || password.isEmpty()) return null
        val params = ArrayList<Pair<String, String>>()
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("alpn" to profile.field(FieldKeys.ALPN))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("insecure" to "1")
        // 与解析/配置生成统一：QUIC -> naive+quic；TLS 字段为 true -> naive+https；否则 naive+http（明文）。
        val scheme = when {
            profile.fieldBool(FieldKeys.QUIC) -> "naive+quic"
            profile.fieldBool(FieldKeys.TLS) -> "naive+https"
            else -> "naive+http"
        }
        val userInfo = UrlCodec.percentEncode(username) + ":" + UrlCodec.percentEncode(password)
        val base = "$scheme://$userInfo@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildSsh(profile: ProxyProfile, authority: String): String? {
        val username = profile.field(FieldKeys.USERNAME)
        val password = profile.field(FieldKeys.PASSWORD)
        val privateKey = profile.field(FieldKeys.SSH_PRIVATE_KEY)
        if (username.isEmpty() || (password.isEmpty() && privateKey.isEmpty())) return null
        val params = ArrayList<Pair<String, String>>()
        params.add("privateKey" to privateKey)
        params.add("privateKeyPassphrase" to profile.field(FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE))
        params.add("hostKey" to profile.field(FieldKeys.HOST_KEY))
        val userInfo = if (password.isNotEmpty()) {
            UrlCodec.percentEncode(username) + ":" + UrlCodec.percentEncode(password)
        } else {
            UrlCodec.percentEncode(username)
        }
        val base = "ssh://$userInfo@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    private fun buildSocks(profile: ProxyProfile, authority: String): String? {
        val version = profile.field(FieldKeys.SOCKS_VERSION, "5").trim().lowercase(Locale.ROOT)
        val scheme = when (version) {
            "4" -> "socks4"
            "4a" -> "socks4a"
            else -> "socks5"
        }
        val userInfo = userInfo(profile.field(FieldKeys.USERNAME), profile.field(FieldKeys.PASSWORD))
        val base = if (userInfo == null) "$scheme://$authority" else "$scheme://$userInfo@$authority"
        return assemble(base, "", fragment(profile.name))
    }

    private fun buildHttp(profile: ProxyProfile, authority: String): String? {
        val userInfo = userInfo(profile.field(FieldKeys.USERNAME), profile.field(FieldKeys.PASSWORD))
        val scheme = if (profile.fieldBool(FieldKeys.TLS)) "https" else "http"
        val params = ArrayList<Pair<String, String>>()
        params.add("sni" to profile.field(FieldKeys.SNI))
        params.add("path" to profile.field(FieldKeys.PATH))
        if (profile.fieldBool(FieldKeys.INSECURE)) params.add("insecure" to "1")
        val base = if (userInfo == null) "$scheme://$authority" else "$scheme://$userInfo@$authority"
        return assemble(base, buildQuery(params), fragment(profile.name))
    }

    // ---------------------------------------------------------------- 辅助

    private fun authority(server: String, port: Int): String {
        val host = if (server.contains(':') && !(server.startsWith("[") && server.endsWith("]"))) {
            "[$server]"
        } else {
            server
        }
        return "$host:$port"
    }

    /** 生成 userinfo；密码/用户名里的 `:`、`@` 等都会 percent-encode。 */
    private fun userInfo(username: String, password: String): String? {
        if (username.isEmpty() && password.isEmpty()) return null
        val encodedUser = UrlCodec.percentEncode(username)
        return if (password.isEmpty()) encodedUser else "$encodedUser:${UrlCodec.percentEncode(password)}"
    }

    private fun fragment(name: String): String =
        if (name.isBlank()) "" else "#" + UrlCodec.percentEncode(name)

    private fun buildQuery(params: List<Pair<String, String>>): String {
        val builder = StringBuilder()
        for ((key, value) in params) {
            if (value.isBlank()) continue
            if (builder.isNotEmpty()) builder.append('&')
            builder.append(key).append('=').append(UrlCodec.percentEncode(value))
        }
        return builder.toString()
    }

    private fun assemble(base: String, query: String, fragment: String): String = buildString {
        append(base)
        if (query.isNotEmpty()) append('?').append(query)
        append(fragment)
    }
}
