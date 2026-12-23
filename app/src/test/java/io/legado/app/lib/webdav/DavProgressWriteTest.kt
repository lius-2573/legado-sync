package io.legado.app.lib.webdav

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DavProgressWriteTest {
    private val path = "/dav/bookProgress/书名+作者.json"
    private val target = "https://dav.jianguoyun.com$path".toHttpUrl()
    private val old = WebDav.Version("{\"page\":1}", null, null)
    private val token = "7a51d3e8"
    private val xml = """<d:multistatus xmlns:d="DAV:"><d:response>
        <d:href>${target.encodedPath}</d:href>
        <d:propstat><d:prop><d:getetag>$token</d:getetag></d:prop>
        <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
        </d:response></d:multistatus>"""
    private val requests = mutableListOf<Request>()
    private val methods get() = requests.map { it.method }
    private var properties = xml
    private var remote = old.json
    private var getCode = 200
    private var putCode = 204
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val (code, body) = when (request.method) {
            "PROPFIND" -> 207 to properties
            "GET" -> getCode to remote
            "PUT" -> putCode to ""
            else -> 405 to ""
        }
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test")
            .body(body.toResponseBody()).build()
    }.build()

    private fun write(version: WebDav.Version? = old, checkCurrent: () -> Unit = {}) = runBlocking {
        client.putProgress(target, "{\"page\":2}", version, checkCurrent)
    }

    @Test fun bareHeaderAndNewFileNeedNoProbeAndNeverRetryAnUnconditionalPut() {
        write(null)
        assertEquals("*", requests.single().header("If-None-Match"))
        putCode = 412
        val error = assertThrows(DavHttpFailure::class.java) { write(old.copy(etag = token)) }
        assertEquals(412, error.code)
        assertEquals(listOf("PUT", "PUT"), methods)
        assertEquals(token, requests.last().header("If-Match"))
    }

    @Test fun missingHeaderUsesOnlyVerifiedPropertiesOfTheSameFile() {
        write()
        assertEquals(listOf("PROPFIND", "GET", "PUT"), methods)
        assertEquals("0", requests.first().header("Depth"))
        assertEquals("identity", requests[1].header("Accept-Encoding"))
        requests.drop(1).forEach { assertEquals(token, it.header("If-Match")) }
    }

    @Test fun defaultNamespaceAndDateOnlyAreSupported() {
        val date = "Wed, 21 Oct 2015 07:28:00 GMT"
        properties = xml.replace("xmlns:d", "xmlns").replace("d:", "")
            .replace("getetag", "getlastmodified").replace(token, date)
        write()
        assertEquals(listOf("PROPFIND", "GET", "PUT"), methods)
        requests.drop(1).forEach { assertEquals(date, it.header("If-Unmodified-Since")) }
    }

    @Test fun unrelatedFailedOrInvalidPropertiesCannotAuthorizePut() {
        for (bad in listOf(xml.replace(target.encodedPath, "/dav/other"), xml.replace("200 OK", "404 Not Found"),
            xml.replace("DAV:", "other:"), xml.replace(token, "*"), xml.replace(token, "W/\"weak\""), "<html/>")) {
            requests.clear()
            properties = bad
            assertThrows(IllegalStateException::class.java) { write() }
            assertEquals(listOf("PROPFIND"), methods)
        }
    }

    @Test fun interveningCloudChangeDeletionOrLocalEditCancelsWrite() {
        for (code in listOf(200, 404, 412)) {
            requests.clear()
            getCode = code
            remote = "{\"page\":3}"
            assertThrows(IllegalStateException::class.java) { write() }
            assertEquals(listOf("PROPFIND", "GET"), methods)
        }
        requests.clear()
        getCode = 200
        remote = old.json
        assertThrows(IllegalStateException::class.java) { write { error("stale local snapshot") } }
        assertEquals(listOf("PROPFIND", "GET"), methods)
    }
}
