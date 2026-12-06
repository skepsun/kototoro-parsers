package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

class LinovelParserTest {

    private val context = ContentLoaderContextMock
    private val parser = LinovelParser(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/linovel/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseCategoryListAndSearch() {
        val catDoc = Jsoup.parse(readFixture("cat.html"), "https://www.linovel.net/cat/-1.html")
        val catItems = parser.parseCategoryCards(catDoc)
        assertEquals(18, catItems.size)
        assertTrue(catItems.first().title.isNotEmpty())
        assertTrue(catItems.first().coverUrl?.startsWith("https://") == true)

        val hitDoc = Jsoup.parse(readFixture("search_ok.html"), "https://www.linovel.net/search/index?kw=魔王")
        val hits = parser.parseSearchCards(hitDoc)
        assertEquals(15, hits.size)
        assertTrue(hits.any { it.title.contains("魔王") })

        val emptyDoc = Jsoup.parse(readFixture("search_empty.html"), "https://www.linovel.net/search/index?kw=zzxqwkjhg998877")
        assertTrue(parser.parseSearchCards(emptyDoc).isEmpty())
    }

    @Test
    fun parseDetailsAndChapterText() {
        val detailDoc = Jsoup.parse(readFixture("detail.html"), "https://www.linovel.net/book/100818.html")
        val base = Content(
            id = 1L,
            title = "无尽白银之械",
            altTitles = emptySet(),
            url = "/book/100818.html",
            publicUrl = "https://www.linovel.net/book/100818.html",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.LINOVEL,
        )
        val details = parser.parseDetails(detailDoc, base)
        assertEquals("无尽白银之械", details.title)
        assertTrue(details.authors.contains("沐之晴"))
        assertEquals(ContentState.FINISHED, details.state)
        assertTrue(details.tags.any { it.title == "幻想" })
        assertTrue(details.chapters.orEmpty().size > 400)
        assertEquals("/book/100818/6176.html", details.chapters.orEmpty().first().url)

        val chDoc = Jsoup.parse(readFixture("chapter.html"), "https://www.linovel.net/book/100818/6176.html")
        val html = parser.extractChapterHtml(chDoc, "https://www.linovel.net/book/100818/6176.html")
        assertTrue(html.contains("新历九一六年"))
    }

    @Test
    fun buildListAndSearchUrls() = runTest {
        val options = parser.getFilterOptions()
        assertEquals(2, options.tagGroups.size)

        val url = parser.listUrl(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(
                tags = setOf(
                    ContentTag("幻想", "cat:1", ContentParserSource.LINOVEL),
                    ContentTag("文库签约", "sign:3", ContentParserSource.LINOVEL),
                ),
            ),
        )
        assertEquals("https://www.linovel.net/cat/1.html?sort=updates&sign=3&page=2", url)
        assertEquals("https://www.linovel.net/auth/login", parser.authUrl)
        assertEquals(false, parser.isAuthorized())
    }
}
