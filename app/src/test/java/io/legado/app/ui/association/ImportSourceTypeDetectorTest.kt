package io.legado.app.ui.association

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

class ImportSourceTypeDetectorTest {

    @Test
    fun detectBookSourceSingleAndArray() {
        val single = """{"bookSourceUrl":"https://book.example.com","bookSourceName":"测试书源"}"""
        val array = """[
            {"bookSourceUrl":"https://book1.example.com","bookSourceName":"书源1"},
            {"bookSourceUrl":"https://book2.example.com","bookSourceName":"书源2"}
        ]"""

        val r1 = ImportSourceTypeDetector.detect(single)
        assertEquals(ImportSourceType.BOOK_SOURCE, r1.detectedType)
        assertEquals(1, r1.count)

        val r2 = ImportSourceTypeDetector.detect(array)
        assertEquals(ImportSourceType.BOOK_SOURCE, r2.detectedType)
        assertEquals(2, r2.count)
    }

    @Test
    fun detectRssSourceSingleAndArrayWithBomAndStream() {
        val singleWithBom = "\uFEFF  {\"sourceUrl\":\"https://rss.example.com\",\"sourceName\":\"测试订阅\"}"
        val r1 = ImportSourceTypeDetector.detect(singleWithBom)
        assertEquals(ImportSourceType.RSS_SOURCE, r1.detectedType)
        assertEquals(1, r1.count)

        val bytesWithBom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            """[
                {"sourceUrl":"https://rss1.example.com","sourceName":"订阅1"},
                {"sourceUrl":"https://rss2.example.com","sourceName":"订阅2"}
            ]""".toByteArray(Charsets.UTF_8)
        val r2 = ImportSourceTypeDetector.detect(ByteArrayInputStream(bytesWithBom))
        assertEquals(ImportSourceType.RSS_SOURCE, r2.detectedType)
        assertEquals(2, r2.count)
    }

    @Test
    fun detectDoesNotFallForSubstringTraps() {
        val rssMentioningBookSourceUrl = """[
            {
                "sourceUrl": "https://rss.example.com",
                "sourceName": "教程订阅",
                "sourceComment": "注意不要与 bookSourceUrl 混淆"
            }
        ]"""
        val bookMentioningSourceUrl = """[
            {
                "bookSourceUrl": "https://book.example.com",
                "bookSourceName": "测试书源",
                "bookSourceComment": "js 里用到了 sourceUrl 变量"
            }
        ]"""

        assertEquals(
            ImportSourceType.RSS_SOURCE,
            ImportSourceTypeDetector.detect(rssMentioningBookSourceUrl).detectedType
        )
        assertEquals(
            ImportSourceType.BOOK_SOURCE,
            ImportSourceTypeDetector.detect(bookMentioningSourceUrl).detectedType
        )
    }

    @Test
    fun detectSourceUrlsWrapper() {
        val wrapper = """{"sourceUrls":["https://a.example/s1.json","https://b.example/s2.json"]}"""
        val result = ImportSourceTypeDetector.detect(wrapper)
        assertEquals(ImportSourceType.SOURCE_URLS, result.detectedType)
        assertEquals(listOf("https://a.example/s1.json", "https://b.example/s2.json"), result.sourceUrls)
    }

    @Test
    fun resolveMismatchExpectBookFoundRssAndNoPingPongLoop() {
        val rssJson = """[
            {"sourceUrl":"https://rss1.example.com","sourceName":"订阅1"},
            {"sourceUrl":"https://rss2.example.com","sourceName":"订阅2"}
        ]"""
        val detection = ImportSourceTypeDetector.detect(rssJson)
        val mismatch = ImportSourceTypeDetector.resolveMismatch(
            detection,
            ImportSourceType.BOOK_SOURCE,
            "file:///cache/import_source_switch_cache.json"
        )
        assertNotNull(mismatch)
        assertEquals(ImportSourceType.BOOK_SOURCE, mismatch!!.expectedType)
        assertEquals(ImportSourceType.RSS_SOURCE, mismatch.detectedType)
        assertEquals(2, mismatch.detectedCount)
        assertEquals("file:///cache/import_source_switch_cache.json", mismatch.switchSource)

        // Switched side sees matching type -> no mismatch loop.
        assertNull(
            ImportSourceTypeDetector.resolveMismatch(
                detection,
                ImportSourceType.RSS_SOURCE,
                mismatch.switchSource
            )
        )
    }

    @Test
    fun resolveMismatchExpectRssFoundBookAndNoPingPongLoop() {
        val bookJson = """{"bookSourceUrl":"https://book.example.com","bookSourceName":"书源1"}"""
        val detection = ImportSourceTypeDetector.detect(bookJson)
        val mismatch = ImportSourceTypeDetector.resolveMismatch(
            detection,
            ImportSourceType.RSS_SOURCE,
            bookJson
        )
        assertNotNull(mismatch)
        assertEquals(ImportSourceType.RSS_SOURCE, mismatch!!.expectedType)
        assertEquals(ImportSourceType.BOOK_SOURCE, mismatch.detectedType)
        assertEquals(1, mismatch.detectedCount)

        assertNull(
            ImportSourceTypeDetector.resolveMismatch(
                detection,
                ImportSourceType.BOOK_SOURCE,
                mismatch.switchSource
            )
        )
    }

    @Test
    fun mixedAndIncompletePayloadsAreExplicitlyRejectedAsMixed() {
        val mixedArray = """[
            {"bookSourceUrl":"https://book.example.com","bookSourceName":"书源"},
            {"sourceUrl":"https://rss.example.com","sourceName":"订阅源"}
        ]"""
        val hybridItem = """{
            "bookSourceUrl":"https://a.example.com",
            "sourceUrl":"https://b.example.com"
        }"""
        val partialInvalidArray = """[
            {"bookSourceUrl":"https://book.example.com","bookSourceName":"书源"},
            {"bookSourceUrl":"","bookSourceName":"空项"}
        ]"""
        val nonObjectMixed = """[
            {"sourceUrl":"https://rss.example.com"},
            "invalid"
        ]"""

        for (sample in listOf(mixedArray, hybridItem, partialInvalidArray, nonObjectMixed)) {
            val result = ImportSourceTypeDetector.detect(sample)
            assertEquals(ImportSourceType.MIXED, result.detectedType)
            assertNull(ImportSourceTypeDetector.resolveMismatch(result, ImportSourceType.BOOK_SOURCE, sample))
            assertNull(ImportSourceTypeDetector.resolveMismatch(result, ImportSourceType.RSS_SOURCE, sample))
        }
    }

    @Test
    fun otherFormatsAndInvalidJsonRemainUnknown() {
        val samples = listOf(
            """[{"name":"替换","pattern":"foo","replacement":"bar"}]""",
            """[{"themeName":"深色主题","primaryColor":"#000000"}]""",
            """[{"name":"词典","urlRule":"https://dict","showRule":"div"}]""",
            """[{"name":"TTS","url":"https://tts.example.com"}]""",
            """[{"bookSourceUrl":"","sourceUrl":"   "}]""",
            "[]",
            "{}",
            "<html><body>404 Not Found</body></html>",
            """{"bookSourceUrl":"https://a.com"} trailing"""
        )

        for (sample in samples) {
            val result = ImportSourceTypeDetector.detect(sample)
            assertEquals(sample, ImportSourceType.UNKNOWN, result.detectedType)
            assertNull(ImportSourceTypeDetector.resolveMismatch(result, ImportSourceType.BOOK_SOURCE, sample))
            assertNull(ImportSourceTypeDetector.resolveMismatch(result, ImportSourceType.RSS_SOURCE, sample))
        }
    }

    @Test
    fun realDefaultDataAssetsClassification() {
        val assetsDir = File("src/main/assets/defaultData").takeIf { it.exists() }
            ?: File("app/src/main/assets/defaultData")
        assertTrue(assetsDir.isDirectory)

        val rssFile = File(assetsDir, "rssSources.json")
        if (rssFile.exists()) {
            val res = rssFile.inputStream().use { ImportSourceTypeDetector.detect(it) }
            assertEquals(ImportSourceType.RSS_SOURCE, res.detectedType)
            assertNotNull(ImportSourceTypeDetector.resolveMismatch(res, ImportSourceType.BOOK_SOURCE, "uri"))
            assertNull(ImportSourceTypeDetector.resolveMismatch(res, ImportSourceType.RSS_SOURCE, "uri"))
        }

        val bookFile = File(assetsDir, "bookSources.json")
        if (bookFile.exists()) {
            val res = bookFile.inputStream().use { ImportSourceTypeDetector.detect(it) }
            if (res.count > 0) {
                assertEquals(ImportSourceType.BOOK_SOURCE, res.detectedType)
                assertNotNull(ImportSourceTypeDetector.resolveMismatch(res, ImportSourceType.RSS_SOURCE, "uri"))
                assertNull(ImportSourceTypeDetector.resolveMismatch(res, ImportSourceType.BOOK_SOURCE, "uri"))
            }
        }

        for (fileName in listOf("httpTTS.json", "themeConfig.json", "txtTocRule.json", "dictRules.json")) {
            val file = File(assetsDir, fileName)
            if (file.exists()) {
                val res = file.inputStream().use { ImportSourceTypeDetector.detect(it) }
                assertEquals(fileName, ImportSourceType.UNKNOWN, res.detectedType)
            }
        }
    }
}
