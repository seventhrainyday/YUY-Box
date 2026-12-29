package com.yuybox.core.backup

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 全部请求都发往本地 MockWebServer（localhost）；地址/凭据均为假数据。
 * 不向任何真实网络主机发送请求。
 *
 * 注：MockWebServer 5.x 的 close() 会等待其内部任务队列空闲（最多 5 秒）。测试必须
 * 复用并在 @After 中释放自己的 OkHttpClient 连接池，否则 ARM64 等慢环境下
 * 残留的 keep-alive 连接会让 teardown 抛 "Gave up waiting for queue to shut down"。
 */
class WebDavClientTest {

    private lateinit var server: FakeWebDavServer
    private lateinit var http: OkHttpClient

    @Before
    fun setUp() {
        // 测试服务器使用自签名证书（仅测试用假证书），客户端需信任它；连接池设为 0 以快速释放。
        val trustAll = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<java.security.cert.X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val sslContext = javax.net.ssl.SSLContext.getInstance("TLS")
        sslContext.init(null, arrayOf<javax.net.ssl.TrustManager>(trustAll), null)
        http = OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectionPool(ConnectionPool(0, 1, TimeUnit.MILLISECONDS))
            .build()
        server = FakeWebDavServer()
        server.start()
    }

    @After
    fun tearDown() {
        // 先让客户端断开所有连接，再关闭 MockWebServer，避免其任务队列等待超时。
        http.connectionPool.evictAll()
        http.dispatcher.executorService.shutdown()
        server.shutdown()
    }

    @Test
    fun testConnectionSucceedsWithPropfindDepthZero() {
        server.enqueue(FakeResponse().setResponseCode(207).setBody("<d:multistatus xmlns:d=\"DAV:\"/>"))

        val result = client().testConnection()

        assertTrue(result.ok)
        assertEquals(207, result.httpCode)
        val request = takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("/remote.php/dav/files/tester/", request.path)
        assertEquals("0", request.getHeader("Depth"))
        assertBasicAuth(request)
        assertTrue(request.body.readUtf8().contains("propfind"))
    }

    @Test
    fun testConnectionMapsAuthFailures() {
        server.enqueue(FakeResponse().setResponseCode(401))
        server.enqueue(FakeResponse().setResponseCode(403))

        val unauthorized = client().testConnection()
        assertFalse(unauthorized.ok)
        assertEquals(401, unauthorized.httpCode)
        assertTrue(unauthorized.message.contains("AUTH_FAILED"))
        takeRequest()

        val forbidden = client().testConnection()
        assertFalse(forbidden.ok)
        assertEquals(403, forbidden.httpCode)
        assertTrue(forbidden.message.contains("AUTH_FAILED"))
        takeRequest()
    }

    @Test
    fun testConnectionReportsMissingDirectoryFor404() {
        server.enqueue(FakeResponse().setResponseCode(404))

        val result = client().testConnection()

        assertFalse(result.ok)
        assertEquals(404, result.httpCode)
        assertTrue(result.message.contains("NOT_FOUND"))
        // 测试连接不得创建目录。
        assertEquals(1, server.requestCount)
        assertEquals("PROPFIND", takeRequest().method)
    }

    @Test
    fun testConnectionReportsUnexpectedHttpStatus() {
        server.enqueue(FakeResponse().setResponseCode(500))

        val result = client().testConnection()

        assertFalse(result.ok)
        assertEquals(500, result.httpCode)
        assertTrue(result.message.contains("HTTP_ERROR"))
        takeRequest()
    }

    @Test
    fun testConnectionDoesNotSendAuthWithoutUsername() {
        server.enqueue(FakeResponse().setResponseCode(200))

        val result = client(username = "", password = "").testConnection()

        assertTrue(result.ok)
        val request = takeRequest()
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun uploadCreatesParentDirectoryAndPutsFile() {
        val content = """{"format":"yuybox-backup"}"""
        server.enqueue(FakeResponse().setResponseCode(201))
        server.enqueue(
            FakeResponse()
                .setResponseCode(201)
                .addHeader("ETag", "\"fake-etag-1\""),
        )

        val result = client().upload(content)

        assertTrue(result.ok)
        assertEquals(201, result.httpCode)
        assertEquals("\"fake-etag-1\"", result.etag)

        val mkcol = takeRequest()
        assertEquals("MKCOL", mkcol.method)
        assertEquals("/remote.php/dav/files/tester/YUY-Box/", mkcol.path)
        assertBasicAuth(mkcol)

        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/remote.php/dav/files/tester/YUY-Box/backup.json", put.path)
        assertEquals(content, put.body.readUtf8())
        assertNull(put.getHeader("If-Match"))
        assertBasicAuth(put)
        val contentType = put.getHeader("Content-Type")
        assertTrue(contentType != null && contentType.startsWith("application/json"))
    }

    @Test
    fun uploadCreatesNestedDirectoriesAndIgnoresExisting405() {
        server.enqueue(FakeResponse().setResponseCode(405))
        server.enqueue(FakeResponse().setResponseCode(201))
        server.enqueue(FakeResponse().setResponseCode(405))
        server.enqueue(FakeResponse().setResponseCode(201))

        val result = client(remotePath = "/a/b/c/backup.json").upload("{}")

        assertTrue(result.ok)
        val first = takeRequest()
        assertEquals("MKCOL", first.method)
        assertEquals("/remote.php/dav/files/tester/a/", first.path)

        val second = takeRequest()
        assertEquals("MKCOL", second.method)
        assertEquals("/remote.php/dav/files/tester/a/b/", second.path)

        val third = takeRequest()
        assertEquals("MKCOL", third.method)
        assertEquals("/remote.php/dav/files/tester/a/b/c/", third.path)

        val put = takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/remote.php/dav/files/tester/a/b/c/backup.json", put.path)
    }

    @Test
    fun uploadPercentEncodesRemotePathSegments() {
        server.enqueue(FakeResponse().setResponseCode(201))
        server.enqueue(FakeResponse().setResponseCode(201))

        val result = client(remotePath = "/备份 目录/back up.json").upload("{}")

        assertTrue(result.ok)
        val mkcol = takeRequest()
        assertEquals(
            "/remote.php/dav/files/tester/%E5%A4%87%E4%BB%BD%20%E7%9B%AE%E5%BD%95/",
            mkcol.path,
        )
        val put = takeRequest()
        assertEquals(
            "/remote.php/dav/files/tester/%E5%A4%87%E4%BB%BD%20%E7%9B%AE%E5%BD%95/back%20up.json",
            put.path,
        )
    }

    @Test
    fun baseUrlWithoutTrailingSlashStillJoinsCleanly() {
        server.enqueue(FakeResponse().setResponseCode(201))
        server.enqueue(FakeResponse().setResponseCode(201))
        val noSlashClient = WebDavClient(
            WebDavConfig(
                baseUrl = server.url("/remote.php/dav/files/tester").toString(),
                username = "tester",
                password = "test-password",
                remotePath = "YUY-Box/backup.json",
            ),
            http,
        )

        assertTrue(noSlashClient.upload("{}").ok)
        assertEquals("/remote.php/dav/files/tester/YUY-Box/", takeRequest().path)
        assertEquals("/remote.php/dav/files/tester/YUY-Box/backup.json", takeRequest().path)
    }

    @Test
    fun uploadMapsAuthenticationFailure() {
        server.enqueue(FakeResponse().setResponseCode(401))

        val error = assertThrows(WebDavException::class.java) {
            client(remotePath = "/backup.json").upload("{}")
        }

        assertEquals("AUTH_FAILED", error.code)
        assertEquals(401, error.httpCode ?: -1)
        assertEquals("PUT", takeRequest().method)
    }

    @Test
    fun uploadThrowsMkcolFailedWhenDirectoryCreationFails() {
        server.enqueue(FakeResponse().setResponseCode(500))

        val error = assertThrows(WebDavException::class.java) {
            client(remotePath = "/newdir/backup.json").upload("{}")
        }

        assertEquals("MKCOL_FAILED", error.code)
        assertEquals(500, error.httpCode ?: -1)
        assertEquals("MKCOL", takeRequest().method)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun uploadMapsMkcolAuthenticationFailure() {
        server.enqueue(FakeResponse().setResponseCode(401))

        val error = assertThrows(WebDavException::class.java) {
            client(remotePath = "/newdir/backup.json").upload("{}")
        }

        assertEquals("AUTH_FAILED", error.code)
        assertEquals(401, error.httpCode ?: -1)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun uploadSendsIfMatchAndPassesThroughNewEtag() {
        server.enqueue(
            FakeResponse()
                .setResponseCode(204)
                .addHeader("ETag", "\"new-etag\""),
        )

        val result = client(remotePath = "/backup.json").upload("{}", etag = "\"old-etag\"")

        assertTrue(result.ok)
        assertEquals(204, result.httpCode)
        assertEquals("\"new-etag\"", result.etag)
        val request = takeRequest()
        assertEquals("PUT", request.method)
        assertEquals("\"old-etag\"", request.getHeader("If-Match"))
    }

    @Test
    fun uploadMapsPreconditionFailure() {
        server.enqueue(FakeResponse().setResponseCode(412))

        val error = assertThrows(WebDavException::class.java) {
            client(remotePath = "/backup.json").upload("{}", etag = "\"old-etag\"")
        }

        assertEquals("PRECONDITION_FAILED", error.code)
        assertEquals(412, error.httpCode ?: -1)
        assertEquals("PUT", takeRequest().method)
    }

    @Test
    fun uploadMapsServerFailure() {
        server.enqueue(FakeResponse().setResponseCode(500))

        val error = assertThrows(WebDavException::class.java) {
            client(remotePath = "/backup.json").upload("{}")
        }

        assertEquals("UPLOAD_FAILED", error.code)
        assertEquals(500, error.httpCode ?: -1)
        assertEquals("PUT", takeRequest().method)
    }

    @Test
    fun uploadDoesNotSendAuthWithoutUsername() {
        server.enqueue(FakeResponse().setResponseCode(204))

        val result = client(username = "", password = "", remotePath = "/backup.json").upload("{}")

        assertTrue(result.ok)
        val request = takeRequest()
        assertEquals("PUT", request.method)
        assertNull(request.getHeader("Authorization"))
    }

    @Test
    fun downloadReturnsContentAndMetadata() {
        val content = """{"format":"yuybox-backup","version":1}"""
        server.enqueue(
            FakeResponse()
                .setResponseCode(200)
                .setBody(content)
                .addHeader("ETag", "\"remote-etag\"")
                .addHeader("Last-Modified", "Wed, 21 Oct 2015 07:28:00 GMT"),
        )

        val download = client().download()
        assertNotNull(download)
        val received = download!!
        assertEquals(content, received.content)
        assertEquals("\"remote-etag\"", received.etag)
        assertEquals("Wed, 21 Oct 2015 07:28:00 GMT", received.lastModified)

        val request = takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/remote.php/dav/files/tester/YUY-Box/backup.json", request.path)
        assertBasicAuth(request)
    }

    @Test
    fun downloadReturnsNullOn404() {
        server.enqueue(FakeResponse().setResponseCode(404))

        assertNull(client().download())
        assertEquals("GET", takeRequest().method)
    }

    @Test
    fun downloadMapsAuthenticationAndServerFailures() {
        server.enqueue(FakeResponse().setResponseCode(401))
        val authError = assertThrows(WebDavException::class.java) { client().download() }
        assertEquals("AUTH_FAILED", authError.code)
        assertEquals(401, authError.httpCode ?: -1)
        takeRequest()

        server.enqueue(FakeResponse().setResponseCode(500))
        val serverError = assertThrows(WebDavException::class.java) { client().download() }
        assertEquals("DOWNLOAD_FAILED", serverError.code)
        assertEquals(500, serverError.httpCode ?: -1)
        takeRequest()
    }

    @Test
    fun listBackupsParsesEntriesAndSkipsDirectoryItself() {
        val xml = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:multistatus xmlns:d="DAV:">
              <d:response>
                <d:href>/remote.php/dav/files/tester/YUY-Box/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:displayname>YUY-Box</d:displayname></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/tester/YUY-Box/2026%E5%B9%B4.json</d:href>
                <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>123</d:getcontentlength><d:getlastmodified>Tue, 01 Jan 2026 00:00:00 GMT</d:getlastmodified></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/tester/YUY-Box/sub/</d:href>
                <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response>
                <d:href>/remote.php/dav/files/tester/YUY-Box/a%20b.json</d:href>
                <d:propstat><d:prop><d:displayname>A B backup</d:displayname><d:getcontentlength>5</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
            </d:multistatus>
        """.trimIndent()
        server.enqueue(FakeResponse().setResponseCode(207).setBody(xml))

        val entries = client().listBackups()

        assertEquals(3, entries.size)
        assertEquals(listOf("2026年.json", "A B backup", "sub"), entries.map { it.displayName })

        val decodedNameEntry = entries[0]
        assertEquals("2026年.json", decodedNameEntry.displayName)
        assertEquals(123L, decodedNameEntry.contentLength ?: -1L)
        assertEquals("Tue, 01 Jan 2026 00:00:00 GMT", decodedNameEntry.lastModified)
        assertFalse(decodedNameEntry.isCollection)

        val folder = entries[2]
        assertTrue(folder.isCollection)
        assertNull(folder.contentLength)
        assertEquals("sub", folder.displayName)

        val request = takeRequest()
        assertEquals("PROPFIND", request.method)
        assertEquals("/remote.php/dav/files/tester/YUY-Box/", request.path)
        assertEquals("1", request.getHeader("Depth"))
    }

    @Test
    fun listBackupsReturnsEmptyListOn404() {
        server.enqueue(FakeResponse().setResponseCode(404))

        assertTrue(client().listBackups().isEmpty())
        takeRequest()
    }

    @Test
    fun invalidConfigurationIsRejectedBeforeAnyRequest() {
        val invalidScheme = assertThrows(WebDavException::class.java) {
            WebDavClient(
                WebDavConfig(
                    baseUrl = "ftp://dav.example.com/",
                    username = "tester",
                    password = "test-password",
                ),
                http,
            )
        }
        assertEquals("INVALID_BASE_URL", invalidScheme.code)

        val invalidUrl = assertThrows(WebDavException::class.java) {
            WebDavClient(
                WebDavConfig(
                    baseUrl = "not a url",
                    username = "tester",
                    password = "test-password",
                ),
                http,
            )
        }
        assertEquals("INVALID_BASE_URL", invalidUrl.code)

        val invalidRemotePath = assertThrows(WebDavException::class.java) {
            client(remotePath = "")
        }
        assertEquals("INVALID_REMOTE_PATH", invalidRemotePath.code)

        val directoryRemotePath = assertThrows(WebDavException::class.java) {
            client(remotePath = "/YUY-Box/")
        }
        assertEquals("INVALID_REMOTE_PATH", directoryRemotePath.code)

        val traversal = assertThrows(WebDavException::class.java) {
            client(remotePath = "/../backup.json")
        }
        assertEquals("INVALID_REMOTE_PATH", traversal.code)

        // 合法的 https 假地址仅构造、不发请求。
        val valid = WebDavClient(
            WebDavConfig(
                baseUrl = "https://dav.example.com/remote.php/dav/files/tester/",
                username = "tester",
                password = "test-password",
            ),
            http,
        )
        assertNotNull(valid)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun plainHttpRefusesToSendBasicCredentials() {
        val client = WebDavClient(
            WebDavConfig(
                baseUrl = "http://127.0.0.1:${server.port}/remote.php/dav/files/tester/",
                username = "tester",
                password = "test-password",
            ),
            http,
        )
        val result = client.testConnection()
        assertFalse(result.ok)
        assertEquals(0, result.httpCode)
        assertTrue(result.message.startsWith("INSECURE_BASIC_AUTH"))
        // 绝不能发出任何明文凭据请求
        assertEquals(0, server.requestCount)
    }

    @Test
    fun anonymousHttpRejectedBeforeAnyNetworkOperation() {
        val config = WebDavConfig("http://127.0.0.1:${server.port}/", "", "")
        val client = WebDavClient(config, http)
        val probe = client.testConnection()
        assertFalse(probe.ok)
        assertEquals(0, probe.httpCode)
        assertTrue(probe.message.startsWith("INSECURE_HTTP:"))
        assertEquals("INSECURE_HTTP", assertThrows(WebDavException::class.java) { client.download() }.code)
        assertEquals("INSECURE_HTTP", assertThrows(WebDavException::class.java) { client.listBackups() }.code)
        for (path in listOf("/backup.json", "/dir/backup.json")) {
            val error = assertThrows(WebDavException::class.java) {
                WebDavClient(config.copy(remotePath = path), http).upload("private backup")
            }
            assertEquals("INSECURE_HTTP", error.code)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun refusesDowngradeEvenWithRedirectsEnabledOnInjectedClient() {
        val target = "http://127.0.0.1:${server.port}/downgrade"
        val client = client(remotePath = "/backup.json")
        assertTrue(http.followRedirects && http.followSslRedirects)
        server.enqueue(FakeResponse().setResponseCode(302).addHeader("Location", target))
        val probe = client.testConnection()
        assertFalse(probe.ok)
        assertEquals(302, probe.httpCode)
        server.enqueue(FakeResponse().setResponseCode(307).addHeader("Location", target))
        val upload = assertThrows(WebDavException::class.java) { client.upload("private backup") }
        assertEquals(307, upload.httpCode ?: -1)
        server.enqueue(FakeResponse().setResponseCode(308).addHeader("Location", target))
        val download = assertThrows(WebDavException::class.java) { client.download() }
        assertEquals(308, download.httpCode ?: -1)
        assertEquals(3, server.requestCount)
        assertEquals(listOf("PROPFIND", "PUT", "GET"), List(3) { takeRequest().method })
    }

    // ---- helpers ----

    private fun baseUrl(): String = server.url("/remote.php/dav/files/tester/").toString()

    private fun client(
        remotePath: String = "/YUY-Box/backup.json",
        username: String = "tester",
        password: String = "test-password",
    ): WebDavClient = WebDavClient(
        WebDavConfig(
            baseUrl = baseUrl(),
            username = username,
            password = password,
            remotePath = remotePath,
        ),
        http,
    )

    private fun takeRequest(): RecordedHttpRequest = server.takeRequest()

    private fun assertBasicAuth(request: RecordedHttpRequest) {
        val expected = "Basic " + Base64.getEncoder()
            .encodeToString("tester:test-password".toByteArray(Charsets.UTF_8))
        assertEquals(expected, request.getHeader("Authorization"))
    }
}
