package com.yuybox.app.util

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val newer: Boolean,
    val releaseUrl: String,
    val notes: String,
    /** 与当前设备 ABI 匹配的 APK 资产（系统浏览器/下载器打开）；没有匹配资产时为空。 */
    val assetUrl: String = "",
    val assetName: String = "",
)

class UpdateCheckException(message: String) : Exception(message)

enum class UpdateCheckTrigger { AUTOMATIC, MANUAL }

/**
 * 检查更新的展示策略：自动检查失败只写日志，不打扰用户；手动检查必须给出结果
 * （有更新 / 已是最新 / 失败原因）。自动检查只有确实存在新版本时才展示结果。
 */
object UpdateCheckPolicy {
    fun shouldShowFailure(trigger: UpdateCheckTrigger): Boolean = trigger == UpdateCheckTrigger.MANUAL

    fun shouldShowResult(trigger: UpdateCheckTrigger, newer: Boolean): Boolean =
        trigger == UpdateCheckTrigger.MANUAL || newer
}

/**
 * 检查更新：只访问本项目仓库的 GitHub Releases（BuildConfig.UPDATE_REPO），
 * 只考虑非草稿、非预发布版本；只有远端正式版本严格大于当前版本时 newer 才为 true，
 * 因此绝不会出现「升级到更旧版本」的提示。
 *
 * GitHub 的 `/releases/latest` 按发布时间取最新，不保证语义版本最大；这里取
 * 分页扫描正式版，再按严格 semver 选出最高版本；部分扫描失败不宣称已是最新。
 */
object UpdateChecker {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    private val json = Json { ignoreUnknownKeys = true }
    private val repoPattern = Regex("""[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+""")
    private val numericReleasePath = Regex("/repositories/[0-9]+/releases")
    private val semverPattern =
        Regex("""^([0-9]+)\.([0-9]+)\.([0-9]+)(?:-([0-9A-Za-z.-]+))?(?:\+([0-9A-Za-z.-]+))?$""")
    private const val MAX_NOTES = 4000
    private const val MAX_PAGES = 20
    private const val PAGE_SIZE = 100
    private const val MAX_PAGE_BYTES = 8L * 1024 * 1024

    internal data class ReleasePage(val code: Int, val body: String, val links: List<String> = emptyList())

    suspend fun check(
        repo: String,
        currentVersion: String,
        preferredAbi: String? = null,
    ): UpdateInfo = withContext(Dispatchers.IO) {
        scanReleases(repo, currentVersion, preferredAbi) { url ->
            ensureActive()
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "YUY-Box/$currentVersion")
                .build()
            try {
                http.newCall(request).execute().use { response ->
                    val body = response.body
                    val text = if (response.isSuccessful && body != null) {
                        if (body.contentLength() > MAX_PAGE_BYTES || body.source().request(MAX_PAGE_BYTES + 1)) {
                            throw UpdateCheckException("发布页响应过大，无法完整检查更新")
                        }
                        body.string()
                    } else ""
                    ReleasePage(response.code, text, response.headers("Link"))
                }
            } catch (t: Exception) {
                if (t is CancellationException || t is UpdateCheckException) throw t
                throw UpdateCheckException(describeNetworkFailure(t))
            }
        }
    }

    internal fun scanReleases(
        repo: String,
        currentVersion: String,
        preferredAbi: String? = null,
        fetch: (HttpUrl) -> ReleasePage,
    ): UpdateInfo {
        val slug = normalizedRepo(repo)
        val current = requireAppVersion(currentVersion)
        val endpoint = checkNotNull("https://api.github.com/repos/$slug/releases?per_page=$PAGE_SIZE".toHttpUrlOrNull())
        var url = endpoint
        var best: ReleaseCandidate? = null
        repeat(MAX_PAGES) { index ->
            val response = fetch(url)
            requireSuccess(response.code, slug)
            val candidate = bestStableRelease(response.body, slug)
            val previous = best
            if (candidate != null && (previous == null || candidate.version > previous.version)) best = candidate
            val next = nextReleasePage(response.links, endpoint, index + 2)
                ?: return updateInfo(best, current, currentVersion, preferredAbi)
            url = next
        }
        throw UpdateCheckException("发布页数量超过检查上限，请打开项目发布页核对最新正式版")
    }

    private val nextLink = Regex("""<([^<>]+)>\s*;\s*rel\s*=\s*(?:"next"|next)(?=\s*(?:[,;]|$))""", RegexOption.IGNORE_CASE)

    private fun nextReleasePage(links: List<String>, endpoint: HttpUrl, page: Int): HttpUrl? {
        val matches = links.flatMap { nextLink.findAll(it).map { match -> match.groupValues[1] }.toList() }
        if (matches.isEmpty()) return null
        val target = matches.singleOrNull()?.toHttpUrlOrNull()
        if (target == null || !target.isHttps || target.host != endpoint.host || target.port != endpoint.port ||
            target.username.isNotEmpty() || target.password.isNotEmpty() || target.fragment != null ||
            target.queryParameterValues("page") != listOf(page.toString()) ||
            target.queryParameterValues("per_page") != listOf(PAGE_SIZE.toString()) ||
            target.queryParameterNames != setOf("page", "per_page") ||
            (target.encodedPath != endpoint.encodedPath && !target.encodedPath.matches(numericReleasePath))
        ) throw UpdateCheckException("更新服务返回了无效的发布分页链接")
        // GitHub 有时用数字仓库 ID 返回链接；始终按原 owner/repo 发下一页，避免跳到其他仓库。
        return endpoint.newBuilder().setQueryParameter("page", page.toString()).build()
    }

    internal fun normalizedRepo(repo: String): String {
        val slug = repo.trim().trim('/')
        if (slug.isBlank() || !slug.matches(repoPattern) || slug.split('/').any { it == "." || it == ".." }) {
            throw UpdateCheckException("未配置有效的更新仓库（格式应为 owner/repo），无法检查更新")
        }
        return slug
    }

    /** 处理 GitHub API 响应（独立函数便于 JVM 单测覆盖非 2xx、空响应与解析失败）。 */
    internal fun handleResponse(
        code: Int,
        body: String?,
        slug: String,
        currentVersion: String,
        preferredAbi: String? = null,
    ): UpdateInfo {
        requireSuccess(code, slug)
        val current = requireAppVersion(currentVersion)
        return updateInfo(bestStableRelease(body.orEmpty(), slug), current, currentVersion, preferredAbi)
    }

    private fun requireSuccess(code: Int, slug: String) {
        when {
            code in 200..299 -> Unit
            code == 404 -> throw UpdateCheckException("未找到本项目仓库的发布页（$slug），请确认仓库地址")
            code == 403 || code == 429 ->
                throw UpdateCheckException("GitHub API 请求受限（HTTP $code），请稍后再试")
            else -> throw UpdateCheckException("检查更新失败：HTTP $code")
        }
    }

    /** 解析 releases 列表；非法 JSON、非数组、没有正式版本时抛出 [UpdateCheckException]。 */
    internal fun parseReleases(
        body: String,
        currentVersion: String,
        preferredAbi: String? = null,
    ): UpdateInfo = updateInfo(bestStableRelease(body, null), requireAppVersion(currentVersion), currentVersion, preferredAbi)

    private fun requireAppVersion(currentVersion: String): Version = parseAppVersion(currentVersion)
        ?: throw UpdateCheckException("当前应用版本号格式无效，无法安全比较更新版本")

    private fun bestStableRelease(body: String, slug: String?): ReleaseCandidate? {
        val root = try {
            json.parseToJsonElement(body)
        } catch (_: IllegalArgumentException) {
            throw UpdateCheckException("更新服务返回了无法解析的数据")
        }
        val releases = root as? JsonArray
            ?: throw UpdateCheckException("更新服务返回了无法解析的数据")

        var best: ReleaseCandidate? = null
        for (element in releases) {
            val item = element as? JsonObject ?: continue
            if (item.bool("draft") || item.bool("prerelease")) continue
            val tag = item.text("tag_name").trim()
            // 远端标签带 -beta/-rc 等后缀时不是正式版本，直接跳过（只提示严格正式版本）。
            val version = parseStableVersion(tag) ?: continue
            if (best == null || version > best.version) {
                best = ReleaseCandidate(
                    version = version,
                    tag = tag,
                    releaseUrl = releaseLink(item.text("html_url"), slug, "tag", tag),
                    notes = item.text("body").take(MAX_NOTES),
                    assets = parseAssets(item, slug, tag),
                )
            }
        }
        return best
    }

    private fun updateInfo(best: ReleaseCandidate?, current: Version, currentVersion: String, preferredAbi: String?): UpdateInfo {
        val latest = best ?: throw UpdateCheckException("仓库中还没有正式发布版本")
        val newer = latest.version > current
        val asset = if (newer) pickApkAsset(latest, preferredAbi) else null
        return UpdateInfo(
            currentVersion = currentVersion,
            latestVersion = latest.tag.removePrefix("v").removePrefix("V"),
            newer = newer,
            releaseUrl = latest.releaseUrl,
            notes = latest.notes,
            assetUrl = asset?.url.orEmpty(),
            assetName = asset?.name.orEmpty(),
        )
    }

    internal fun describeNetworkFailure(t: Throwable): String = when (t) {
        is SocketTimeoutException, is InterruptedIOException -> "检查更新超时，请检查网络后重试"
        is UnknownHostException -> "检查更新失败：无法解析 GitHub 地址，请检查网络"
        is ConnectException -> "检查更新失败：无法连接 GitHub，请检查网络"
        // Platform errors can contain a URL, proxy credentials or a private endpoint.
        else -> "检查更新失败，请检查网络后重试"
    }

    /**
     * 仅当 remote 是正式版本且严格大于 current 时返回 true；用于避免任何降级或预发布提示。
     * 当前版本无法解析时禁用比较，避免把未知版本当作 0.0.0 而提示降级。
     */
    fun isStrictlyNewer(remote: String, current: String): Boolean {
        val r = parseStableVersion(remote) ?: return false
        val c = parseAppVersion(current) ?: return false
        return r > c
    }

    private data class ReleaseCandidate(
        val version: Version,
        val tag: String,
        val releaseUrl: String,
        val notes: String,
        val assets: List<ReleaseAsset>,
    )

    private data class ReleaseAsset(val name: String, val url: String)

    private fun parseAssets(item: JsonObject, slug: String?, tag: String): List<ReleaseAsset> {
        val array = item["assets"] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val name = obj.text("name").trim()
            val url = releaseLink(obj.text("browser_download_url"), slug, "download", tag, name)
            if (name.isBlank() || url.isBlank()) null else ReleaseAsset(name, url)
        }
    }

    /**
     * 只选 APK 资产：优先当前设备 ABI 对应的分包（arm64-v8a / armeabi-v7a / x86 / x86_64），
     * 其次 universal；都没有时返回 null，由 UI 回退到 release 页面。
     */
    private fun pickApkAsset(release: ReleaseCandidate, preferredAbi: String?): ReleaseAsset? {
        fun matching(abi: String): ReleaseAsset? {
            val version = release.tag.removePrefix("v").removePrefix("V")
            val names = setOf("app-$abi-release.apk", "YUY-Box-$version-$abi-release.apk")
            return release.assets.singleOrNull { it.name in names }
        }
        val abi = preferredAbi?.trim()?.lowercase()
        return abi?.takeIf { it in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "riscv64") }
            ?.let(::matching) ?: matching("universal")
    }

    private fun releaseLink(raw: String, slug: String?, kind: String, tag: String, asset: String? = null): String {
        val url = raw.trim().toHttpUrlOrNull() ?: return ""
        if (!url.isHttps || url.host != "github.com" || url.port != 443 ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.query != null || url.fragment != null
        ) return ""
        val segments = url.pathSegments
        if (segments.size != (if (asset == null) 5 else 6)) return ""
        val ownerRepo = "${segments[0]}/${segments[1]}"
        if (!ownerRepo.matches(repoPattern) || (slug != null && !ownerRepo.equals(slug, ignoreCase = true))) return ""
        if (segments.drop(2) != listOfNotNull("releases", kind, tag, asset)) return ""
        return url.toString()
    }

    private fun JsonObject.text(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private data class Version(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val prerelease: List<String> = emptyList(),
    ) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            return comparePrerelease(prerelease, other.prerelease)
        }
    }

    /** 严格解析 `v1.2.3` / `1.2.3-rc.1+build`；数字必须为非负且无前导零，格式不合法返回 null。 */
    private fun parseVersion(raw: String): Version? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val withoutPrefix = if (trimmed.startsWith("v", ignoreCase = true)) trimmed.substring(1) else trimmed
        val match = semverPattern.matchEntire(withoutPrefix) ?: return null
        val major = parseCoreNumber(match.groupValues[1]) ?: return null
        val minor = parseCoreNumber(match.groupValues[2]) ?: return null
        val patch = parseCoreNumber(match.groupValues[3]) ?: return null
        val prerelease = parsePrerelease(match.groupValues[4]) ?: return null
        val build = match.groupValues[5]
        if (build.isNotEmpty() && !validBuildMetadata(build)) return null
        return Version(major, minor, patch, prerelease)
    }

    /** 远端发布只接受正式版（不允许 -beta/-rc 等预发布标识；build metadata 不影响优先级）。 */
    private fun parseStableVersion(raw: String): Version? =
        parseVersion(raw)?.takeIf { it.prerelease.isEmpty() }

    /**
     * 测试包的 `+<SHA>.b<run>.<attempt>` 构建标识只用于显示和归因，不参与更新优先级；
     * 同核心版本的正式包不误报更新，只有更高核心版本才提示。
     * `-debug` 也只是构建变体后缀（可接在 metadata 后），其余 `-rc.1` 仍按预发布比较。
     */
    private fun parseAppVersion(raw: String): Version? {
        val trimmed = raw.trim()
        val withoutDebug = if (trimmed.endsWith("-debug", ignoreCase = true)) {
            trimmed.dropLast("-debug".length)
        } else {
            trimmed
        }
        return parseVersion(withoutDebug)
    }

    private fun parseCoreNumber(raw: String): Int? {
        if (raw.isEmpty()) return null
        if (raw.length > 1 && raw.startsWith("0")) return null
        return raw.toIntOrNull()
    }

    private fun parsePrerelease(raw: String): List<String>? {
        if (raw.isEmpty()) return emptyList()
        val parts = raw.split('.')
        if (parts.any { part -> part.isEmpty() || !part.all(::isSemverIdentifierChar) }) return null
        if (parts.any { part -> part.length > 1 && part.startsWith("0") && part.all { it in '0'..'9' } }) return null
        return parts
    }

    private fun validBuildMetadata(raw: String): Boolean =
        raw.split('.').all { part -> part.isNotEmpty() && part.all(::isSemverIdentifierChar) }

    private fun isSemverIdentifierChar(c: Char): Boolean =
        c in '0'..'9' || c in 'A'..'Z' || c in 'a'..'z' || c == '-'

    private fun comparePrerelease(a: List<String>, b: List<String>): Int {
        if (a.isEmpty() && b.isEmpty()) return 0
        // 正式版（无预发布标识）高于同核心版本的任何预发布版。
        if (a.isEmpty()) return 1
        if (b.isEmpty()) return -1
        val shared = minOf(a.size, b.size)
        for (i in 0 until shared) {
            val left = a[i]
            val right = b[i]
            val leftNumeric = left.all { it in '0'..'9' }
            val rightNumeric = right.all { it in '0'..'9' }
            val compared = when {
                leftNumeric && rightNumeric -> compareNumeric(left, right)
                leftNumeric -> -1
                rightNumeric -> 1
                else -> left.compareTo(right)
            }
            if (compared != 0) return compared
        }
        return a.size.compareTo(b.size)
    }

    private fun compareNumeric(a: String, b: String): Int {
        if (a.length != b.length) return a.length.compareTo(b.length)
        return a.compareTo(b)
    }
}

/** Called on the ViewModel's main dispatcher. A tap during a startup check must show its
 * outcome, including an error or an up-to-date result, without sending a second request. */
internal class UpdateCheckRequests {
    private var pending: UpdateCheckTrigger? = null

    suspend fun run(manual: Boolean, fetch: suspend () -> UpdateInfo): Pair<UpdateCheckTrigger, Result<UpdateInfo>>? {
        if (pending != null) {
            if (manual) pending = UpdateCheckTrigger.MANUAL
            return null
        }
        pending = if (manual) UpdateCheckTrigger.MANUAL else UpdateCheckTrigger.AUTOMATIC
        try {
            val result = try {
                Result.success(fetch())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            return checkNotNull(pending) to result
        } finally {
            pending = null
        }
    }
}
