@file:Suppress("UNCHECKED_CAST")

package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProfileSource
import com.yuybox.core.model.Protocols
import com.yuybox.core.model.ProxyProfile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.util.Locale

/**
 * 订阅解析结果。
 *
 * [format] 取值：`plain`（纯链接文本）、`base64`、`clash`、`singbox-json`、`sip008`。
 * base64 包装的内容（包括 base64 包装的 JSON/YAML）统一标为 `base64`。
 */
data class SubscriptionParseResult(
    val format: String,
    val profiles: List<ProxyProfile>,
    val errors: List<ParseError>,
)

/**
 * 订阅内容解析器：自动识别纯链接、base64、Clash YAML、sing-box JSON 与 SIP008 JSON。
 * 所有节点来源标记为 [ProfileSource.SUBSCRIPTION]；任何不支持的条目都会产生 [ParseError]。
 */
object SubscriptionParser {
    private val clashProxiesRegex = Regex("(?m)^\\s*proxies\\s*:")
    private val skipSingboxTypes = setOf("selector", "urltest", "direct", "block", "dns")

    /** 自动识别订阅格式并解析。 */
    fun parse(content: String, userAgentForErrors: String = ""): SubscriptionParseResult {
        val cleaned = content.removePrefix("\uFEFF").trim()
        val uaSuffix = if (userAgentForErrors.isNotBlank()) "（User-Agent: $userAgentForErrors）" else ""
        if (cleaned.isEmpty()) {
            return SubscriptionParseResult(
                format = "plain",
                profiles = emptyList(),
                errors = listOf(ParseError(0, "", "订阅内容为空$uaSuffix", "content")),
            )
        }

        // JSON：sing-box 或 SIP008
        if (cleaned.startsWith("{") || cleaned.startsWith("[")) {
            val root = try {
                Json.parseToJsonElement(cleaned)
            } catch (e: Exception) {
                return SubscriptionParseResult(
                    format = "singbox-json",
                    profiles = emptyList(),
                    errors = listOf(
                        ParseError(1, snippet(cleaned), "JSON 解析失败: ${e.message ?: e.javaClass.simpleName}", "json"),
                    ),
                )
            }
            val obj = root as? JsonObject
            if (obj != null) {
                if (obj.containsKey("outbounds") || obj.containsKey("endpoints")) {
                    val result = parseSingboxJson(cleaned)
                    return SubscriptionParseResult("singbox-json", result.profiles, result.errors)
                }
                if (obj.containsKey("servers")) {
                    val result = parseSip008(obj)
                    return SubscriptionParseResult("sip008", result.profiles, result.errors)
                }
            }
            return SubscriptionParseResult(
                format = "singbox-json",
                profiles = emptyList(),
                errors = listOf(
                    ParseError(
                        1,
                        snippet(cleaned),
                        "无法识别的 JSON 订阅（需要 outbounds/endpoints 或 SIP008 的 servers）",
                        "json",
                    ),
                ),
            )
        }

        // 明确的 HTML / XML 响应（常见于需要 UA 或登录的机场订阅）
        if (cleaned.startsWith("<")) {
            return SubscriptionParseResult(
                format = "plain",
                profiles = emptyList(),
                errors = listOf(
                    ParseError(0, snippet(cleaned), "订阅返回 HTML/XML 内容而不是节点链接$uaSuffix", "content"),
                ),
            )
        }

        // Clash YAML
        if (clashProxiesRegex.containsMatchIn(cleaned)) {
            val result = parseClashYaml(cleaned)
            return SubscriptionParseResult("clash", result.profiles, result.errors)
        }

        // base64（可能包着链接、JSON 或 Clash YAML）
        if (!cleaned.contains("://")) {
            val decoded = UrlCodec.base64Decode(cleaned)
            if (decoded != null) {
                val inner = decoded.removePrefix("\uFEFF").trim()
                if (inner.startsWith("{") || inner.startsWith("[")) {
                    val root = try {
                        Json.parseToJsonElement(inner)
                    } catch (_: Exception) {
                        null
                    }
                    val obj = root as? JsonObject
                    if (obj != null) {
                        return when {
                            obj.containsKey("outbounds") || obj.containsKey("endpoints") -> {
                                val result = parseSingboxJson(inner)
                                SubscriptionParseResult("base64", result.profiles, result.errors)
                            }
                            obj.containsKey("servers") -> {
                                val result = parseSip008(obj)
                                SubscriptionParseResult("base64", result.profiles, result.errors)
                            }
                            else -> SubscriptionParseResult(
                                format = "base64",
                                profiles = emptyList(),
                                errors = listOf(
                                    ParseError(
                                        1,
                                        snippet(inner),
                                        "无法识别的 JSON 订阅（需要 outbounds/endpoints 或 SIP008 的 servers）",
                                        "json",
                                    ),
                                ),
                            )
                        }
                    }
                }
                if (clashProxiesRegex.containsMatchIn(inner)) {
                    val result = parseClashYaml(inner)
                    return SubscriptionParseResult("base64", result.profiles, result.errors)
                }
                if (inner.contains("://")) {
                    val result = parseBase64OrList(cleaned)
                    return SubscriptionParseResult("base64", result.profiles, result.errors)
                }
            }
        }

        // 纯链接文本
        val result = parseBase64OrList(cleaned)
        return SubscriptionParseResult("plain", result.profiles, result.errors)
    }

    /**
     * 解析纯链接列表，或整体 base64 编码的链接列表（兼容 URL-safe、无 padding、带换行）。
     * 结果中的节点 source 均为 SUBSCRIPTION。
     */
    fun parseBase64OrList(text: String): ParseResult {
        val cleaned = text.removePrefix("\uFEFF").trim()
        if (cleaned.isEmpty()) return ParseResult(emptyList(), emptyList())
        val payload = if (cleaned.contains("://")) {
            cleaned
        } else {
            val decoded = UrlCodec.base64Decode(cleaned)
            if (decoded != null && decoded.contains("://")) decoded else cleaned
        }
        val result = LinkParser.parseLines(payload)
        return ParseResult(
            profiles = result.profiles.map { it.copy(source = ProfileSource.SUBSCRIPTION) },
            errors = result.errors,
        )
    }

    /** 解析 Clash YAML 的 `proxies:` 列表（使用 snakeyaml SafeConstructor）。 */
    @Suppress("UNCHECKED_CAST")
    fun parseClashYaml(yaml: String): ParseResult {
        val cleaned = yaml.removePrefix("\uFEFF")
        val root: Any? = try {
            Yaml(SafeConstructor(LoaderOptions())).load(cleaned)
        } catch (e: Exception) {
            return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "Clash YAML 解析失败: ${e.message ?: e.javaClass.simpleName}", "yaml")),
            )
        }
        val rootMap = root as? Map<Any?, Any?>
        if (rootMap == null) {
            return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "Clash YAML 根节点必须是映射", "yaml")),
            )
        }
        val proxiesValue = rootMap["proxies"]
            ?: return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "Clash YAML 缺少 proxies 列表", "proxies")),
            )
        val proxies = proxiesValue as? List<*>
            ?: return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "Clash YAML 的 proxies 必须是列表", "proxies")),
            )
        val profiles = ArrayList<ProxyProfile>()
        val errors = ArrayList<ParseError>()
        for ((index, item) in proxies.withIndex()) {
            val line = index + 1
            val map = item as? Map<Any?, Any?>
            if (map == null) {
                errors.add(ParseError(line, "proxies[$index]", "Clash proxies 条目必须是映射", "proxies"))
                continue
            }
            val name = map.text("name")
            val input = name.ifBlank { "proxies[$index]" }
            try {
                profiles.add(convertClashProxy(map).copy(source = ProfileSource.SUBSCRIPTION))
            } catch (e: LinkParseException) {
                errors.add(ParseError(line, input, e.message ?: "Clash 节点解析失败", e.field))
            } catch (e: Exception) {
                errors.add(
                    ParseError(
                        line,
                        input,
                        "Clash 节点解析失败: ${e.message ?: e.javaClass.simpleName}",
                        null,
                    ),
                )
            }
        }
        // dialer-proxy 引用回填：按 Clash proxy 名称解析为节点 id；目标不存在或同名歧义时标记不支持。
        val idsByName = LinkedHashMap<String, MutableList<String>>()
        profiles.forEach { p ->
            if (p.name.isNotBlank()) idsByName.getOrPut(p.name) { ArrayList() }.add(p.id)
        }
        // 同名节点报告（名称绑定 dialer-proxy/分组会歧义；不静默按首个匹配绑定）。
        val duplicateNames = idsByName.filter { it.key.isNotBlank() && it.value.size > 1 }.keys
        for (name in duplicateNames) {
            errors.add(ParseError(1, "proxies[$name]", "Clash 订阅存在同名节点「$name」，名称无法唯一绑定（dialer-proxy 等可能错位）", "name"))
        }
        val dialerByProfileName = LinkedHashMap<String, String>()
        for (item in proxies) {
            val map = item as? Map<Any?, Any?> ?: continue
            val name = map.text("name")
            val targetName = map.text("dialer-proxy").ifBlank { map.text("dialerProxy") }
            if (name.isNotBlank() && targetName.isNotBlank()) dialerByProfileName[name] = targetName
        }
        for (i in profiles.indices) {
            val item = profiles[i]
            val targetName = dialerByProfileName[item.name] ?: continue
            val candidates = idsByName[targetName].orEmpty()
            val targetId = if (candidates.size == 1) candidates.first() else null
            profiles[i] = when {
                candidates.size > 1 -> item.copy(
                    unsupportedReason = appendReason(
                        item.unsupportedReason,
                        "Clash dialer-proxy 目标名称「$targetName」匹配到多个节点，无法确定绑定（请改名后重新导入）",
                    ),
                )
                targetId != null && targetId != item.id -> item.copy(detourProfileId = targetId)
                else -> item.copy(
                    unsupportedReason = appendReason(
                        item.unsupportedReason,
                        "Clash dialer-proxy 指向不存在的节点「$targetName」",
                    ),
                )
            }
        }
        return ParseResult(profiles, errors)
    }

    /** 解析 sing-box 配置的 `outbounds` 与 `endpoints`；selector/urltest/direct/block/dns 跳过。 */
    fun parseSingboxJson(json: String): ParseResult {
        val cleaned = json.removePrefix("\uFEFF").trim()
        val root = try {
            Json.parseToJsonElement(cleaned) as? JsonObject
        } catch (e: Exception) {
            return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "sing-box JSON 解析失败: ${e.message ?: e.javaClass.simpleName}", "json")),
            )
        } ?: return ParseResult(
            emptyList(),
            listOf(ParseError(1, snippet(cleaned), "sing-box JSON 根节点必须是对象", "json")),
        )
        val outboundsElement = root["outbounds"]
        val endpointsElement = root["endpoints"]
        if (outboundsElement == null && endpointsElement == null) {
            return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "sing-box JSON 缺少 outbounds/endpoints", "json")),
            )
        }
        val outbounds: List<JsonElement> = when (outboundsElement) {
            null -> emptyList()
            is JsonArray -> outboundsElement
            else -> return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "sing-box JSON 的 outbounds 必须是数组", "outbounds")),
            )
        }
        val endpoints: List<JsonElement> = when (endpointsElement) {
            null -> emptyList()
            is JsonArray -> endpointsElement
            else -> return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(cleaned), "sing-box JSON 的 endpoints 必须是数组", "endpoints")),
            )
        }
        val profiles = ArrayList<ProxyProfile>()
        val errors = ArrayList<ParseError>()
        var line = 0
        for (element in outbounds) {
            line += 1
            parseSingboxEntry(element, line, "outbounds", false, profiles, errors)
        }
        for (element in endpoints) {
            line += 1
            parseSingboxEntry(element, line, "endpoints", true, profiles, errors)
        }
        // detour 引用回填：sing-box 的 detour 是 tag 引用；目标不存在/被跳过时标记 unsupportedReason。
        val tagToId = LinkedHashMap<String, String>()
        profiles.forEach { tagToId.putIfAbsent(it.name, it.id) }
        val detourByTag = LinkedHashMap<String, String>()
        for (element in outbounds + endpoints) {
            val obj = element as? JsonObject ?: continue
            val tag = obj.text("tag") ?: continue
            val detour = obj.text("detour")?.takeIf { it.isNotBlank() } ?: continue
            detourByTag[tag] = detour
        }
        for (i in profiles.indices) {
            val item = profiles[i]
            val detourTag = detourByTag[item.name] ?: continue
            val targetId = tagToId[detourTag]
            profiles[i] = if (targetId != null && targetId != item.id) {
                item.copy(detourProfileId = targetId)
            } else {
                item.copy(unsupportedReason = appendReason(item.unsupportedReason, "sing-box detour 指向不存在的节点「$detourTag」"))
            }
        }
        return ParseResult(profiles, errors)
    }

    private fun appendReason(existing: String?, message: String): String =
        if (existing.isNullOrBlank()) message else "$existing；$message"

    // ---------------------------------------------------------------- sing-box JSON

    private fun parseSingboxEntry(
        element: JsonElement,
        line: Int,
        sourceName: String,
        isEndpoint: Boolean,
        profiles: MutableList<ProxyProfile>,
        errors: MutableList<ParseError>,
    ) {
        val obj = element as? JsonObject
        if (obj == null) {
            errors.add(ParseError(line, "$sourceName[$line]", "sing-box $sourceName 条目必须是对象", "json"))
            return
        }
        val type = obj.text("type")?.lowercase(Locale.ROOT).orEmpty()
        val tag = obj.text("tag")?.takeIf { it.isNotBlank() } ?: type
        if (type.isEmpty()) {
            errors.add(ParseError(line, tag.ifBlank { "$sourceName[$line]" }, "sing-box $sourceName 条目缺少 type", "type"))
            return
        }
        if (type in skipSingboxTypes) return
        try {
            profiles.add(convertSingboxElement(obj, type, isEndpoint).copy(source = ProfileSource.SUBSCRIPTION))
        } catch (e: LinkParseException) {
            errors.add(
                ParseError(line, tag.ifBlank { "$sourceName[$line]" }, e.message ?: "sing-box 出站解析失败", e.field),
            )
        } catch (e: Exception) {
            errors.add(
                ParseError(
                    line,
                    tag.ifBlank { "$sourceName[$line]" },
                    "sing-box 出站解析失败: ${e.message ?: e.javaClass.simpleName}",
                    null,
                ),
            )
        }
    }

    private fun convertSingboxElement(obj: JsonObject, type: String, isEndpoint: Boolean): ProxyProfile {
        if (isEndpoint && type != Protocols.WIREGUARD) {
            throw LinkParseException("不支持的 sing-box endpoint 类型: $type", "type")
        }
        val name = obj.text("tag")?.takeIf { it.isNotBlank() } ?: type
        return when (type) {
            Protocols.SHADOWSOCKS -> convertSingboxShadowsocks(obj, name)
            Protocols.VMESS -> convertSingboxVmess(obj, name)
            Protocols.VLESS -> convertSingboxVless(obj, name)
            Protocols.TROJAN -> convertSingboxTrojan(obj, name)
            Protocols.HYSTERIA -> convertSingboxHysteria(obj, name)
            Protocols.HYSTERIA2 -> convertSingboxHysteria2(obj, name)
            Protocols.TUIC -> convertSingboxTuic(obj, name)
            Protocols.ANYTLS -> convertSingboxAnytls(obj, name)
            Protocols.WIREGUARD -> convertSingboxWireguard(obj, name, isEndpoint)
            Protocols.NAIVE -> convertSingboxNaive(obj, name)
            Protocols.SSH -> convertSingboxSsh(obj, name)
            Protocols.SOCKS -> convertSingboxSocks(obj, name)
            Protocols.HTTP -> convertSingboxHttp(obj, name)
            else -> throw LinkParseException("不支持的 sing-box outbound 类型: $type", "type")
        }
    }

    private fun singboxServerPort(obj: JsonObject): Pair<String, Int> {
        val server = obj.text("server")?.trim().orEmpty()
        if (server.isEmpty()) throw LinkParseException("sing-box 出站缺少 server", "server")
        val portRaw = obj.text("server_port")?.trim().orEmpty()
        if (portRaw.isEmpty()) throw LinkParseException("sing-box 出站缺少 server_port", "port")
        val port = portRaw.toIntOrNull() ?: throw LinkParseException("server_port 非法: $portRaw", "port")
        if (port !in 1..65535) throw LinkParseException("server_port 超出范围: $portRaw", "port")
        return server to port
    }

    /** 解析 TLS 对象，写入 tls/sni/insecure/alpn/fingerprint/reality/publicKey/shortId/ech 字段。 */
    private fun applySingboxTls(obj: JsonObject, fields: MutableMap<String, String>): Boolean {
        val tls = obj.obj("tls") ?: return false
        val enabled = parseBoolish(tls.text("enabled")) ?: false
        if (!enabled) return false
        fields[FieldKeys.TLS] = "true"
        tls.text("server_name")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.SNI] = it }
        if (parseBoolish(tls.text("insecure")) == true) fields[FieldKeys.INSECURE] = "true"
        val alpn = tls.textList("alpn").joinToString(",").takeIf { it.isNotBlank() }
        if (alpn != null) fields[FieldKeys.ALPN] = alpn
        val utls = tls.obj("utls")
        if (utls != null) {
            val utlsEnabled = parseBoolish(utls.text("enabled")) ?: true
            if (utlsEnabled) {
                utls.text("fingerprint")?.takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.FINGERPRINT] = it
                }
            }
        }
        val reality = tls.obj("reality")
        if (reality != null) {
            val realityEnabled = parseBoolish(reality.text("enabled")) ?: true
            if (realityEnabled) {
                val publicKey = reality.text("public_key")?.takeIf { it.isNotBlank() }
                    ?: throw LinkParseException("sing-box reality 缺少 public_key", FieldKeys.PUBLIC_KEY)
                fields[FieldKeys.REALITY] = "true"
                fields[FieldKeys.PUBLIC_KEY] = publicKey
                reality.text("short_id")?.takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.SHORT_ID] = it
                }
            }
        }
        val certPins = tls.textList("certificate_public_key_sha256")
        if (certPins.isNotEmpty()) {
            LinkSupport.normalizeCertPin(certPins.joinToString(","))?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        }
        tls.text("certificate_public_key_sha256")?.takeIf { it.isNotBlank() }?.let { raw ->
            LinkSupport.normalizeCertPin(raw)?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        }
        // disable-sni 保留（sing-box 字段）。
        if (parseBoolish(tls.text("disable_sni")) == true) fields["disableSni"] = "true"
        val ech = tls.obj("ech")
        if (ech != null) {
            val echEnabled = parseBoolish(ech.text("enabled")) ?: true
            if (echEnabled) {
                val config = ech.textList("config").joinToString("\n").takeIf { it.isNotBlank() }
                if (config != null) fields[FieldKeys.ECH_CONFIG] = config
                ech.text("query_server_name")?.takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.ECH_QUERY_SERVER_NAME] = it
                }
            }
        }
        return true
    }

    /** 解析 transport 对象；返回 unsupportedReason。xhttp/kcp 都会保留字段并标记不支持。 */
    private fun applySingboxTransport(
        obj: JsonObject,
        fields: MutableMap<String, String>,
        displayName: String,
    ): String? {
        val transport = obj.obj("transport")
        if (transport == null) {
            return LinkSupport.applyTransportFields(
                fields, "tcp", null, null, null, null, null, displayName,
            )
        }
        val network = LinkSupport.normalizeNetwork(transport.text("type"))
        val headers = transport.obj("headers")
        val host = headerValue(headers, "Host")
            ?: transport.textList("host").joinToString(",").takeIf { it.isNotBlank() }
            ?: transport.text("host")
        val path = transport.text("path")
        val serviceName = transport.text("service_name")
        val mode = transport.text("mode")
        val headerType = transport.text("header_type")
        return LinkSupport.applyTransportFields(
            fields, network, host, path, serviceName, mode, headerType, displayName,
        )
    }

    private fun convertSingboxShadowsocks(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val method = obj.text("method")?.trim().orEmpty()
        if (method.isEmpty()) throw LinkParseException("sing-box shadowsocks 缺少 method", FieldKeys.METHOD)
        val password = obj.text("password") ?: ""
        if (password.isEmpty()) throw LinkParseException("sing-box shadowsocks 缺少 password", FieldKeys.PASSWORD)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.METHOD] = method
        fields[FieldKeys.PASSWORD] = password
        obj.text("plugin")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PLUGIN] = it }
        obj.text("plugin_opts")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PLUGIN_OPTS] = it }
        if (parseBoolish(obj.text("udp_over_tcp")) == true) fields[FieldKeys.UDP_OVER_TCP] = "true"
        return LinkSupport.newProfile(Protocols.SHADOWSOCKS, name, server, port, fields)
    }

    private fun convertSingboxVmess(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val uuid = LinkSupport.requireUuid(obj.text("uuid"), "sing-box VMess")
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.UUID] = uuid
        fields[FieldKeys.ALTER_ID] = obj.text("alter_id")?.trim()?.ifBlank { "0" } ?: "0"
        fields[FieldKeys.SECURITY] = obj.text("security")?.takeIf { it.isNotBlank() } ?: "auto"
        obj.text("packet_encoding")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PACKET_ENCODING] = it }
        applySingboxTls(obj, fields)
        val unsupported = applySingboxTransport(obj, fields, "VMess")
        return LinkSupport.newProfile(Protocols.VMESS, name, server, port, fields, unsupported)
    }

    private fun convertSingboxVless(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val uuid = LinkSupport.requireUuid(obj.text("uuid"), "sing-box VLESS")
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.UUID] = uuid
        obj.text("flow")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.FLOW] = it }
        val tlsEnabled = applySingboxTls(obj, fields)
        fields[FieldKeys.SECURITY] = when {
            fields[FieldKeys.REALITY] == "true" -> "reality"
            tlsEnabled -> "tls"
            else -> "none"
        }
        var unsupported = applySingboxTransport(obj, fields, "VLESS")
        val encryption = obj.text("encryption")?.trim().orEmpty()
        if (encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
            fields[FieldKeys.ENCRYPTION] = encryption
            unsupported = appendReason(unsupported, "VLESS encryption=$encryption 不受 sing-box 1.14.11 支持，节点已保留但无法连接")
        }
        return LinkSupport.newProfile(Protocols.VLESS, name, server, port, fields, unsupported)
    }

    private fun convertSingboxTrojan(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val password = obj.text("password") ?: ""
        if (password.isEmpty()) throw LinkParseException("sing-box trojan 缺少 password", FieldKeys.PASSWORD)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.PASSWORD] = password
        applySingboxTls(obj, fields)
        val unsupported = applySingboxTransport(obj, fields, "Trojan")
        return LinkSupport.newProfile(Protocols.TROJAN, name, server, port, fields, unsupported)
    }

    private fun convertSingboxHysteria(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val auth = obj.text("auth_str")?.takeIf { it.isNotBlank() }
            ?: obj.text("auth")?.takeIf { it.isNotBlank() }
            ?: throw LinkParseException("sing-box hysteria 缺少 auth_str", FieldKeys.AUTH)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.AUTH] = auth
        fields[FieldKeys.TLS] = "true"
        obj.text("obfs")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.OBFS] = it }
        obj.text("up_mbps")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.UP_MBPS] = it }
        obj.text("down_mbps")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.DOWN_MBPS] = it }
        val serverPorts = obj.textList("server_ports").joinToString(",").takeIf { it.isNotBlank() }
        if (serverPorts != null) fields[FieldKeys.SERVER_PORTS] = serverPorts
        LinkSupport.normalizeHopInterval(obj.text("hop_interval"))?.let { fields[FieldKeys.HOP_INTERVAL] = it }
        applySingboxTls(obj, fields)
        fields[FieldKeys.TLS] = "true"
        return LinkSupport.newProfile(Protocols.HYSTERIA, name, server, port, fields)
    }

    private fun convertSingboxHysteria2(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val password = obj.text("password") ?: ""
        if (password.isEmpty()) throw LinkParseException("sing-box hysteria2 缺少 password", FieldKeys.PASSWORD)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.PASSWORD] = password
        fields[FieldKeys.TLS] = "true"
        val obfs = obj.obj("obfs")
        if (obfs != null) {
            obfs.text("type")?.takeIf { it.isNotBlank() && it != "none" }?.let { fields[FieldKeys.OBFS] = it }
            obfs.text("password")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.OBFS_PASSWORD] = it }
        } else {
            obj.text("obfs")?.takeIf { it.isNotBlank() && it != "none" }?.let { fields[FieldKeys.OBFS] = it }
            obj.text("obfs_password")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.OBFS_PASSWORD] = it }
        }
        obj.text("up_mbps")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.UP_MBPS] = it }
        obj.text("down_mbps")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.DOWN_MBPS] = it }
        val serverPorts = obj.textList("server_ports").joinToString(",").takeIf { it.isNotBlank() }
        if (serverPorts != null) fields[FieldKeys.SERVER_PORTS] = serverPorts
        LinkSupport.normalizeHopInterval(obj.text("hop_interval"))?.let { fields[FieldKeys.HOP_INTERVAL] = it }
        applySingboxTls(obj, fields)
        fields[FieldKeys.TLS] = "true"
        return LinkSupport.newProfile(Protocols.HYSTERIA2, name, server, port, fields)
    }

    private fun convertSingboxTuic(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val uuid = LinkSupport.requireUuid(obj.text("uuid"), "sing-box TUIC")
        val password = obj.text("password") ?: ""
        if (password.isEmpty()) throw LinkParseException("sing-box TUIC 缺少 password", FieldKeys.PASSWORD)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.UUID] = uuid
        fields[FieldKeys.PASSWORD] = password
        obj.text("congestion_control")?.takeIf { it.isNotBlank() }?.let {
            fields[FieldKeys.CONGESTION_CONTROL] = it
        }
        obj.text("udp_relay_mode")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.UDP_RELAY_MODE] = it }
        obj.text("zero_rtt_handshake")?.let { value ->
            fields[FieldKeys.ZERO_RTT] = parseBoolish(value)?.toString() ?: value
        }
        applySingboxTls(obj, fields)
        fields[FieldKeys.TLS] = "true"
        return LinkSupport.newProfile(Protocols.TUIC, name, server, port, fields)
    }

    private fun convertSingboxAnytls(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val password = obj.text("password") ?: ""
        if (password.isEmpty()) throw LinkParseException("sing-box anytls 缺少 password", FieldKeys.PASSWORD)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.PASSWORD] = password
        applySingboxTls(obj, fields)
        fields[FieldKeys.TLS] = "true"
        return LinkSupport.newProfile(Protocols.ANYTLS, name, server, port, fields)
    }

    private fun convertSingboxNaive(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val username = obj.text("username")?.takeIf { it.isNotBlank() }
            ?: obj.text("user")?.takeIf { it.isNotBlank() }
            ?: throw LinkParseException("sing-box naive 缺少 username", FieldKeys.USERNAME)
        val password = obj.text("password") ?: ""
        if (password.isEmpty()) throw LinkParseException("sing-box naive 缺少 password", FieldKeys.PASSWORD)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.USERNAME] = username
        fields[FieldKeys.PASSWORD] = password
        val quicOn = when (val element = obj["quic"]) {
            null, is JsonNull -> false
            is JsonPrimitive -> parseBoolish(element.content) ?: false
            is JsonObject -> parseBoolish(element.text("enabled")) ?: true
            else -> false
        }
        fields[FieldKeys.QUIC] = quicOn.toString()
        val tlsEnabled = applySingboxTls(obj, fields)
        // Naive 在 sing-box 中是 TLS 协议（always tls）；quic 也要求 TLS。统一写 true。
        fields[FieldKeys.TLS] = if (tlsEnabled || quicOn) "true" else "true"
        return LinkSupport.newProfile(Protocols.NAIVE, name, server, port, fields)
    }

    private fun convertSingboxSsh(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val username = obj.text("user")?.takeIf { it.isNotBlank() }
            ?: obj.text("username")?.takeIf { it.isNotBlank() }
            ?: throw LinkParseException("sing-box ssh 缺少 user", FieldKeys.USERNAME)
        val password = obj.text("password") ?: ""
        val privateKey = run {
            val el = obj["private_key"]
            when (el) {
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.content }.joinToString("\n")
                is JsonPrimitive -> el.content
                else -> ""
            }
        }
        if (password.isEmpty() && privateKey.isEmpty()) {
            throw LinkParseException("sing-box ssh 缺少 password/private_key", FieldKeys.PASSWORD)
        }
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.USERNAME] = username
        if (password.isNotEmpty()) fields[FieldKeys.PASSWORD] = password
        if (privateKey.isNotEmpty()) fields[FieldKeys.SSH_PRIVATE_KEY] = privateKey
        obj.text("private_key_passphrase")?.takeIf { it.isNotBlank() }?.let {
            fields[FieldKeys.SSH_PRIVATE_KEY_PASSPHRASE] = it
        }
        val hostKey = run {
            val el = obj["host_key"]
            when (el) {
                is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.content }.joinToString("\n")
                is JsonPrimitive -> el.content
                else -> ""
            }
        }
        if (hostKey.isNotBlank()) fields[FieldKeys.HOST_KEY] = hostKey
        return LinkSupport.newProfile(Protocols.SSH, name, server, port, fields)
    }

    private fun convertSingboxSocks(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val fields = LinkedHashMap<String, String>()
        fields[FieldKeys.SOCKS_VERSION] = obj.text("version")?.takeIf { it.isNotBlank() } ?: "5"
        obj.text("username")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.USERNAME] = it }
        obj.text("password")?.takeIf { it.isNotEmpty() }?.let { fields[FieldKeys.PASSWORD] = it }
        return LinkSupport.newProfile(Protocols.SOCKS, name, server, port, fields)
    }

    private fun convertSingboxHttp(obj: JsonObject, name: String): ProxyProfile {
        val (server, port) = singboxServerPort(obj)
        val fields = LinkedHashMap<String, String>()
        obj.text("username")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.USERNAME] = it }
        obj.text("password")?.takeIf { it.isNotEmpty() }?.let { fields[FieldKeys.PASSWORD] = it }
        val tlsEnabled = applySingboxTls(obj, fields)
        fields[FieldKeys.TLS] = tlsEnabled.toString()
        obj.text("path")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PATH] = it }
        return LinkSupport.newProfile(Protocols.HTTP, name, server, port, fields)
    }

    private fun convertSingboxWireguard(obj: JsonObject, name: String, isEndpoint: Boolean): ProxyProfile {
        val fields = LinkedHashMap<String, String>()
        val privateKey = obj.text("private_key")?.trim().orEmpty()
        if (privateKey.isEmpty()) throw LinkParseException("sing-box wireguard 缺少 private_key", FieldKeys.PRIVATE_KEY)
        fields[FieldKeys.PRIVATE_KEY] = privateKey

        val address = obj.textList("address").ifEmpty { obj.textList("local_address") }
            .joinToString(",").takeIf { it.isNotBlank() }
        if (address != null) fields[FieldKeys.LOCAL_ADDRESS] = address
        obj.text("mtu")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.MTU] = it }

        val server: String
        val port: Int
        val peerPublicKey: String
        var preSharedKey: String? = null
        var reserved: String? = null
        var persistentKeepalive: String? = null
        var unsupported: String? = null

        if (isEndpoint) {
            val peers = obj.arr("peers") ?: throw LinkParseException("sing-box wireguard endpoint 缺少 peers", "peers")
            val firstPeer = peers.firstOrNull() as? JsonObject
                ?: throw LinkParseException("sing-box wireguard endpoint 缺少 peer", "peers")
            if (peers.size > 1) {
                unsupported = "sing-box WireGuard endpoint 含多个 peer，仅导入了第一个 peer"
            }
            server = firstPeer.text("address")?.trim().orEmpty()
            val portRaw = firstPeer.text("port")?.trim().orEmpty()
            if (server.isEmpty()) throw LinkParseException("sing-box wireguard peer 缺少 address", "server")
            if (portRaw.isEmpty()) throw LinkParseException("sing-box wireguard peer 缺少 port", "port")
            port = portRaw.toIntOrNull() ?: throw LinkParseException("sing-box wireguard peer 的 port 非法: $portRaw", "port")
            if (port !in 1..65535) throw LinkParseException("sing-box wireguard peer 的 port 超出范围: $portRaw", "port")
            peerPublicKey = firstPeer.text("public_key")?.trim().orEmpty()
            preSharedKey = firstPeer.text("pre_shared_key")?.takeIf { it.isNotBlank() }
            persistentKeepalive = firstPeer.text("persistent_keepalive")?.takeIf { it.isNotBlank() }
            reserved = firstPeer.textList("reserved").joinToString(",").takeIf { it.isNotBlank() }
                ?: obj.textList("reserved").joinToString(",").takeIf { it.isNotBlank() }
        } else {
            val serverRaw = obj.text("server")?.trim().orEmpty()
            if (serverRaw.isEmpty()) throw LinkParseException("sing-box wireguard 缺少 server", "server")
            val portRaw = obj.text("server_port")?.trim().orEmpty()
            if (portRaw.isEmpty()) throw LinkParseException("sing-box wireguard 缺少 server_port", "port")
            val parsedPort = portRaw.toIntOrNull()
                ?: throw LinkParseException("sing-box wireguard 的 server_port 非法: $portRaw", "port")
            if (parsedPort !in 1..65535) {
                throw LinkParseException("sing-box wireguard 的 server_port 超出范围: $portRaw", "port")
            }
            server = serverRaw
            port = parsedPort
            peerPublicKey = obj.text("peer_public_key")?.trim().orEmpty()
            preSharedKey = obj.text("pre_shared_key")?.takeIf { it.isNotBlank() }
            persistentKeepalive = obj.text("persistent_keepalive")?.takeIf { it.isNotBlank() }
            reserved = obj.textList("reserved").joinToString(",").takeIf { it.isNotBlank() }
        }
        if (peerPublicKey.isEmpty()) {
            throw LinkParseException("sing-box wireguard 缺少 peer 的 public_key", FieldKeys.PEER_PUBLIC_KEY)
        }
        fields[FieldKeys.PEER_PUBLIC_KEY] = peerPublicKey
        if (preSharedKey != null) fields[FieldKeys.PRE_SHARED_KEY] = preSharedKey
        if (reserved != null) fields[FieldKeys.RESERVED] = reserved
        if (persistentKeepalive != null) fields[FieldKeys.PERSISTENT_KEEPALIVE] = persistentKeepalive
        return LinkSupport.newProfile(Protocols.WIREGUARD, name, server, port, fields, unsupported)
    }

    // ---------------------------------------------------------------- SIP008

    private fun parseSip008(root: JsonObject): ParseResult {
        val serversElement = root["servers"]
        val servers = serversElement as? JsonArray
            ?: return ParseResult(
                emptyList(),
                listOf(ParseError(1, snippet(root.toString()), "SIP008 缺少 servers 数组", "servers")),
            )
        val profiles = ArrayList<ProxyProfile>()
        val errors = ArrayList<ParseError>()
        for ((index, element) in servers.withIndex()) {
            val line = index + 1
            val obj = element as? JsonObject
            if (obj == null) {
                errors.add(ParseError(line, "servers[$index]", "SIP008 server 条目必须是对象", "servers"))
                continue
            }
            val input = obj.text("remarks")?.takeIf { it.isNotBlank() }
                ?: obj.text("id")?.takeIf { it.isNotBlank() }
                ?: "servers[$index]"
            try {
                val server = obj.text("server")?.trim().orEmpty()
                if (server.isEmpty()) throw LinkParseException("SIP008 server 缺少 server", "server")
                val portRaw = obj.text("server_port")?.trim().orEmpty()
                if (portRaw.isEmpty()) throw LinkParseException("SIP008 server 缺少 server_port", "port")
                val port = portRaw.toIntOrNull() ?: throw LinkParseException("SIP008 server_port 非法: $portRaw", "port")
                if (port !in 1..65535) throw LinkParseException("SIP008 server_port 超出范围: $portRaw", "port")
                val method = obj.text("method")?.trim().orEmpty()
                if (method.isEmpty()) throw LinkParseException("SIP008 server 缺少 method", FieldKeys.METHOD)
                val password = obj.text("password") ?: ""
                if (password.isEmpty()) throw LinkParseException("SIP008 server 缺少 password", FieldKeys.PASSWORD)
                val fields = LinkedHashMap<String, String>()
                fields[FieldKeys.METHOD] = method
                fields[FieldKeys.PASSWORD] = password
                obj.text("plugin")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PLUGIN] = it }
                obj.text("plugin_opts")?.takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PLUGIN_OPTS] = it }
                val name = obj.text("remarks")?.takeIf { it.isNotBlank() }
                    ?: obj.text("id")?.takeIf { it.isNotBlank() }
                    ?: ""
                profiles.add(
                    LinkSupport.newProfile(Protocols.SHADOWSOCKS, name, server, port, fields)
                        .copy(source = ProfileSource.SUBSCRIPTION),
                )
            } catch (e: LinkParseException) {
                errors.add(ParseError(line, input, e.message ?: "SIP008 节点解析失败", e.field))
            } catch (e: Exception) {
                errors.add(
                    ParseError(
                        line,
                        input,
                        "SIP008 节点解析失败: ${e.message ?: e.javaClass.simpleName}",
                        null,
                    ),
                )
            }
        }
        return ParseResult(profiles, errors)
    }

    // ---------------------------------------------------------------- Clash YAML

    private fun convertClashProxy(map: Map<Any?, Any?>): ProxyProfile {
        val type = map.text("type").lowercase(Locale.ROOT)
        val server = map.text("server")
        if (server.isEmpty()) throw LinkParseException("Clash 节点缺少 server", "server")
        val port = map.int("port") ?: throw LinkParseException("Clash 节点缺少端口", "port")
        if (port !in 1..65535) throw LinkParseException("Clash 节点端口非法: $port", "port")
        val name = map.text("name")
        val fields = LinkedHashMap<String, String>()
        var unsupported: String? = null
        val protocol: String = when (type) {
            "ss", "shadowsocks" -> {
                val method = map.text("cipher").ifBlank { map.text("method") }
                if (method.isEmpty()) throw LinkParseException("Clash ss 缺少 cipher (method)", FieldKeys.METHOD)
                val password = map.text("password")
                if (password.isEmpty()) throw LinkParseException("Clash ss 缺少 password", FieldKeys.PASSWORD)
                fields[FieldKeys.METHOD] = method
                fields[FieldKeys.PASSWORD] = password
                val clashPlugin = map.text("plugin").trim()
                val pluginOpts = when (val value = map["plugin-opts"]) {
                    null -> map.text("plugin_opts")
                    is String -> value
                    is Map<*, *> -> value.entries.joinToString(";") { entry ->
                        val key = entry.key?.toString().orEmpty()
                        when (val option = entry.value) {
                            null -> key
                            is Boolean -> if (option) key else "$key=false"
                            else -> "$key=${scalarText(option)}"
                        }
                    }
                    else -> scalarText(value)
                }.trim()
                // Clash 的 obfs 插件在 sing-box 里名称为 obfs-local；选项是 mode=...;host=...
                val pluginName = when (clashPlugin.lowercase(Locale.ROOT)) {
                    "obfs", "obfs-local", "simple-obfs" -> "obfs-local"
                    else -> clashPlugin
                }
                if (pluginName.isNotBlank()) fields[FieldKeys.PLUGIN] = pluginName
                else if (pluginOpts.contains("mode=", ignoreCase = true)) fields[FieldKeys.PLUGIN] = "obfs-local"
                if (pluginOpts.isNotBlank()) fields[FieldKeys.PLUGIN_OPTS] = pluginOpts
                Protocols.SHADOWSOCKS
            }

            "vmess" -> {
                val uuid = LinkSupport.requireUuid(map.text("uuid"), "Clash VMess")
                fields[FieldKeys.UUID] = uuid
                fields[FieldKeys.ALTER_ID] = (map.int("alterId") ?: map.int("alter-id") ?: 0).toString()
                // cipher（VMess 加密）与 security（传输安全 tls/none）要分开保留。
                val cipher = map.text("cipher").trim()
                val securityValue = map.text("security").trim()
                if (cipher.isNotEmpty()) fields["cipher"] = cipher
                if (securityValue.isNotEmpty()) {
                    if (securityValue.equals("tls", true) || securityValue.equals("reality", true)) {
                        fields[FieldKeys.TLS] = "true"
                    }
                    fields[FieldKeys.SECURITY] = securityValue
                } else {
                    fields[FieldKeys.SECURITY] = cipher.ifEmpty { "auto" }
                }
                if (securityValue.equals("tls", true)) {
                    // 让后续 applyClashTls 默认开启 TLS
                    if (!map.containsKey("tls")) { /* TLS 已在上面标记 */ }
                }
                map.text("packet-encoding").takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.PACKET_ENCODING] = it
                }
                applyClashTls(map, fields, "vmess", defaultTls = false)
                unsupported = applyClashTransport(map, fields, "VMess")
                Protocols.VMESS
            }

            "vless" -> {
                val uuid = LinkSupport.requireUuid(map.text("uuid"), "Clash VLESS")
                fields[FieldKeys.UUID] = uuid
                map.text("flow").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.FLOW] = it }
                map.text("packet-encoding").takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.PACKET_ENCODING] = it
                }
                val tls = applyClashTls(map, fields, "vless", defaultTls = false)
                fields[FieldKeys.SECURITY] = when {
                    tls.reality -> "reality"
                    tls.tls -> "tls"
                    else -> "none"
                }
                unsupported = applyClashTransport(map, fields, "VLESS")
                val encryption = map.text("encryption").trim()
                if (encryption.isNotEmpty() && !encryption.equals("none", ignoreCase = true)) {
                    fields[FieldKeys.ENCRYPTION] = encryption
                    unsupported = appendReason(unsupported, "VLESS encryption=$encryption 不受 sing-box 1.14.11 支持，节点已保留但无法连接")
                }
                Protocols.VLESS
            }

            "trojan" -> {
                val password = map.text("password")
                if (password.isEmpty()) throw LinkParseException("Clash trojan 缺少 password", FieldKeys.PASSWORD)
                fields[FieldKeys.PASSWORD] = password
                applyClashTls(map, fields, "trojan", defaultTls = true)
                unsupported = applyClashTransport(map, fields, "Trojan")
                Protocols.TROJAN
            }

            "hysteria" -> {
                val authStr = map.text("auth-str")
                val auth = authStr.ifBlank { map.text("auth") }
                val password = map.text("password")
                when {
                    auth.isNotBlank() -> fields[FieldKeys.AUTH] = auth
                    password.isNotBlank() -> fields[FieldKeys.PASSWORD] = password
                    else -> throw LinkParseException("Clash hysteria 缺少 auth-str", FieldKeys.AUTH)
                }
                applyClashTls(map, fields, "hysteria", defaultTls = true, forceTls = true)
                map.text("obfs").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.OBFS] = it }
                map.text("obfs-password").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.OBFS_PASSWORD] = it }
                LinkSupport.normalizeBandwidth(map.text("up").ifBlank { map.text("upmbps") })
                    ?.let { fields[FieldKeys.UP_MBPS] = it }
                LinkSupport.normalizeBandwidth(map.text("down").ifBlank { map.text("downmbps") })
                    ?.let { fields[FieldKeys.DOWN_MBPS] = it }
                map.text("ports").ifBlank { map.text("mport") }.takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.SERVER_PORTS] = it
                }
                LinkSupport.normalizeHopInterval(map.text("hop-interval"))?.let { fields[FieldKeys.HOP_INTERVAL] = it }
                Protocols.HYSTERIA
            }

            "hysteria2", "hy2" -> {
                val password = map.text("password")
                if (password.isEmpty()) throw LinkParseException("Clash hysteria2 缺少 password", FieldKeys.PASSWORD)
                fields[FieldKeys.PASSWORD] = password
                applyClashTls(map, fields, "hysteria2", defaultTls = true, forceTls = true)
                map.text("obfs").takeIf { it.isNotBlank() && it != "none" }?.let {
                    fields[FieldKeys.OBFS] = it
                }
                map.text("obfs-password").takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.OBFS_PASSWORD] = it
                }
                LinkSupport.normalizeBandwidth(map.text("up").ifBlank { map.text("upmbps") })
                    ?.let { fields[FieldKeys.UP_MBPS] = it }
                LinkSupport.normalizeBandwidth(map.text("down").ifBlank { map.text("downmbps") })
                    ?.let { fields[FieldKeys.DOWN_MBPS] = it }
                map.text("ports").ifBlank { map.text("mport") }.takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.SERVER_PORTS] = it
                }
                LinkSupport.normalizeHopInterval(map.text("hop-interval"))?.let { fields[FieldKeys.HOP_INTERVAL] = it }
                Protocols.HYSTERIA2
            }

            "tuic" -> {
                fields[FieldKeys.UUID] = LinkSupport.requireUuid(map.text("uuid"), "Clash TUIC")
                val password = map.text("password")
                if (password.isEmpty()) throw LinkParseException("Clash TUIC 缺少 password", FieldKeys.PASSWORD)
                fields[FieldKeys.PASSWORD] = password
                map.text("congestion-controller").ifBlank { map.text("congestion_control") }
                    .takeIf { it.isNotBlank() }?.let { fields[FieldKeys.CONGESTION_CONTROL] = it }
                map.text("udp-relay-mode").ifBlank { map.text("udp_relay_mode") }
                    .takeIf { it.isNotBlank() }?.let { fields[FieldKeys.UDP_RELAY_MODE] = it }
                val zeroRtt = map.bool("reduce-rtt") ?: map.bool("zero-rtt")
                if (zeroRtt != null) fields[FieldKeys.ZERO_RTT] = zeroRtt.toString()
                applyClashTls(map, fields, "tuic", defaultTls = true, forceTls = true)
                Protocols.TUIC
            }

            "wireguard" -> {
                val privateKey = map.text("private-key").ifBlank { map.text("privateKey") }
                if (privateKey.isEmpty()) {
                    throw LinkParseException("Clash wireguard 缺少 private-key", FieldKeys.PRIVATE_KEY)
                }
                val publicKey = map.text("public-key").ifBlank { map.text("publicKey") }
                if (publicKey.isEmpty()) {
                    throw LinkParseException("Clash wireguard 缺少 public-key", FieldKeys.PEER_PUBLIC_KEY)
                }
                fields[FieldKeys.PRIVATE_KEY] = privateKey
                fields[FieldKeys.PEER_PUBLIC_KEY] = publicKey
                map.text("pre-shared-key").takeIf { it.isNotBlank() }?.let {
                    fields[FieldKeys.PRE_SHARED_KEY] = it
                }
                val addresses = listOf(map.text("ip"), map.text("ipv6")).filter { it.isNotBlank() }
                if (addresses.isNotEmpty()) fields[FieldKeys.LOCAL_ADDRESS] = addresses.joinToString(",")
                (map.int("mtu") ?: map.text("mtu").toIntOrNull())?.let { fields[FieldKeys.MTU] = it.toString() }
                map.text("reserved").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.RESERVED] = it }
                (map.int("persistent-keepalive") ?: map.int("persistentKeepalive"))?.let {
                    fields[FieldKeys.PERSISTENT_KEEPALIVE] = it.toString()
                }
                Protocols.WIREGUARD
            }

            "anytls" -> {
                val password = map.text("password")
                if (password.isEmpty()) throw LinkParseException("Clash anytls 缺少 password", FieldKeys.PASSWORD)
                fields[FieldKeys.PASSWORD] = password
                applyClashTls(map, fields, "anytls", defaultTls = true, forceTls = true)
                Protocols.ANYTLS
            }

            "socks5", "socks" -> {
                fields[FieldKeys.SOCKS_VERSION] = "5"
                map.text("username").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.USERNAME] = it }
                map.text("password").takeIf { it.isNotEmpty() }?.let { fields[FieldKeys.PASSWORD] = it }
                Protocols.SOCKS
            }

            "http" -> {
                map.text("username").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.USERNAME] = it }
                map.text("password").takeIf { it.isNotEmpty() }?.let { fields[FieldKeys.PASSWORD] = it }
                val tls = applyClashTls(map, fields, "http", defaultTls = false)
                fields[FieldKeys.TLS] = tls.tls.toString()
                map.text("path").takeIf { it.isNotBlank() }?.let { fields[FieldKeys.PATH] = it }
                Protocols.HTTP
            }

            else -> throw LinkParseException("不支持的 Clash 代理类型: $type", "type")
        }
        return LinkSupport.newProfile(protocol, name, server, port, fields, unsupported)
    }

    private data class ClashTlsResult(val tls: Boolean, val reality: Boolean)

    private fun applyClashTls(
        map: Map<Any?, Any?>,
        fields: MutableMap<String, String>,
        protocol: String,
        defaultTls: Boolean = false,
        forceTls: Boolean = false,
    ): ClashTlsResult {
        val realityOpts = map["reality-opts"] as? Map<Any?, Any?>
        val reality = realityOpts != null
        val tlsEnabled = forceTls || reality || (map.bool("tls") ?: defaultTls)
        if (reality) {
            val publicKey = realityOpts?.text("public-key")?.takeIf { it.isNotBlank() }
                ?: realityOpts?.text("publicKey")?.takeIf { it.isNotBlank() }
                ?: throw LinkParseException("Clash $protocol reality 缺少 public-key", FieldKeys.PUBLIC_KEY)
            fields[FieldKeys.TLS] = "true"
            fields[FieldKeys.REALITY] = "true"
            fields[FieldKeys.PUBLIC_KEY] = publicKey
            realityOpts?.text("short-id")?.takeIf { it.isNotBlank() }?.let {
                fields[FieldKeys.SHORT_ID] = it
            }
        } else if (tlsEnabled) {
            fields[FieldKeys.TLS] = "true"
        }
        map.text("servername").ifBlank { map.text("sni") }.takeIf { it.isNotBlank() }?.let {
            fields[FieldKeys.SNI] = it
        }
        if (map.bool("skip-cert-verify") == true) fields[FieldKeys.INSECURE] = "true"
        // Clash 的 fingerprint 是证书 pin（SHA-256），不是 uTLS 指纹；uTLS 用 client-fingerprint。
        val clientFp = map.text("client-fingerprint").takeIf { it.isNotBlank() }
        if (clientFp != null) {
            fields[FieldKeys.FINGERPRINT] = clientFp
        } else {
            // 某些配置把 uTLS 指纹写在 fingerprint 字段（chrome/firefox/random 等已知值）
            val fp = map.text("fingerprint").takeIf { it.isNotBlank() }
            if (fp != null && fp.lowercase(Locale.ROOT) in setOf("chrome", "firefox", "safari", "ios", "android", "edge", "random", "randomized")) {
                fields[FieldKeys.FINGERPRINT] = fp
            }
        }
        map.text("fingerprint").takeIf { it.isNotBlank() }?.let { raw ->
            val pin = LinkSupport.normalizeCertPin(raw)
            if (pin != null && raw.lowercase(Locale.ROOT) !in setOf("chrome", "firefox", "safari", "ios", "android", "edge", "random", "randomized")) {
                fields[FieldKeys.CERT_PIN_SHA256] = pin
            }
        }
        map.text("pinSHA256").takeIf { it.isNotBlank() }?.let { raw ->
            LinkSupport.normalizeCertPin(raw)?.let { fields[FieldKeys.CERT_PIN_SHA256] = it }
        }
        if (map.bool("disable-sni") == true) fields["disableSni"] = "true"
        scalarText(map["alpn"]).takeIf { it.isNotBlank() }?.let { fields[FieldKeys.ALPN] = it }
        val ech = map["ech-opts"] as? Map<Any?, Any?>
        if (ech != null && ech.bool("enabled") != false) {
            scalarText(ech["config"]).takeIf { it.isNotBlank() }?.let { fields[FieldKeys.ECH_CONFIG] = it }
        }
        return ClashTlsResult(tls = tlsEnabled, reality = reality)
    }

    /** 解析 Clash 的 ws-opts/grpc-opts/http-opts/h2-opts/httpupgrade-opts/xhttp-opts 等传输配置。 */
    private fun applyClashTransport(
        map: Map<Any?, Any?>,
        fields: MutableMap<String, String>,
        displayName: String,
    ): String? {
        val rawNetwork = map.text("network").ifBlank { "tcp" }.lowercase(Locale.ROOT)
        val network = LinkSupport.normalizeNetwork(rawNetwork)
        val wsOpts = map["ws-opts"] as? Map<Any?, Any?>
        val grpcOpts = map["grpc-opts"] as? Map<Any?, Any?>
        val httpOpts = map["http-opts"] as? Map<Any?, Any?>
        val h2Opts = map["h2-opts"] as? Map<Any?, Any?>
        val httpUpgradeOpts = map["httpupgrade-opts"] as? Map<Any?, Any?>
        val xhttpOpts = map["xhttp-opts"] as? Map<Any?, Any?>
        var host: String? = null
        var path: String? = null
        var serviceName: String? = null
        var mode: String? = null
        var headerType: String? = null

        when (rawNetwork) {
            "ws" -> {
                path = wsOpts?.text("path")?.takeIf { it.isNotBlank() }
                    ?: map.text("ws-path").takeIf { it.isNotBlank() }
                host = headerHost(wsOpts?.get("headers") as? Map<Any?, Any?>)
                    ?: wsOpts?.text("host")?.takeIf { it.isNotBlank() }
                    ?: headerHost(map["ws-headers"] as? Map<Any?, Any?>)
                headerType = map.text("header-type").takeIf { it.isNotBlank() }
            }

            "grpc" -> {
                serviceName = grpcOpts?.text("grpc-service-name")?.takeIf { it.isNotBlank() }
                    ?: map.text("grpc-service-name").takeIf { it.isNotBlank() }
            }

            "h2" -> {
                path = h2Opts?.text("path")?.takeIf { it.isNotBlank() }
                host = scalarText(h2Opts?.get("host")).takeIf { it.isNotBlank() }
            }

            "http" -> {
                val opts = httpOpts
                val pathValue = opts?.get("path")
                path = scalarText(pathValue).takeIf { it.isNotBlank() }
                    ?: map.text("http-path").takeIf { it.isNotBlank() }
                host = headerHost(opts?.get("headers") as? Map<Any?, Any?>)
                    ?: opts?.text("host")?.takeIf { it.isNotBlank() }
                mode = opts?.text("method")?.takeIf { it.isNotBlank() }
            }

            "httpupgrade" -> {
                val opts = httpUpgradeOpts ?: wsOpts
                path = opts?.text("path")?.takeIf { it.isNotBlank() }
                host = headerHost(opts?.get("headers") as? Map<Any?, Any?>)
                    ?: opts?.text("host")?.takeIf { it.isNotBlank() }
            }

            "xhttp" -> {
                val opts = xhttpOpts ?: wsOpts
                path = opts?.text("path")?.takeIf { it.isNotBlank() }
                host = headerHost(opts?.get("headers") as? Map<Any?, Any?>)
                    ?: opts?.text("host")?.takeIf { it.isNotBlank() }
                mode = opts?.text("mode")?.takeIf { it.isNotBlank() }
            }

            "tcp" -> {
                headerType = map.text("header-type").takeIf { it.isNotBlank() }
                    ?: map.text("headerType").takeIf { it.isNotBlank() }
            }
        }
        return LinkSupport.applyTransportFields(
            fields = fields,
            network = network,
            host = host,
            path = path,
            serviceName = serviceName,
            mode = mode,
            headerType = headerType,
            displayName = displayName,
        )
    }

    // ---------------------------------------------------------------- 通用辅助

    private fun snippet(text: String): String = text.replace(Regex("\\s+"), " ").trim().take(160)

    private fun parseBoolish(value: String?): Boolean? = when (value?.trim()?.lowercase(Locale.ROOT)) {
        "1", "true", "yes", "on" -> true
        "0", "false", "no", "off" -> false
        else -> null
    }

    /** SnakeYAML 标量/列表/映射转字符串；列表用逗号连接。 */
    private fun scalarText(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        is List<*> -> value.map { scalarText(it) }.filter { it.isNotEmpty() }.joinToString(",")
        is Map<*, *> -> value.entries.joinToString(";") { "${it.key}=${scalarText(it.value)}" }
        else -> value.toString()
    }

    private fun Map<Any?, Any?>.text(key: String): String = scalarText(this[key]).trim()

    private fun Map<Any?, Any?>.int(key: String): Int? = when (val value = this[key]) {
        is Number -> value.toInt()
        is String -> value.trim().toIntOrNull()
        else -> null
    }

    private fun Map<Any?, Any?>.bool(key: String): Boolean? = when (val value = this[key]) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> parseBoolish(value)
        else -> null
    }

    private fun headerHost(headers: Map<Any?, Any?>?): String? {
        if (headers == null) return null
        for ((key, value) in headers) {
            if (key?.toString()?.equals("Host", ignoreCase = true) == true) {
                val host = scalarText(value).trim()
                if (host.isNotEmpty()) return host
            }
        }
        return null
    }

    private fun headerValue(headers: JsonObject?, name: String): String? {
        if (headers == null) return null
        for ((key, value) in headers) {
            if (key.equals(name, ignoreCase = true)) {
                val text = if (value is JsonPrimitive && value !is JsonNull) value.content else null
                if (!text.isNullOrBlank()) return text
            }
        }
        return null
    }

    private fun JsonObject.text(key: String): String? = when (val element = this[key]) {
        null, is JsonNull -> null
        is JsonPrimitive -> element.content
        else -> null
    }

    private fun JsonObject.textList(key: String): List<String> = when (val element = this[key]) {
        null, is JsonNull -> emptyList()
        is JsonPrimitive -> listOf(element.content)
        is JsonArray -> element.mapNotNull { item ->
            if (item is JsonPrimitive && item !is JsonNull) item.content else null
        }
        else -> emptyList()
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
}
