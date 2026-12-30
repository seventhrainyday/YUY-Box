package com.yuybox.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.yuybox.app.logging.LogReplayDeduplicator
import com.yuybox.app.logging.LogReplayPatterns
import com.yuybox.app.logging.NetworkLogPatterns
import com.yuybox.app.engine.xray.XrayLogPatterns
import com.yuybox.core.config.ConfigRedactor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.regex.Pattern

/** Android ICU checks for live logging patterns and a compatibility snapshot for other sources. */
@RunWith(AndroidJUnit4::class)
class RegexIcuCompatibilityTest {
    @Test
    fun legacyRegexSnapshotCompilesUnderAndroidIcu() {
        val failures = ArrayList<String>()
        for ((name, pattern) in LEGACY_PATTERN_SNAPSHOT) {
            try {
                Pattern.compile(pattern)
            } catch (t: Throwable) {
                failures.add("$name: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        assertTrue("ICU 拒绝的生产正则: $failures", failures.isEmpty())
    }

    @Test
    fun liveLoggingPatternsCompileUnderAndroidIcu() {
        // The holders compile all declarations through their production compiler seam. Recording
        // those calls picks up new declarations, interpolated constants and flags without copies.
        val failures = ArrayList<String>()
        val replayAttempts = ArrayList<String>()
        LogReplayPatterns { pattern, option ->
            replayAttempts += pattern
            compileAndRecord("LogReplayPatterns", failures) { Regex(pattern, option) }
        }
        assertAllRegexFieldsUseCompiler(LogReplayPatterns::class.java, replayAttempts.size)

        val networkAttempts = ArrayList<String>()
        NetworkLogPatterns { pattern ->
            networkAttempts += pattern
            compileAndRecord("NetworkLogPatterns", failures) { Regex(pattern) }
        }
        assertAllRegexFieldsUseCompiler(NetworkLogPatterns::class.java, networkAttempts.size)

        val xrayAttempts = ArrayList<String>()
        XrayLogPatterns { pattern, option ->
            xrayAttempts += pattern
            compileAndRecord("XrayLogPatterns", failures) { Regex(pattern, option) }
        }
        assertAllRegexFieldsUseCompiler(XrayLogPatterns::class.java, xrayAttempts.size)

        // ConfigRedactorPatterns is internal to another Gradle module. Use its existing injection
        // constructor rather than exposing a testing API or duplicating sensitive patterns here.
        val redactorType = Class.forName("com.yuybox.core.config.ConfigRedactorPatterns")
        val compilerConstructor = redactorType.getDeclaredConstructor(Function1::class.java)
        val redactorAttempts = ArrayList<String>()
        val compiler: (String) -> Regex = { pattern ->
            redactorAttempts += pattern
            compileAndRecord("ConfigRedactorPatterns", failures) { Regex(pattern) }
        }
        compilerConstructor.newInstance(compiler)
        assertAllRegexFieldsUseCompiler(redactorType, redactorAttempts.size)
        assertTrue("ICU 拒绝的当前日志正则: $failures", failures.isEmpty())
    }

    private fun assertAllRegexFieldsUseCompiler(holder: Class<*>, attempted: Int) {
        val fields = holder.declaredFields.filter { it.type == Regex::class.java || it.type == Pattern::class.java }
        assertFalse("${holder.simpleName} 未发现正则字段", fields.isEmpty())
        assertEquals("${holder.simpleName} 正则字段与编译调用数不符：${fields.map { it.name }}", fields.size, attempted)
    }

    private inline fun compileAndRecord(owner: String, failures: MutableList<String>, compile: () -> Regex): Regex =
        try {
            compile()
        } catch (e: java.util.regex.PatternSyntaxException) {
            failures.add("$owner: ${e.message}")
            throw e
        }

    @Test
    fun replayDeduplicatorUsesLivePatternsOnDevice() {
        val dedup = LogReplayDeduplicator()
        val xray = "2026/12/27 00:00:01.123456 [warning] [123456] alpha"
        val singBox = "2026-12-27T00:00:00+08:00 INFO[0000] [123456 1ms] beta"
        assertTrue(dedup.accept(xray))
        assertFalse(dedup.accept(xray))
        assertTrue(dedup.accept(singBox))
        assertFalse(dedup.accept(singBox.replace("1ms", "9ms")))
        assertEquals(2, dedup.sizeForTest())
    }

    @Test
    fun configRedactorCompilesAndMasksOnDevice() {
        assertTrue("脱敏器模式编译失败: ${ConfigRedactor.patternErrors()}", ConfigRedactor.patternErrors().isEmpty())
        val out = ConfigRedactor.redactText("password: device-secret token=abc123 authentication: [\"u:p@ss\"]")
        assertFalse(out.contains("device-secret"))
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("p@ss"))
        assertFalse("不得降级整段打码", out == ConfigRedactor.DEGRADED_MASK)
    }

    @Test
    fun appProcessStartedWithoutRedactorCrash() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        assertNotNull(app)
        assertTrue("Application 必须已正常启动（YuyBoxApp）", app.javaClass.name.endsWith("YuyBoxApp"))
    }

    companion object {
        // Supplementary snapshot outside live holders; not a whole-repository discovery test.
        private val LEGACY_PATTERN_SNAPSHOT: List<Pair<String, String>> = listOf(
            "app/src/main/java/com/yuybox/app/engine/LocalMixedPostcheck.kt:76" to "(?m)^mixed-port\\s*:\\s*[\"']?(\\d+)[\"']?\\s*(?:#.*)?\$",
            "app/src/main/java/com/yuybox/app/engine/mihomo/LocalListenProbe.kt:135" to "\\s+",
            "app/src/main/java/com/yuybox/app/engine/mihomo/MihomoEngine.kt:440" to "(?m)^\\s*mode\\s*:\\s*[\"']?direct",
            "app/src/main/java/com/yuybox/app/engine/mihomo/MihomoEngine.kt:453" to "(?m)^\\s*mode\\s*:\\s*[\"']?global[\"']?\\s*(?:#.*)?\$",
            "app/src/main/java/com/yuybox/app/engine/mihomo/MihomoEngine.kt:456" to "(?m)^\\s*-\\s*[\"']?MATCH,GLOBAL[\"']?\\s*(?:#.*)?\$",
            "app/src/main/java/com/yuybox/app/engine/mihomo/MihomoEngine.kt:831" to "(?m)^socks-port\\s*:\\s*[\"']?(\\d+)[\"']?\\s*(?:#.*)?\$",
            "app/src/main/java/com/yuybox/app/engine/mihomo/MihomoEngine.kt:832" to "(?m)^port\\s*:\\s*[\"']?(\\d+)[\"']?\\s*(?:#.*)?\$",
            "app/src/main/java/com/yuybox/app/engine/xray/XrayLogParser.kt:20" to "^\\s*(?:\\d{4}[/-]\\d{1,2}[/-]\\d{1,2}[ T]\\d{1,2}:\\d{1,2}:\\d{1,2}(?:\\.\\d+)?\\s+)?\\[(Debug|Info|Warning|Warn|Error|Fatal|Panic)\\]\\s",
            "app/src/main/java/com/yuybox/app/logging/LogReplayDeduplicator.kt:56" to "^2026-12-29 12:00:00(?:\\[(?:Debug|Info|Warning|Warn|Error|Fatal|Panic)\\]\\s+)?\\[(\\d+)\\]\\s+(.*)\$",
            "app/src/main/java/com/yuybox/app/logging/LogReplayDeduplicator.kt:62" to "^2026-12-29 12:00:00(?:[A-Za-z]+(?:\\[\\d+\\])?\\s+)?\\[(\\d+)\\s+[^\\]]+\\]\\s+(.*)\$",
            "app/src/main/java/com/yuybox/app/logging/NetworkLogClassifier.kt:7" to "outbound/[A-Za-z0-9_-]+\\[([^\\]]+)]",
            "app/src/main/java/com/yuybox/app/logging/NetworkLogClassifier.kt:8" to "(?i)(?:to |--> )([A-Za-z0-9_.\\-\\[\\]:]+:\\d{1,5})",
            "app/src/main/java/com/yuybox/app/logging/NetworkLogClassifier.kt:9" to "(?i)connection refused|connect: connection refused|握手.*refused",
            "app/src/main/java/com/yuybox/app/logging/NetworkLogClassifier.kt:10" to "(?i)i/o timeout|context deadline exceeded|timed out",
            "app/src/main/java/com/yuybox/app/logging/NetworkLogClassifier.kt:11" to "(?i)failed\\s+to\\s+process\\s+outbound",
            "app/src/main/java/com/yuybox/app/sub/SubscriptionUpdatePolicy.kt:102" to "(?i)\\b((?:proxy-)?authorization)\\s*[:=]\\s*(?:(?:bearer|basic)\\s+)?[^\\s,;]+",
            "app/src/main/java/com/yuybox/app/sub/SubscriptionUpdatePolicy.kt:106" to "(?i)\\b(bearer)\\s+[A-Za-z0-9._~+/=-]{4,}",
            "app/src/main/java/com/yuybox/app/sub/SubscriptionUpdatePolicy.kt:110" to "\\b(Basic)\\s+([A-Za-z0-9._~+/=-]{8,})",
            "app/src/main/java/com/yuybox/app/sub/SubscriptionUpdatePolicy.kt:117" to "([a-zA-Z][a-zA-Z0-9+.-]*://)(?:[^/@\\s]+@)?([^/\\s?#]+)(?:[/?#][^\\s]*)?",
            "app/src/main/java/com/yuybox/app/sub/SubscriptionUpdatePolicy.kt:121" to "(?i)\\b(token|key|secret|password|passwd|auth|uuid|access_token|apikey|api_key)=([^&\\s]+)",
            "app/src/main/java/com/yuybox/app/system/GeoDataProvisioner.kt:120" to "(?i)(?<![a-z0-9_-])(geosite|geoip)(?![a-z0-9_-])",
            "app/src/main/java/com/yuybox/app/system/GeoDataUpdater.kt:371" to "^([0-9a-fA-F]{64})",
            "app/src/main/java/com/yuybox/app/system/RestoreHandoffPolicy.kt:91" to "^[0-9a-f]{8,64}\$",
            "app/src/main/java/com/yuybox/app/ui/icons/YuyIcons.kt:51" to "[MmLlHhVvCcSsQqTtAaZz]|[-+]?(?:\\d*\\.\\d+|\\d+\\.?)(?:[eE][-+]?\\d+)?",
            "app/src/main/java/com/yuybox/app/ui/state/MainViewModel.kt:2022" to "\\bp_[0-9A-Za-z]+\\b",
            "app/src/main/java/com/yuybox/app/ui/state/RuleDegradePolicy.kt:82" to "^rules\\[(\\d+)]",
            "app/src/main/java/com/yuybox/app/util/UpdateChecker.kt:62" to "[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+",
            "app/src/main/java/com/yuybox/app/util/UpdateChecker.kt:64" to "^([0-9]+)\\.([0-9]+)\\.([0-9]+)(?:-([0-9A-Za-z.-]+))?(?:\\+([0-9A-Za-z.-]+))?\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigGenerator.kt:3210" to "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigGenerator.kt:3211" to "^[0-9a-fA-F]{1,16}\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigGenerator.kt:3247" to "^[!#%&'*+\\-.^_`|~0-9A-Za-z\\x24]+\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigGenerator.kt:3260" to "^\\d{1,3}(\\.\\d{1,3}){3}\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigGenerator.kt:3261" to "^[0-9a-fA-F:.]+\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:29" to "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:32" to "(?i)\\b(ss|ssr|vmess|vless|trojan|hysteria2?|hy2|tuic|anytls|wireguard|wg|socks5?|http|https|ssh|naive\\+https|naive\\+quic)://[^\\s\"'<>]+",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:49" to "(?i)^(?:(?:[A-Za-z0-9]+[_-])*(?:password|passwd|pass|private[-_]?key[-_]?passphrase|private[-_]?key|pre[-_]?shared[-_]?key|peer[-_]?public[-_]?key|public[-_]?key|access[-_]?token|refresh[-_]?token|auth[-_]?str|authorization|proxy-authorization|auth[-_]?token|client[-_]?secret|client[-_]?passphrase|pass[-_]?phrase|restart[-_]?token|restore[-_]?token|pending[-_]?restart[-_]?token|set-cookie|cookie|plugin[-_]?opts|session[-_]?id|session|api[-_]?key|apikey|uuid|token|secret|auth|key))\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:50" to "(?i)(\\\\?[\"']?\\b(?:(?:[A-Za-z0-9]+[_-])*(?:password|passwd|pass|private[-_]?key[-_]?passphrase|private[-_]?key|pre[-_]?shared[-_]?key|peer[-_]?public[-_]?key|public[-_]?key|access[-_]?token|refresh[-_]?token|auth[-_]?str|authorization|proxy-authorization|auth[-_]?token|client[-_]?secret|client[-_]?passphrase|pass[-_]?phrase|restart[-_]?token|restore[-_]?token|pending[-_]?restart[-_]?token|set-cookie|cookie|plugin[-_]?opts|session[-_]?id|session|api[-_]?key|apikey|uuid|token|secret|auth|key))\\b\\\\?[\"']?[ \\t]*[:=][ \\t]*)(\\\\?[\"'])((?:\\\\.|[^\\r\\n])*?)\\2",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:56" to "(?i)\\b(authorization|proxy-authorization)[ \\t]*([:=])[ \\t]*(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\r\\n]+)",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:59" to "(?i)\\b(cookie|set-cookie)[ \\t]*([:=])[ \\t]*(\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\r\\n]+)",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:64" to "v2:\\d{1,19}:\\d{1,19}:[0-9a-fA-F]{8,64}",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:69" to "(?mi)^([ \\t]*-?[ \\t]*[\"']?(?:(?:[A-Za-z0-9]+[_-])*(?:password|passwd|pass|private[-_]?key[-_]?passphrase|private[-_]?key|pre[-_]?shared[-_]?key|peer[-_]?public[-_]?key|public[-_]?key|access[-_]?token|refresh[-_]?token|auth[-_]?str|authorization|proxy-authorization|auth[-_]?token|client[-_]?secret|client[-_]?passphrase|pass[-_]?phrase|restart[-_]?token|restore[-_]?token|pending[-_]?restart[-_]?token|set-cookie|cookie|plugin[-_]?opts|session[-_]?id|session|api[-_]?key|apikey|uuid|token|secret|auth|key))[\"']?[ \\t]*:[ \\t]*)(.+)\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:80" to "(?i)\\b((?:[A-Za-z0-9]+[_-])*(?:password|passwd|pass|private[-_]?key[-_]?passphrase|private[-_]?key|pre[-_]?shared[-_]?key|peer[-_]?public[-_]?key|public[-_]?key|access[-_]?token|refresh[-_]?token|auth[-_]?str|authorization|proxy-authorization|auth[-_]?token|client[-_]?secret|client[-_]?passphrase|pass[-_]?phrase|restart[-_]?token|restore[-_]?token|pending[-_]?restart[-_]?token|set-cookie|cookie|plugin[-_]?opts|session[-_]?id|session|api[-_]?key|apikey|uuid|token|secret|auth|key))(?:([\"']?[ \\t]*=[ \\t]*)()|([\"']?[ \\t]*:[ \\t]*)())",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:86" to "(?i)\\b(?:private[_ -]?key|public[_ -]?key|peer[_ -]?public[_ -]?key|pre[_ -]?shared[_ -]?key|reality[_ -]?(?:private|public)[_ -]?key|short[_ -]?id)\\b\\s*[:=]\\s*([A-Za-z0-9+/=_-]{15,})",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:89" to "(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:94" to "(?i:\\bbasic)\\s+([A-Za-z0-9._~+/=-]{8,})",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:95" to "[A-Za-z0-9+/=_-]{64,}",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:100" to "(?i)([\"']?\\bauthentication\\b[\"']?[ \\t]*[:=][ \\t]*)(\\[[^\\]]*]|[{][^{}\\r\\n]*[}]|-[ \\t]*[^\\r\\n]*|\"[^\"\\r\\n]*\"|'[^'\\r\\n]*'|[^\\s\\r\\n]+)",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:106" to "(?mi)^([ \\t]*[\"']?\\bauthentication\\b[\"']?[ \\t]*:[ \\t]*)(\\r?\\n)((?:[ \\t]*-[ \\t]*[^\\r\\n]*(?:\\r?\\n|\$))+)",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:109" to "(?m)^([ \\t]*-)[^\\r\\n]*",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:114" to "\\u001B\\](?:[^\\u0007\\u001B]|\\u001B(?!\\\\))*(?:\\u0007|\\u001B\\\\)",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:115" to "(?:\\u001B\\[|\\u009B)[0-?]*[ -/]*[@-~]",
            "core-config/src/main/kotlin/com/yuybox/core/config/ConfigRedactor.kt:116" to "\\u001B[ -/]*[0-~]",
            "core-config/src/main/kotlin/com/yuybox/core/config/DnsServerRules.kt:30" to "^[A-Za-z0-9._\\-:\\[\\]]+\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/MihomoConfigGenerator.kt:107" to "^profiles\\[(\\d+)]\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/MihomoConfigSupport.kt:19" to "^(\\d+(?:\\.\\d+)?)(ms|s|m|h)?\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/MihomoConfigSupport.kt:20" to "^(\\d+(?:\\.\\d+)?)(\\s*[KMGT]?[Bb]ps)?\$",
            "core-config/src/main/kotlin/com/yuybox/core/config/MihomoYaml.kt:127" to "^[A-Za-z_][A-Za-z0-9_-]*\$",
            "core-link/src/main/kotlin/com/yuybox/core/link/LinkParser.kt:48" to "^[a-z][a-z0-9+.-]*\$",
            "core-link/src/main/kotlin/com/yuybox/core/link/LinkSupport.kt:68" to "\\d+",
            "core-link/src/main/kotlin/com/yuybox/core/link/SubscriptionParser.kt:37" to "(?m)^\\s*proxies\\s*:",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:331" to "<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?response\\b[^>]*>(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?response\\s*>",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:336" to "href",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:337" to "displayname",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:338" to "getcontentlength",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:339" to "getlastmodified",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:341" to "<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?collection\\b[^>]*?(?:/>|>)",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:346" to "&(#x[0-9A-Fa-f]+|#[0-9]+|lt|gt|amp|quot|apos);",
            "core-backup/src/main/kotlin/com/yuybox/core/backup/WebDavClient.kt:348" to "<(?:[A-Za-z_][A-Za-z0-9_.-]*:)?x\\b[^>]*>(.*?)</(?:[A-Za-z_][A-Za-z0-9_.-]*:)?x\\s*>",
            "core-model/src/main/kotlin/com/yuybox/core/model/Normalize.kt:26" to "^(\\d+(?:\\.\\d+)?)(ms|s|m|h)\$",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleSets.kt:24" to "^[A-Za-z0-9!@._-]{1,64}\$",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:13" to "^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+\$",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:14" to "^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\$",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:15" to "^[A-Za-z0-9._-]+\$",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:19" to "\\(\\?(?:[=!]|<[=!])",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:20" to "\\(\\?>",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:21" to "\\\\[1-9]",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:22" to "\\\\k<",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:23" to "(?:[*+?]|\\{\\d+(?:,\\d*)?\\})\\+",
            "core-model/src/main/kotlin/com/yuybox/core/model/RuleValues.kt:24" to "\\(\\?#",
        )
    }
}
