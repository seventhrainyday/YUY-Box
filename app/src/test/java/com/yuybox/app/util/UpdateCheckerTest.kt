package com.yuybox.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException

/**
 * 更新检查的版本比较必须严格单调：只有远端版本 > 当前版本才提示，
 * 任何更旧的版本、相同版本、预发布标签或非法标签都不能触发更新提示。
 */
class UpdateCheckerTest {
    @Test
    fun newerVersionIsAccepted() {
        assertTrue(UpdateChecker.isStrictlyNewer("v1.0.1", "1.0.0"))
        assertTrue(UpdateChecker.isStrictlyNewer("1.1.0", "1.0.9"))
        assertTrue(UpdateChecker.isStrictlyNewer("2.0.0", "1.99.99"))
        assertTrue(UpdateChecker.isStrictlyNewer("v1.2.10", "1.2.9"))
        assertTrue(UpdateChecker.isStrictlyNewer("v1.0.16", "1.0.15"))
        assertTrue(UpdateChecker.isStrictlyNewer("V1.0.16", "1.0.15"))
    }

    @Test
    fun equalOrOlderVersionIsNeverOffered() {
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.0", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("0.9.9", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.0", "1.0.1"))
        assertFalse(UpdateChecker.isStrictlyNewer("v0.1.0", "1.0.0"))
        // 当前版本 1.0.15：同版与低版本都不提示，禁止降级。
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.15", "1.0.15"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.14", "1.0.15"))
    }

    @Test
    fun prereleaseOrGarbageTagsDoNotTriggerUpgrade() {
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.1-beta.1", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.16-rc.1", "1.0.15"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.16-beta", "1.0.15"))
        assertFalse(UpdateChecker.isStrictlyNewer("nightly", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("v", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("1.2.3.4", "1.0.0"))
        // 非严格 semver（缺段、前导零、带非版本前缀）一律忽略，不崩溃。
        assertFalse(UpdateChecker.isStrictlyNewer("1.2", "1.0.0"))
        assertFalse(UpdateChecker.isStrictlyNewer("01.0.16", "1.0.15"))
        assertFalse(UpdateChecker.isStrictlyNewer("release-1.0.16", "1.0.15"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.16-", "1.0.15"))
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.16-rc..1", "1.0.15"))
    }

    @Test
    fun cleanStableVersionBeatsSameCorePrerelease() {
        // 当前是预发布（-rc）时，同核心版本的正式版按 semver 更高，应提示。
        assertTrue(UpdateChecker.isStrictlyNewer("1.0.15", "1.0.15-rc.1"))
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.15-rc.2", "1.0.15-rc.1"))
    }

    @Test
    fun buildMetadataDoesNotAffectPrecedence() {
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.15+build.7", "1.0.15"))
        assertTrue(UpdateChecker.isStrictlyNewer("1.0.16+build.7", "1.0.15"))
    }

    @Test
    fun currentVersionWithDebugSuffixIsParsedAsBaseVersion() {
        // debug 构建的 versionName 形如 1.0.15-debug：只比较数字部分，不因构建后缀触发更新
        assertFalse(UpdateChecker.isStrictlyNewer("1.0.15", "1.0.15-debug"))
        assertTrue(UpdateChecker.isStrictlyNewer("1.0.16", "1.0.15-debug"))
    }

    @Test
    fun maintenanceBuildIdentifiersNeverOfferEqualOrOlderStableVersions() {
        for (current in listOf("1.0.18+34fe10b.b489.1", "1.0.18+34fe10b.b490.2-debug", "1.0.18+34fe10b.local-debug")) {
            assertFalse(UpdateChecker.isStrictlyNewer("v1.0.17", current))
            assertFalse(UpdateChecker.isStrictlyNewer("v1.0.18", current))
            assertFalse(UpdateChecker.isStrictlyNewer("v1.0.18+abcdef0.b999.9", current))
            assertTrue(UpdateChecker.isStrictlyNewer("v1.0.19", current))
            assertFalse(UpdateChecker.isStrictlyNewer("v1.0.19-rc.1", current))
        }
    }

    @Test
    fun releaseResultsPreserveCompleteCurrentBuildIdentifier() {
        for (current in listOf("1.0.18+34fe10b.b489.1", "1.0.18+34fe10b.b490.2-debug", "1.0.18+34fe10b.local-debug")) {
            val same = UpdateChecker.parseReleases("[${release("v1.0.18")}]", current)
            assertEquals(current, same.currentVersion)
            assertFalse(same.newer)
            val newer = UpdateChecker.parseReleases("[${release("v1.0.19")}]", current)
            assertEquals(current, newer.currentVersion)
            assertEquals("1.0.19", newer.latestVersion)
            assertTrue(newer.newer)
        }
    }

    @Test
    fun parsesLatestStableReleaseAndAssets() {
        val body = """
            [
              ${release("v1.0.16", notes = "修复若干问题\n更新日志第二行", assets = "[${apk("YUY-Box-1.0.16-arm64-v8a-release.apk")},${apk("YUY-Box-1.0.16-armeabi-v7a-release.apk")}]")},
              ${release("v1.0.17-beta.1")},
              ${release("v1.0.18", draft = true)},
              ${release("v1.0.15")},
              ${release("not-a-version")}
            ]
        """.trimIndent()

        val info = UpdateChecker.parseReleases(body, "1.0.15", "arm64-v8a")

        assertEquals("1.0.15", info.currentVersion)
        assertEquals("1.0.16", info.latestVersion)
        assertTrue(info.newer)
        assertEquals("修复若干问题\n更新日志第二行", info.notes)
        assertEquals("https://github.com/o/r/releases/tag/v1.0.16", info.releaseUrl)
        assertEquals("YUY-Box-1.0.16-arm64-v8a-release.apk", info.assetName)
        assertEquals(
            "https://github.com/o/r/releases/download/v1.0.16/YUY-Box-1.0.16-arm64-v8a-release.apk",
            info.assetUrl,
        )
    }

    @Test
    fun picksHighestStableSemverEvenWhenReleaseListIsUnsorted() {
        val body = "[${release("v1.0.16")},${release("v1.0.18")},${release("v1.0.17")}]"
        val info = UpdateChecker.parseReleases(body, "1.0.15")
        assertEquals("1.0.18", info.latestVersion)
        assertTrue(info.newer)
    }

    @Test
    fun sameVersionIsNotAnUpdate() {
        val info = UpdateChecker.parseReleases("[${release("v1.0.15")}]", "1.0.15")
        assertEquals("1.0.15", info.latestVersion)
        assertFalse(info.newer)
    }

    @Test
    fun olderReleaseIsNeverOfferedAsUpdate() {
        val info = UpdateChecker.parseReleases("[${release("v1.0.14")}]", "1.0.15")
        assertEquals("1.0.14", info.latestVersion)
        assertFalse(info.newer)
    }

    @Test
    fun releasesWithoutStableVersionFailCleanly() {
        val body = "[${release("v1.0.16-rc.1")},${release("nightly")},${release("v1.0.18", draft = true)},${release("v1.0.19", prerelease = true)}]"
        val error = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.parseReleases(body, "1.0.15")
        }
        assertTrue(error.message.orEmpty().contains("还没有正式发布版本"))
    }

    @Test
    fun malformedApiBodyFailsCleanly() {
        val error = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.parseReleases("<html>bad gateway</html>", "1.0.15")
        }
        assertTrue(error.message.orEmpty().contains("无法解析"))
    }

    @Test
    fun nonSuccessHttpStatusIsReported() {
        val serverError = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.handleResponse(503, "{}", "o/r", "1.0.15")
        }
        assertTrue(serverError.message.orEmpty().contains("HTTP 503"))

        val notFound = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.handleResponse(404, "{}", "o/r", "1.0.15")
        }
        assertTrue(notFound.message.orEmpty().contains("未找到"))

        val limited = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.handleResponse(403, "{}", "o/r", "1.0.15")
        }
        assertTrue(limited.message.orEmpty().contains("请求受限"))
    }

    @Test
    fun timeoutHasReadableMessage() {
        val message = UpdateChecker.describeNetworkFailure(SocketTimeoutException("timeout"))
        assertTrue(message.contains("超时"))
    }

    @Test
    fun invalidRepositoryIsRejected() {
        val error = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.normalizedRepo("not-a-repo")
        }
        assertTrue(error.message.orEmpty().contains("owner/repo"))
        assertEquals("seventhrainyday/YUY-Box", UpdateChecker.normalizedRepo(" /seventhrainyday/YUY-Box/ "))
    }

    @Test
    fun assetFallsBackToUniversalThenReleasePage() {
        val universalBody = "[${release("v1.0.16", assets = "[${apk("YUY-Box-1.0.16-universal-release.apk")}]")}]"
        val universal = UpdateChecker.parseReleases(universalBody, "1.0.15", "arm64-v8a")
        assertEquals("YUY-Box-1.0.16-universal-release.apk", universal.assetName)

        val mismatchedBody = "[${release("v1.0.16", assets = "[${apk("YUY-Box-1.0.16-arm64-v8a-release.apk")}]")}]"
        val mismatched = UpdateChecker.parseReleases(mismatchedBody, "1.0.15", "armeabi-v7a")
        assertEquals("", mismatched.assetUrl)
        assertEquals("", mismatched.assetName)
        // 没有匹配资产时仍保留 release 页面，UI 可以回退到手动下载。
        assertEquals("https://github.com/o/r/releases/tag/v1.0.16", mismatched.releaseUrl)
    }

    @Test
    fun nonHttpsUrlsFromApiAreIgnored() {
        val assets = """[{"name":"app-arm64-v8a-release.apk","browser_download_url":"javascript:alert(1)"}]"""
        val body = "[${release("v1.0.16", assets = assets)}]"
        val info = UpdateChecker.parseReleases(body, "1.0.15", "arm64-v8a")
        assertEquals("", info.assetUrl)
    }

    @Test
    fun unparseableCurrentVersionDoesNotOfferADowngradeOrFetch() {
        assertFalse(UpdateChecker.isStrictlyNewer("v1.0.16", "dev-build"))
        val error = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.scanReleases("o/r", "dev-build") { throw AssertionError("unexpected network request") }
        }
        assertTrue(error.message.orEmpty().contains("当前应用版本号"))
    }

    @Test
    fun paginatedScanFindsHighestStableEvenWhenFirstPageHasNoStableRelease() {
        val pages = mutableListOf<String>()
        val info = UpdateChecker.scanReleases("o/r", "1.0.15") { url ->
            pages += url.toString()
            when (pages.size) {
                1 -> UpdateChecker.ReleasePage(200, "[${release("v2.0.0-rc.1")}]", nextLink(2))
                2 -> UpdateChecker.ReleasePage(200, "[${release("v1.0.16")}]", nextLink(3))
                else -> UpdateChecker.ReleasePage(200, "[${release("v1.0.19")},${release("v1.0.18")}]")
            }
        }
        assertEquals("1.0.19", info.latestVersion)
        assertEquals(listOf(
            "https://api.github.com/repos/o/r/releases?per_page=100",
            "https://api.github.com/repos/o/r/releases?per_page=100&page=2",
            "https://api.github.com/repos/o/r/releases?per_page=100&page=3",
        ), pages)
    }

    @Test
    fun secondPageFailureIsNotReportedAsSuccessfulCheck() {
        var requests = 0
        val error = assertThrows(UpdateCheckException::class.java) {
            UpdateChecker.scanReleases("o/r", "1.0.16") {
                if (++requests == 1) UpdateChecker.ReleasePage(200, "[${release("v1.0.16")}]", nextLink(2))
                else UpdateChecker.ReleasePage(503, "")
            }
        }
        assertEquals(2, requests)
        assertTrue(error.message.orEmpty().contains("HTTP 503"))
    }

    @Test
    fun invalidPaginationLinksNeverTriggerASecondRequest() {
        for (target in listOf(
            "https://example.invalid/repos/o/r/releases?per_page=100&page=2",
            "https://api.github.com/repos/other/r/releases?per_page=100&page=2",
            "https://api.github.com/repos/o/r/releases?per_page=100&page=1",
        )) {
            var requests = 0
            val error = assertThrows(UpdateCheckException::class.java) {
                UpdateChecker.scanReleases("o/r", "1.0.15") {
                    ++requests
                    UpdateChecker.ReleasePage(200, "[]", listOf("<$target>; rel=next"))
                }
            }
            assertEquals(1, requests)
            assertTrue(error.message.orEmpty().contains("分页链接"))
        }
    }

    @Test
    fun assetMustMatchAbiReleaseBuildRepositoryAndTagExactly() {
        val assets = listOf(
            apk("app-x86_64-release.apk"),
            apk("app-x86-debug.apk"),
            apk("app-x86-release.apk", tag = "v1.0.15"),
            apk("app-x86-release.apk", repo = "elsewhere/r"),
            apk("YUY-Box-1.0.15-x86-release.apk"),
            apk("app-x86-release.apk"),
            apk("app-universal-release.apk"),
        ).joinToString(",", "[", "]")
        val body = "[${release("v1.0.16", assets = assets)}]"
        val x86 = UpdateChecker.handleResponse(200, body, "o/r", "1.0.15", "x86")
        assertEquals("https://github.com/o/r/releases/download/v1.0.16/app-x86-release.apk", x86.assetUrl)
        val older = UpdateChecker.handleResponse(200, body, "o/r", "1.0.17", "x86")
        assertFalse(older.newer)
        assertEquals("", older.assetUrl)
    }

    private fun nextLink(page: Int): List<String> = listOf(
        "<https://api.github.com/repositories/123/releases?per_page=100&page=$page>; rel=\"next\", " +
            "<https://api.github.com/repositories/123/releases?per_page=100&page=3>; rel=\"last\"",
    )

    private fun release(
        tag: String,
        draft: Boolean = false,
        prerelease: Boolean = false,
        notes: String = "",
        assets: String = "[]",
    ): String {
        val escapedNotes = notes
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
        return """{"tag_name":"$tag","draft":$draft,"prerelease":$prerelease,"body":"$escapedNotes","html_url":"https://github.com/o/r/releases/tag/$tag","assets":$assets}"""
    }

    private fun apk(name: String, tag: String = "v1.0.16", repo: String = "o/r"): String =
        """{"name":"$name","browser_download_url":"https://github.com/$repo/releases/download/$tag/$name"}"""
}
