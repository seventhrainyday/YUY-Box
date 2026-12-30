package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/** 单行解析失败信息；[line] 为 1-based 行号，[field] 指出出错的字段（可为 null）。 */
data class ParseError(
    val line: Int,
    val input: String,
    val message: String,
    val field: String? = null,
)

/** 单条链接的解析结果。 */
sealed interface LinkOutcome {
    data class Success(val profile: ProxyProfile) : LinkOutcome
    data class Failure(val error: ParseError) : LinkOutcome
}

/** 批量解析结果：成功节点与逐行错误。 */
data class ParseResult(
    val profiles: List<ProxyProfile>,
    val errors: List<ParseError>,
)

/**
 * 分享链接解析器。
 *
 * 支持 shadowsocks(SIP002/整体 base64)、vmess、vless、trojan、hysteria、
 * hysteria2/hy2、tuic、anytls、wireguard/wg、naive+https/quic/http、ssh、
 * socks/socks5/socks4/socks4a、http/https。
 *
 * 约定：
 * - URL 的 path/query/fragment 使用 RFC 3986 percent-decoding，`+` 不转空格；
 * - 每个失败行都会生成 [ParseError]，不做静默丢弃；
 * - XHTTP、kcp 等 sing-box 1.14.11 不支持的传输保留节点并写入 unsupportedReason；
 * - 未知 scheme 直接产生 field=scheme 的错误。
 */
object LinkParser {
    private val schemeRegex = Regex("^[a-z][a-z0-9+.-]*$")

    /**
     * 逐行解析文本：空行与以 `#` 开头的纯注释行跳过，其余每行都进入 [parseLink]。
     * 行号从 1 开始，错误里的 input 保留原始行内容。
     */
    fun parseLines(text: String): ParseResult {
        val profiles = ArrayList<ProxyProfile>()
        val errors = ArrayList<ParseError>()
        val lines = text.split("\r\n", "\n", "\r")
        for ((index, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            when (val outcome = parseLink(rawLine, index + 1)) {
                is LinkOutcome.Success -> profiles.add(outcome.profile)
                is LinkOutcome.Failure -> errors.add(outcome.error)
            }
        }
        return ParseResult(profiles, errors)
    }

    /** 解析一条分享链接。 */
    fun parseLink(line: String, lineNumber: Int = 1): LinkOutcome {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) {
            return LinkOutcome.Failure(ParseError(lineNumber, line, "链接为空", "link"))
        }
        val schemeEnd = trimmed.indexOf("://")
        if (schemeEnd <= 0) {
            return LinkOutcome.Failure(ParseError(lineNumber, line, "链接缺少 scheme:// 前缀", "scheme"))
        }
        val scheme = trimmed.substring(0, schemeEnd).lowercase(Locale.ROOT)
        if (!schemeRegex.matches(scheme)) {
            return LinkOutcome.Failure(ParseError(lineNumber, line, "非法的链接 scheme: $scheme", "scheme"))
        }
        val body = trimmed.substring(schemeEnd + 3)
        return try {
            val profile = when (scheme) {
                "ss" -> parseShadowsocks(body)
                "vmess" -> parseVmess(body)
                "vless" -> parseVless(body)
                "trojan" -> parseTrojan(body)
                "hysteria" -> parseHysteria(body)
                "hysteria2", "hy2" -> parseHysteria2(body)
                "tuic" -> parseTuic(body)
                "anytls" -> parseAnyTls(body)
                "wireguard", "wg" -> parseWireguard(body)
                "naive+https" -> parseNaive(body, quic = false, cleartext = false)
                "naive+quic" -> parseNaive(body, quic = true, cleartext = false)
                "naive+http" -> parseNaive(body, quic = false, cleartext = true)
                "ssh" -> parseSsh(body)
                "socks", "socks5", "socks5h" -> parseSocks(body, "5")
                "socks4" -> parseSocks(body, "4")
                "socks4a" -> parseSocks(body, "4a")
                "http" -> parseHttp(body, tls = false)
                "https" -> parseHttp(body, tls = true)
                else -> throw LinkParseException("不支持的链接协议: $scheme", "scheme")
            }
            LinkOutcome.Success(profile)
        } catch (e: LinkParseException) {
            LinkOutcome.Failure(ParseError(lineNumber, line, e.message ?: "链接解析失败", e.field))
        } catch (e: Exception) {
            LinkOutcome.Failure(
                ParseError(lineNumber, line, "链接解析失败: ${e.message ?: e.javaClass.simpleName}", null),
            )
        }
    }

    // ---------------------------------------------------------------- 通用 URL 结构

    private data class ParsedLink(
        val rawUserInfo: String?,
        val server: String,
        val port: Int,
        val path: String,
        val query: Map<String, String>,
        val fragment: String?,
    )

    private fun parseStandardLink(body: String): ParsedLink {
        val hash = body.indexOf('#')
        val beforeFragment = if (hash >= 0) body.substring(0, hash) else body
        val fragmentRaw = if (hash >= 0) body.substring(hash + 1) else null

        val question = beforeFragment.indexOf('?')
        val main = if (question >= 0) beforeFragment.substring(0, question) else beforeFragment
        val queryRaw = if (question >= 0) beforeFragment.substring(question + 1) else ""

        val slash = main.indexOf('/')
        val authority = if (slash >= 0) main.substring(0, slash) else main
        val pathRaw = if (slash >= 0) main.substring(slash) else ""

        val at = authority.lastIndexOf('@')
        val rawUserInfo = if (at >= 0) authority.substring(0, at) else null
        val hostPort = if (at >= 0) authority.substring(at + 1) else authority
        val (server, port) = parseHostPort(hostPort)
        return ParsedLink(
            rawUserInfo = rawUserInfo,
            server = server,
            port = port,
            path = UrlCodec.percentDecode(pathRaw),
            query = parseQuery(queryRaw),
            fragment = fragmentRaw?.let { UrlCodec.percentDecode(it) },
        )
    }

    private fun parseHostPort(input: String): Pair<String, Int> {
        val text = input.trim()
        if (text.isEmpty()) throw LinkParseException("缺少服务器地址", "server")
        val host: String
        val portRaw: String
        if (text.startsWith("[")) {
            val end = text.indexOf(']')
            if (end < 0) throw LinkParseException("IPv6 服务器地址缺少 ]", "server")
            host = text.substring(1, end)
            val rest = text.substring(end + 1)
            if (rest.isEmpty()) throw LinkParseException("缺少端口", "port")
            if (!rest.startsWith(":")) throw LinkParseException("服务器地址格式非法: $text", "server")
            portRaw = rest.substring(1)
        } else {
            val colon = text.lastIndexOf(':')
            if (colon < 0) throw LinkParseException("缺少端口（需要 host:port）", "port")
            if (text.indexOf(':') != colon) {
                throw LinkParseException("IPv6 地址需要使用 [地址]:端口 形式", "server")
            }
            host = text.substring(0, colon)
            portRaw = text.substring(colon + 1)
        }
        if (host.isBlank()) throw LinkParseException("缺少服务器地址", "server")
        if (portRaw.isBlank()) throw LinkParseException("缺少端口", "port")
        val port = portRaw.trim().toIntOrNull() ?: throw LinkParseException("端口非法: $portRaw", "port")
        if (port !in 1..65535) throw LinkParseException("端口超出范围（1-65535）: $port", "port")
        return UrlCodec.percentDecode(host) to port
    }

    /** query 使用 percent-decoding，`+` 保留为 `+`；重复 key 以最后一次为准。 */
    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = UrlCodec.percentDecode(if (eq >= 0) part.substring(0, eq) else part)
            val value = UrlCodec.percentDecode(if (eq >= 0) part.substring(eq + 1) else "")
            if (key.isNotEmpty()) result[key] = value
        }
        return result
    }

    private fun queryValue(query: Map<String, String>, vararg keys: String): String? {
        for (key in keys) {
            val value = query[key]
            if (value != null) return value
        }
        return null
    }

    private fun parseBoolish(value: String?): Boolean? = when (value?.trim()?.lowercase(Locale.ROOT)) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> null
    }

    private fun pickName(preferred: String?, fragment: String?, server: String, port: Int): String {
        val preferredName = preferred?.trim()
        if (!preferredName.isNullOrEmpty()) return preferredName
        val fragmentName = fragment?.trim()
        if (!fragmentName.isNullOrEmpty()) return fragmentName
        return "$server:$port"
    }

    private fun applyInsecure(fields: MutableMap<String, String>, query: Map<String, String>) {
        val value = queryValue(query, "insecure", "allowInsecure", "allow_insecure", "skip-cert-verify")
        if (parseBoolish(value) == true) fields[FieldKeys.INSECURE] = "true"
    }

    private fun putField(fields: MutableMap<String, String>, key: String, value: String?) {
        if (value != null && value.isNotBlank()) fields[key] = value
    }

    // ---------------------------------------------------------------- 协议实现

    private fun parseShadowsocks(body: String): ProxyProfile {
        val hash = body.indexOf('#')
        val beforeFragment = if (hash >= 0) body.substring(0, hash) else body
        val fragment = if (hash >= 0) UrlCodec.percentDecode(body.substring(hash + 1)) else null

        val question = beforeFragment.indexOf('?')
        val main = if (question >= 0) beforeFragment.substring(0, question) else beforeFragment
        val query = parseQuery(if (question >= 0) beforeFragment.substring(question + 1) else "")

        val fields = LinkedHashMap<String, String>()
        val server: String
        val port: Int
        val at = main.lastIndexOf('@')
        if (at >= 0) {
            // SIP002: base64(method:password)@host:port[/?plugin=...]，也兼容明文 method:password。
            val userInfoRaw = main.substring(0, at)
            val hostPart = main.substring(at + 1).substringBefore('/')
            val (parsedServer, parsedPort) = parseHostPort(hostPart)
            server = parsedServer
            port = parsedPort
            val decodedUserInfo = if (userInfoRaw.contains(':')) {
                UrlCodec.percentDecode(userInfoRaw)
            } else {
                UrlCodec.base64Decode(userInfoRaw) ?: UrlCodec.percentDecode(userInfoRaw)
            }
            val (method, password) = splitMethodPassword(decodedUserInfo)
            fields[FieldKeys.METHOD] = method
            fields[FieldKeys.PASSWORD] = password
        } else {
            // 旧格式: base64(method:password@host:port)
            val decoded = UrlCodec.base64Decode(main)
                ?: throw LinkParseException("Shadowsocks 链接缺少服务器信息或 base64 无法解码", "link")
            val decodedAt = decoded.lastIndexOf('@')
            if (decodedAt < 0) throw LinkParseException("Shadowsocks 链接缺少服务器信息", "server")
            val (parsedServer, parsedPort) = parseHostPort(decoded.substring(decodedAt + 1).substringBefore('/'))
            server = parsedServer
            port = parsedPort
            val (method, password) = splitMethodPassword(decoded.substring(0, decodedAt))
            fields[FieldKeys.METHOD] = method
            fields[FieldKeys.PASSWORD] = password
        }

        val pluginRaw = query["plugin"]
        if (pluginRaw != null && pluginRaw.isNotBlank()) {
            val semicolon = pluginRaw.indexOf(';')
            if (semicolon >= 0) {
                val plugin = pluginRaw.substring(0, semicolon).trim()
                val opts = pluginRaw.substring(semicolon + 1)
                if (plugin.isNotEmpty()) fields[FieldKeys.PLUGIN] = plugin
                if (opts.isNotEmpty()) fields[FieldKeys.PLUGIN_OPTS] = opts
            } else {
                fields[FieldKeys.PLUGIN] = pluginRaw.trim()
            }
        }

        return LinkSupport.newProfile(
            type = Protocols.SHADOWSOCKS,
            name = pickName(null, fragment, server, port),
            server = server,
            port = port,
            fields = fields,
        )
    }

    private fun splitMethodPassword(decoded: String): Pair<String, String> {
        val colon = decoded.indexOf(':')
        if (colon < 0) {
            throw LinkParseException("Shadowsocks 缺少 method:password", FieldKeys.PASSWORD)
        }
        val method = decoded.substring(0, colon).trim()
        val password = decoded.substring(colon + 1)
        if (method.isEmpty()) throw LinkParseException("Shadowsocks 缺少加密方式 (method)", FieldKeys.METHOD)
        if (password.isEmpty()) throw LinkParseException("Shadowsocks 缺少密码 (password)", FieldKeys.PASSWORD)
        return method to password
    }

    private fun parseVmess(body: String): ProxyProfile {
        val hash = body.indexOf('#')
        val rawBody = (if (hash >= 0) body.substring(0, hash) else body).trim()
        val fragment = if (hash >= 0) UrlCodec.percentDecode(body.substring(hash + 1)) else null
        if (rawBody.isEmpty()) throw LinkParseException("VMess 链接内容为空", "link")

        val decoded = UrlCodec.base64Decode(rawBody)
            ?: throw LinkParseException("VMess 链接的 base64 无法解码", "link")
        val element: JsonElement = try {
            Json.parseToJsonElement(decoded)
        } catch (e: Exception) {
            throw LinkParseException("VMess 节点 JSON 解析失败: ${e.message ?: e.javaClass.simpleName}", "link")
        }
        val obj = element as? JsonObject
            ?: throw LinkParseException("VMess 节点 JSON 必须是对象", "link")

        val server = obj.stringValue("add")?.trim().orEmpty()
        if (server.isEmpty()) throw LinkParseException("VMess 缺少 add 服务器地址", "server")
        val portRaw = obj.stringValue("port")?.trim().orEmpty()
        if (portRaw.isEmpty()) throw LinkParseException("VMess 缺少端口", "port")
        val port = portRaw.toIntOrNull() ?: throw LinkParseException("VMess 端口非法: $portRaw", "port")
        if (port !in 1..65535) throw LinkParseException("VMess 端口超出范围: $portRaw", "port")
        val uuid = LinkSupport.requireUuid(obj.stringValue("id"), "VMess")

        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.UUID] = uuid
        fields[FieldKeys.ALTER_ID] = obj.stringValue("aid")?.trim()?.ifBlank { "0" } ?: "0"
        fields[FieldKeys.SECURITY] = obj.stringValue("scy")?.takeIf { it.isNotBlank() }
            ?: obj.stringValue("security")?.takeIf { it.isNotBlank() }
            ?: "auto"

        val network = LinkSupport.normalizeNetwork(obj.stringValue("net") ?: obj.stringValue("network"))
        val transportType = obj.stringValue("type")?.trim().orEmpty()
        val host = obj.stringValue("host")
        val path = obj.stringValue("path")
        var serviceName = obj.stringValue("serviceName") ?: obj.stringValue("service_name")
        var mode = obj.stringValue("mode")
        if (network == "grpc") {
            if (serviceName.isNullOrBlank()) serviceName = path
            if (mode.isNullOrBlank()) mode = transportType.takeIf { it.isNotBlank() }
        } else if (network == "xhttp") {
            if (mode.isNullOrBlank()) mode = transportType.takeIf { it.isNotBlank() }
        }
        val headerType = if (network == "tcp" || network == "http") transportType else null
        val unsupported = LinkSupport.applyTransportFields(
            fields = fields,
            network = network,
            host = host,
            path = path,
            serviceName = serviceName,
            mode = mode,
            headerType = headerType,
            displayName = "VMess",
        )

        val tlsValue = obj.stringValue("tls")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val publicKey = obj.stringValue("pbk") ?: obj.stringValue("publicKey")
        val reality = tlsValue == "reality" || !publicKey.isNullOrBlank()
        val tlsEnabled = reality || tlsValue == "tls" || tlsValue == "xtls" || parseBoolish(tlsValue) == true
        if (tlsEnabled) fields[FieldKeys.TLS] = "true"
        if (reality) {
            if (publicKey.isNullOrBlank()) {
                throw LinkParseException("VMess reality 缺少 pbk (publicKey)", FieldKeys.PUBLIC_KEY)
            }
            fields[FieldKeys.REALITY] = "true"
            fields[FieldKeys.PUBLIC_KEY] = publicKey!!
            putField(fields, FieldKeys.SHORT_ID, obj.stringValue("sid") ?: obj.stringValue("shortId"))
            putField(fields, FieldKeys.SPIDER_X, obj.stringValue("spx") ?: obj.stringValue("spiderX"))
        }
        putField(
            fields,
            FieldKeys.SNI,
            obj.stringValue("sni") ?: obj.stringValue("peer") ?: obj.stringValue("servername"),
        )
        putField(fields, FieldKeys.ALPN, obj.joinedValue("alpn"))
        putField(fields, FieldKeys.FINGERPRINT, obj.stringValue("fp") ?: obj.stringValue("fingerprint"))
        // Xray 分享链接的 pcs（pinSHA256）是证书 pin，不能映射成 uTLS 指纹。
        LinkSupport.normalizeCertPin(obj.stringValue("pcs") ?: obj.stringValue("pinSHA256"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        putField(
            fields,
            FieldKeys.PACKET_ENCODING,
            obj.stringValue("packetEncoding") ?: obj.stringValue("packet-encoding"),
        )
        if (parseBoolish(
                obj.stringValue("insecure") ?: obj.stringValue("allowInsecure")
                    ?: obj.stringValue("skip-cert-verify"),
            ) == true
        ) {
            fields[FieldKeys.INSECURE] = "true"
        }

        return LinkSupport.newProfile(
            type = Protocols.VMESS,
            name = pickName(obj.stringValue("ps"), fragment, server, port),
            server = server,
            port = port,
            fields = fields,
            unsupportedReason = unsupported,
        )
    }

    private fun parseVless(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val uuid = LinkSupport.requireUuid(
            link.rawUserInfo?.let { UrlCodec.percentDecode(it) },
            "VLESS",
        )
        val query = link.query
        val network = LinkSupport.normalizeNetwork(queryValue(query, "type", "network", "net"))
        val publicKey = queryValue(query, "pbk", "publicKey", "public_key")?.takeIf { it.isNotBlank() }
        val shortId = queryValue(query, "sid", "shortId", "short_id")?.takeIf { it.isNotBlank() }
        val securityRaw = queryValue(query, "security")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val tlsFlag = parseBoolish(queryValue(query, "tls"))
        val reality = securityRaw == "reality" || publicKey != null
        val security = when {
            reality -> "reality"
            securityRaw == "tls" || securityRaw == "xtls" || tlsFlag == true -> "tls"
            else -> "none"
        }
        if (reality && publicKey == null) {
            throw LinkParseException("VLESS reality 缺少 publicKey (pbk)", FieldKeys.PUBLIC_KEY)
        }

        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.UUID] = uuid
        fields[FieldKeys.SECURITY] = security
        if (security != "none") fields[FieldKeys.TLS] = "true"
        if (reality) {
            fields[FieldKeys.REALITY] = "true"
            fields[FieldKeys.PUBLIC_KEY] = publicKey!!
            if (shortId != null) fields[FieldKeys.SHORT_ID] = shortId
            putField(fields, FieldKeys.SPIDER_X, queryValue(query, "spx", "spiderX"))
        }
        putField(fields, FieldKeys.FLOW, queryValue(query, "flow"))
        putField(
            fields,
            FieldKeys.SNI,
            queryValue(query, "sni", "peer", "servername", "serverName", "server_name"),
        )
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        putField(fields, FieldKeys.FINGERPRINT, queryValue(query, "fp", "fingerprint"))
        putField(fields, FieldKeys.ECH_CONFIG, queryValue(query, "ech", "echConfig"))
        putField(
            fields,
            FieldKeys.PACKET_ENCODING,
            queryValue(query, "packetEncoding", "packet_encoding", "packet-encoding"),
        )
        applyInsecure(fields, query)
        val mux = queryValue(query, "mux")?.trim()?.takeIf { it in setOf("smux", "yamux", "h2mux") }
        if (mux != null) fields[FieldKeys.MUX] = mux
        putField(fields, FieldKeys.MUX_MAX_STREAMS, queryValue(query, "muxMaxStreams", "mux_max_streams"))
        putField(fields, FieldKeys.MUX_MIN_STREAMS, queryValue(query, "muxMinStreams", "mux_min_streams"))
        putField(fields, FieldKeys.MUX_PADDING, queryValue(query, "muxPadding", "mux_padding"))

        val transportUnsupported = LinkSupport.applyTransportFields(
            fields = fields,
            network = network,
            host = queryValue(query, "host"),
            path = queryValue(query, "path"),
            serviceName = queryValue(query, "serviceName", "service_name", "service-name"),
            mode = queryValue(query, "mode"),
            headerType = queryValue(query, "headerType", "header_type", "header-type"),
            displayName = "VLESS",
        )
        val encryption = queryValue(query, "encryption")?.trim().orEmpty()
        val reasons = ArrayList<String>()
        transportUnsupported?.let { reasons += it }
        if (encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
            fields[FieldKeys.ENCRYPTION] = encryption
            reasons += "VLESS encryption=$encryption 不受 sing-box 1.14.11 支持，节点已保留但无法连接"
        }
        LinkSupport.normalizeCertPin(queryValue(query, "pinSHA256", "pin-sha256", "pin_sha256", "pinsha256", "pcs"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        return LinkSupport.newProfile(
            type = Protocols.VLESS,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
            unsupportedReason = reasons.joinToString("；").ifBlank { null },
        )
    }

    private fun parseTrojan(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val password = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }.orEmpty()
        if (password.isEmpty()) throw LinkParseException("Trojan 缺少 password", FieldKeys.PASSWORD)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.PASSWORD] = password

        val network = LinkSupport.normalizeNetwork(queryValue(query, "type", "network", "net"))
        val publicKey = queryValue(query, "pbk", "publicKey", "public_key")?.takeIf { it.isNotBlank() }
        val securityRaw = queryValue(query, "security")?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val reality = securityRaw == "reality" || publicKey != null
        val noTls = securityRaw == "none" || parseBoolish(queryValue(query, "tls")) == false
        val tlsEnabled = reality || !noTls
        if (reality && publicKey == null) {
            throw LinkParseException("Trojan reality 缺少 publicKey (pbk)", FieldKeys.PUBLIC_KEY)
        }
        fields[FieldKeys.TLS] = tlsEnabled.toString()
        if (reality) {
            fields[FieldKeys.REALITY] = "true"
            fields[FieldKeys.PUBLIC_KEY] = publicKey!!
            putField(fields, FieldKeys.SHORT_ID, queryValue(query, "sid", "shortId", "short_id"))
            putField(fields, FieldKeys.SPIDER_X, queryValue(query, "spx", "spiderX"))
        }
        putField(
            fields,
            FieldKeys.SNI,
            queryValue(query, "sni", "peer", "servername", "serverName", "server_name"),
        )
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        putField(fields, FieldKeys.FINGERPRINT, queryValue(query, "fp", "fingerprint"))
        applyInsecure(fields, query)

        val unsupported = LinkSupport.applyTransportFields(
            fields = fields,
            network = network,
            host = queryValue(query, "host"),
            path = queryValue(query, "path"),
            serviceName = queryValue(query, "serviceName", "service_name", "service-name"),
            mode = queryValue(query, "mode"),
            headerType = queryValue(query, "headerType", "header_type", "header-type"),
            displayName = "Trojan",
        )
        LinkSupport.normalizeCertPin(queryValue(query, "pinSHA256", "pin-sha256", "pin_sha256", "pinsha256", "pcs"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        return LinkSupport.newProfile(
            type = Protocols.TROJAN,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
            unsupportedReason = unsupported,
        )
    }

    private fun parseHysteria(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }?.takeIf { it.isNotBlank() }
        val auth = queryValue(query, "auth", "auth_str", "authStr")?.takeIf { it.isNotBlank() }
        if (auth != null) {
            fields[FieldKeys.AUTH] = auth
        } else if (userInfo != null) {
            fields[FieldKeys.PASSWORD] = userInfo
        } else {
            val password = queryValue(query, "password")?.takeIf { it.isNotBlank() }
                ?: throw LinkParseException("Hysteria 缺少认证信息（auth/password）", FieldKeys.AUTH)
            fields[FieldKeys.PASSWORD] = password
        }
        fields[FieldKeys.TLS] = "true"
        putField(fields, FieldKeys.OBFS, queryValue(query, "obfs")?.takeIf { it != "none" })
        putField(
            fields,
            FieldKeys.OBFS_PASSWORD,
            queryValue(query, "obfsParam", "obfs-password", "obfsPassword", "obfs_password"),
        )
        putField(
            fields,
            FieldKeys.UP_MBPS,
            LinkSupport.normalizeBandwidth(queryValue(query, "upmbps", "up_mbps", "upMbps", "up")),
        )
        putField(
            fields,
            FieldKeys.DOWN_MBPS,
            LinkSupport.normalizeBandwidth(queryValue(query, "downmbps", "down_mbps", "downMbps", "down")),
        )
        putField(fields, FieldKeys.SNI, queryValue(query, "peer", "sni", "serverName"))
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        applyInsecure(fields, query)
        putField(
            fields,
            FieldKeys.SERVER_PORTS,
            queryValue(query, "mport", "ports", "serverPorts", "server_ports"),
        )
        LinkSupport.normalizeHopInterval(queryValue(query, "hopInterval", "hop_interval", "hop-interval"))
            ?.let { fields[FieldKeys.HOP_INTERVAL] = it }
        LinkSupport.normalizeCertPin(queryValue(query, "pinSHA256", "pin-sha256", "pin_sha256", "pinsha256"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        return LinkSupport.newProfile(
            type = Protocols.HYSTERIA,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseHysteria2(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }?.takeIf { it.isNotEmpty() }
        val password = userInfo
            ?: queryValue(query, "password", "auth")?.takeIf { it.isNotEmpty() }
            ?: throw LinkParseException("Hysteria2 缺少 password", FieldKeys.PASSWORD)
        fields[FieldKeys.PASSWORD] = password
        fields[FieldKeys.TLS] = "true"
        putField(fields, FieldKeys.SNI, queryValue(query, "sni", "peer", "serverName"))
        applyInsecure(fields, query)
        putField(fields, FieldKeys.OBFS, queryValue(query, "obfs")?.takeIf { it != "none" })
        putField(
            fields,
            FieldKeys.OBFS_PASSWORD,
            queryValue(query, "obfs-password", "obfsPassword", "obfs_password"),
        )
        putField(fields, FieldKeys.UP_MBPS, LinkSupport.normalizeBandwidth(queryValue(query, "upmbps", "up_mbps", "upMbps", "up")))
        putField(fields, FieldKeys.DOWN_MBPS, LinkSupport.normalizeBandwidth(queryValue(query, "downmbps", "down_mbps", "downMbps", "down")))
        putField(
            fields,
            FieldKeys.SERVER_PORTS,
            queryValue(query, "mport", "ports", "serverPorts", "server_ports"),
        )
        LinkSupport.normalizeHopInterval(queryValue(query, "hopInterval", "hop_interval", "hop-interval"))
            ?.let { fields[FieldKeys.HOP_INTERVAL] = it }
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        putField(fields, FieldKeys.FINGERPRINT, queryValue(query, "fp", "fingerprint"))
        // Hysteria2 的 pinSHA256 是证书 pin，不是 uTLS 指纹，必须写入独立字段。
        LinkSupport.normalizeCertPin(queryValue(query, "pinSHA256", "pin-sha256", "pin_sha256", "pinsha256"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        return LinkSupport.newProfile(
            type = Protocols.HYSTERIA2,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseTuic(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }.orEmpty()
        if (userInfo.isEmpty()) throw LinkParseException("TUIC 缺少 uuid", FieldKeys.UUID)
        val colon = userInfo.indexOf(':')
        if (colon < 0) {
            throw LinkParseException("TUIC 缺少 password（格式应为 uuid:password）", FieldKeys.PASSWORD)
        }
        val uuid = LinkSupport.requireUuid(userInfo.substring(0, colon), "TUIC")
        val password = userInfo.substring(colon + 1)
        if (password.isEmpty()) throw LinkParseException("TUIC 缺少 password", FieldKeys.PASSWORD)

        val query = link.query
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.UUID] = uuid
        fields[FieldKeys.PASSWORD] = password
        fields[FieldKeys.TLS] = "true"
        putField(
            fields,
            FieldKeys.CONGESTION_CONTROL,
            queryValue(query, "congestion_control", "congestionControl", "congestion-controller"),
        )
        putField(
            fields,
            FieldKeys.UDP_RELAY_MODE,
            queryValue(query, "udp_relay_mode", "udpRelayMode", "udp-relay-mode"),
        )
        val zeroRtt = queryValue(query, "zero_rtt_handshake", "zeroRtt", "zero-rtt")
        if (zeroRtt != null) {
            fields[FieldKeys.ZERO_RTT] = (parseBoolish(zeroRtt)?.toString() ?: zeroRtt)
        }
        putField(fields, FieldKeys.SNI, queryValue(query, "sni", "peer", "serverName"))
        putField(fields, FieldKeys.FINGERPRINT, queryValue(query, "fp", "fingerprint"))
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        applyInsecure(fields, query)
        // 证书 pin（SHA-256 SPKI）：pinSHA256/pcs 等别名与 VLESS/Trojan 约定一致。
        LinkSupport.normalizeCertPin(queryValue(query, "pinSHA256", "pin-sha256", "pin_sha256", "pinsha256", "pcs"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        return LinkSupport.newProfile(
            type = Protocols.TUIC,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseAnyTls(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val password = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }.orEmpty()
        if (password.isEmpty()) throw LinkParseException("AnyTLS 缺少 password", FieldKeys.PASSWORD)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.PASSWORD] = password
        fields[FieldKeys.TLS] = "true"
        putField(fields, FieldKeys.SNI, queryValue(query, "sni", "peer", "serverName"))
        applyInsecure(fields, query)
        putField(fields, FieldKeys.FINGERPRINT, queryValue(query, "fp", "fingerprint"))
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        // 证书 pin（SHA-256 SPKI）：pinSHA256/pcs 等别名与 VLESS/Trojan 约定一致。
        LinkSupport.normalizeCertPin(queryValue(query, "pinSHA256", "pin-sha256", "pin_sha256", "pinsha256", "pcs"))
            ?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        return LinkSupport.newProfile(
            type = Protocols.ANYTLS,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseWireguard(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        val privateKey = (link.rawUserInfo?.let { UrlCodec.percentDecode(it) }?.takeIf { it.isNotBlank() }
            ?: queryValue(query, "privatekey", "privateKey", "private_key", "private-key")
                ?.takeIf { it.isNotBlank() })
            ?: throw LinkParseException("WireGuard 缺少 privateKey", FieldKeys.PRIVATE_KEY)
        val peerPublicKey = queryValue(
            query,
            "publickey",
            "publicKey",
            "public-key",
            "peerPublicKey",
            "peer_public_key",
            "public_key",
        )?.takeIf { it.isNotBlank() }
            ?: throw LinkParseException("WireGuard 缺少 peerPublicKey (publickey)", FieldKeys.PEER_PUBLIC_KEY)
        fields[FieldKeys.PRIVATE_KEY] = privateKey
        fields[FieldKeys.PEER_PUBLIC_KEY] = peerPublicKey
        putField(
            fields,
            FieldKeys.PRE_SHARED_KEY,
            queryValue(query, "presharedkey", "preSharedKey", "pre_shared_key", "preshared-key", "pre-shared-key", "psk"),
        )
        putField(
            fields,
            FieldKeys.LOCAL_ADDRESS,
            queryValue(query, "address", "localAddress", "local_address", "ip"),
        )
        putField(fields, FieldKeys.MTU, queryValue(query, "mtu"))
        putField(fields, FieldKeys.RESERVED, queryValue(query, "reserved"))
        putField(
            fields,
            FieldKeys.PERSISTENT_KEEPALIVE,
            queryValue(query, "keepalive", "persistentKeepalive", "persistent_keepalive", "persistent-keepalive"),
        )
        return LinkSupport.newProfile(
            type = Protocols.WIREGUARD,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseNaive(body: String, quic: Boolean, cleartext: Boolean): ProxyProfile {
        val link = parseStandardLink(body)
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }.orEmpty()
        val colon = userInfo.indexOf(':')
        val username = if (colon >= 0) userInfo.substring(0, colon) else userInfo
        val password = if (colon >= 0) userInfo.substring(colon + 1) else ""
        if (username.isEmpty()) throw LinkParseException("Naive 缺少 username", FieldKeys.USERNAME)
        if (password.isEmpty()) throw LinkParseException("Naive 缺少 password", FieldKeys.PASSWORD)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.USERNAME] = username
        fields[FieldKeys.PASSWORD] = password
        fields[FieldKeys.QUIC] = quic.toString()
        // 三处统一：naive+http 明文（TLS=false）；naive+https / naive+quic 走 TLS。
        fields[FieldKeys.TLS] = (quic || !cleartext).toString()
        putField(fields, FieldKeys.SNI, queryValue(query, "sni", "peer", "serverName"))
        applyInsecure(fields, query)
        putField(fields, FieldKeys.ALPN, queryValue(query, "alpn"))
        return LinkSupport.newProfile(
            type = Protocols.NAIVE,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseSsh(body: String): ProxyProfile {
        val link = parseStandardLink(body)
        val query = link.query
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }.orEmpty()
        val colon = userInfo.indexOf(':')
        var username = if (colon >= 0) userInfo.substring(0, colon) else userInfo
        var password = if (colon >= 0) userInfo.substring(colon + 1) else ""
        if (username.isBlank()) {
            username = queryValue(query, "username", "user")?.trim().orEmpty()
        }
        if (password.isEmpty()) {
            password = queryValue(query, "password") ?: ""
        }
        if (username.isEmpty()) throw LinkParseException("SSH 缺少 username", FieldKeys.USERNAME)
        val privateKey = queryValue(query, "privateKey", "private_key", "privatekey")
            ?.takeIf { it.isNotBlank() }
        if (password.isEmpty() && privateKey == null) {
            throw LinkParseException("SSH 缺少密码或私钥", FieldKeys.PASSWORD)
        }
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.USERNAME] = username
        if (password.isNotEmpty()) fields[FieldKeys.PASSWORD] = password
        if (privateKey != null) fields[FieldKeys.SSH_PRIVATE_KEY] = privateKey
        putField(
            fields,
            FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE,
            queryValue(query, "privateKeyPassphrase", "private_key_passphrase", "passphrase"),
        )
        putField(fields, FieldKeys.HOST_KEY, queryValue(query, "hostKey", "host_key", "hostkey"))
        return LinkSupport.newProfile(
            type = Protocols.SSH,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseSocks(body: String, version: String): ProxyProfile {
        val link = parseStandardLink(body)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.SOCKS_VERSION] = queryValue(query, "version")?.trim()?.takeIf { it.isNotEmpty() } ?: version
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }
        if (userInfo != null && userInfo.isNotEmpty()) {
            val colon = userInfo.indexOf(':')
            val username = if (colon >= 0) userInfo.substring(0, colon) else userInfo
            val password = if (colon >= 0) userInfo.substring(colon + 1) else ""
            if (username.isNotEmpty()) fields[FieldKeys.USERNAME] = username
            if (password.isNotEmpty()) fields[FieldKeys.PASSWORD] = password
        }
        return LinkSupport.newProfile(
            type = Protocols.SOCKS,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    private fun parseHttp(body: String, tls: Boolean): ProxyProfile {
        val link = parseStandardLink(body)
        val query = link.query
        val fields = LinkedHashMap<String, String>()
        val userInfo = link.rawUserInfo?.let { UrlCodec.percentDecode(it) }
        if (userInfo != null && userInfo.isNotEmpty()) {
            val colon = userInfo.indexOf(':')
            val username = if (colon >= 0) userInfo.substring(0, colon) else userInfo
            val password = if (colon >= 0) userInfo.substring(colon + 1) else ""
            if (username.isNotEmpty()) fields[FieldKeys.USERNAME] = username
            if (password.isNotEmpty()) fields[FieldKeys.PASSWORD] = password
        }
        val tlsEnabled = parseBoolish(queryValue(query, "tls")) ?: tls
        fields[FieldKeys.TLS] = tlsEnabled.toString()
        putField(fields, FieldKeys.SNI, queryValue(query, "sni", "peer", "servername", "serverName"))
        applyInsecure(fields, query)
        val path = queryValue(query, "path")?.takeIf { it.isNotBlank() }
            ?: link.path.takeIf { it.isNotBlank() }
        if (path != null) fields[FieldKeys.PATH] = path
        return LinkSupport.newProfile(
            type = Protocols.HTTP,
            name = pickName(null, link.fragment, link.server, link.port),
            server = link.server,
            port = link.port,
            fields = fields,
        )
    }

    // ---------------------------------------------------------------- JSON 辅助

    /** 读取 JSON 字符串/数字/布尔值；对象与数组返回 null。 */
    private fun JsonObject.stringValue(key: String): String? = when (val element = this[key]) {
        null -> null
        is JsonNull -> null
        is JsonPrimitive -> element.content
        else -> null
    }

    /** 字符串或字符串数组，数组用逗号连接。 */
    private fun JsonObject.joinedValue(key: String): String? = when (val element = this[key]) {
        null -> null
        is JsonNull -> null
        is JsonPrimitive -> element.content
        is JsonArray -> element.mapNotNull { item ->
            if (item is JsonPrimitive && item !is JsonNull) item.content else null
        }.joinToString(",").ifBlank { null }
        else -> null
    }
}
