package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProxyProfile
import java.util.Locale
import java.util.UUID

/**
 * 解析阶段抛出的内部异常；[field] 会被带进 [ParseError.field]，
 * 便于 UI 定位到具体字段（server / port / uuid / password / scheme ...）。
 */
internal class LinkParseException(message: String, val field: String? = null) : Exception(message)

/** 解析器与订阅转换器共用的小工具。 */
internal object LinkSupport {
    /**
     * sing-box 1.14.11 的 V2Ray 传输：tcp(无 transport)、ws、grpc、http、httpupgrade、quic。
     * 其余（特别是 xhttp / kcp）都要保留节点并标记 unsupportedReason，不能伪装。
     */
    val supportedNetworks: Set<String> = setOf("tcp", "ws", "grpc", "http", "httpupgrade", "quic")

    private val uuidRegex =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /** 归一化网络名：空/tcp/raw => tcp，h2 => http，splithttp => xhttp。 */
    fun normalizeNetwork(raw: String?): String {
        val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return when (value) {
            "", "tcp", "raw" -> "tcp"
            "h2" -> "http"
            "splithttp" -> "xhttp"
            else -> value
        }
    }

    /** 不支持的传输返回清晰文案；支持时返回 null。 */
    fun unsupportedReasonForNetwork(displayName: String, network: String): String? {
        if (network.isEmpty() || network in supportedNetworks) return null
        if (network == "xhttp") {
            return "XHTTP 传输不受 sing-box 1.14.11 支持，节点已保留但无法连接"
        }
        return "sing-box 1.14.11 不支持 $displayName 的 $network 传输，节点已保留但无法连接"
    }

    /** 校验并归一化 UUID；无效格式产生带字段名的错误，绝不静默接受。 */
    fun requireUuid(value: String?, displayName: String, field: String = FieldKeys.UUID): String {
        val trimmed = value?.trim().orEmpty()
        if (trimmed.isEmpty()) throw LinkParseException("$displayName 缺少 $field", field)
        if (!uuidRegex.matches(trimmed)) {
            throw LinkParseException("$displayName 的 $field 格式非法: $trimmed", field)
        }
        return trimmed
    }

    /** 校验服务器与端口；成功返回 (server, port)。 */
    fun requireServerPort(server: String?, port: Int?): Pair<String, Int> {
        val host = server?.trim().orEmpty()
        if (host.isEmpty()) throw LinkParseException("缺少服务器地址", "server")
        if (port == null) throw LinkParseException("缺少端口", "port")
        if (port !in 1..65535) throw LinkParseException("端口超出范围（1-65535）: $port", "port")
        return host to port
    }

    /**
     * 把传输参数写入 fields，并返回 unsupportedReason（传输受支持时为 null）。
     * XHTTP 的 host/path/mode 会完整保留，但额外标记不支持。
     */
    fun applyTransportFields(
        fields: MutableMap<String, String>,
        network: String,
        host: String?,
        path: String?,
        serviceName: String?,
        mode: String?,
        headerType: String?,
        displayName: String,
    ): String? {
        fields[FieldKeys.NETWORK] = network
        if (host != null && host.isNotBlank()) fields[FieldKeys.HOST] = host
        if (path != null && path.isNotBlank()) fields[FieldKeys.PATH] = path
        val resolvedServiceName = if (network == "grpc") {
            serviceName?.takeIf { it.isNotBlank() } ?: path?.takeIf { it.isNotBlank() }
        } else {
            serviceName?.takeIf { it.isNotBlank() }
        }
        if (resolvedServiceName != null && resolvedServiceName.isNotBlank()) {
            fields[FieldKeys.SERVICE_NAME] = resolvedServiceName
        }
        if (mode != null && mode.isNotBlank()) fields[FieldKeys.MODE] = mode
        val trimmedHeaderType = headerType?.trim().orEmpty()
        if ((network == "tcp" || network == "http") && trimmedHeaderType.isNotEmpty() &&
            trimmedHeaderType.lowercase(Locale.ROOT) != "none"
        ) {
            fields[FieldKeys.HEADER_TYPE] = trimmedHeaderType
        }
        return unsupportedReasonForNetwork(displayName, network)
    }

    /** 创建带新 UUID、当前时间戳的节点。 */
    fun newProfile(
        type: String,
        name: String,
        server: String,
        port: Int,
        fields: Map<String, String>,
        unsupportedReason: String? = null,
    ): ProxyProfile {
        val now = System.currentTimeMillis()
        return ProxyProfile(
            id = UUID.randomUUID().toString(),
            type = type,
            name = name.trim().ifBlank { "$server:$port" },
            server = server,
            port = port,
            fields = fields.toMap(),
            unsupportedReason = unsupportedReason,
            createdAt = now,
            updatedAt = now,
        )
    }
}
