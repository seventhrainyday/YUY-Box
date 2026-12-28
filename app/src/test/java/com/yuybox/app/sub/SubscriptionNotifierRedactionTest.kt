package com.yuybox.app.sub

import com.yuybox.core.config.LogRedactor
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 1.0.16 第四轮追加审计 (a)：SubscriptionNotifier 通知原因只走 LogRedactor→ConfigRedactor 唯一实现，
 * 参数形态覆盖面不得窄于上一版 SubscriptionUpdatePolicy.redactSecrets：
 * token/key/secret/password/passwd/auth/uuid/access_token/apikey/api_key + URL/Authorization/Bearer/Basic。
 */
class SubscriptionNotifierRedactionTest {
    private fun source(relative: String): String {
        val candidates = listOf(
            File("src/main/java/$relative"),
            File("app/src/main/java/$relative"),
            File("YUY-Box/app/src/main/java/$relative"),
        )
        return candidates.firstOrNull { it.isFile }?.readText()
            ?: error("source $relative not found from ${File(".").absolutePath}")
    }

    @Test
    fun notifierReasonsGoThroughSharedLogRedactor() {
        val notifier = source("com/yuybox/app/sub/SubscriptionNotifier.kt")
        assertTrue(
            "通知原因必须经 LogRedactor.redact 脱敏（唯一实现）",
            notifier.contains("LogRedactor.redact(reason)"),
        )
    }

    @Test
    fun sharedRedactorCoversBareParamsInlineColonAndAuthForms() {
        val secrets = listOf(
            "token" to "Tok-1234567890",
            "key" to "Key-1234567890",
            "secret" to "Sec-1234567890",
            "password" to "Pwd-1234567890",
            "passwd" to "Pwd2-1234567890",
            "auth" to "Auth-1234567890",
            "uuid" to "11111111-2222-3333-4444-555555555555",
            "access_token" to "Access-1234567890",
            "apikey" to "ApiK-1234567890",
            "api_key" to "ApiK2-1234567890",
        )
        val inlinePassword = "InlineColonPwd-1234567890"
        val inlineKey = "InlineColonKey-1234567890"
        val raw = buildString {
            append("订阅更新失败: ")
            append(secrets.joinToString(" ") { (k, v) -> "$k=$v" })
            append(" WARN password: $inlinePassword key: $inlineKey")
            append(" Authorization: Bearer BearerTok-1234567890 Proxy-Authorization: Basic dXNlcjpwYXNz")
            append(" https://user:pass@sub.example.com/path/PathSecret123?token=QuerySecret456")
        }
        val out = LogRedactor.redact(raw)
        secrets.forEach { (k, v) ->
            assertFalse("$k 参数值不得漏出（$v）: $out", out.contains(v))
        }
        assertFalse("行中冒号 password 不得漏出: $out", out.contains(inlinePassword))
        assertFalse("行中冒号 key 不得漏出: $out", out.contains(inlineKey))
        assertFalse("Bearer token 不得漏出: $out", out.contains("BearerTok-1234567890"))
        assertFalse("Basic 凭据不得漏出: $out", out.contains("dXNlcjpwYXNz"))
        assertFalse("URL 路径/query 凭据不得漏出: $out", out.contains("PathSecret123") || out.contains("QuerySecret456"))
        assertFalse("URL userinfo 不得漏出: $out", out.contains("user:pass"))
        assertTrue("失败原因正文保留: $out", out.contains("订阅更新失败"))
    }
}
