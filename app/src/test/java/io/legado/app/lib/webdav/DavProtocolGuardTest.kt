package io.legado.app.lib.webdav

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class DavProtocolGuardTest {
    private val gmt = "Wed, 21 Oct 2015 07:28:00 GMT"

    @Test fun sameInstantAcrossServerOffsets() {
        val expected = Instant.parse("2015-10-21T07:28:00Z").toEpochMilli()
        for (date in listOf(gmt, "Wed, 21 Oct 2015 15:28:00 +0800", "Tue, 20 Oct 2015 23:28:00 -0800")) {
            assertEquals(expected, DavProtocol.modifiedMillis(date))
        }
        assertNull(DavProtocol.modifiedMillis(null))
        assertNull(DavProtocol.modifiedMillis("not a date"))
        assertNull(DavProtocol.modifiedMillis("Wed, 21 Oct 2015 07:28:00"))
    }

    @Test fun existingFileNeedsARealVersion() {
        assertEquals("If-None-Match" to "*", DavProtocol.writeCondition(false, null, null))
        assertEquals("If-Match" to "\"abc\"", DavProtocol.writeCondition(true, "\"abc\"", gmt))
        assertEquals("If-Unmodified-Since" to gmt, DavProtocol.writeCondition(true, "W/\"abc\"", gmt))
        for (value in listOf(null, "", "*", "W/\"weak\"", "\"a\", \"b\"", "invalid")) {
            assertTrue(runCatching { DavProtocol.writeCondition(true, value, "bad date") }.isFailure)
        }
    }

    @Test fun nutstoreAcceptsOneBareWriteTokenOnlyOnItsOwnEndpoint() {
        val target = "https://dav.jianguoyun.com/dav/bookProgress/book.json".toHttpUrl()
        val token = "a13f87c4-2"
        assertEquals("If-Match" to token, DavProtocol.writeCondition(true, token, null, target))
        assertNull(DavProtocol.strongETag(token))
        for (url in listOf("https://dav.jianguoyun.com.example.org/dav/", "http://dav.jianguoyun.com/dav/",
            "https://dav.jianguoyun.com:8443/dav/", "https://example.org/dav/")) {
            assertTrue(runCatching { DavProtocol.writeCondition(true, token, null, url.toHttpUrl()) }.isFailure)
        }
        for (bad in listOf(null, "", "*", "a*b", "W/\"weak\"", "w/bare", "a,b", "a b", "\"a\", \"b\"", "a\r\nb")) {
            assertTrue(runCatching { DavProtocol.writeCondition(true, bad, null, target) }.isFailure)
            assertEquals("If-Unmodified-Since" to gmt, DavProtocol.writeCondition(true, bad, gmt, target))
        }
    }

    @Test fun cachedBodyBelongsToOneSessionAndExactPath() {
        val cache = DavVersionCache<String>()
        val auth = Any()
        cache.store("a", cache.snapshot(auth, "a"), "v1")
        assertEquals("v1", cache.snapshot(auth, "a").value)
        assertNull(cache.snapshot(auth, "b").value)
        val old = cache.snapshot(auth, "a")
        val second = Any()
        assertNull(cache.snapshot(second, "a").value)
        cache.store("a", old, "late")
        assertNull(cache.snapshot(second, "a").value)
    }

    @Test fun putInvalidatesInFlightGetAndCacheIsBounded() {
        val cache = DavVersionCache<String>(2)
        val auth = Any()
        for (key in listOf("a", "b", "c")) cache.store(key, cache.snapshot(auth, key), key)
        assertNull(cache.snapshot(auth, "a").value)
        val beforePut = cache.snapshot(auth, "b")
        assertTrue(cache.isCurrent(auth, "b", beforePut))
        cache.invalidate(auth, "b")
        assertTrue(!cache.isCurrent(auth, "b", beforePut))
        cache.store("b", beforePut, "late")
        assertNull(cache.snapshot(auth, "b").value)
        assertEquals("c", cache.snapshot(auth, "c").value)
    }
}
