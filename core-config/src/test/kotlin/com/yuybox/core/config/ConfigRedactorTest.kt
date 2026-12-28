package com.yuybox.core.config

import com.yuybox.core.model.AppJson
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigRedactorTest {
    private val secretPassword = "super-secret-password-123"
    private val secretUuid = "11111111-2222-3333-4444-555555555555"
    private val secretKey = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
    private val publicKeyValue = "cHVibGljLWtleS1mb3ItdGVzdC1vbmx5LTAxMjM="

    @Test
    fun redactJsonMasksCredentialsButKeepsStructure() {
        val json = """
            {
              "outbounds": [
                {
                  "type": "vless",
                  "tag": "p_test",
                  "server": "example.com",
                  "server_port": 443,
                  "uuid": "$secretUuid",
                  "flow": "xtls-rprx-vision",
                  "tls": {
                    "enabled": true,
                    "server_name": "example.com",
                    "reality": {"enabled": true, "public_key": "$publicKeyValue", "short_id": "0123abcd"}
                  }
                },
                {"type": "wireguard", "private_key": "$secretKey", "peers": [{"public_key": "$publicKeyValue", "pre_shared_key": "$secretKey"}]},
                {"type": "trojan", "password": "$secretPassword"},
                {"type": "http", "headers": {"Authorization": "Bearer abcdef", "X-Test": "visible"}}
              ],
              "dns": {"servers": [{"type": "https", "server": "1.1.1.1", "tls": {"enabled": true}}]}
            }
        """.trimIndent()
        val redacted = ConfigRedactor.redactJson(json)
        // 凭据与 UUID 全部消失
        assertFalse(redacted.contains(secretPassword))
        assertFalse(redacted.contains(secretUuid))
        assertFalse(redacted.contains(secretKey))
        assertFalse(redacted.contains("Bearer abcdef"))
        // 结构与非敏感字段保留
        val parsed = AppJson.parseToJsonElement(redacted).jsonObject
        val outbounds = parsed["outbounds"]!!.let { it as kotlinx.serialization.json.JsonArray }.map { it.jsonObject }
        assertTrue(outbounds[0]["server"]!!.jsonPrimitive.content == "example.com")
        assertTrue(outbounds[0]["uuid"]!!.jsonPrimitive.content == "***")
        assertTrue(outbounds[0]["tls"]!!.jsonObject["server_name"]!!.jsonPrimitive.content == "example.com")
        // 按审计要求：Reality/WG 裸密钥（含 public_key）一律打码，宁可多打码。
        assertTrue(outbounds[0]["tls"]!!.jsonObject["reality"]!!.jsonObject["public_key"]!!.jsonPrimitive.content == "***")
        assertTrue(outbounds[1]["peers"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].jsonObject["public_key"]!!.jsonPrimitive.content == "***")
        // 私钥/预共享密钥必须打码；short_id 不是密钥可保留
        assertTrue(outbounds[1]["private_key"]!!.jsonPrimitive.content == "***")
        assertTrue(outbounds[1]["peers"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].jsonObject["pre_shared_key"]!!.jsonPrimitive.content == "***")
        assertTrue(outbounds[2]["password"]!!.jsonPrimitive.content == "***")
        val headers = outbounds[3]["headers"]!!.jsonObject
        assertTrue(headers["Authorization"]!!.jsonPrimitive.content == "***")
        assertTrue(headers["X-Test"]!!.jsonPrimitive.content == "visible")
    }

    @Test
    fun redactJsonFallsBackToTextRulesForInvalidJson() {
        val redacted = ConfigRedactor.redactJson("not json password=$secretPassword")
        assertFalse(redacted.contains(secretPassword))
        assertTrue(redacted.contains("password=***"))
    }

    @Test
    fun redactTextCoversUuidLinksTokensAndBlobs() {
        val longBlob = "A".repeat(80)
        val text = buildString {
            appendLine("uuid=$secretUuid")
            appendLine("bare $secretUuid")
            appendLine("password=$secretPassword")
            appendLine("token=abc123")
            appendLine("Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig")
            appendLine("vmess://$longBlob")
            appendLine("https://example.com/sub?token=$secretPassword")
            appendLine("plugin_opts=a=b;c=d")
            appendLine("normal message with server 198.51.100.10 and name node-1")
        }
        val redacted = ConfigRedactor.redactText(text)
        assertFalse(redacted.contains(secretUuid))
        assertFalse(redacted.contains(secretPassword))
        assertFalse(redacted.contains("abc123"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiJ9"))
        assertFalse(redacted.contains(longBlob))
        assertTrue(redacted.contains("bare [REDACTED-UUID]"))
        assertTrue(redacted.contains("vmess://[REDACTED]"))
        assertTrue(redacted.contains("https://[REDACTED]"))
        assertTrue(redacted.contains("198.51.100.10"))
        assertTrue(redacted.contains("node-1"))
        // 幂等：再次脱敏不破坏已打码结果中的非敏感部分
        val again = ConfigRedactor.redactText(redacted)
        assertFalse(again.contains(secretPassword))
        assertFalse(again.contains(secretUuid))
    }

    @Test
    fun logRedactorDelegatesAndRedactsSubscriptionLinks() {
        val line = "2026-01-01 INFO load subscription: vless://$secretUuid@example.com:443?security=reality#$secretPassword and ss://abc"
        val redacted = LogRedactor.redact(line)
        assertFalse(redacted.contains(secretUuid))
        assertFalse(redacted.contains(secretPassword))
        assertTrue(redacted.contains("vless://[REDACTED]"))
        assertTrue(redacted.contains("ss://[REDACTED]"))
    }

    @Test
    fun redactTextRedactsAuthStringsInKeyValueForm() {
        val text = "auth_str=$secretPassword auth=$secretPassword password=$secretPassword"
        val redacted = ConfigRedactor.redactText(text)
        assertFalse(redacted.contains(secretPassword))
    }

    @Test
    fun redactTextRedactsBearerTokenBeforeKeyValueRules() {
        // 1.0.16 #34：`authorization=Bearer <token>` 曾因 KV 规则先吃成 `authorization=*** <token>` 而漏真 token。
        val equalsToken = "BearerEqToken-abcdef-0123456789"
        val colonToken = "BearerColonToken-abcdef-0123456789"
        val bareToken = "BearerBareToken-abcdef-0123456789"
        val text = buildString {
            appendLine("authorization=Bearer $equalsToken")
            appendLine("proxy-authorization=Bearer $colonToken")
            appendLine("Authorization: Bearer $colonToken")
            appendLine("upstream rejected: Bearer $bareToken")
            appendLine("normal text stays visible")
        }
        val out = ConfigRedactor.redactText(text)
        assertFalse("等号形式不得漏 Bearer token: $out", out.contains(equalsToken))
        assertFalse("代理鉴权等号形式不得漏 Bearer token: $out", out.contains(colonToken))
        assertFalse("冒号形式不得漏 Bearer token: $out", out.contains(bareToken))
        assertFalse("Bearer 关键字后的令牌必须整体打码", out.contains("Bearer $equalsToken"))
        assertTrue("普通文本不受影响: $out", out.contains("normal text stays visible"))
        // 幂等：再次脱敏不会把已打码结果里的非敏感文本破坏。
        assertFalse(ConfigRedactor.redactText(out).contains(equalsToken))
    }

    @Test
    fun logRedactorSharesTheSameBearerRuleAsConfigRedactor() {
        val token = "SharedImplBearerToken-abcdef-998877"
        val line = "WARN health: authorization=Bearer $token"
        val viaLog = LogRedactor.redact(line)
        val viaConfig = ConfigRedactor.redactText(line)
        assertEquals("LogRedactor 必须就是 ConfigRedactor 同一实现（不得两份正则漂移）", viaConfig, viaLog)
        assertFalse(viaLog.contains(token))
    }

    @Test
    fun redactTextRedactsBasicCredentialsBeforeKeyValueRules() {
        // 1.0.16 #7：Basic 凭据（Authorization: Basic、authorization=Basic、裸 Basic <base64>）必须脱敏，
        // 且不能把 "Basic authentication needed" 这类普通英文误伤。
        val token = "dXNlcjpwYXNz"
        val mixedToken = "YWxpY2U6c2VjcmV0"
        val text = buildString {
            appendLine("Authorization: Basic $token")
            appendLine("authorization=Basic $token")
            appendLine("gateway rejected Basic $mixedToken")
            appendLine("HTTP 407 Proxy Authentication Required: Basic authentication needed")
        }
        val out = ConfigRedactor.redactText(text)
        assertFalse("Authorization: Basic 不得漏凭据: $out", out.contains(token))
        assertFalse("等号形式/裸 Basic 不得漏凭据: $out", out.contains(mixedToken))
        assertTrue("Basic 关键字应保留为打码形式: $out", out.contains("Basic ***"))
        assertTrue("普通英文不应被误伤: $out", out.contains("Basic authentication needed"))
        // 幂等
        val again = ConfigRedactor.redactText(out)
        assertFalse(again.contains(token))
        assertFalse(again.contains(mixedToken))
    }

    @Test
    fun redactTextCoversYamlKeyValueCredentials() {
        // Mihomo YAML 配置预览：未加引号的冒号键值凭据也必须脱敏。
        val yaml = """
            proxies:
              - name: node-1
                type: vless
                server: example.com
                port: 443
                uuid: $secretUuid
                password: $secretPassword
                private-key: $secretKey
        """.trimIndent()
        val out = ConfigRedactor.redactText(yaml)
        assertFalse(out.contains(secretUuid))
        assertFalse(out.contains(secretPassword))
        assertFalse(out.contains(secretKey))
        assertTrue(out.contains("name: node-1"))
        assertTrue(out.contains("server: example.com"))
        assertTrue(out.contains("uuid: ***"))
        assertTrue(out.contains("password: ***"))
        assertTrue(out.contains("private-key: ***"))
    }

    @Test
    fun auditRedactsPassphraseColonHeadersAndBareKeys() {
        val text = """
            private_key_passphrase=super-passphrase
            Authorization: Basic dXNlcjpwYXNz
            Cookie: session=abc123; theme=dark
            private_key: c2VjcmV0LWtleS1mb3ItdGVzdGluZy0xMjM0NTY3ODkw
        """.trimIndent()
        val out = ConfigRedactor.redactText(text)
        assertFalse(out.contains("super-passphrase"))
        assertFalse(out.contains("dXNlcjpwYXNz"))
        assertFalse(out.contains("abc123"))
        assertFalse(out.contains("c2VjcmV0LWtleS1mb3ItdGVzdGluZy0xMjM0NTY3ODkw"))
    }

    @Test
    fun logRedactorStripsAnsiCsiColorsWithoutTouchingNormalText() {
        // 典型内核 FATAL 彩色行：ESC[31m / ESC[0m。
        val fatal = "\u001B[31mFATAL\u001B[0m[0000] initialize outbound[10]: cronet: library not found"
        assertEquals("FATAL[0000] initialize outbound[10]: cronet: library not found", LogRedactor.redact(fatal))

        // 256 色 / 真彩色 / 粗体与嵌套 SGR。
        val nested = "\u001B[1m\u001B[38;5;196mFATAL\u001B[0m\u001B[39m \u001B[38;2;255;0;0m红色\u001B[0m"
        assertEquals("FATAL 红色", LogRedactor.redact(nested))

        // OSC 标题/超链接与 8 位 CSI 也不应漏出 ESC 控制字符。
        val osc = "\u001B]0;yuybox title\u0007line1\n\u001B]8;;https://example.com\u001B\\link\u001B]8;;\u001B\\"
        val strippedOsc = LogRedactor.redact(osc)
        assertFalse(strippedOsc.contains("\u001B"))
        assertTrue(strippedOsc.contains("line1"))
        assertTrue(strippedOsc.contains("link"))
        assertFalse(LogRedactor.redact("\u009B31mred\u009B0m").contains("\u001B"))
        assertFalse(LogRedactor.redact("\u009B31mred\u009B0m").contains("\u009B"))
        assertEquals("red", LogRedactor.redact("\u009B31mred\u009B0m"))

        // 普通文本、中文、换行保持不变；没有 ESC 的 "[31m" 不是 ANSI，不能被误删。
        val plain = "正常中文 line\nsecond line [31m not ansi"
        assertEquals(plain, LogRedactor.redact(plain))

        // 嵌套 ANSI 包裹的凭据仍会被脱敏，且不残留颜色码。
        val coloredSecret = "\u001B[31mpassword=super-secret-value\u001B[0m"
        val redacted = LogRedactor.redact(coloredSecret)
        assertFalse(redacted.contains("super-secret-value"))
        assertFalse(redacted.contains("\u001B"))
        assertTrue(redacted.contains("password=***"))
    }
}
