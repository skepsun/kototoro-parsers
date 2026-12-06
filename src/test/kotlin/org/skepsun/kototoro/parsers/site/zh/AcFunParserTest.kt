package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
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

class AcFunParserTest {

    private val context = ContentLoaderContextMock
    private val parser = AcFunParser(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/acfun/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseBangumiListAndSearch() {
        val doc = Jsoup.parse(readFixture("bangumilist.html"), "https://www.acfun.cn/bangumilist")
        val list = parser.parseListDoc(doc)
        assertEquals(42, list.size)
        assertTrue(list.first().url.startsWith("/bangumi/aa"))
        assertTrue(list.first().coverUrl?.startsWith("https://") == true)

        val hit = parser.parseSearchJson(JSONObject(readFixture("search_ok.json")))
        assertEquals(1, hit.size)
        assertEquals("冰上的尤里", hit.first().title)

        val empty = parser.parseSearchJson(JSONObject(readFixture("search_empty.json")))
        assertTrue(empty.isEmpty())
    }

    @Test
    fun parseDetailsAndExtractM3u8() {
        val html = readFixture("detail.html")
        val base = Content(
            id = 1L,
            title = "冰上的尤里",
            altTitles = emptySet(),
            url = "/bangumi/aa6147910",
            publicUrl = "https://www.acfun.cn/bangumi/aa6147910",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.ACFUN,
        )
        val details = parser.parseDetails(html, base)
        assertTrue(details.title.isNotEmpty())
        assertEquals(42, details.chapters.orEmpty().size)

        val videoUrl = parser.extractVideoUrl(html, "https://www.acfun.cn/bangumi/aa6147910")
        assertTrue(videoUrl.startsWith("https://"))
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
                    ContentTag("番剧", "type:61", ContentParserSource.ACFUN),
                    ContentTag("二次元", "style:805306423", ContentParserSource.ACFUN),
                ),
                states = setOf(ContentState.FINISHED),
                year = 2025,
            ),
        )
        assertEquals(
            "https://www.acfun.cn/bangumilist?filters=11,22,61,56,805306423&pageNum=2",
            url,
        )
        assertEquals("https://www.acfun.cn/login/", parser.authUrl)
        assertEquals(false, parser.isAuthorized())
    }

    @Test
    fun parseVideoSearchAndDetails() {
        val videoItems = parser.parseVideoSearchJson(JSONObject(readFixture("video_search.json")))
        assertEquals(30, videoItems.size)
        assertTrue(videoItems.first().url.startsWith("/v/ac"))

        val videoHtml = readFixture("video_detail.html")
        val base = Content(
            id = 2L,
            title = "动画人的事怎么能叫抄呢",
            altTitles = emptySet(),
            url = "/v/ac27547719",
            publicUrl = "https://www.acfun.cn/v/ac27547719",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.ACFUN,
        )
        val details = parser.parseDetails(videoHtml, base)
        assertTrue(details.authors.isNotEmpty())
        assertEquals(1, details.chapters.orEmpty().size)

        val streamUrl = parser.extractVideoUrl(videoHtml, "https://www.acfun.cn/v/ac27547719")
        assertTrue(streamUrl.startsWith("https://"))
    }
}
