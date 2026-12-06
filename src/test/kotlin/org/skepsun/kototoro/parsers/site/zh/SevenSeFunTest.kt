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

class SevenSeFunTest {

    private val context = ContentLoaderContextMock
    private val parser = SevenSeFun(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/sevensefun/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseShowList() {
        val doc = Jsoup.parse(readFixture("show.html"), "https://www.7sefun.top/vodshow/1-----------.html")
        val list = parser.parseCards(doc)
        assertEquals(20, list.size)
        val first = list.first()
        assertTrue(first.title.isNotEmpty())
        assertTrue(first.url.startsWith("/voddetail/"))
        assertTrue(!first.coverUrl.isNullOrEmpty())
    }

    @Test
    fun parseSearchHitAndGarbageEmpty() {
        val hitDoc = Jsoup.parse(
            readFixture("search_ok.html"),
            "https://www.7sefun.top/vodsearch/-------------.html?wd=%E8%BF%9B%E5%87%BB%E7%9A%84%E5%B7%A8%E4%BA%BA",
        )
        val hits = parser.parseCards(hitDoc)
        assertEquals(12, hits.size)
        assertTrue(hits.any { it.title.contains("进击的巨人") })

        val emptyDoc = Jsoup.parse(
            readFixture("search_empty.html"),
            "https://www.7sefun.top/vodsearch/-------------.html?wd=zzxqwkjhg998877",
        )
        val empty = parser.parseCards(emptyDoc)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun parseDetailsAndEpisodes() {
        val doc = Jsoup.parse(readFixture("detail.html"), "https://www.7sefun.top/voddetail/38494.html")
        val base = Content(
            id = 1L,
            title = "宝可梦 地平线",
            altTitles = emptySet(),
            url = "/voddetail/38494.html",
            publicUrl = "https://www.7sefun.top/voddetail/38494.html",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.SEVENSEFUN,
        )
        val details = parser.parseDetails(doc, base)
        assertEquals("宝可梦 地平线", details.title)
        assertTrue(details.altTitles.isNotEmpty())
        assertTrue(!details.description.isNullOrEmpty())
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(details.tags.any { it.title == "冒险" })
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.size >= 100)
        assertEquals("/vodplay/38494-2-1.html", chapters.first().url)
        assertEquals("七色A线", chapters.first().branch)
        assertTrue(chapters.any { it.branch == "七色B线" })
    }

    @Test
    fun parsePlayerAndDecryptEcUrl() {
        val playHtml = readFixture("play_lmm.html")
        val playerConfig = parser.parsePlayerConfig(playHtml, "https://www.7sefun.top/vodplay/38494-2-1.html")
        assertEquals("lmm", playerConfig.from)
        assertEquals("https://www.lmm21.com/play/5737_1_1.html", playerConfig.url)

        val ecHtml = readFixture("ec_player.html")
        val videoUrl = parser.decryptEcPlayerUrl(ecHtml, "https://dp.no3acg.com/player/ec.php")
        assertTrue(videoUrl.startsWith("https://v16m-default.akamaized.net/"))
    }

    @Test
    fun buildUrlsAndFilterOptions() = runTest {
        val options = parser.getFilterOptions()
        assertTrue(options.tagGroups.size == 4)
        assertTrue(options.availableTags.any { it.key == "genre:异世界" })

        val url = parser.showUrl(
            page = 2,
            order = SortOrder.POPULARITY,
            filter = ContentListFilter(
                tags = setOf(
                    ContentTag("剧场电影", "channel:2", ContentParserSource.SEVENSEFUN),
                    ContentTag("奇幻", "genre:奇幻", ContentParserSource.SEVENSEFUN),
                ),
                year = 2024,
            ),
        )
        assertEquals(
            "https://www.7sefun.top/vodshow/2--hits-%E5%A5%87%E5%B9%BB-----2---2024.html",
            url,
        )
    }
}
