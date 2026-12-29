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
        assertFalse(redacted.contains("0123abcd"))
        assertTrue(outbounds[1]["private_key"]!!.jsonPrimitive.content == "***")
        assertTrue(outbounds[1]["peers"]!!.let { it as kotlinx.serialization.json.JsonArray }[0].jsonObject["pre_shared_key"]!!.jsonPrimitive.content == "***")
        assertTrue(outbounds[2]["password"]!!.jsonPrimitive.content == "***")
        val headers = outbounds[3]["headers"]!!.jsonObject
        assertTrue(headers["Authorization"]!!.jsonPrimitive.content == "***")
        assertTrue(headers["X-Test"]!!.jsonPrimitive.content == "visible")
    }

    @Test
    fun masksUnprocessedTailAfterParameterLimit() {
        val raw = "token=x ".repeat(10_000) + "token=tailSecret\nunchecked tail"
        val out = LogRedactor.redact(raw)
        assertTrue(out.startsWith("token=***"))
        assertTrue(out.endsWith(ConfigRedactor.DEGRADED_MASK))
        assertFalse(out.contains("tailSecret") || out.contains("unchecked"))
    }

    @Test
    fun bareKeysShortIdsNaiveAndShortBasic() {
        val wg = "+/" + "A".repeat(41) + "="
        val reality = "_-" + "B".repeat(41)
        val raw = "peer $wg other=$reality\nshortId=abcd short-id=dead short_id=beef\n" +
            "naive://demo@example.org Basic YTpi basic Og=="
        val out = LogRedactor.redact(raw)
        assertTrue(out.contains("peer [REDACTED-KEY] other=[REDACTED-KEY]"))
        assertTrue(out.contains("naive://[REDACTED] Basic *** Basic ***"))
        listOf(wg, reality, "abcd", "dead", "beef", "demo", "YTpi", "Og==").forEach { assertFalse(out.contains(it)) }
        val json = ConfigRedactor.redactJson("""{"shortId":"abcd","short-id":"dead","note":"$reality"}""")
        assertFalse(json.contains("abcd") || json.contains("dead") || json.contains(reality))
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

    @Test
    fun redactTextCoversMihomoAuthenticationYamlBlockAndInlineForms() {
        // 1.0.16 #4：Mihomo/Clash 入站的 authentication 是 `user:pass` 列表，YAML 块列表与内联数组两种形式都要打码。
        val lanPass = "lan-share-secret-7711"
        val yamlBlock = buildString {
            appendLine("mixed-port: 2080")
            appendLine("allow-lan: true")
            appendLine("bind-address: \"*\"")
            appendLine("authentication:")
            appendLine("  - \"tester:$lanPass\"")
            appendLine("proxies:")
            appendLine("  - name: node-1")
            appendLine("    type: vless")
            appendLine("    server: example.com")
        }
        val blockOut = ConfigRedactor.redactText(yamlBlock)
        assertFalse("YAML 块列表的 authentication 凭据不得漏出: $blockOut", blockOut.contains(lanPass))
        assertTrue("YAML 结构应保留: $blockOut", blockOut.contains("authentication:"))
        assertTrue("列表项应替换为打码值: $blockOut", blockOut.contains("  - ***"))
        assertTrue("非敏感字段保留: $blockOut", blockOut.contains("name: node-1"))
        // 二次脱敏（日志/导出兜底）不得把已打码内容还原或漏出新值。
        assertFalse(ConfigRedactor.redactText(blockOut).contains(lanPass))

        val yamlInline = "authentication: [\"tester:$lanPass\", \"u2:$lanPass\"]\nproxies: []"
        val inlineOut = ConfigRedactor.redactText(yamlInline)
        assertFalse("内联数组 authentication 凭据不得漏出: $inlineOut", inlineOut.contains(lanPass))
        assertTrue("内联数组应整体打码: $inlineOut", inlineOut.contains("authentication: [***]"))

        val logLine = "WARN inbound mixed: authentication=[\"tester:$lanPass\"] user:pass rejected"
        val logOut = LogRedactor.redact(logLine)
        assertFalse("日志行的 authentication 数组不得漏出: $logOut", logOut.contains(lanPass))
        assertTrue("日志其他正文保留: $logOut", logOut.contains("user:pass rejected"))

        val eqLog = "INFO listener auth authentication=tester:$lanPass bind=0.0.0.0"
        assertFalse(LogRedactor.redact(eqLog).contains(lanPass))

        // 同一行紧跟 `- ` 的列表项写法（配置片段/日志里出现过）也必须整行打码，不能只吃掉那个 `-`。
        val sameLineItem = "authentication: - \"tester:$lanPass\"\nmixed-port: 2080"
        val sameLineOut = ConfigRedactor.redactText(sameLineItem)
        assertFalse("单行 `authentication: - \"user:pass\"` 不得漏凭据: $sameLineOut", sameLineOut.contains(lanPass))
    }

    @Test
    fun redactJsonCoversMihomoAuthenticationList() {
        // 1.0.16 #4：Clash/Mihomo 配置以 JSON 预览（redactJson）时 authentication 数组也要逐项打码。
        val lanPass = "lan-share-json-secret-5522"
        val json = buildString {
            appendLine("{")
            appendLine("  \"mixed-port\": 2080,")
            appendLine("  \"allow-lan\": true,")
            appendLine("  \"authentication\": [\"tester:$lanPass\", \"bob:$lanPass\"],")
            appendLine("  \"proxies\": [{\"name\": \"node-1\"}]")
            appendLine("}")
        }
        val out = ConfigRedactor.redactJson(json)
        assertFalse("JSON 预览不得漏 authentication 凭据: $out", out.contains(lanPass))
        val parsed = AppJson.parseToJsonElement(out).jsonObject
        val auth = parsed["authentication"]!!.let { it as kotlinx.serialization.json.JsonArray }
        assertEquals(2, auth.size)
        assertTrue(auth.all { it.jsonPrimitive.content == "***" })
        // 非敏感字段保留
        assertEquals("node-1", parsed["proxies"]!!.let { it as kotlinx.serialization.json.JsonArray }[0]
            .jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun logExportSecondPassRedactsMihomoAuthenticationAfterPreview() {
        // 1.0.16 #4：配置预览（redactText）与日志/导出（LogRedactor.redact→同一实现）都要脱敏；
        // 模拟「配置文本进日志 → 落盘 → 导出再脱敏一次」的二次脱敏路径。
        val lanPass = "lan-share-export-secret-9933"
        val config = "authentication:\n  - \"tester:$lanPass\"\nmixed-port: 2080\n"
        val preview = ConfigRedactor.redactText(config)
        assertFalse(preview.contains(lanPass))
        // 旧日志/升级前落盘文件里可能残留未脱敏配置行：导出路径再过一遍 LogRedactor 必须打码。
        val legacyLog = "2026-01-01 INFO active config snippet:\n$config"
        val exported = LogRedactor.redact(legacyLog)
        assertFalse("导出二次脱敏不得漏 authentication: $exported", exported.contains(lanPass))
        // 幂等：已脱敏文本再脱敏一次仍然不含凭据。
        assertFalse(LogRedactor.redact(preview).contains(lanPass))
        assertTrue("普通日志内容保留: $exported", exported.contains("active config snippet"))
    }

    @Test
    fun redactTextCoversInlineColonAndBareParameterForms() {
        // 1.0.16 第四轮追加审计 (a)：旧规则只认行首 YAML 冒号与等号，行中 `password: xxx`、
        // `key=`、`access_token=`、`api_key=`、`apikey=` 等裸参数会整段漏出。
        val inlinePassword = "inline-colon-password-8811"
        val inlineToken = "inline-colon-token-8822"
        val inlineApiKey = "inline-colon-apikey-8833"
        val eqKey = "eq-key-value-8844"
        val eqAccessToken = "eq-access-token-8855"
        val eqApiKey = "eq-api-key-8866"
        val eqApiKeyShort = "eq-apikey-8877"
        val bareToken = "bare-token-8888"
        val text = buildString {
            appendLine("WARN upstream auth failed: password: $inlinePassword, retry")
            appendLine("ERROR handshake failed token: $inlineToken")
            appendLine("WARN config dump api_key: $inlineApiKey")
            appendLine("INFO fetch key=$eqKey access_token=$eqAccessToken api_key=$eqApiKey apikey=$eqApiKeyShort")
            appendLine("INFO rejected token=$bareToken")
            appendLine("normal text stays visible")
        }
        val out = ConfigRedactor.redactText(text)
        listOf(inlinePassword, inlineToken, inlineApiKey, eqKey, eqAccessToken, eqApiKey, eqApiKeyShort, bareToken)
            .forEach { assertFalse("裸参数/行中冒号形态凭据不得漏出（$it）: $out", out.contains(it)) }
        assertTrue("行中冒号形态应保留键名并打码: $out", out.contains("password: ***"))
        assertTrue("key= 应打码: $out", out.contains("key=***"))
        assertTrue("access_token= 应打码: $out", out.contains("access_token=***"))
        assertTrue("api_key= 应打码: $out", out.contains("api_key=***"))
        assertTrue("普通文本不受影响: $out", out.contains("normal text stays visible"))
        // 幂等：二次脱敏不还原、不破坏。
        val again = ConfigRedactor.redactText(out)
        listOf(inlinePassword, inlineToken, eqKey, eqAccessToken, eqApiKey, bareToken)
            .forEach { assertFalse("二次脱敏不得漏出（$it）: $again", again.contains(it)) }
        assertTrue(again.contains("normal text stays visible"))
    }

    @Test
    fun logRedactorCoversSameBareParametersAsSubscriptionNotifierDidBefore() {
        // 1.0.16 第四轮追加审计 (a)：SubscriptionNotifier 通知原因走 LogRedactor→ConfigRedactor 唯一实现，
        // 覆盖面不得窄于上一版 SubscriptionUpdatePolicy.redactSecrets 的裸参数：
        // token/key/secret/password/passwd/auth/uuid/access_token/apikey/api_key。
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
        val raw = "update failed: " + secrets.joinToString(" ") { (k, v) -> "$k=$v" } +
            " Authorization: Bearer BearerTok-1234567890 Proxy-Authorization: Basic dXNlcjpwYXNz" +
            " https://user:pass@sub.example.com/path/PathSecret123?token=QuerySecret456"
        val out = LogRedactor.redact(raw)
        secrets.forEach { (k, v) ->
            assertFalse("$k 参数值不得漏出（$v）: $out", out.contains(v))
        }
        assertFalse("Bearer token 不得漏出: $out", out.contains("BearerTok-1234567890"))
        assertFalse("Basic 凭据不得漏出: $out", out.contains("dXNlcjpwYXNz"))
        assertFalse("URL 路径/query 凭据不得漏出: $out", out.contains("PathSecret123") || out.contains("QuerySecret456"))
        assertFalse("URL userinfo 不得漏出: $out", out.contains("user:pass"))
        assertTrue("普通文本保留: $out", out.contains("update failed"))
    }

    @Test
    fun redactsCamelCaseAndShortKeyVariables() {
        // 1.0.16 第四轮追加审计 (a)：Xray/Sing-box JSON 配置的 camelCase 键名（publicKey/privateKey/
        // accessToken/apiKey）与短名 key 也不能漏（旧 SENSITIVE_KEYS 只有下划线形态）。
        val json = """
            {
              "publicKey": "CamelPublicKeyValue0123456789",
              "privateKey": "CamelPrivateKeyValue0123456789",
              "accessToken": "CamelAccessToken0123456789",
              "apiKey": "CamelApiKey0123456789",
              "key": "CamelShortKey0123456789",
              "ssh_private_key": "PrefixedPrivateKey0123456789",
              "auth_token": "PrefixedAuthToken0123456789"
            }
        """.trimIndent()
        val out = ConfigRedactor.redactJson(json)
        listOf(
            "CamelPublicKeyValue0123456789",
            "CamelPrivateKeyValue0123456789",
            "CamelAccessToken0123456789",
            "CamelApiKey0123456789",
            "CamelShortKey0123456789",
            "PrefixedPrivateKey0123456789",
            "PrefixedAuthToken0123456789",
        ).forEach { assertFalse("camelCase/短名凭据不得漏出（$it）: $out", out.contains(it)) }

        val textOut = ConfigRedactor.redactText(
            "WARN publicKey=PubKeyValue0123456789 privateKey=PrivKeyValue0123456789 " +
                "accessToken=AccessTokValue0123456789 apiKey=ApiKeyValue0123456789 key=ShortKeyValue0123456789 " +
                "ssh_private_key=PrefixedPrivValue0123456789 auth_token=PrefixedTokValue0123456789",
        )
        listOf(
            "PubKeyValue0123456789",
            "PrivKeyValue0123456789",
            "AccessTokValue0123456789",
            "ApiKeyValue0123456789",
            "ShortKeyValue0123456789",
            "PrefixedPrivValue0123456789",
            "PrefixedTokValue0123456789",
        ).forEach { assertFalse("文本 camelCase/短名凭据不得漏出（$it）: $textOut", textOut.contains(it)) }
    }

    @Test
    fun redactTextCoversJsonStringValuesForPasswordAndHeaders() {
        // 1.0.16 第五轮追加审计 (b)：JSON 字符串值形态（"password":"xxx"、headers 内的
        // Authorization/Cookie/X-Api-Key）必须脱敏，且不能把同行后续正常字段一起打掉。
        val password = "json-string-password-9101"
        val bearer = "JsonBearerToken-9102-abcdef"
        val cookie = "sid=json-cookie-secret-9103; theme=dark"
        val apiKey = "json-x-api-key-9104"
        val setCookie = "sess=json-set-cookie-9105"
        val text = buildString {
            appendLine("""{"password":"$password"}""")
            appendLine("""headers: { Authorization: "Bearer $bearer", "Cookie": "$cookie", "X-Api-Key": "$apiKey", "X-Test": "visible" } tail=visible""")
            appendLine("""{"Set-Cookie":"$setCookie"}""")
            appendLine("normal: value remains")
        }
        val out = ConfigRedactor.redactText(text)
        listOf(password, bearer, "json-cookie-secret-9103", apiKey, setCookie).forEach {
            assertFalse("JSON 字符串值形态凭据不得漏出（$it）: $out", out.contains(it))
        }
        assertTrue("password JSON 字符串值应保留键与引号只替换值: $out", out.contains("\"password\":\"***\""))
        assertTrue("headers 内 Authorization 应保留引号形态: $out", out.contains("Authorization: \"***\""))
        assertTrue("headers 内 Cookie 应脱敏: $out", out.contains("\"Cookie\": \"***\""))
        assertTrue("headers 内 X-Api-Key 应脱敏: $out", out.contains("\"X-Api-Key\": \"***\""))
        assertTrue("headers 内非敏感头应保留: $out", out.contains("\"X-Test\": \"visible\""))
        assertTrue("Set-Cookie 字符串值应脱敏: $out", out.contains("\"Set-Cookie\":\"***\""))
        assertTrue("同行后续正常字段不得被一起打掉: $out", out.contains("tail=visible"))
        assertTrue("普通文本保留: $out", out.contains("normal: value remains"))
    }

    @Test
    fun redactJsonMasksAdditionalSensitiveHeaders() {
        // 1.0.16 第五轮追加审计 (b)：headers 敏感头补齐（X-Api-Key / X-Auth-Token / X-Access-Token / api-key 等），
        // 非敏感头（X-Request-Id / Content-Type / X-Test）保持原样。
        val json = """
            {
              "http": {
                "headers": {
                  "Authorization": "Bearer header-bearer-9401",
                  "Proxy-Authorization": "Basic dXNlcjpwYXNz",
                  "Cookie": "sid=header-cookie-9402",
                  "Set-Cookie": "sid=header-setcookie-9403",
                  "X-Api-Key": "header-xapikey-9404",
                  "X-Auth-Token": "header-xauthtoken-9405",
                  "X-Access-Token": "header-xaccesstoken-9406",
                  "api-key": "header-apikey-9407",
                  "X-Request-Id": "req-9408",
                  "Content-Type": "application/json",
                  "X-Test": "visible"
                }
              }
            }
        """.trimIndent()
        val out = ConfigRedactor.redactJson(json)
        listOf(
            "header-bearer-9401", "dXNlcjpwYXNz", "header-cookie-9402", "header-setcookie-9403",
            "header-xapikey-9404", "header-xauthtoken-9405", "header-xaccesstoken-9406", "header-apikey-9407",
        ).forEach { assertFalse("headers 敏感头值不得漏出（$it）: $out", out.contains(it)) }
        listOf("req-9408", "application/json", "visible").forEach {
            assertTrue("非敏感头应保留（$it）: $out", out.contains(it))
        }
        val headers = AppJson.parseToJsonElement(out).jsonObject["http"]!!.jsonObject["headers"]!!.jsonObject
        assertEquals("***", headers["X-Auth-Token"]!!.jsonPrimitive.content)
        assertEquals("req-9408", headers["X-Request-Id"]!!.jsonPrimitive.content)
    }

    @Test
    fun redactTextColonBranchStopsAtValueEndWithoutMaskingLineTail() {
        // 1.0.16 第五轮追加审计 (c)：上一轮 N3 的行中冒号分支整行脱敏会把同行后续正常内容打掉；
        // 现在只打码到该 token/值结束（到空白/& 或闭合引号），行尾正常内容保留可读。
        val pwd = "colon-tail-password-9501"
        val tok = "colon-tail-token-9502"
        val line = "WARN upstream failed: password: $pwd, retry=3 backoff=500ms and token: $tok next=ok"
        val out = ConfigRedactor.redactText(line)
        assertFalse(out.contains(pwd))
        assertFalse(out.contains(tok))
        assertTrue("敏感值应打码并保留键名: $out", out.contains("password: ***"))
        assertTrue("第二个敏感值也应打码: $out", out.contains("token: ***"))
        assertTrue("同行后续正常字段不得被打掉: $out", out.contains("retry=3 backoff=500ms"))
        assertTrue("敏感值之后的后续字段不得被打掉: $out", out.contains("next=ok"))
    }

    @Test
    fun redactTextMasksOnlySensitiveValuesInMultiKeyValueLine() {
        // 1.0.16 第五轮追加审计 (c)：同一行多个 key=value 只打码敏感值（保留到空白/& 的等号形态）。
        val token = "multi-token-9601"
        val password = "multi-password-9602"
        val apiKey = "multi-apikey-9603"
        val line = "INFO token=$token host=api.example.com retry=3 password=$password mode=rule api_key=$apiKey keep=visible"
        val out = ConfigRedactor.redactText(line)
        listOf(token, password, apiKey).forEach { assertFalse("敏感 key 值不得漏出（$it）: $out", out.contains(it)) }
        assertTrue(out.contains("token=***"))
        assertTrue(out.contains("password=***"))
        assertTrue(out.contains("api_key=***"))
        listOf("host=api.example.com", "retry=3", "mode=rule", "keep=visible").forEach {
            assertTrue("同一行非敏感 key=value 不得被打码（$it）: $out", out.contains(it))
        }
    }

    @Test
    fun logRedactorRedactsThrowableWithoutStackTrace() {
        // 1.0.16 第五轮追加审计 (d)：logcat 异常出口只记类名/脱敏消息，不打印 message/stack 原文。
        val t = IllegalStateException("connect failed password=throwable-secret-9701 token=throwable-token-9702")
        val out = LogRedactor.redactThrowable(t)
        assertTrue("保留异常类名: $out", out.startsWith("IllegalStateException: "))
        assertFalse(out.contains("throwable-secret-9701"))
        assertFalse(out.contains("throwable-token-9702"))
        assertFalse("异常输出不得包含换行/堆栈: $out", out.contains("\n"))
        assertEquals("NullPointerException", LogRedactor.redactThrowable(NullPointerException()))
    }

    @Test
    fun redactTextMasksEntireAuthorizationValueForAnyScheme() {
        // 1.0.16 第六轮追加审计：Authorization 整段打码，不限 Bearer/Basic——Digest/自定义方案
        // （带逗号、空格、多个参数）也必须整值打码，不能只吃掉首个 token（"Digest" / "CustomScheme"）。
        val digestNonce = "digest-nonce-9811"
        val digestResponse = "digest-response-9812"
        val customSecret = "custom-scheme-secret-9813"
        val text = buildString {
            appendLine(
                "Authorization: Digest username=\"alice\", nonce=\"$digestNonce\", " +
                    "response=\"$digestResponse\"",
            )
            appendLine("proxy-authorization: CustomScheme realm=\"api\", key=\"$customSecret\"")
            appendLine("WARN retry Authorization: Negotiate abc123def456, extra=1")
            appendLine("X-Test: ok tail=visible")
        }
        val out = ConfigRedactor.redactText(text)
        listOf(digestNonce, digestResponse, customSecret, "abc123def456").forEach {
            assertFalse("Authorization 整段凭据不得漏出（$it）: $out", out.contains(it))
        }
        assertFalse("Digest 方案后面的参数不得残留: $out", out.contains("nonce="))
        assertFalse("自定义方案后面的参数不得残留: $out", out.contains("realm="))
        assertTrue("Authorization 头名保留、值整段打码: $out", out.contains("Authorization: ***"))
        assertTrue("Proxy-Authorization 也应整段打码: $out", out.contains("proxy-authorization: ***"))
        assertTrue("普通同行文本（非敏感头）不得被脱敏: $out", out.contains("X-Test: ok tail=visible"))
    }

    @Test
    fun redactTextMasksMultiWordSecretValuesEntirely() {
        // 1.0.16 第六轮追加审计：多词口令整段打码（不因空格截断），同时保留同行的普通文本。
        val phrase = "my secret pass phrase"
        val clientPhrase = "my client secret value"
        val passphrase = "the quick brown fox jumps"
        val text = buildString {
            appendLine("password: $phrase")
            appendLine("WARN upstream handshake failed password: $phrase")
            appendLine("clientSecret=$clientPhrase")
            appendLine("passphrase: $passphrase")
            appendLine("X-Test: ok tail=visible")
        }
        val out = ConfigRedactor.redactText(text)
        listOf(phrase, clientPhrase, passphrase, "pass phrase", "brown fox").forEach {
            assertFalse("多词口令不得因空格截断而漏出（$it）: $out", out.contains(it))
        }
        assertTrue("多词口令应整段打码: $out", out.contains("password: ***"))
        assertTrue("等号形式多词口令应整段打码: $out", out.contains("clientSecret=***"))
        assertTrue("passphrase 冒号形式应打码: $out", out.contains("passphrase: ***"))
        assertTrue("普通同行文本不得被脱敏: $out", out.contains("X-Test: ok tail=visible"))
        // 敏感多词口令之后若紧跟另一个 key=value 参数，该参数仍须保留（不能整行吞掉）。
        val mixed = "WARN password: $phrase retry=3 backoff=500ms token: $phrase next=ok"
        val mixedOut = ConfigRedactor.redactText(mixed)
        assertFalse("多词口令不得漏出: $mixedOut", mixedOut.contains(phrase))
        assertTrue("口令之后的正常参数不得打掉: $mixedOut", mixedOut.contains("retry=3 backoff=500ms"))
        assertTrue("口令之后的正常参数不得打掉: $mixedOut", mixedOut.contains("next=ok"))
    }

    @Test
    fun redactsAuthTokenClientSecretAndPassphraseKeys() {
        // 1.0.16 第六轮追加审计：authToken / clientSecret / passphrase 等键（含 camelCase）补脱敏。
        val json = """
            {
              "authToken": "AuthTokenJsonValue-9911",
              "clientSecret": "ClientSecretJsonValue-9912",
              "passphrase": "PassphraseJsonValue-9913",
              "client_secret": "ClientSecretSnakeValue-9914",
              "auth_token": "AuthTokenSnakeValue-9915"
            }
        """.trimIndent()
        val jsonOut = ConfigRedactor.redactJson(json)
        listOf(
            "AuthTokenJsonValue-9911",
            "ClientSecretJsonValue-9912",
            "PassphraseJsonValue-9913",
            "ClientSecretSnakeValue-9914",
            "AuthTokenSnakeValue-9915",
        ).forEach { assertFalse("JSON 键值不得漏出（$it）: $jsonOut", jsonOut.contains(it)) }

        val text = "WARN authToken=AuthTokenTextValue-9916 clientSecret=ClientSecretTextValue-9917 " +
            "passphrase=PassphraseTextValue-9918 key=KeptSecretValue-9919"
        val textOut = ConfigRedactor.redactText(text)
        listOf(
            "AuthTokenTextValue-9916",
            "ClientSecretTextValue-9917",
            "PassphraseTextValue-9918",
            "KeptSecretValue-9919",
        ).forEach { assertFalse("文本键值不得漏出（$it）: $textOut", textOut.contains(it)) }
        assertTrue(textOut.contains("authToken=***"))
        assertTrue(textOut.contains("passphrase=***"))
    }

    @Test
    fun redactsEscapedNestedJsonPasswordAndToken() {
        // 1.0.16 第六轮追加审计：转义嵌套 JSON（`"config":"{\"password\":\"x\"}"` 与 `{\"password\": \"x\"}`）。
        val nestedPassword = "nested-escaped-password-9921"
        val nestedToken = "nested-escaped-token-9922"
        val doc = """{"config":"{\"password\":\"$nestedPassword\",\"authToken\":\"$nestedToken\"}"}"""
        val textOut = ConfigRedactor.redactText(doc)
        assertFalse("转义嵌套 JSON 的 password 不得漏出: $textOut", textOut.contains(nestedPassword))
        assertFalse("转义嵌套 JSON 的 authToken 不得漏出: $textOut", textOut.contains(nestedToken))
        assertTrue("应保留转义键名并打码值: $textOut", textOut.contains("\\\"password\\\":\\\"***\\\""))
        // redactJson 也要处理字符串值里嵌套的 JSON（解析后递归脱敏）。
        val jsonOut = ConfigRedactor.redactJson(doc)
        assertFalse("redactJson 不得漏出嵌套 JSON 凭据: $jsonOut", jsonOut.contains(nestedPassword))
        assertFalse("redactJson 不得漏出嵌套 JSON 凭据: $jsonOut", jsonOut.contains(nestedToken))
        assertTrue("嵌套结构应保留: $jsonOut", jsonOut.contains("config"))

        // 非法 JSON 片段形态（带空格的转义键值）走文本规则兜底。
        val fragment = """payload {\"password\": \"$nestedPassword\", \"clientSecret\": \"$nestedToken\"} end"""
        val fragmentOut = ConfigRedactor.redactText(fragment)
        assertFalse("转义片段 password 不得漏出: $fragmentOut", fragmentOut.contains(nestedPassword))
        assertFalse("转义片段 clientSecret 不得漏出: $fragmentOut", fragmentOut.contains(nestedToken))
        assertTrue("转义片段后的普通文本保留: $fragmentOut", fragmentOut.contains("end"))
    }

    @Test
    fun redactTextMultiWordSecretStopsAtParamsAndLeavesNonSensitiveLinesIntact() {
        // 1.0.16 第七轮：核对「多词口令整段打码（值可吃到行尾）」的边界——
        // 只影响敏感键所在的赋值，不含敏感键的行（X-Test / 普通冒号文本 / 状态行）必须原样可读。
        val phrase = "my secret pass phrase"
        val plainLines = listOf(
            "X-Test: ok tail=visible",
            "INFO note: hello world tail=visible",
            "WARN reconnect: attempt 3 of 5 in 500ms",
            "INFO stage=handshake retries=3 status=ok",
        )
        val text = buildString {
            appendLine("password: $phrase")
            plainLines.forEach { appendLine(it) }
        }
        val out = ConfigRedactor.redactText(text)
        assertFalse("多词口令仍须整段打码: $out", out.contains(phrase))
        assertTrue("敏感键与打码值保留: $out", out.contains("password: ***"))
        plainLines.forEach { line ->
            assertTrue("非敏感行不得被误打码（$line）: $out", out.contains(line))
        }
        assertTrue("口令所在行的下一行不受影响: $out", out.contains("X-Test: ok tail=visible"))

        // 同一行：口令后紧跟另一个普通 key=value 参数时，在参数处停下（该参数保留，不能整行吞掉）。
        val paramTail = "WARN password: $phrase user=alice tail=visible"
        val paramOut = ConfigRedactor.redactText(paramTail)
        assertFalse("多词口令不得漏出: $paramOut", paramOut.contains(phrase))
        assertTrue("口令后的普通参数必须保留: $paramOut", paramOut.contains("user=alice tail=visible"))
        // 同一行：口令后是普通文本（非参数）→ 按「值到行尾」整段打码（可接受取舍，优先不漏凭据）。
        val plainTail = "WARN password: $phrase connection to api.example.com failed"
        val plainOut = ConfigRedactor.redactText(plainTail)
        assertFalse("多词口令后的普通文本与口令一起被打码（不漏凭据）: $plainOut", plainOut.contains("phrase"))
        assertTrue("敏感键名仍保留可读: $plainOut", plainOut.contains("password: ***"))
    }

    // ===== 1.0.16 第十四轮：restore token 不得进持久日志/导出 =====

    @Test
    fun redactTextMasksRestartAndRestoreTokenValuesInEveryShape() {
        val uuid = "0123456789abcdef0123456789abcdef"
        val token1 = "v2:1000000:1060000:$uuid"
        val token2 = "v2:2000000:2060000:fedcba9876543210"
        val token3 = "v2:3000000:3060000:0a1b2c3d4e5f6071"
        val token4 = "v2:4000000:4060000:9988776655443322"
        val text = listOf(
            "INFO auto-restore ACTION_START received target=xray generation=1764 restartToken=$token1",
            "WARN restart-token: $token2",
            "INFO restoreToken=\"$token3\" status=starting",
            "INFO pendingRestartToken=$token4 tail=visible",
            "INFO incoming=$token1 recorded=none request=none",
        ).joinToString("\n")
        val out = ConfigRedactor.redactText(text)
        listOf(token1, token2, token3, token4, uuid).forEach {
            assertFalse("restore token 明文不得漏出（$it）: $out", out.contains(it))
        }
        assertTrue("应保留键名并打码值: $out", out.contains("restartToken=***"))
        assertTrue("冒号形态也要打码: $out", out.contains("restart-token: ***"))
        assertTrue("引号形态保留引号只打码值: $out", out.contains("restoreToken=\"***\""))
        assertTrue("行尾普通字段保留: $out", out.contains("tail=visible"))
        assertTrue("generation 数字本身不是令牌，可保留: $out", out.contains("generation=1764"))
        assertTrue("任意键名下的令牌值也被识别并打码: $out", out.contains("[REDACTED-TOKEN]"))
        // 原始日志「incoming=<token> recorded=<token> request=<token>」形态：未知键名后跟明文令牌也要打码。
        val rawLog = "auto-restore ACTION_START rejected: reason=stale-generation " +
            "(incoming=$token1, recorded=$token2, request=$token1)"
        val rawOut = ConfigRedactor.redactText(rawLog)
        listOf(token1, token2).forEach {
            assertFalse("原始日志形态不得漏出令牌（$it）: $rawOut", rawOut.contains(it))
        }
        // 日志出口二次脱敏幂等且仍不含明文。
        val again = LogRedactor.redact(out)
        listOf(token1, token2, token3, token4, uuid).forEach {
            assertFalse("二次脱敏不得漏出（$it）: $again", again.contains(it))
        }
    }

    @Test
    fun redactJsonMasksRestartTokenKeys() {
        val json = """{"restartToken":"v2:1000000:1060000:aabbccdd11223344","restoreToken":"v2:2000000:2060000:5566778899aabbcc","pendingRestartToken":"v2:3000000:3060000:0011223344556677"}"""
        val out = ConfigRedactor.redactJson(json)
        listOf("aabbccdd11223344", "5566778899aabbcc", "0011223344556677").forEach {
            assertFalse("JSON 里的 restore/restart token 不得漏出（$it）: $out", out.contains(it))
        }
        val parsed = AppJson.parseToJsonElement(out).jsonObject
        assertEquals("***", parsed["restartToken"]!!.jsonPrimitive.content)
        assertEquals("***", parsed["restoreToken"]!!.jsonPrimitive.content)
        assertEquals("***", parsed["pendingRestartToken"]!!.jsonPrimitive.content)
    }

    @Test
    fun patternCompileFailureDegradesToMaskInsteadOfCrashingOrLeaking() {
        // 1.0.17：模拟 Android ICU 拒绝某条模式——脱敏器必须降级为整段打码并记录错误，绝不抛异常/漏明文。
        val failing = ConfigRedactorPatterns { pattern ->
            throw java.util.regex.PatternSyntaxException("simulated ICU rejection", pattern, 0)
        }
        assertTrue("编译失败必须记录错误", failing.patternErrors.isNotEmpty())
        val out = ConfigRedactor.redactTextWithPatterns(failing, "password: s3cr3t-token token=abc123 Bearer xyz")
        assertEquals(ConfigRedactor.DEGRADED_MASK, out)
        assertFalse("降级输出不得泄漏明文", out.contains("s3cr3t"))
        assertFalse("降级输出不得泄漏 token", out.contains("abc123"))
    }

    @Test
    fun productionPatternsCompileWithoutErrorsOnJvm() {
        assertTrue("生产模式应全部编译成功: ${ConfigRedactor.patternErrors()}", ConfigRedactor.patternErrors().isEmpty())
        val out = ConfigRedactor.redactText("authentication: [\"u:p@ss\"] password: s3cr3t tail=visible")
        assertFalse(out.contains("p@ss"))
        assertFalse(out.contains("s3cr3t"))
        assertTrue(out.contains("tail=visible"))
    }
}
