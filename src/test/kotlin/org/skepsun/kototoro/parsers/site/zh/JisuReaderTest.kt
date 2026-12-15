package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentParserSource

class JisuReaderTest {
    private val reader = "https://www.1kkk.com/ch7-4321/"
    private val image = "https://cdn.example.org/1.jpg?cid=4321"
    private val context = OfflineContentLoaderContext(
        fixtures = mapOf(reader to "dm5family/jisu_reader.html", image to "dm5family/jisu_reader.html"),
    )

    // Exercise the real interceptor before the terminal, fully offline HTTP fixture.
    private fun referer(parser: Dm5FamilyParser, explicit: String?): String? {
        val client = context.httpClient.newBuilder().apply { interceptors().add(0, parser) }.build()
        val request = Request.Builder().url(image).apply {
            if (explicit != null) header("Referer", explicit)
        }.build()
        return client.newCall(request).execute().use { it.request.header("Referer") }
    }

    @Test
    fun pageAndInterceptorKeepNumberedReaderAcrossParserInstances() = runBlocking {
        val parser = JisuMangaParser(context)
        val chapter = ContentChapter(
            id = 1L, title = null, number = 7f, volume = 0, url = "/ch7-4321/",
            scanlator = null, uploadDate = 0L, branch = null, source = ContentParserSource.JISUMANGA,
        )
        val pages = parser.getPages(chapter)
        assertEquals(2, pages.size)
        assertEquals(reader, referer(parser, "https://www.1kkk.com/"))
        for (page in pages) {
            assertNull(page.preview)
            assertEquals(reader, page.headers?.get("Referer"))
            assertEquals(reader, referer(JisuMangaParser(context), page.headers?.get("Referer")))
        }
    }

    @Test
    fun rejectForeignOrMismatchedReaderAndLeaveOtherSitesAlone() {
        val parser = JisuMangaParser(context)
        assertEquals("https://www.1kkk.com/m4321/", referer(parser, "https://other.example/ch7-4321/"))
        assertEquals("https://www.1kkk.com/m4321/", referer(parser, "https://www.1kkk.com/ch7-999/"))
        assertEquals("https://www.dm5.com/m4321/", referer(Dm5Parser(context), reader))
    }
}
