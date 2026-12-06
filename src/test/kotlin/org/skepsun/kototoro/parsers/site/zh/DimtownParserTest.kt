package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag

class DimtownParserTest {

    private val context = ContentLoaderContextMock
    private val parser = DimtownParser(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/dimtown/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseListDetailAndPages() {
        val listDoc = Jsoup.parse(readFixture("cosplay.html"), "https://dimtown.com/cosplay")
        val items = parser.parseListDoc(listDoc)
        assertEquals(30, items.size)
        assertTrue(items.first().url.endsWith(".html"))
        assertTrue(items.first().coverUrl?.startsWith("https://") == true)

        val detailDoc = Jsoup.parse(readFixture("detail.html"), "https://dimtown.com/165083.html")
        val base = Content(
            id = 1L,
            title = "雪花菈米",
            altTitles = emptySet(),
            url = "/165083.html",
            publicUrl = "https://dimtown.com/165083.html",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.DIMTOWN,
        )
        val details = parser.parseDetails(detailDoc, base)
        assertTrue(details.title.contains("雪花菈米"))
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(1, details.chapters.orEmpty().size)

        val pages = parser.parsePages(detailDoc, "/165083.html")
        assertEquals(6, pages.size)
        assertTrue(pages.first().url.startsWith("https://cc-img.townimg.com/"))
    }

    @Test
    fun buildListUrlsAndCapabilities() = runTest {
        assertFalse(parser.filterCapabilities.isSearchSupported)
        val options = parser.getFilterOptions()
        assertEquals(14, options.availableTags.size)

        val url = parser.listUrl(
            page = 2,
            filter = ContentListFilter(
                tags = setOf(ContentTag("动漫插画", "pixiv-illustration", ContentParserSource.DIMTOWN)),
            ),
        )
        assertEquals("https://dimtown.com/pixiv-illustration/page/2", url)
    }
}
