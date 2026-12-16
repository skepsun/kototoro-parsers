package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

class CyfzTest {

    private val context = ContentLoaderContextMock
    private val parser = Cyfz(context)

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/cyfz/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    @Test
    fun parseShowListAndOutOfBoundsEmpty() {
        val doc = Jsoup.parse(readFixture("show.html"), "https://www.cyfz.org/vodshow/24.html")
        val list = parser.parseCatalog(doc, requestedPage = 1)
        assertEquals(40, list.size)
        val first = list.first()
        assertTrue(first.title.isNotEmpty())
        assertTrue(first.url.startsWith("/pages/"))
        assertTrue(!first.coverUrl.isNullOrEmpty())
        assertFalse(first.coverUrl!!.startsWith("data:image/"))
        assertFalse(first.coverUrl!!.contains("p.upyun.com"))

        val oobDoc = Jsoup.parse(readFixture("show_oob.html"), "https://www.cyfz.org/vodshow/24/page/9999.html")
        assertTrue(oobDoc.select(".public-list-box").isNotEmpty())
        val oobList = parser.parseCatalog(oobDoc, requestedPage = 9999)
        assertTrue(oobList.isEmpty())
    }

    @Test
    fun parseSuggestHitAndGarbageEmpty() {
        val hitJson = JSONObject(readFixture("suggest_ok.json"))
        val hits = parser.parseSuggestJson(hitJson)
        assertEquals(26, hits.size)
        assertTrue(hits.any { it.title.contains("进击的巨人") })
        assertTrue(hits.all { it.url.startsWith("/pages/") && it.url.endsWith(".html") })
        assertNull(hits.first().contentRating)
        assertTrue(hits.all { it.contentRating == null })

        val emptyJson = JSONObject(readFixture("suggest_empty.json"))
        val empty = parser.parseSuggestJson(emptyJson)
        assertTrue(empty.isEmpty())
    }

    @Test
    fun parseDetailsPrefersDataSrcAndFiltersCyfunC() {
        val doc = Jsoup.parse(readFixture("detail_5407.html"), "https://www.cyfz.org/pages/5407.html")
        val base = Content(
            id = 1L,
            title = "乱世千金倪亚‧利斯顿",
            altTitles = emptySet(),
            url = "/pages/5407.html",
            publicUrl = "https://www.cyfz.org/pages/5407.html",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.CYFZ,
        )
        val details = parser.parseDetails(doc, base)
        assertTrue(details.title.contains("乱世千金"))
        assertTrue(!details.coverUrl.isNullOrEmpty())
        assertTrue(details.coverUrl!!.startsWith("https://img.qkacg.top/"))
        assertFalse(details.coverUrl!!.contains("p.upyun.com"))
        assertEquals(0.8f, details.rating)
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(!details.description.isNullOrEmpty())
        assertTrue(details.tags.any { it.title == "奇幻" })
        assertTrue(details.authors.contains("中西基樹"))

        val chapters = details.chapters.orEmpty()
        assertEquals(11, chapters.size)
        assertTrue(chapters.all { it.branch == "次元番G3" })
        assertFalse(chapters.any { it.branch?.startsWith("次元番C") == true })
        assertEquals("/vodplay/5407-1-1.html", chapters.first().url)

        val vipDoc = Jsoup.parse(readFixture("detail_vip.html"), "https://www.cyfz.org/pages/5457.html")
        assertThrows(AuthRequiredException::class.java) {
            parser.parseDetails(vipDoc, base.copy(url = "/pages/5457.html"))
        }
    }

    @Test
    fun parsePlayerJsm3u8AndRejectAdOrCyfunC() {
        val playHtml = readFixture("play_jsm3u8.html")
        val config = parser.parsePlayerConfig(playHtml, "https://www.cyfz.org/vodplay/5407-1-1.html")
        assertEquals("jsm3u8", config.from)
        assertEquals("https://vv.jisuzyv.com/play/dG69py8b/index.m3u8", config.url)
        val streamUrl = parser.resolvePlayableStreamUrl(playHtml, "https://www.cyfz.org/vodplay/5407-1-1.html")
        assertEquals("https://vv.jisuzyv.com/play/dG69py8b/index.m3u8", streamUrl)

        val adHtml = readFixture("play_ad.html")
        assertThrows(ParseException::class.java) {
            parser.resolvePlayableStreamUrl(adHtml, "https://www.cyfz.org/vodplay/5407-1-1.html")
        }

        val cyfunCHtml = readFixture("play_cyfunc.html")
        assertThrows(ParseException::class.java) {
            parser.resolvePlayableStreamUrl(cyfunCHtml, "https://www.cyfz.org/vodplay/5407-1-2.html", "次元番C1")
        }

        // encrypt=1 保留 '+' 且支持 %uXXXX
        val plusHtml = """<script>var player_aaaa={"encrypt":1,"from":"jsm3u8","url":"https%3A%2F%2Fv.example.com%2F%u6D4B%u8BD5+1.m3u8?token=a+b"};</script>"""
        val plusUrl = parser.resolvePlayableStreamUrl(plusHtml, "https://www.cyfz.org/vodplay/1-1-1.html")
        assertEquals("https://v.example.com/测试+1.m3u8?token=a+b", plusUrl)

        // 查询参数里带 .m3u8 的解析页不可误放行
        val queryM3u8Html = """<script>var player_aaaa={"encrypt":0,"from":"jsm3u8","url":"https://example.com/parse.php?url=https://a.com/x.m3u8"};</script>"""
        assertThrows(ParseException::class.java) {
            parser.resolvePlayableStreamUrl(queryM3u8Html, "https://www.cyfz.org/vodplay/1-1-1.html")
        }

        // encrypt=2 非法 Base64 抛带上下文的 ParseException
        val badB64Html = """<script>var player_aaaa={"encrypt":2,"from":"jsm3u8","url":"!!!not_base64!!!"};</script>"""
        assertThrows(ParseException::class.java) {
            parser.resolvePlayableStreamUrl(badB64Html, "https://www.cyfz.org/vodplay/1-1-1.html")
        }
    }

    @Test
    fun buildUrlsAndFilterOptions() = runTest {
        val options = parser.getFilterOptions()
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertEquals(2, options.tagGroups.size)
        assertTrue(options.availableTags.any { it.key == "channel:24" })
        assertTrue(options.availableTags.any { it.key == "genre:奇幻" })

        val url = parser.showUrl(
            page = 2,
            order = SortOrder.POPULARITY,
            filter = ContentListFilter(
                tags = setOf(
                    ContentTag("国漫", "channel:21", ContentParserSource.CYFZ),
                    ContentTag("奇幻", "genre:奇幻", ContentParserSource.CYFZ),
                ),
                year = 2026,
            ),
        )
        assertEquals(
            "https://www.cyfz.org/vodshow/21/by/hits/class/%E5%A5%87%E5%B9%BB/year/2026/page/2.html",
            url,
        )

        val searchUrl = parser.searchUrl("进击的巨人")
        assertTrue(searchUrl.startsWith("https://www.cyfz.org/index.php/ajax/suggest?mid=1&wd="))
        assertTrue(searchUrl.endsWith("&limit=30"))
    }
}
