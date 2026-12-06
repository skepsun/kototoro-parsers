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

class CosplayLaParserTest {

    private val context = ContentLoaderContextMock
    private val parser = CosplayLaParser(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/cosplayla/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseListDetailAndPages() {
        val listDoc = Jsoup.parse(readFixture("list.html"), "https://www.cosplayla.com/picture/")
        val items = parser.parseListDoc(listDoc)
        assertEquals(30, items.size)
        assertEquals("雾子大祭司", items.first().title)
        assertEquals("/picture/picture-nr-406484.html", items.first().url)

        val detailDoc = Jsoup.parse(
            readFixture("detail.html"),
            "https://www.cosplayla.com/picture/picture-nr-406484.html",
        )
        val base = Content(
            id = 1L,
            title = "雾子大祭司",
            altTitles = emptySet(),
            url = "/picture/picture-nr-406484.html",
            publicUrl = "https://www.cosplayla.com/picture/picture-nr-406484.html",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.COSPLAYLA,
        )
        val details = parser.parseDetails(detailDoc, base)
        assertTrue(details.authors.contains("汐泠"))
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(1, details.chapters.orEmpty().size)

        val pages = parser.parsePages(detailDoc, "/picture/picture-nr-406484.html")
        assertEquals(6, pages.size)
        assertTrue(pages.first().url.startsWith("https://www.cosplayla.com/picup/cospic/"))
    }

    @Test
    fun buildListUrlsAndCapabilities() = runTest {
        assertFalse(parser.filterCapabilities.isSearchSupported)
        val options = parser.getFilterOptions()
        assertEquals(3, options.availableTags.size)

        val url = parser.listUrl(
            page = 2,
            filter = ContentListFilter(
                tags = setOf(ContentTag("cos正片", "picture-4", ContentParserSource.COSPLAYLA)),
            ),
        )
        assertEquals("https://www.cosplayla.com/picture-4/?page=2", url)
    }
}
