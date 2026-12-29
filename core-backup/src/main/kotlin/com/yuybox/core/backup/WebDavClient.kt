package com.yuybox.core.backup

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * WebDAV 服务器配置（不使用真实地址/凭据的示例见测试）。
 *
 * [baseUrl] 仅允许通过 `https://` 通信，其路径前缀会被保留（例如
 * `https://dav.example.com/remote.php/dav/files/tester/`）。[remotePath] 是相对于
 * baseUrl 的文件路径，默认 `/YUY-Box/backup.json`；每段会做百分号编码，`/` 保留。
 */
data class WebDavConfig(
    val baseUrl: String,
    val username: String,
    val password: String,
    val remotePath: String = "/YUY-Box/backup.json",
)

/**
 * WebDAV 错误。异常消息中不包含密码或 Authorization 头。
 *
 * 错误码：`INVALID_BASE_URL`、`INVALID_REMOTE_PATH`、`AUTH_FAILED`、`NETWORK_ERROR`、
 * `MKCOL_FAILED`、`UPLOAD_FAILED`、`PRECONDITION_FAILED`、`DOWNLOAD_FAILED`、`LIST_FAILED`。
 */
class WebDavException(
    val code: String,
    message: String,
    val httpCode: Int? = null,
    cause: Throwable? = null,
) : Exception(message, cause)

/** 只读/上传类操作的结果。网络错误时 [httpCode] 为 0（没有 HTTP 响应）。 */
data class WebDavResult(
    val ok: Boolean,
    val httpCode: Int,
    val etag: String? = null,
    val message: String = "",
)

data class WebDavDownload(
    val content: String,
    val etag: String?,
    val lastModified: String?,
)

/**
 * PROPFIND 返回的目录条目。
 * [href] 保留服务器原值（可能是绝对 URL 或绝对路径）；[displayName] 优先取
 * `<displayname>`，缺失时从 href 最后一段解码得到。
 */
data class WebDavEntry(
    val href: String,
    val displayName: String,
    val isCollection: Boolean,
    val contentLength: Long?,
    val lastModified: String?,
)

/**
 * 轻量 WebDAV 客户端（OkHttp，JVM/Android 通用）。
 *
 * 行为：
 * - 明文 HTTP 在发请求前拒绝；仅当 [WebDavConfig.username] 非空时发送预置 Basic Authorization。
 *   不跟随重定向，避免凭据、上传内容被降级或转发给其他主机。
 * - [testConnection]：对 baseUrl 目录做 `PROPFIND Depth: 0`。
 *   2xx（含 207）→ `ok=true`；401/403 → `ok=false` 且 message 以 `AUTH_FAILED:` 开头；
 *   404 → `ok=false` 且 message 以 `NOT_FOUND:` 开头（不创建目录）；其他 HTTP →
 *   `ok=false` 且 message 以 `HTTP_ERROR:` 开头；网络异常 → `ok=false`、httpCode=0、
 *   message 以 `NETWORK_ERROR:` 开头。不会抛 [WebDavException]（配置非法在构造时抛）。
 * - [upload]：先对 [WebDavConfig.remotePath] 的每一级父目录发送 `MKCOL`（2xx 或
 *   405 Already-Exists 均继续），然后 `PUT` 内容；可传 [etag] 作为 `If-Match`。
 *   成功返回 `ok=true` 与响应 ETag；失败抛 [WebDavException]：
 *   401/403→`AUTH_FAILED`，MKCOL 失败（非 2xx/405）→`MKCOL_FAILED`，
 *   PUT 412→`PRECONDITION_FAILED`，其他 PUT 失败→`UPLOAD_FAILED`，
 *   网络异常→`NETWORK_ERROR`。
 * - [download]：`GET`；404 → null；401/403→`AUTH_FAILED`；其他非 2xx→`DOWNLOAD_FAILED`；
 *   成功返回内容、ETag、Last-Modified。
 * - [listBackups]：对 remotePath 的父目录做 `PROPFIND Depth: 1` 并用正则解析
 *   `<response>/<href>/<displayname>/<resourcetype>/<getcontentlength>/<getlastmodified>`
 *   （不引入 XML 库），排除目录自身条目，按 (displayName, href) 稳定排序；
 *   404 返回空列表。
 *
 * 备份内容的 encode/decode 由调用方组合 [BackupCodec] 完成；本类只收发文本，不记录内容。
 */
class WebDavClient(
    private val config: WebDavConfig,
    http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .build(),
) {
    private val baseUrl: HttpUrl = parseBaseUrl(config.baseUrl)
    private val remoteSegments: List<String> = parseRemotePath(config.remotePath)
    private val http = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    /**
     * 探测 WebDAV 目录。永不抛 [WebDavException]，失败通过 [WebDavResult.ok] 与
     * [WebDavResult.message] 中的错误码前缀表示。
     */
    fun testConnection(): WebDavResult {
        val request = try {
            propfindRequest(urlFor(emptyList(), directory = true), depth = "0")
        } catch (e: WebDavException) {
            return WebDavResult(ok = false, httpCode = 0, message = "${e.code}: ${e.message}")
        }
        return try {
            http.newCall(request).execute().use { response ->
                val code = response.code
                when {
                    code in 200..299 -> WebDavResult(ok = true, httpCode = code)
                    code == 401 || code == 403 -> WebDavResult(
                        ok = false,
                        httpCode = code,
                        message = "AUTH_FAILED: Authentication failed (HTTP $code). Check the username and password.",
                    )
                    code == 404 -> WebDavResult(
                        ok = false,
                        httpCode = code,
                        message = "NOT_FOUND: The WebDAV directory does not exist; check the URL or create it on the server.",
                    )
                    else -> WebDavResult(
                        ok = false,
                        httpCode = code,
                        message = "HTTP_ERROR: Unexpected WebDAV response (HTTP $code).",
                    )
                }
            }
        } catch (e: IOException) {
            WebDavResult(ok = false, httpCode = 0, message = "NETWORK_ERROR: ${networkDetail(e)}")
        }
    }

    /**
     * 上传 [content]（UTF-8 JSON）。自动逐级 MKCOL 创建缺失父目录。
     *
     * @param etag 非 null 时作为 `If-Match` 发送，服务器已变更时通常返回 412，
     * 这里映射为 `PRECONDITION_FAILED`。
     * @throws WebDavException 见类文档；成功返回 `WebDavResult(ok=true, httpCode, etag)`。
     */
    fun upload(content: String, etag: String? = null): WebDavResult {
        ensureRemoteParents()
        val builder = Request.Builder()
            .url(urlFor(remoteSegments, directory = false))
            .withAuth()
            .put(content.toByteArray(Charsets.UTF_8).toRequestBody(JSON_MEDIA_TYPE))
        if (etag != null) builder.header("If-Match", etag)
        return execute(builder.build()).use { response ->
            val code = response.code
            when {
                code in 200..299 -> WebDavResult(
                    ok = true,
                    httpCode = code,
                    etag = response.header("ETag"),
                )
                code == 401 || code == 403 -> throw authError(code)
                code == 412 -> throw WebDavException(
                    "PRECONDITION_FAILED",
                    "The remote backup has changed (HTTP 412). Download it again before uploading.",
                    code,
                )
                else -> throw WebDavException("UPLOAD_FAILED", "Upload failed (HTTP $code).", code)
            }
        }
    }

    /**
     * 下载备份内容。404 返回 null（表示远端还没有备份，不是错误）。
     *
     * @throws WebDavException 401/403→`AUTH_FAILED`，其他非 2xx→`DOWNLOAD_FAILED`，
     * 网络异常→`NETWORK_ERROR`。
     */
    fun download(): WebDavDownload? {
        val request = Request.Builder()
            .url(urlFor(remoteSegments, directory = false))
            .withAuth()
            .get()
            .build()
        return execute(request).use { response ->
            val code = response.code
            when {
                code == 404 -> null
                code == 401 || code == 403 -> throw authError(code)
                code in 200..299 -> {
                    val content = try {
                        (response.body?.string() ?: "")
                    } catch (e: IOException) {
                        throw networkError(e)
                    }
                    WebDavDownload(
                        content = content,
                        etag = response.header("ETag"),
                        lastModified = response.header("Last-Modified"),
                    )
                }
                else -> throw WebDavException("DOWNLOAD_FAILED", "Download failed (HTTP $code).", code)
            }
        }
    }

    /**
     * 列出 [WebDavConfig.remotePath] 所在目录（baseUrl 下 remotePath 的父目录）的条目。
     * 404 返回空列表；排除目录自身；见类文档。
     */
    fun listBackups(): List<WebDavEntry> {
        val directoryUrl = urlFor(remoteSegments.dropLast(1), directory = true)
        val request = propfindRequest(directoryUrl, depth = "1")
        val xml: String = execute(request).use { response ->
            val code = response.code
            when {
                code == 404 -> return emptyList()
                code == 401 || code == 403 -> throw authError(code)
                code in 200..299 -> try {
                    (response.body?.string() ?: "")
                } catch (e: IOException) {
                    throw networkError(e)
                }
                else -> throw WebDavException(
                    "LIST_FAILED",
                    "Listing the WebDAV directory failed (HTTP $code).",
                    code,
                )
            }
        }
        return parseEntries(xml, directoryUrl)
    }

    /** 逐级创建 remotePath 的父目录（不包含 baseUrl 目录本身）。 */
    private fun ensureRemoteParents() {
        val parents = remoteSegments.dropLast(1)
        if (parents.isEmpty()) return
        for (count in 1..parents.size) {
            val url = urlFor(parents.subList(0, count), directory = true)
            val request = Request.Builder()
                .url(url)
                .withAuth()
                .method("MKCOL", null)
                .build()
            execute(request).use { response ->
                val code = response.code
                when {
                    code in 200..299 || code == 405 -> Unit
                    code == 401 || code == 403 -> throw authError(code)
                    else -> throw WebDavException(
                        "MKCOL_FAILED",
                        "Could not create the WebDAV directory (HTTP $code).",
                        code,
                    )
                }
            }
        }
    }

    private fun propfindRequest(target: HttpUrl, depth: String): Request =
        Request.Builder()
            .url(target)
            .withAuth()
            .header("Depth", depth)
            .header("Content-Type", XML_MEDIA_TYPE.toString())
            .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_MEDIA_TYPE))
            .build()

    private fun Request.Builder.withAuth(): Request.Builder {
        // 所有操作均经过此处；匿名访问也可能携带敏感的备份正文或路径。
        if (!baseUrl.isHttps) {
            throw WebDavException(
                if (config.username.isEmpty()) "INSECURE_HTTP" else "INSECURE_BASIC_AUTH",
                "WebDAV requires an https:// URL, even without authentication.",
            )
        }
        // 只在有用户名时加 Basic Auth；密码/Authorization 值从不进入异常消息或日志。
        if (config.username.isNotEmpty()) {
            val pair = "${config.username}:${config.password}"
            val token = Base64.getEncoder().encodeToString(pair.toByteArray(Charsets.UTF_8))
            header("Authorization", "Basic $token")
        }
        return this
    }

    private fun urlFor(segments: List<String>, directory: Boolean): HttpUrl {
        val basePath = baseUrl.encodedPath.trimEnd('/')
        val encoded = segments.joinToString("/") { encodePathSegment(it) }
        var path = if (encoded.isEmpty()) basePath else "$basePath/$encoded"
        if (path.isEmpty()) path = "/"
        if (directory && !path.endsWith("/")) path += "/"
        return baseUrl.newBuilder()
            .encodedPath(path)
            .query(null)
            .fragment(null)
            .build()
    }

    private fun execute(request: Request): Response = try {
        http.newCall(request).execute()
    } catch (e: IOException) {
        throw networkError(e)
    }

    private fun authError(httpCode: Int): WebDavException = WebDavException(
        "AUTH_FAILED",
        "WebDAV authentication failed (HTTP $httpCode). Check the username and password.",
        httpCode,
    )

    private fun networkError(e: IOException): WebDavException = WebDavException(
        "NETWORK_ERROR",
        "Network error while contacting the WebDAV server: ${networkDetail(e)}",
        cause = e,
    )

    private fun networkDetail(e: IOException): String = e.message ?: e.javaClass.simpleName
}

// ---- 顶部私有常量/工具（不引入 XML 库） ----

private val JSON_MEDIA_TYPE: MediaType = "application/json; charset=utf-8".toMediaType()
private val XML_MEDIA_TYPE: MediaType = "application/xml; charset=utf-8".toMediaType()

private const val PROPFIND_BODY: String =
    """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:displayname/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>"""

private val RESPONSE_BLOCK_REGEX = Regex(
    """<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?response\b[^>]*>(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?response\s*>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

private val HREF_REGEX = tagRegex("href")
private val DISPLAYNAME_REGEX = tagRegex("displayname")
private val CONTENT_LENGTH_REGEX = tagRegex("getcontentlength")
private val LAST_MODIFIED_REGEX = tagRegex("getlastmodified")

private val COLLECTION_REGEX = Regex(
    """<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?collection\b[^>]*?(?:/>|>)""",
    RegexOption.IGNORE_CASE,
)

private val XML_ENTITY_REGEX = Regex("&(#x[0-9A-Fa-f]+|#[0-9]+|lt|gt|amp|quot|apos);")

private fun tagRegex(localName: String): Regex = Regex(
    """<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?$localName\b[^>]*>(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?$localName\s*>""",
    setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
)

private fun parseBaseUrl(raw: String): HttpUrl {
    val value = raw.trim()
    if (value.isEmpty()) {
        throw WebDavException("INVALID_BASE_URL", "WebDAV base URL must not be empty.")
    }
    val url = value.toHttpUrlOrNull()
        ?: throw WebDavException("INVALID_BASE_URL", "WebDAV base URL must be a valid http or https URL.")
    if (url.scheme != "http" && url.scheme != "https") {
        throw WebDavException("INVALID_BASE_URL", "WebDAV base URL must use http or https.")
    }
    return url
}

private fun parseRemotePath(path: String): List<String> {
    val segments = path.split('/').filter { it.isNotEmpty() }
    if (segments.isEmpty() || path.endsWith("/")) {
        throw WebDavException(
            "INVALID_REMOTE_PATH",
            "Remote path must point to a file, for example /YUY-Box/backup.json.",
        )
    }
    if (segments.any { it == "." || it == ".." }) {
        throw WebDavException("INVALID_REMOTE_PATH", "Remote path must not contain '.' or '..' segments.")
    }
    return segments
}

private fun encodePathSegment(segment: String): String =
    URLEncoder.encode(segment, Charsets.UTF_8.name()).replace("+", "%20")

private fun decodePercent(value: String): String = try {
    // '+' 在路径里是字面量，不能让 URLDecoder 按表单规则变成空格。
    URLDecoder.decode(value.replace("+", "%2B"), Charsets.UTF_8.name())
} catch (e: IllegalArgumentException) {
    value
}

private fun hrefPathOnly(href: String): String {
    val trimmed = href.trim()
    if (trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
    ) {
        val parsed = trimmed.toHttpUrlOrNull()
        if (parsed != null) return parsed.encodedPath
    }
    return trimmed.substringBefore('?').substringBefore('#')
}

private fun displayNameFromHref(href: String): String {
    val path = hrefPathOnly(href)
    val stripped = path.trimEnd('/')
    val segment = stripped.substringAfterLast('/')
    return decodePercent(if (segment.isEmpty()) stripped else segment)
}

private fun decodeXmlEntities(text: String): String {
    if (!text.contains('&')) return text
    return XML_ENTITY_REGEX.replace(text) { match ->
        when (val entity = match.groupValues[1]) {
            "lt" -> "<"
            "gt" -> ">"
            "amp" -> "&"
            "quot" -> "\""
            "apos" -> "'"
            else -> {
                val codePoint = if (entity.startsWith("#x", ignoreCase = true)) {
                    entity.substring(2).toIntOrNull(16)
                } else {
                    entity.substring(1).toIntOrNull(10)
                }
                if (codePoint == null) match.value else String(Character.toChars(codePoint))
            }
        }
    }
}

private fun parseEntries(xml: String, directoryUrl: HttpUrl): List<WebDavEntry> {
    val selfPath = decodePercent(directoryUrl.encodedPath).trimEnd('/')
    val entries = ArrayList<WebDavEntry>()
    for (match in RESPONSE_BLOCK_REGEX.findAll(xml)) {
        val block = match.groupValues[1]
        val hrefRaw = HREF_REGEX.find(block)?.groupValues?.get(1).orEmpty()
        val href = decodeXmlEntities(hrefRaw).trim()
        if (href.isEmpty()) continue
        // 排除 PROPFIND 返回的目录自身条目。
        if (decodePercent(hrefPathOnly(href)).trimEnd('/') == selfPath) continue

        val explicitName = decodeXmlEntities(
            DISPLAYNAME_REGEX.find(block)?.groupValues?.get(1).orEmpty(),
        ).trim()
        val fallbackName = displayNameFromHref(href)
        val displayName = explicitName.ifBlank { fallbackName }

        val lengthText = decodeXmlEntities(
            CONTENT_LENGTH_REGEX.find(block)?.groupValues?.get(1).orEmpty(),
        ).trim()
        val modifiedText = decodeXmlEntities(
            LAST_MODIFIED_REGEX.find(block)?.groupValues?.get(1).orEmpty(),
        ).trim()

        entries += WebDavEntry(
            href = href,
            displayName = displayName.ifBlank { href },
            isCollection = COLLECTION_REGEX.containsMatchIn(block),
            contentLength = lengthText.toLongOrNull(),
            lastModified = modifiedText.ifEmpty { null },
        )
    }
    return entries.sortedWith(compareBy<WebDavEntry>({ it.displayName }, { it.href }))
}
