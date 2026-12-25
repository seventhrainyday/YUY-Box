package com.yuybox.app.util

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.util.concurrent.TimeUnit

data class UpdateInfo(
    val currentVersion: String,
    val latestVersion: String,
    val newer: Boolean,
    val releaseUrl: String,
    val notes: String,
)

class UpdateCheckException(message: String) : Exception(message)

/**
 * 检查更新：只访问本项目仓库的 GitHub Releases（BuildConfig.UPDATE_REPO），
 * 只考虑非草稿、非预发布版本；只有远端版本严格大于当前版本时 newer 才为 true，
 * 因此绝不会出现「升级到更旧版本」的提示。
 */
object UpdateChecker {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    suspend fun check(repo: String, currentVersion: String): UpdateInfo = withContext(Dispatchers.IO) {
        val slug = repo.trim().trim('/')
        if (slug.isBlank() || !slug.matches(Regex("""[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"""))) {
            throw UpdateCheckException("未配置有效的更新仓库（格式应为 owner/repo），无法检查更新")
        }
        val request = Request.Builder()
            .url("https://api.github.com/repos/$slug/releases?per_page=30")
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "YUY-Box/$currentVersion")
            .build()
        val body = try {
            http.newCall(request).execute().use { response ->
                if (response.code == 404) throw UpdateCheckException("未找到本项目仓库的发布页（$slug），请确认仓库地址")
                if (response.code == 403 || response.code == 429) throw UpdateCheckException("GitHub API 请求受限（HTTP ${response.code}），请稍后再试")
                if (!response.isSuccessful) throw UpdateCheckException("检查更新失败：HTTP ${response.code}")
                response.body?.string().orEmpty()
            }
        } catch (e: UpdateCheckException) {
            throw e
        } catch (t: Throwable) {
            throw UpdateCheckException("检查更新失败：${t.message?.take(120) ?: t.javaClass.simpleName}")
        }
        val releases = try {
            JSONArray(body)
        } catch (t: Throwable) {
            throw UpdateCheckException("更新服务返回了无法解析的数据")
        }
        val current = parseVersion(currentVersion, allowSuffix = true) ?: Version(0, 0, 0)
        var best: Version? = null
        var bestTag = ""
        var bestUrl = ""
        var bestNotes = ""
        for (i in 0 until releases.length()) {
            val item = releases.optJSONObject(i) ?: continue
            if (item.optBoolean("draft", false) || item.optBoolean("prerelease", false)) continue
            val tag = item.optString("tag_name").trim()
            // 远端标签带 -beta/-rc 等后缀时不是正式版本，直接跳过（只提示严格正式版本）。
            val version = parseVersion(tag, allowSuffix = false) ?: continue
            if (best == null || version > best) {
                best = version
                bestTag = tag.removePrefix("v").removePrefix("V")
                bestUrl = item.optString("html_url")
                bestNotes = item.optString("body").take(4000)
            }
        }
        val latest = best ?: throw UpdateCheckException("仓库中还没有正式发布版本")
        UpdateInfo(
            currentVersion = currentVersion,
            latestVersion = bestTag,
            newer = latest > current,
            releaseUrl = bestUrl,
            notes = bestNotes,
        )
    }

    private data class Version(val major: Int, val minor: Int, val patch: Int) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            return patch.compareTo(other.patch)
        }
    }

    /**
     * 解析 `v1.2.3`（或带本地后缀的当前版本 `1.2.3-debug`）。
     * [allowSuffix]=false 时，带 `-beta`/`-rc`/`+meta` 的标签视为非正式版本，返回 null。
     */
    private fun parseVersion(raw: String, allowSuffix: Boolean = false): Version? {
        val trimmed = raw.trim().removePrefix("v").removePrefix("V")
        if (trimmed.isEmpty()) return null
        val core = trimmed.substringBefore('-').substringBefore('+')
        if (!allowSuffix && core != trimmed) return null
        val parts = core.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        return Version(numbers.getOrElse(0) { 0 }, numbers.getOrElse(1) { 0 }, numbers.getOrElse(2) { 0 })
    }

    /** 仅当 remote 是正式版本且严格大于 current 时返回 true；用于避免任何降级或预发布提示。 */
    fun isStrictlyNewer(remote: String, current: String): Boolean {
        val r = parseVersion(remote, allowSuffix = false) ?: return false
        val c = parseVersion(current, allowSuffix = true) ?: return true
        return r > c
    }
}
