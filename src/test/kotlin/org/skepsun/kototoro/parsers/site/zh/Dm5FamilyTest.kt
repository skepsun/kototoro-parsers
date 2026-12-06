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

class Dm5FamilyTest {

    private val context = ContentLoaderContextMock
    private val dm5 = Dm5Parser(context)
    private val jisu = JisuMangaParser(context)
    private val mangabz = MangabzParser(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/dm5family/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseDm5ListAndDetail() {
        val listDoc = Jsoup.parse(readFixture("dm5_list.html"), "https://www.dm5.com/manhua-list/")
        val items = dm5.parseCardList(listDoc)
        assertTrue(items.size >= 36)
        assertTrue(items.first().coverUrl?.startsWith("https://") == true)

        val detailDoc = Jsoup.parse(readFixture("dm5_detail.html"), "https://www.dm5.com/manhua-haizeiwang-aisi/")
        val base = Content(
            id = 1L,
            title = "海贼王 艾斯",
            altTitles = emptySet(),
            url = "/manhua-haizeiwang-aisi/",
            publicUrl = "https://www.dm5.com/manhua-haizeiwang-aisi/",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.DONGMANWU,
        )
        val details = dm5.parseDetails(detailDoc, base)
        assertEquals("海贼王 艾斯", details.title)
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(details.authors.contains("Boichi"))
        assertTrue(details.tags.any { it.key == "rexue" })
        val chapters = details.chapters.orEmpty()
        assertEquals(4, chapters.size)
        // 验证已反转为正序（第1话在前，第4话在后）
        assertTrue(chapters.first().title.orEmpty().contains("1"))
        assertTrue(chapters.last().title.orEmpty().contains("4"))
    }

    @Test
    fun parseDm5ChapterSessionAndUnpack() {
        val chapterHtml = readFixture("dm5_chapter.html")
        val session = dm5.parseChapterSession(chapterHtml, "https://www.dm5.com/m1217572/")
        assertEquals("1217572", session.cid)
        assertEquals("72057", session.mid)
        assertEquals(46, session.imageCount)

        val rawJs = readFixture("dm5_chapterfun.js")
        val urls = dm5.parseChapterApiResponse(rawJs, "https://www.dm5.com/m1217572/chapterfun.ashx")
        assertEquals(2, urls.size)
        assertTrue(urls.first().startsWith("https://"))
        assertTrue(urls.first().contains("cid=1217572"))
    }

    @Test
    fun parseMangabzListDetailAndEmptySearch() {
        val listDoc = Jsoup.parse(readFixture("mangabz_list.html"), "https://www.mangabz.com/manga-list/")
        val items = mangabz.parseCardList(listDoc)
        assertEquals(12, items.size)
        assertTrue(items.first().coverUrl?.startsWith("https://") == true)

        val detailDoc = Jsoup.parse(readFixture("mangabz_detail.html"), "https://www.mangabz.com/73bz/")
        val base = Content(
            id = 2L,
            title = "鬼滅之刃",
            altTitles = emptySet(),
            url = "/73bz/",
            publicUrl = "https://www.mangabz.com/73bz/",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.MANGABZ,
        )
        val details = mangabz.parseDetails(detailDoc, base)
        assertEquals("鬼滅之刃", details.title)
        assertEquals(ContentState.FINISHED, details.state)
        assertTrue(details.chapters.orEmpty().size > 200)

        val emptySearchDoc = Jsoup.parse(
            readFixture("mangabz_search_empty.html"),
            "https://www.mangabz.com/search?title=zzxqwkjhg998877&language=1",
        )
        assertTrue(mangabz.parseCardList(emptySearchDoc).isEmpty())
    }

    @Test
    fun buildUrlsForAllThreeParsers() = runTest {
        assertEquals(
            "https://www.dm5.com/manhua-rexue-p2/",
            dm5.listUrl(
                page = 2,
                order = SortOrder.POPULARITY,
                filter = ContentListFilter(tags = setOf(ContentTag("热血", "rexue", ContentParserSource.DONGMANWU))),
            ),
        )
        assertEquals(
            "https://www.1kkk.com/manhua-list-st1-s2-p3/",
            jisu.listUrl(
                page = 3,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(states = setOf(ContentState.ONGOING)),
            ),
        )
        assertEquals(
            "https://www.mangabz.com/manga-list-31-2-2-p2/",
            mangabz.listUrl(
                page = 2,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(
                    tags = setOf(ContentTag("熱血", "31", ContentParserSource.MANGABZ)),
                    states = setOf(ContentState.FINISHED),
                ),
            ),
        )
        assertEquals("https://www.dm5.com/login/", dm5.authUrl)
        assertEquals("https://www.1kkk.com/login/", jisu.authUrl)
        assertEquals("https://www.mangabz.com/login/", mangabz.authUrl)
        assertEquals(false, dm5.isAuthorized())
    }
}
