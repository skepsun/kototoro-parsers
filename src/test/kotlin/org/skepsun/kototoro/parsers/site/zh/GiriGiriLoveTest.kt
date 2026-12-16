package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.ContentParser
import org.skepsun.kototoro.parsers.bitmap.Bitmap
import org.skepsun.kototoro.parsers.config.ContentSourceConfig
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.LinkResolver
import java.util.EnumSet
import java.util.Locale

class GiriGiriLoveTest {

    private val context = ContentLoaderContextMock
    private val parser = GiriGiriLove(context)

    private fun readFixtureText(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/girigirilove/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun readFixtureJson(name: String): JSONObject = JSONObject(readFixtureText(name))

    private class ReplayContext(
        private val responder: (HttpUrl) -> String,
    ) : ContentLoaderContext() {
        val requestedUrls = ArrayList<HttpUrl>()

        override val cookieJar = ContentLoaderContextMock.cookieJar

        override val httpClient: OkHttpClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requestedUrls.add(request.url)
                val body = responder(request.url)
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                    .build()
            }
            .build()

        @Deprecated("Deprecated in Java")
        override suspend fun evaluateJs(script: String): String? = null
        override suspend fun evaluateJs(baseUrl: String, script: String): String? = null
        override fun getConfig(source: ContentSource): ContentSourceConfig = ContentLoaderContextMock.getConfig(source)
        override fun getPreferredLocales(): List<Locale> = ContentLoaderContextMock.getPreferredLocales()
        override fun getDefaultUserAgent(): String = ContentLoaderContextMock.getDefaultUserAgent()
        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response = response
        override fun createBitmap(width: Int, height: Int): Bitmap = ContentLoaderContextMock.createBitmap(width, height)
        override fun newParserInstance(source: ContentSource): ContentParser =
            ContentLoaderContextMock.newParserInstance(source)

        override fun newLinkResolver(link: HttpUrl): LinkResolver = ContentLoaderContextMock.newLinkResolver(link)
    }

    @Test
    fun domainPresetOnlyContainsLiveApiHost() {
        assertEquals(listOf("m3u8.girigirilove.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("m3u8.girigirilove.com", parser.configKeyDomain.defaultValue)
    }

    @Test
    fun parseListPage() {
        val list = parser.parseListResponse(readFixtureJson("list.json"))
        assertEquals(3, list.size)
        val first = list.first()
        assertEquals("黑暗机器", first.title)
        assertEquals("/GV27170/", first.url)
        assertEquals("https://bg.girigirilove.com/GV27170/", first.publicUrl)
        assertTrue(first.coverUrl.orEmpty().startsWith("https://jpg.girigirilove.com/"))
        assertEquals(0.4f, first.rating, 0.001f)
        assertEquals(ContentState.ONGOING, first.state)
        assertTrue(!first.description.isNullOrBlank())
    }

    @Test
    fun getListPageOfflineReplayCoversFiltersSearchAndGarbage() = runTest {
        val replay = ReplayContext { url ->
            when {
                url.queryParameter("vod_name") == "zzxqwkjhg998877" -> readFixtureText("search_empty.json")
                url.queryParameter("vod_name") == "黑暗" -> readFixtureText("search_ok.json")
                url.queryParameter("vod_year") == "2024" -> readFixtureText("filter_class_year.json")
                else -> readFixtureText("list.json")
            }
        }
        val replayParser = GiriGiriLove(replay)

        // 1. 分类 + 季度 + 年份 + 分区筛选，验证编码后参数值
        val filtered = replayParser.getListPage(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(
                tags = setOf(
                    ContentTag("奇幻", "class:奇幻", ContentParserSource.GIRIGIRILOVE),
                    ContentTag("动作", "class:动作", ContentParserSource.GIRIGIRILOVE),
                    ContentTag("十月", "area:十月", ContentParserSource.GIRIGIRILOVE),
                    ContentTag("动画电影", "type:21", ContentParserSource.GIRIGIRILOVE),
                ),
                year = 2024,
            ),
        )
        assertEquals("事与愿违的不死冒险者", filtered.first().title)
        val filterReq = replay.requestedUrls.last()
        assertEquals("20", filterReq.queryParameter("offset"))
        assertEquals("20", filterReq.queryParameter("limit"))
        assertEquals("21", filterReq.queryParameter("type_id"))
        assertEquals("奇幻,动作", filterReq.queryParameter("vod_class"))
        assertEquals("十月", filterReq.queryParameter("vod_area"))
        assertEquals("2024", filterReq.queryParameter("vod_year"))

        // 2. 搜索且未显式选分区时，不传 type_id
        val searchHit = replayParser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "黑暗"))
        assertTrue(searchHit.any { it.title.contains("黑暗") })
        val searchReq = replay.requestedUrls.last()
        assertNull(searchReq.queryParameter("type_id"))
        assertEquals("黑暗", searchReq.queryParameter("vod_name"))

        // 3. 垃圾词搜索返回 0 条且不传 type_id
        val garbage = replayParser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzxqwkjhg998877"))
        assertTrue(garbage.isEmpty())
        val garbageReq = replay.requestedUrls.last()
        assertNull(garbageReq.queryParameter("type_id"))
        assertEquals("zzxqwkjhg998877", garbageReq.queryParameter("vod_name"))
    }

    @Test
    fun parseOutOfBoundsPageReturnsEmpty() {
        val oob = parser.parseListResponse(readFixtureJson("page_oob.json"))
        assertTrue(oob.isEmpty())

        val syntheticOob = JSONObject()
            .put("code", 1)
            .put("msg", "获取成功")
            .put(
                "info",
                JSONObject()
                    .put("offset", 40)
                    .put("limit", 20)
                    .put("total", 35)
                    .put(
                        "rows",
                        listOf(
                            mapOf("vod_id" to 27170, "vod_name" to "黑暗机器"),
                        ),
                    ),
            )
        assertTrue(parser.parseListResponse(syntheticOob).isEmpty())
    }

    @Test
    fun missingTotalOrRowsThrowsParseExceptionWithUrl() {
        val reqUrl = "https://m3u8.girigirilove.com/api.php/Vod/get_list?offset=0&limit=20"
        val missingTotal = JSONObject()
            .put("code", 1)
            .put("info", JSONObject().put("rows", org.json.JSONArray()))
        val exTotal = assertThrows(ParseException::class.java) {
            parser.parseListResponse(missingTotal, reqUrl)
        }
        assertEquals(reqUrl, exTotal.url)

        val missingRows = JSONObject()
            .put("code", 1)
            .put("info", JSONObject().put("total", 10))
        val exRows = assertThrows(ParseException::class.java) {
            parser.parseListResponse(missingRows, reqUrl)
        }
        assertEquals(reqUrl, exRows.url)
    }

    @Test
    fun parseDetailsMultiBranchAndGetPages() = runTest {
        val base = Content(
            id = 1L,
            title = "天是红河岸",
            altTitles = emptySet(),
            url = "/GV27083/",
            publicUrl = "https://bg.girigirilove.com/GV27083/",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.GIRIGIRILOVE,
        )
        val details = parser.parseDetailResponse(readFixtureJson("detail_multi.json"), base)
        assertEquals("天是红河岸", details.title)
        assertTrue(details.coverUrl.orEmpty().startsWith("https://jpg.girigirilove.com/upload/"))
        assertTrue(details.tags.any { it.title == "奇幻" })
        assertTrue(details.authors.isNotEmpty())

        val chapters = details.chapters.orEmpty()
        assertEquals(3, chapters.size)
        // chs 优先级高于 cht
        assertEquals("简中", chapters.first().branch)
        assertTrue(chapters.any { it.branch == "繁中" })
        assertTrue(chapters.first().url.endsWith(".m3u8"))

        val pages = parser.getPages(chapters.first())
        assertEquals(1, pages.size)
        assertEquals(chapters.first().url, pages.first().url)
    }

    @Test
    fun filtersNonUrlBygaEntriesDropsEmptyBranchAndDecouplesChapterUid() = runTest {
        val base = Content(
            id = 2L,
            title = "罗比哈奇",
            altTitles = emptySet(),
            url = "/GV5109/",
            publicUrl = "https://bg.girigirilove.com/GV5109/",
            rating = -1f,
            contentRating = ContentRating.SAFE,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = ContentParserSource.GIRIGIRILOVE,
        )
        val details = parser.parseDetailResponse(readFixtureJson("detail_byga.json"), base)
        assertEquals(ContentState.FINISHED, details.state)
        val chapters = details.chapters.orEmpty()
        assertEquals(2, chapters.size)
        // chs 排在 fsm3u8 前面，BYGA 整条线路因无 http(s) URL 被丢弃
        assertEquals("简中", chapters[0].branch)
        assertEquals("https://ana.girigirilove.com/2022/robihachi/01.mp4", chapters[0].url)
        assertEquals("fsm3u8", chapters[1].branch)
        assertEquals("https://s3.fsvod1.com/20220310/TGWYTby2/index.m3u8", chapters[1].url)
        assertFalse(chapters.any { it.branch == "BYGA" })
        assertFalse(chapters.any { it.url.startsWith("BYGA-") })

        // 验证 chapter.id 与 CDN 域名/路径无关，仅依赖 vodId:lineCode:epNumber
        val altHostJson = readFixtureJson("detail_byga.json")
        altHostJson.getJSONObject("info").put(
            "vod_play_url",
            "第01集\$https://cdn2.example.com/alt/index.m3u8$$\$第01集\$BYGA-999$$\$第01集\$https://cdn2.example.com/alt/01.mp4",
        )
        val altDetails = parser.parseDetailResponse(altHostJson, base)
        val altChapters = altDetails.chapters.orEmpty()
        assertEquals(chapters[0].id, altChapters[0].id)
        assertEquals(chapters[1].id, altChapters[1].id)
    }

    @Test
    fun filterOptionsAndCapabilitiesAreAccurate() = runTest {
        assertEquals(EnumSet.of(SortOrder.UPDATED), parser.availableSortOrders)
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertTrue(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertTrue(parser.filterCapabilities.isMultipleTagsSupported)
        assertTrue(parser.filterCapabilities.isYearSupported)
        assertFalse(parser.filterCapabilities.isTagsExclusionSupported)
        assertFalse(parser.filterCapabilities.isOriginalLocaleSupported)

        val options = parser.getFilterOptions()
        assertEquals(3, options.tagGroups.size)
        assertEquals(24, options.tagGroups[0].tags.size)
        assertEquals(4, options.tagGroups[1].tags.size)
        assertEquals(3, options.tagGroups[2].tags.size)
        assertTrue(options.tagGroups[2].tags.any { it.key == "type:21" && it.title == "动画电影" })
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }
}
