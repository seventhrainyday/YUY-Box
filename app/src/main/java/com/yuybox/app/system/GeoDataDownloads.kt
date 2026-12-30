package com.yuybox.app.system

import com.yuybox.core.model.AppJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.IOException
import java.time.Instant
import java.util.Locale

/** Accept only an HTTPS origin. No account, query, fragment, path, port, or IP literal. */
internal fun geoMirrorOrigin(value: String): String? {
    val origin = value.trim().removeSuffix("/").lowercase(Locale.US)
    if (origin.isEmpty()) return "".takeIf { value.isBlank() }
    if (!origin.startsWith("https://")) return null
    val host = origin.removePrefix("https://")
    if (host.length !in 4..253 || '.' !in host || !dnsSuffix.matches(host.substringAfterLast('.'))) return null
    if (host.split('.').any { !dnsLabel.matches(it) }) return null
    return origin
}

private val dnsLabel = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
private val dnsSuffix = Regex("[a-z]{2,63}")
private val checksumLine = Regex("""([0-9a-fA-F]{64})(?:[ \t]+[^\r\n]+)?""")
private val githubDigest = Regex("sha256:([0-9a-fA-F]{64})")

/** One instance per route attempt. A mirror may deliver bytes but never the hash or the release date. */
internal class GeoDataDownloads(private val transport: GeoDataTransport, private val mirror: String) {
    private data class Asset(val hash: String, val dateMs: Long?, val alternateUrl: String? = null)
    private val assets = mutableMapOf<String, Asset>()
    var usedMirror = false
        private set
    var usedApi = false
        private set

    fun checksum(url: String, sidecar: String, label: String): String {
        val asset = try {
            val response = fetch(sidecar, 64 * 1024, "$label checksum")
            val text = response.bytes.toString(Charsets.UTF_8).trim()
            val hash = checksumLine.matchEntire(text)?.groupValues?.get(1)?.lowercase(Locale.US)
                ?: throw IOException("$label checksum 文件格式无效")
            Asset(hash, response.lastModifiedMs)
        } catch (primary: GeoDataNetworkFailure) {
            val release = releaseFor(url) ?: throw primary
            // When github.com is blocked the release API can still identify one exact file.
            // No response from a third-party host can authorize a new hash.
            try {
                releaseAsset(release, url.substringAfterLast('/'), label)
            } catch (api: GeoDataNetworkFailure) {
                throw GeoDataNetworkFailure("${primary.message}；${api.message}", api)
            }
        }
        assets[url] = asset
        return asset.hash
    }

    fun download(url: String, maxBytes: Long, label: String): GeoDataHttpResponse {
        val asset = checkNotNull(assets[url]) { "$label 缺少官方 SHA256" }
        val response = try {
            fetch(asset.alternateUrl ?: url, maxBytes, label)
        } catch (primary: GeoDataNetworkFailure) {
            if (mirror.isEmpty() || releaseFor(url) == null) throw primary
            val mirrored = try {
                fetch("$mirror/$url", maxBytes, "$label 镜像")
            } catch (e: GeoDataNetworkFailure) {
                throw GeoDataNetworkFailure("${primary.message}；${e.message}", e)
            }
            usedMirror = true
            GeoDataHttpResponse(mirrored.code, mirrored.bytes, asset.dateMs)
        }
        if (response.bytes.isEmpty()) throw IOException("$label 下载内容为空")
        if (GeoDataProvisioner.sha256Hex(response.bytes) != asset.hash) throw IOException("$label SHA256 校验失败")
        return GeoDataHttpResponse(response.code, response.bytes, response.lastModifiedMs ?: asset.dateMs)
    }

    private fun fetch(url: String, limit: Long, label: String): GeoDataHttpResponse {
        val response = try {
            transport.get(url, limit)
        } catch (e: IOException) {
            // A redirect target or signed URL may be present in the raw exception.
            throw GeoDataNetworkFailure("$label 下载失败（${e.javaClass.simpleName}）", e)
        }
        if (response.code != 200) throw GeoDataNetworkFailure("$label HTTP ${response.code}", httpCode = response.code)
        if (response.bytes.size > limit) throw IOException("$label 下载内容过大")
        return response
    }

    @Serializable private data class Release(val assets: List<ReleaseAsset>)
    @Serializable private data class ReleaseAsset(
        val name: String,
        val id: Long,
        val digest: String? = null,
        val updated_at: String? = null,
    )

    private fun releaseAsset(api: String, name: String, label: String): Asset {
        val response = fetch(api, 1024 * 1024, "$label GitHub API")
        val release = try {
            AppJson.decodeFromString(Release.serializer(), response.bytes.toString(Charsets.UTF_8))
        } catch (_: SerializationException) {
            throw IOException("$label GitHub 发布信息无效")
        }
        val asset = release.assets.singleOrNull { it.name == name }?.takeIf { it.id > 0 }
            ?: throw IOException("$label 官方发布文件缺失或重复")
        val hash = githubDigest.matchEntire(asset.digest.orEmpty())?.groupValues?.get(1)?.lowercase(Locale.US)
            ?: throw IOException("$label 官方 SHA256 缺失或无效")
        val date = asset.updated_at?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
        usedApi = true
        return Asset(hash, date, api.substringBefore("/releases/") + "/releases/assets/${asset.id}")
    }

    // Do not forward arbitrary URLs, signed redirects or release-supplied download links to mirrors.
    private fun releaseFor(url: String) = when (url) {
        GeoDataSources.V2FLY.geositeUrl -> "https://api.github.com/repos/v2fly/domain-list-community/releases/latest"
        GeoDataSources.V2FLY.geoipUrl -> "https://api.github.com/repos/v2fly/geoip/releases/latest"
        GeoDataSources.V2FLY.gfwUrl -> "https://api.github.com/repos/MetaCubeX/meta-rules-dat/releases/tags/latest"
        else -> null
    }
}
