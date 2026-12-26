package com.yuybox.core.link

import com.yuybox.core.model.FieldKeys
import com.yuybox.core.model.ProxyProfile
import java.util.Base64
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

    /**
     * 证书 pin（SHA-256）归一化：
     * - Clash 的 fingerprint 常为 64 位十六进制（可能带冒号/空格）；转换为 base64（SHA-256 SPKI pin）。
     * - 已是 base64 的 pin 保留主体（去掉空白、可选 sha256/ 前缀）。
     * - 支持逗号/分号/换行分隔的多个 pin；空返回 null。
     */
    fun normalizeCertPin(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        val parts = v.split(',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        return parts.joinToString(",") { normalizeSingleCertPin(it) }.takeIf { it.isNotEmpty() }
    }

    private fun normalizeSingleCertPin(raw: String): String {
        var v = raw.trim().removeSurrounding("\"").removeSurrounding("'")
        if (v.startsWith("sha256/", ignoreCase = true)) v = v.substring(7)
        val compact = v.replace(Regex("\\s+"), "")
        val hex = compact.replace(":", "")
        if (hex.length == 64 && hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            val bytes = ByteArray(32) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            return Base64.getEncoder().encodeToString(bytes)
        }
        return compact
    }

    /** Hysteria 带宽字段归一化：接受 10 / 10mbps / 10 Mbps / 10M 等写法，输出纯数字（Mbps）。 */
    fun normalizeBandwidth(raw: String?): String? {
        val v = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (v.isEmpty()) return null
        val cleaned = v.removeSuffix("mbps").removeSuffix("m").trim()
        val number = cleaned.toDoubleOrNull() ?: return if (cleaned.matches(Regex("\\d+"))) cleaned else null
        val value = if (number == number.toLong().toDouble()) number.toLong().toString() else number.toString()
        return value
    }

    /**
     * hop interval 归一化：保留单位（30s 不再剥成 30）；纯数字按秒补 s。
     * sing-box 的 hop_interval 是 duration 字符串，写 "30" 会被当成非法值。
     */
    fun normalizeHopInterval(raw: String?): String? {
        val v = raw?.trim()?.lowercase(Locale.ROOT)?.replace(" ", "").orEmpty()
        if (v.isEmpty()) return null
        val match = Regex("^(\\d+(?:\\.\\d+)?)(ms|s|m|h)?$").matchEntire(v) ?: return null
        val number = match.groupValues[1].let { if (it.contains('.')) it.trimEnd('0').trimEnd('.') else it }
        if (number.isEmpty()) return null
        val unit = match.groupValues[2].ifEmpty { "s" }
        return number + unit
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
        val reasons = ArrayList<String>()
        unsupportedReasonForNetwork(displayName, network)?.let { reasons += it }
        if (trimmedHeaderType.equals("http", ignoreCase = true)) {
            reasons += "TCP HTTP 伪装（headerType=http）不受 sing-box 1.14.11 支持，节点已保留但无法连接"
        }
        return reasons.joinToString("；").ifBlank { null }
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
