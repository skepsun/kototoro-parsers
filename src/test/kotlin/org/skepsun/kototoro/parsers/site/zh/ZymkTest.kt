package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

/**
 * 离线夹具测试：知音漫客移动站（m.zymk.cn）列表/搜索、详情、阅读页与 URL/权限边界。
 */
internal class ZymkTest {

    private val parser = Zymk(ContentLoaderContextMock)

    private val domain = "https://m.zymk.cn"
    private val listUrl = "$domain/apinew/getsortlist_new?type=all&sort=click&page=1&client-type=wap"
    private val searchUrl = "$domain/apinew/getsortlist_new?key=%E5%87%A4%E9%80%86%E5%A4%A9%E4%B8%8B" +
        "&page=1&client-type=wap"
    private val detailUrl = "$domain/101/"
    private val chapterUrl = "$domain/101/168663.html"
    private val vipChapterUrl = "$domain/2895/366190.html"
    private val oldUptime = 1543491605000L
    private val announceUptime = 1708041600000L

    @Test
    fun `source metadata exposes domain, mobile UA, orders and headers`() {
        assertEquals(ContentParserSource.ZYMK, parser.source)
        assertEquals("m.zymk.cn", parser.configKeyDomain.defaultValue)
        assertEquals(listOf("m.zymk.cn"), parser.configKeyDomain.presetValues.toList())
        assertEquals(30, parser.pageSize)
        assertEquals(
            setOf(SortOrder.POPULARITY, SortOrder.RATING, SortOrder.UPDATED),
            parser.availableSortOrders,
        )
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it == parser.configKeyDomain })
        val userAgentKeys = keys.filterIsInstance<ConfigKey.UserAgent>()
        assertEquals(listOf(UserAgents.CHROME_MOBILE), userAgentKeys.map { it.defaultValue })

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_MOBILE, headers["User-Agent"])
        assertEquals("https://m.zymk.cn/", headers["Referer"])
        assertEquals("XMLHttpRequest", headers["X-Requested-With"])
        assertEquals("zh-CN,zh;q=0.9", headers["Accept-Language"])
    }

    @Test
    fun `filter options expose 23 categories, states and single-select capabilities`() = runBlocking {
        val options = parser.getFilterOptions()
        assertEquals(23, options.availableTags.size)
        assertEquals(1, options.tagGroups.size)
        assertEquals("分类", options.tagGroups.single().title)
        assertEquals(options.availableTags.toList(), options.tagGroups.single().tags.toList())
        assertEquals(setOf(ContentState.ONGOING, ContentState.FINISHED), options.availableStates)

        val tags = options.availableTags.toList()
        assertEquals("全部", tags.first().title)
        assertEquals("all", tags.first().key)
        assertEquals("武侠", tags.last().title)
        assertEquals("66", tags.last().key)
        assertEquals(
            listOf("all", "5", "6", "7", "8", "9", "10", "12", "16", "17", "18", "20", "22",
                "23", "24", "25", "26", "27", "53", "62", "63", "64", "66"),
            tags.map { it.key },
        )
        assertEquals(
            listOf("全部", "热血", "搞笑", "玄幻", "生活", "恋爱", "动作", "战争", "历史", "穿越", "后宫",
                "都市", "漫改", "连载", "完结", "少男", "少女", "青年", "修真", "霸总", "古风", "游戏", "武侠"),
            tags.map { it.title },
        )
        assertTrue(tags.all { it.source == ContentParserSource.ZYMK })

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
    }

    @Test
    fun `build list url maps tags, sorts, paging and search query`() {
        assertEquals(listUrl, parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY))
        assertEquals(
            "$domain/apinew/getsortlist_new?type=5&sort=click&page=2&client-type=wap",
            parser.buildListUrl(
                2,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("热血", "5", parser.source))),
            ),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=all&sort=score&page=1&client-type=wap",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=66&sort=date&page=1&client-type=wap",
            parser.buildListUrl(
                1,
                SortOrder.UPDATED,
                ContentListFilter(tags = setOf(ContentTag("武侠", "66", parser.source))),
            ),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=all&sort=click&page=1&client-type=wap",
            parser.buildListUrl(-3, SortOrder.ALPHABETICAL, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=all&sort=click&page=1&client-type=wap",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("未知", "unknown", parser.source))),
            ),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=30&sort=click&page=1&client-type=wap",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("飒漫画", "30", parser.source))),
            ),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=23&sort=click&page=1&client-type=wap",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.ONGOING)),
            ),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=24&sort=click&page=1&client-type=wap",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.FINISHED)),
            ),
        )
        assertEquals(
            listUrl,
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.ONGOING, ContentState.FINISHED)),
            ),
        )
        assertEquals(
            "$domain/apinew/getsortlist_new?type=7&sort=click&page=1&client-type=wap",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(
                    tags = linkedSetOf(
                        ContentTag("玄幻", "7", parser.source),
                        ContentTag("热血", "5", parser.source),
                    ),
                ),
            ),
        )
        assertEquals(searchUrl, parser.buildListUrl(1, SortOrder.RATING, ContentListFilter(query = "凤逆天下")))
        assertEquals(
            searchUrl,
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter(query = "  凤逆天下  ")),
        )
        assertEquals(
            listUrl,
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter(query = "   ")),
        )
    }

    @Test
    fun `list json parses fields, rating, cover and skips invalid items`() {
        val items = parser.parseListJson(readFixture("list_page1.json"), listUrl)

        assertEquals(3, items.size)
        val first = items[0]
        assertEquals("凤逆天下", first.title)
        assertEquals("/101/", first.url)
        assertEquals("https://m.zymk.cn/101/", first.publicUrl)
        assertEquals(parser.generateUid("/101/"), first.id)
        assertEquals("https://chapter-cover.yyhao.com/file/cover/000/000/101.jpg-300x400", first.coverUrl)
        assertEquals(0.9743f, first.rating, 0.0001f)
        assertEquals("她穿越而来，回眸一笑，天下风云乱！", first.description)
        assertEquals(ContentParserSource.ZYMK, first.source)
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertNull(first.state)

        assertEquals("风起苍岚", items[1].title)
        assertEquals("/145/", items[1].url)
        assertEquals("https://chapter-cover.yyhao.com/file/cover/000/000/145.jpg-300x400", items[1].coverUrl)
        assertEquals(0.9738f, items[1].rating, 0.0001f)
        assertEquals("穿越西元3000后", items[2].title)
        assertEquals("/100/", items[2].url)
        assertEquals(0.9636f, items[2].rating, 0.0001f)
        assertEquals("https://chapter-cover.yyhao.com/file/cover/000/000/100.jpg-300x400", items[2].coverUrl)

        val mixedJson = """
            {"data":{"page":{"total_page":1,"current_page":1,"comic_list":[
              {"comic_id":0,"comic_name":"无效ID"},
              {"comic_id":22,"comic_name":"   "},
              {"comic_id":33,"comic_name":"有效作品","score":0,"comic_feature":" "},
              {"comic_id":44,"comic_name":"无分作品"}
            ]}}}
        """.trimIndent()
        val mixed = parser.parseListJson(mixedJson, listUrl)
        assertEquals(listOf("有效作品", "无分作品"), mixed.map { it.title })
        assertEquals(RATING_UNKNOWN, mixed[0].rating)
        assertEquals(RATING_UNKNOWN, mixed[1].rating)
        assertNull(mixed[0].description)
        assertEquals("https://chapter-cover.yyhao.com/file/cover/000/000/044.jpg-300x400", mixed[1].coverUrl)
    }

    @Test
    fun `list json rejects malformed payloads with url context`() {
        val payloads = listOf(
            "not json at all",
            """{"data":{}}""",
            """{"data":{"page":{"total_page":1,"current_page":1}}}""",
            """{"data":{"page":{"current_page":1,"comic_list":[]}}}""",
            """{"data":{"page":{"total_page":-1,"current_page":1,"comic_list":[]}}}""",
            """{"data":{"page":{"total_page":1,"current_page":0,"comic_list":[]}}}""",
        )
        for (payload in payloads) {
            val error = assertThrowable<ParseException>(payload) {
                parser.parseListJson(payload, listUrl)
            }
            assertEquals(listUrl, error.url)
            assertTrue(error.shortMessage.orEmpty().contains("知音漫客"), error.shortMessage)
        }
        val emptyJson = """{"data":{"page":{"total_page":0,"current_page":1,"comic_list":[]}}}"""
        assertTrue(parser.parseListJson(emptyJson, listUrl).isEmpty())
    }

    @Test
    fun `list out of range returns empty even when payload carries decoy items`() {
        assertTrue(parser.parseListJson(readFixture("list_out_of_range.json"), listUrl).isEmpty())
        assertTrue(parser.parseListJson(readFixture("list_page1.json"), listUrl, requestedPage = 194).isEmpty())
        assertTrue(
            parser.parseListJson(readFixture("list_out_of_range.json"), listUrl, requestedPage = 1).isEmpty(),
        )
    }

    @Test
    fun `cover url builds 9-digit three-part path`() {
        assertEquals(
            "https://chapter-cover.yyhao.com/file/cover/000/000/101.jpg-300x400",
            parser.buildCoverUrl(101L),
        )
        assertEquals(
            "https://chapter-cover.yyhao.com/file/cover/000/001/966.jpg-300x400",
            parser.buildCoverUrl(1966L),
        )
        assertEquals(
            "https://chapter-cover.yyhao.com/file/cover/000/000/005.jpg-300x400",
            parser.buildCoverUrl(5L),
        )
        assertEquals(
            "https://chapter-cover.yyhao.com/file/cover/123/456/789.jpg-300x400",
            parser.buildCoverUrl(123456789L),
        )
    }

    @Test
    fun `offline list request sends required headers`() = runBlocking {
        val captured = mutableListOf<Headers>()
        val context = OfflineContentLoaderContext(
            mapOf(listUrl to "zymk/list_page1.json"),
            responseTypes = mapOf(listUrl to "application/json; charset=utf-8"),
            transformBody = { request, body ->
                captured += request.headers
                body
            },
        )
        val offlineParser = Zymk(context)
        val items = offlineParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)

        assertEquals(3, items.size)
        assertEquals(listOf(listUrl), context.requests)
        val headers = captured.single()
        assertEquals(UserAgents.CHROME_MOBILE, headers["User-Agent"])
        assertEquals("https://m.zymk.cn/", headers["Referer"])
        assertEquals("XMLHttpRequest", headers["X-Requested-With"])
        assertEquals("zh-CN,zh;q=0.9", headers["Accept-Language"])
    }

    @Test
    fun `search fixtures hit and empty queries return zero`() = runBlocking {
        val hit = parser.parseListJson(readFixture("search_hit.json"), searchUrl)
        assertEquals(2, hit.size)
        assertEquals("凤逆天下", hit[0].title)
        assertEquals("/101/", hit[0].url)
        assertEquals("战神狂妃：凤倾天下", hit[1].title)
        assertEquals("/5322/", hit[1].url)
        assertEquals("https://chapter-cover.yyhao.com/file/cover/000/005/322.jpg-300x400", hit[1].coverUrl)
        assertEquals(0.9423f, hit[1].rating, 0.0001f)

        val garbage1 = "zzqxjvkwp"
        val garbage2 = "qwertyuiop987654"
        val garbage1Url = "$domain/apinew/getsortlist_new?key=$garbage1&page=1&client-type=wap"
        val garbage2Url = "$domain/apinew/getsortlist_new?key=$garbage2&page=1&client-type=wap"
        val context = OfflineContentLoaderContext(
            mapOf(
                searchUrl to "zymk/search_hit.json",
                garbage1Url to "zymk/search_empty_zzqxjvkwp.json",
                garbage2Url to "zymk/search_empty_qwertyuiop987654.json",
            ),
            responseTypes = mapOf(
                searchUrl to "application/json; charset=utf-8",
                garbage1Url to "application/json; charset=utf-8",
                garbage2Url to "application/json; charset=utf-8",
            ),
        )
        val offlineParser = Zymk(context)

        val hits = offlineParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "凤逆天下"))
        assertEquals(2, hits.size)
        assertEquals("凤逆天下", hits[0].title)
        assertTrue(
            offlineParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = garbage1)).isEmpty(),
        )
        assertTrue(
            offlineParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = garbage2)).isEmpty(),
        )
        assertEquals(listOf(searchUrl, garbage1Url, garbage2Url), context.requests)
    }

    @Test
    fun `out of range http 500 falls back to page one total and is cached`() = runBlocking {
        val outUrl = "$domain/apinew/getsortlist_new?type=all&sort=click&page=194&client-type=wap"
        val context = OfflineContentLoaderContext(
            mapOf(
                listUrl to "zymk/list_page1.json",
                outUrl to "zymk/list_out_of_range.json",
            ),
            responseCodes = mapOf(outUrl to 500),
            responseTypes = mapOf(
                listUrl to "application/json; charset=utf-8",
                outUrl to "application/json; charset=utf-8",
            ),
        )
        val offlineParser = Zymk(context)

        assertTrue(offlineParser.getListPage(194, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertTrue(offlineParser.getListPage(194, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(outUrl, listUrl), context.requests)
    }

    @Test
    fun `empty page one is refetched instead of permanently short-circuited`() = runBlocking {
        val emptyJson = """{"data":{"page":{"total_page":0,"current_page":1,"comic_list":[]}}}"""
        var requestCount = 0
        val context = OfflineContentLoaderContext(
            mapOf(listUrl to "zymk/list_page1.json"),
            responseTypes = mapOf(listUrl to "application/json; charset=utf-8"),
            transformBody = { _, body ->
                requestCount += 1
                if (requestCount == 1) emptyJson else body
            },
        )
        val offlineParser = Zymk(context)

        assertTrue(offlineParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertEquals(3, offlineParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).size)
        assertEquals(listOf(listUrl, listUrl), context.requests)
    }

    @Test
    fun `http 500 within total page is rethrown instead of swallowed`() = runBlocking {
        val page2Url = "$domain/apinew/getsortlist_new?type=all&sort=click&page=2&client-type=wap"
        val context = OfflineContentLoaderContext(
            mapOf(
                listUrl to "zymk/list_page1.json",
                page2Url to "zymk/list_page1.json",
            ),
            responseCodes = mapOf(page2Url to 500),
            responseTypes = mapOf(
                listUrl to "application/json; charset=utf-8",
                page2Url to "application/json; charset=utf-8",
            ),
        )
        val offlineParser = Zymk(context)

        val error = assertThrowable<HttpStatusException>("failed page") {
            runBlocking {
                offlineParser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }
        }
        assertEquals(500, error.statusCode)
        assertEquals(listOf(page2Url, listUrl), context.requests)
    }

    @Test
    fun `detail fixture parses header, tags, score and reverses chapter list`() {
        val doc = fixtureDocument("detail.html")
        val details = parser.parseDetails(doc)
            ?: error("details should be parsed from detail.html")

        assertEquals("凤逆天下", details.title)
        assertEquals("飒飒动漫", details.author)
        assertEquals(
            "https://chapter-cover.yyhao.com/file/cover/000/000/101.jpg-300x400",
            details.coverUrl,
        )
        assertTrue(details.description.orEmpty().startsWith("【独家/每周五更新】"))
        assertEquals(ContentState.ONGOING, details.state)
        assertEquals(0.97f, details.rating, 0.0001f)
        val tagList = details.tags.toList()
        assertEquals(listOf("穿越", "玄幻", "热血", "连载", "少女", "飒漫画"), tagList.map { it.title })
        assertEquals(listOf("17", "7", "5", "23", "26", "30"), tagList.map { it.key })
        assertTrue(tagList.all { it.source == ContentParserSource.ZYMK })

        val chapters = parser.parseChapterList(doc, "101")
        assertEquals(4, chapters.size)
        assertEquals(listOf("1话", "2话", "3话", "2月16日请假条"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f, 3f, 4f), chapters.map { it.number })
        assertEquals(
            listOf("/101/168663.html", "/101/168664.html", "/101/168665.html", "/101/433822.html"),
            chapters.map { it.url },
        )
        assertEquals(listOf(oldUptime, oldUptime, oldUptime, announceUptime), chapters.map { it.uploadDate })
        assertEquals(4, chapters.map { it.id }.toSet().size)
        assertEquals(parser.generateUid("/101/168663.html"), chapters[0].id)
        assertTrue(chapters.all { it.source == ContentParserSource.ZYMK })
        assertTrue(chapters.all { it.volume == 0 && it.scanlator == null && it.branch == null })
    }

    @Test
    fun `removed work has no chapters and fails with parse exception`() = runBlocking {
        val doc = fixtureDocument("detail_removed.html")
        assertTrue(parser.parseChapterList(doc, "5322").isEmpty())
        assertNull(parser.parseDetails(Jsoup.parse("<html><body>页面出错了_知音漫客网</body></html>")))

        val removedUrl = "$domain/5322/"
        val context = OfflineContentLoaderContext(mapOf(removedUrl to "zymk/detail_removed.html"))
        val offlineParser = Zymk(context)
        val manga = Content(
            id = offlineParser.generateUid("/5322/"),
            title = "战神狂妃：凤倾天下",
            altTitles = emptySet(),
            url = "/5322/",
            publicUrl = removedUrl,
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = offlineParser.source,
        )
        val error = captureParseError(removedUrl) {
            offlineParser.getDetails(manga)
        }
        assertTrue(error.shortMessage.orEmpty().contains("下架"), error.shortMessage)
        assertEquals(listOf(removedUrl), context.requests)
    }

    @Test
    fun `offline get details enriches list item and returns chapters`() = runBlocking {
        val context = OfflineContentLoaderContext(mapOf(detailUrl to "zymk/detail.html"))
        val offlineParser = Zymk(context)
        val listItem = offlineParser.parseListJson(readFixture("list_page1.json"), listUrl).first()

        val detailed = offlineParser.getDetails(listItem)

        assertEquals(listItem.id, detailed.id)
        assertEquals("凤逆天下", detailed.title)
        assertEquals(setOf("飒飒动漫"), detailed.authors)
        assertEquals(
            "https://chapter-cover.yyhao.com/file/cover/000/000/101.jpg-300x400",
            detailed.coverUrl,
        )
        assertTrue(detailed.description.orEmpty().startsWith("【独家/每周五更新】"))
        assertEquals(ContentState.ONGOING, detailed.state)
        assertEquals(0.97f, detailed.rating, 0.0001f)
        assertEquals(listOf("17", "7", "5", "23", "26", "30"), detailed.tags.map { it.key })
        val detailedChapters = detailed.chapters.orEmpty()
        assertEquals(4, detailedChapters.size)
        assertEquals("1话", detailedChapters.first().title)
        assertEquals(1f, detailedChapters.first().number)
        assertEquals(listOf(detailUrl), context.requests)
    }

    @Test
    fun `chapter fixture builds 31 encoded image urls and offline get pages`() = runBlocking {
        val pages = parser.parseChapterPages(readFixture("chapter.html"), chapterUrl)
        assertEquals(31, pages.size)
        val prefix = "https://mhpic.yyhao.com/comic/F/%E5%87%A4%E9%80%86%E5%A4%A9%E4%B8%8B/" +
            "%E7%AC%AC1%E8%AF%9DF2_131600/"
        assertEquals("${prefix}1.jpg-zymk.middle", pages.first().url)
        assertEquals("${prefix}31.jpg-zymk.middle", pages.last().url)
        assertTrue(pages.all { it.preview == null })
        assertTrue(pages.all { it.source == ContentParserSource.ZYMK })
        assertEquals(31, pages.map { it.id }.toSet().size)

        val context = OfflineContentLoaderContext(
            mapOf(chapterUrl to "zymk/chapter.html"),
            responseTypes = mapOf(chapterUrl to "text/html; charset=utf-8"),
        )
        val offlineParser = Zymk(context)
        val chapter = ContentChapter(
            id = offlineParser.generateUid("/101/168663.html"),
            title = "1话",
            number = 1f,
            volume = 0,
            url = "/101/168663.html",
            scanlator = null,
            uploadDate = oldUptime,
            branch = null,
            source = offlineParser.source,
        )
        val offlinePages = offlineParser.getPages(chapter)
        assertEquals(31, offlinePages.size)
        assertEquals(offlinePages.first().url, offlineParser.getPageUrl(offlinePages.first()))
        assertEquals(offlinePages.last().url, offlineParser.getPageUrl(offlinePages.last()))
        assertEquals(listOf(chapterUrl), context.requests)
    }

    @Test
    fun `vip fixture is rejected with chapter url before anything else`() = runBlocking {
        val directError = captureParseError(vipChapterUrl) {
            parser.parseChapterPages(readFixture("chapter_vip.html"), vipChapterUrl)
        }
        assertTrue(directError.shortMessage.orEmpty().contains("付费"), directError.shortMessage)
        assertTrue(directError.shortMessage.orEmpty().contains("会员"), directError.shortMessage)
        assertTrue(directError.message.orEmpty().contains(vipChapterUrl))

        val context = OfflineContentLoaderContext(mapOf(vipChapterUrl to "zymk/chapter_vip.html"))
        val offlineParser = Zymk(context)
        val chapter = ContentChapter(
            id = offlineParser.generateUid("/2895/366190.html"),
            title = "会员专属番外",
            number = 1f,
            volume = 0,
            url = "/2895/366190.html",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = offlineParser.source,
        )
        val offlineError = captureParseError(vipChapterUrl) {
            offlineParser.getPages(chapter)
        }
        assertTrue(offlineError.shortMessage.orEmpty().contains("付费"), offlineError.shortMessage)
        assertEquals(listOf(vipChapterUrl), context.requests)
    }

    @Test
    fun `chapter_type 2 free chapter and paid-titled free notice remain readable`() {
        val fixture = readFixture("chapter.html")
        val typeTwo = fixture.replace("chapter_type:1", "chapter_type:2")
        assertEquals(31, parser.parseChapterPages(typeTwo, chapterUrl).size)

        val freeNotice = fixture
            .replace("chapter_name:\"1话\"", "chapter_name:\"付费通知\"")
            .replace("chapter_title:\"神秘的黑玉1\"", "chapter_title:\"付费通知\"")
            .replace("chapter_type:1", "chapter_type:2")
        assertEquals(31, parser.parseChapterPages(freeNotice, chapterUrl).size)
    }

    @Test
    fun `chapter lock flags and price reject only for permission flags`() = runBlocking {
        val fixture = readFixture("chapter.html")
        val lockedVariants = listOf(
            fixture.replace(",is_vip:0,", ",is_vip:1,"),
            fixture.replace(",price:0,", ",price:1,"),
            fixture.replace(",download_price:0,", ",download_price:0.5,"),
            fixture.replace(",charge_level:0,", ",charge_level:1,"),
        )
        for (html in lockedVariants) {
            val error = captureParseError(chapterUrl) {
                parser.parseChapterPages(html, chapterUrl)
            }
            assertTrue(error.shortMessage.orEmpty().contains("付费"), error.shortMessage)
            assertTrue(error.shortMessage.orEmpty().contains("绕过"), error.shortMessage)
        }
    }

    @Test
    fun `missing or invalid billing fields fail closed with chapter url`() = runBlocking {
        val fixture = readFixture("chapter.html")
        val invalidVariants = listOf(
            fixture.replace(",is_vip:0,", ","),
            fixture.replace(",price:0,", ","),
            fixture.replace(",download_price:0,", ","),
            fixture.replace(",charge_level:0,", ","),
            fixture.replace(",is_vip:0,", ",is_vip:\"unknown\","),
            fixture.replace(",price:0,", ",price:\"unknown\","),
        )
        for (html in invalidVariants) {
            val error = captureParseError(chapterUrl) {
                parser.parseChapterPages(html, chapterUrl)
            }
            assertTrue(error.shortMessage.orEmpty().contains("计费字段"), error.shortMessage)
            assertTrue(error.shortMessage.orEmpty().contains("权限"), error.shortMessage)
        }
    }

    @Test
    fun `chapter malformed pages fail with chapter url`() = runBlocking {
        val fixture = readFixture("chapter.html")
        val malformed = listOf(
            "<html><body><h1>页面出错了_知音漫客网</h1></body></html>",
            fixture.replace("start_var:1,end_var:31", "start_var:5,end_var:4"),
            fixture.replace("chapter_addr_original:\"F/凤逆天下/第1话F2_131600/\"", "chapter_addr_original:\"\""),
            fixture.replace("end_var:31", "end_var:\"abc\""),
            fixture.replace("start_var:1", "start_var:0"),
            fixture.replace("image_suffix:\".jpg\",", ""),
            fixture.substringBefore("})"),
        )
        for (html in malformed) {
            val error = captureParseError(chapterUrl) {
                parser.parseChapterPages(html, chapterUrl)
            }
            assertTrue(error.shortMessage.orEmpty().contains("知音漫客"), error.shortMessage)
        }
    }

    @Test
    fun `chapter inline config supports single quotes, unicode escapes and nested strings`() {
        val html = """
            <html><body><script>
            __cr.init({
              chapter_id: 7,
              chapter_addr_original: "/A/\u6d4b\u8bd5/章/",
              domain: 'img.example.com',
              image_suffix: '.jpg',
              comic_size: '-s',
              start_var: 2,
              end_var: 3,
              is_vip: 0,
              price: 0,
              download_price: 0,
              charge_level: 0,
              note: "a } b",
              chapter_image: {low: 'x', middle: "y"}
            })
            </script></body></html>
        """.trimIndent()
        val pages = parser.parseChapterPages(html, chapterUrl)
        assertEquals(2, pages.size)
        val prefix = "https://mhpic.img.example.com/comic/A/%E6%B5%8B%E8%AF%95/%E7%AB%A0/"
        assertEquals("${prefix}2.jpg-s", pages[0].url)
        assertEquals("${prefix}3.jpg-s", pages[1].url)
    }

    @Test
    fun `encode url path preserves safe characters and percent encodes by code point`() {
        assertEquals("AZaz09-._~/", parser.encodeUrlPath("AZaz09-._~/"))
        assertEquals("", parser.encodeUrlPath(""))
        assertEquals("/", parser.encodeUrlPath("/"))
        assertEquals("a%20b", parser.encodeUrlPath("a b"))
        assertEquals("%E5%87%A4%E9%80%86%E5%A4%A9%E4%B8%8B", parser.encodeUrlPath("凤逆天下"))
        assertEquals("%F0%9F%98%80", parser.encodeUrlPath("😀"))
        assertEquals("%23%3F%25%5B%5D%28%29", parser.encodeUrlPath("#?%[]()"))
        assertEquals(
            "F/%E5%87%A4%E9%80%86%E5%A4%A9%E4%B8%8B/%E7%AC%AC1%E8%AF%9DF2_131600/",
            parser.encodeUrlPath("F/凤逆天下/第1话F2_131600/"),
        )
    }

    @Test
    fun `long escaped config strings parse without stack overflow on small stack thread`() {
        val doubleSuffix = buildString(60_000) {
            repeat(15_000) { append("a\\\"'") }
        }
        val singleSuffix = buildString(60_000) {
            repeat(15_000) { append("b'\"\\") }
        }
        assertEquals(60_000, doubleSuffix.length)
        assertEquals(60_000, singleSuffix.length)
        // 解码后为 59,999 个 '0' 加 1 个 '7'，验证带转义的超长数字字符串仍解析为 7。
        val escapedChapterId = "\\0".repeat(30_000) + "0".repeat(29_999) + "7"
        val html = """
            <html><body><script>
            __cr.init({
              chapter_id: "$escapedChapterId",
              chapter_addr_original: "F/凤逆天下/第1话F2_131600/",
              domain: "img.example.com",
              image_suffix: "${encodeJsString(doubleSuffix, '"')}",
              comic_size: '${encodeJsString(singleSuffix, '\'')}',
              start_var: 1,
              end_var: 2,
              is_vip: 0,
              price: 0,
              download_price: 0,
              charge_level: 0
            })
            </script></body></html>
        """.trimIndent()

        var failure: Throwable? = null
        var pages: List<ContentPage> = emptyList()
        val thread = Thread(
            null,
            {
                try {
                    pages = parser.parseChapterPages(html, chapterUrl)
                } catch (t: Throwable) {
                    failure = t
                }
            },
            "zymk-small-stack",
            256L * 1024L,
        )
        thread.start()
        thread.join()

        assertNull(failure, "Unexpected failure: $failure")
        assertEquals(2, pages.size)
        val prefix = "https://mhpic.img.example.com/comic/F/%E5%87%A4%E9%80%86%E5%A4%A9%E4%B8%8B/" +
            "%E7%AC%AC1%E8%AF%9DF2_131600/"
        assertEquals("${prefix}1$doubleSuffix$singleSuffix", pages[0].url)
        assertEquals("${prefix}2$doubleSuffix$singleSuffix", pages[1].url)
        assertEquals(parser.generateUid("7#0"), pages[0].id)
        assertEquals(parser.generateUid("7#1"), pages[1].id)
    }

    private fun encodeJsString(value: String, quote: Char): String = buildString(value.length + 32) {
        for (c in value) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> if (quote == '"') append("\\\"") else append(c)
                '\'' -> if (quote == '\'') append("\\'") else append(c)
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    private fun readFixture(name: String): String = requireNotNull(
        javaClass.getResourceAsStream("/fixtures/zymk/$name"),
    ) {
        "Missing fixture: $name"
    }.bufferedReader(Charsets.UTF_8).use { it.readText() }

    private fun fixtureDocument(name: String): Document = Jsoup.parse(readFixture(name), detailUrl)

    private inline fun <reified T : Throwable> assertThrowable(
        message: String,
        crossinline block: () -> Unit,
    ): T {
        val error = assertThrows(T::class.java) { block() }
        assertTrue(error.message.orEmpty().isNotEmpty(), message)
        return error
    }

    private suspend fun captureParseError(
        expectedUrl: String,
        block: suspend () -> Unit,
    ): ParseException {
        val error = try {
            block()
            error("Expected ParseException for $expectedUrl")
        } catch (e: ParseException) {
            e
        }
        assertEquals(expectedUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("知音漫客"), error.shortMessage)
        return error
    }
}
