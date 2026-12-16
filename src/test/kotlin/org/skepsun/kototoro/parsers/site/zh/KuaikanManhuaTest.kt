package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

class KuaikanManhuaTest {

    private val host = "www.kuaikanmanhua.com"
    private val baseUrl = "https://$host"
    private val searchApi = "https://api.kkmh.com/v1/search/topic"

    private val listUrl = "$baseUrl/tag/0?region=1&pays=0&state=0&sort=2&page=1"
    private val detailUrl = "$baseUrl/web/topic/21881/"
    private val publicChapterUrl = "$baseUrl/webs/comic-next/682699"
    private val lockedChapterUrl = "$baseUrl/webs/comic-next/682705"
    private val searchHitUrl = "$searchApi?q=%E9%94%99%E6%92%A9&since=0&size=20"

    private fun parser(context: OfflineContentLoaderContext = OfflineContentLoaderContext()) =
        KuaikanManhua(context)

    private fun seed(parser: KuaikanManhua, rawUrl: String, title: String = "错撩") = Content(
        id = parser.generateUid("/web/topic/21881/"),
        title = title,
        altTitles = emptySet(),
        url = rawUrl,
        publicUrl = rawUrl,
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.SAFE,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.KUAIKAN,
    )

    private fun chapterSeed(
        parser: KuaikanManhua,
        chapterId: Long,
        title: String = "序章 我要当你小舅妈",
    ) = ContentChapter(
        id = parser.generateUid("/webs/comic-next/$chapterId"),
        title = title,
        number = 1f,
        volume = 0,
        url = "/webs/comic-next/$chapterId",
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = parser.source,
    )

    private fun tags(parser: KuaikanManhua, vararg titles: String) =
        titles.map { ContentTag(it, it, parser.source) }.toSet()

    @Test
    fun `exposes source metadata, config keys and request headers`() {
        val parser = parser()
        assertEquals(ContentParserSource.KUAIKAN, parser.source)
        assertEquals("zh", parser.source.locale)
        assertEquals(ContentType.MANGA, parser.source.contentType)
        assertEquals(42, parser.pageSize)
        assertEquals(listOf("www.kuaikanmanhua.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("www.kuaikanmanhua.com", parser.configKeyDomain.defaultValue)
        val keys = mutableListOf<ConfigKey<*>>().also { parser.onCreateConfig(it) }
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(listOf(parser.configKeyDomain, userAgentKey), keys)

        val headers = parser.getRequestHeaders()
        assertEquals("https://$host/", headers["Referer"])
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(headers["Accept"]?.contains("text/html") == true)
        assertEquals("zh-CN,zh;q=0.9", headers["Accept-Language"])
    }

    @Test
    fun `exposes sort orders and real tag filter options`() = runBlocking {
        val parser = parser()
        assertEquals(setOf(SortOrder.POPULARITY, SortOrder.UPDATED), parser.availableSortOrders)
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)

        val options = parser.getFilterOptions()
        assertEquals(
            listOf(
                "20" to "恋爱",
                "46" to "古风",
                "74" to "校园",
                "65" to "悬疑",
                "22" to "奇幻",
                "67" to "热血",
                "23" to "剧情",
                "71" to "搞笑",
            ),
            options.availableTags.map { it.key to it.title },
        )
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertEquals(1, options.tagGroups.size)
        assertEquals("题材", options.tagGroups.single().title)
        assertEquals(options.availableTags, options.tagGroups.single().tags)
        assertEquals(setOf(ContentState.ONGOING, ContentState.FINISHED), options.availableStates)
        assertTrue(options.availableContentRating.isEmpty())
        assertTrue(options.availableContentTypes.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `builds browse, tag, sort and search urls`() {
        val parser = parser()
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=0&sort=2&page=1",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=0&sort=3&page=2",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        val romance = ContentListFilter(
            tags = setOf(ContentTag("恋爱", "20", parser.source)),
        )
        assertEquals(
            "$baseUrl/tag/20?region=1&pays=0&state=0&sort=3&page=2",
            parser.buildListUrl(2, SortOrder.UPDATED, romance),
        )
        val chineseRomance = ContentListFilter(
            tags = setOf(ContentTag("恋爱", "恋爱", parser.source)),
        )
        assertEquals(
            "$baseUrl/tag/20?region=1&pays=0&state=0&sort=3&page=2",
            parser.buildListUrl(2, SortOrder.UPDATED, chineseRomance),
        )
        val unknownTag = ContentListFilter(
            tags = setOf(ContentTag("未知", "9999", parser.source)),
        )
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=0&sort=2&page=1",
            parser.buildListUrl(1, SortOrder.POPULARITY, unknownTag),
        )
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=0&sort=2&page=1",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=1&sort=2&page=1",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.ONGOING)),
            ),
        )
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=2&sort=2&page=1",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.FINISHED)),
            ),
        )
        assertEquals(
            "$baseUrl/tag/0?region=1&pays=0&state=0&sort=2&page=1",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(states = setOf(ContentState.ONGOING, ContentState.FINISHED)),
            ),
        )

        assertEquals(
            "https://api.kkmh.com/v1/search/topic?q=%E9%94%99%E6%92%A9&since=0&size=20",
            parser.buildSearchUrl(1, "错撩"),
        )
        assertEquals(
            "https://api.kkmh.com/v1/search/topic?q=%E9%94%99%E6%92%A9&since=20&size=20",
            parser.buildSearchUrl(2, " 错撩 "),
        )
        assertEquals(
            parser.buildSearchUrl(1, "错撩"),
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = " 错撩 ")),
        )
    }

    @Test
    fun `parses list page fields, tag filter requests and out of bounds pages`() = runBlocking {
        val romanceUrl = "$baseUrl/tag/20?region=1&pays=0&state=0&sort=3&page=2"
        val oobUrl = "$baseUrl/tag/0?region=1&pays=0&state=0&sort=2&page=9999"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listUrl to "kuaikan/list_page1.html",
                romanceUrl to "kuaikan/list_page1.html",
                oobUrl to "kuaikan/list_oob.html",
            ),
        )
        val parser = parser(context)

        val items = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf(listUrl), context.requests)
        assertEquals(listOf("怦然心动", "甜美的咬痕", "捡到只小狐狸"), items.map { it.title })

        val first = items[0]
        assertEquals(parser.generateUid("/web/topic/766/"), first.id)
        assertEquals("/web/topic/766/", first.url)
        assertEquals("$baseUrl/web/topic/766/", first.publicUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/210207/brBOLprTO.webp-w320.w.jpg", first.coverUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/210701/kEyTiENGJ.webp-w750.jpg", first.largeCoverUrl)
        assertEquals(setOf("※kid岁"), first.authors)
        assertEquals(tags(parser, "日常", "青春", "治愈"), first.tags)
        assertNull(first.state)
        assertEquals("暂无介绍~", first.description)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.SAFE, first.contentRating)
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.chapters)
        assertEquals(parser.source, first.source)

        val second = items[1]
        assertEquals(listOf("逆袭", "奇幻"), second.tags.map { it.title })
        assertEquals(setOf("锐思+伊凯"), second.authors)
        assertEquals("https://hs1-f2.v3mh.com/image/180703/5MTLzw5TQ.webp-w320.w.jpg", second.coverUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/210629/fxJAjkZqf.webp-w750.jpg", second.largeCoverUrl)
        assertEquals(tags(parser, "逆袭", "奇幻"), second.tags)

        val third = items[2]
        assertEquals("叨叨君（主笔）+通幽（编剧）", third.authors.single())
        assertEquals(tags(parser, "奇幻"), third.tags)
        assertNull(third.state)

        val filtered = parser.getListPage(
            page = 2,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(ContentTag("恋爱", "恋爱", parser.source))),
        )
        assertEquals(3, filtered.size)
        assertEquals(romanceUrl, context.requests.last())

        val oob = parser.getListPage(9999, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(oob.isEmpty())
        assertEquals(oobUrl, context.requests.last())
    }

    @Test
    fun `search maps hits and never returns recommendations`() = runBlocking {
        val page2Url = "$searchApi?q=%E9%94%99%E6%92%A9&since=20&size=20"
        val garbageAUrl = "$searchApi?q=zzqxjvkwp&since=0&size=20"
        val garbageBUrl = "$searchApi?q=qwertyuiop987654&since=0&size=20"
        val jsonType = "application/json; charset=utf-8"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                searchHitUrl to "kuaikan/search_hit.json",
                page2Url to "kuaikan/search_empty.json",
                garbageAUrl to "kuaikan/search_empty.json",
                garbageBUrl to "kuaikan/search_empty.json",
            ),
            responseTypes = mapOf(
                searchHitUrl to jsonType,
                page2Url to jsonType,
                garbageAUrl to jsonType,
                garbageBUrl to jsonType,
            ),
        )
        val parser = parser(context)

        val hits = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "错撩"))
        assertEquals(listOf(searchHitUrl), context.requests)
        assertEquals(1, hits.size)
        val hit = hits.single()
        assertEquals("错撩", hit.title)
        assertEquals(parser.generateUid("/web/topic/21881/"), hit.id)
        assertEquals("/web/topic/21881/", hit.url)
        assertEquals("$baseUrl/web/topic/21881/", hit.publicUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/240102/qLTIUuLow.webp-w320.w", hit.coverUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/240103/WcEIZscBe.webp-w750", hit.largeCoverUrl)
        assertEquals(setOf("翘摇（原著）+绿绿绿酱"), hit.authors)
        assertEquals(tags(parser, "恋爱", "总裁"), hit.tags)
        assertTrue(hit.description?.contains("责编：33") == true)
        assertNull(hit.state)
        assertEquals(RATING_UNKNOWN, hit.rating)
        assertEquals(ContentRating.SAFE, hit.contentRating)
        assertNull(hit.chapters)

        val page2 = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter(query = "错撩"))
        assertTrue(page2.isEmpty())
        val garbageA = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "zzqxjvkwp"))
        val garbageB = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = " qwertyuiop987654 "))
        assertTrue(garbageA.isEmpty())
        assertTrue(garbageB.isEmpty())
        assertEquals(listOf(searchHitUrl, page2Url, garbageAUrl, garbageBUrl), context.requests)

        val filteredOnly = parser.parseSearchJson(
            """{"code":200,"message":"OK","data":{"hit":[],"recommend":[{"id":1,"title":"推荐作品"}]}}""",
            garbageAUrl,
        )
        assertTrue(filteredOnly.isEmpty())
        val apiError = assertThrows(ParseException::class.java) {
            parser.parseSearchJson(
                """{"code":500,"message":"error","data":{"hit":[{"id":1,"title":"不应返回"}]}}""",
                garbageAUrl,
            )
        }
        assertTrue(apiError.shortMessage?.contains("500") == true)
        assertEquals(garbageAUrl, apiError.url)

        val noData = assertThrows(ParseException::class.java) {
            parser.parseSearchJson("""{"code":200,"message":"OK"}""", garbageAUrl)
        }
        assertTrue(noData.shortMessage?.contains("data") == true)
        assertEquals(garbageAUrl, noData.url)

        val noHit = assertThrows(ParseException::class.java) {
            parser.parseSearchJson("""{"code":200,"message":"OK","data":{}}""", garbageAUrl)
        }
        assertTrue(noHit.shortMessage?.contains("hit") == true)
        assertEquals(garbageAUrl, noHit.url)

        val badJson = assertThrows(ParseException::class.java) {
            parser.parseSearchJson("<html>not json</html>", garbageAUrl)
        }
        assertTrue(badJson.shortMessage?.contains("搜索接口") == true)
        assertEquals(garbageAUrl, badJson.url)
    }

    @Test
    fun `parses details with chapters, tags and locked titles`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                searchHitUrl to "kuaikan/search_hit.json",
                detailUrl to "kuaikan/detail_21881.html",
            ),
        )
        val parser = parser(context)
        val seed = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "错撩")).single()
        val details = parser.getDetails(seed)
        assertEquals(listOf(searchHitUrl, detailUrl), context.requests)

        assertEquals(seed.id, details.id)
        assertEquals(parser.generateUid("/web/topic/21881/"), details.id)
        assertEquals("错撩", details.title)
        assertEquals("/web/topic/21881/", details.url)
        assertEquals("$baseUrl/web/topic/21881/", details.publicUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/240102/qLTIUuLow.webp-w320.w.jpg", details.coverUrl)
        assertEquals("https://hs1-f2.v3mh.com/image/240103/WcEIZscBe.webp-w750.jpg", details.largeCoverUrl)
        assertEquals(setOf("翘摇（原著）+绿绿绿酱"), details.authors)
        assertEquals(
            listOf(
                ContentTag("恋爱", "恋爱", parser.source),
                ContentTag("都市", "都市", parser.source),
                ContentTag("总裁", "总裁", parser.source),
                ContentTag("古言", "古言", parser.source),
            ),
            details.tags.toList(),
        )
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(details.description?.startsWith("财经美女记者郑书意") == true)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.SAFE, details.contentRating)
        assertTrue(details.altTitles.isEmpty())

        val chapters = requireNotNull(details.chapters)
        assertEquals(4, chapters.size)
        assertEquals(
            listOf(
                "/webs/comic-next/682699",
                "/webs/comic-next/682701",
                "/webs/comic-next/682705",
                "/webs/comic-next/856763",
            ),
            chapters.map { it.url },
        )
        assertEquals(
            listOf(
                "序章 我要当你小舅妈",
                "第1话 扑空",
                "🔒 第4话 进攻",
                "🔒 第94话 出轨？",
            ),
            chapters.map { it.title },
        )
        assertEquals(
            listOf(682699L, 682701L, 682705L, 856763L).map { parser.generateUid("/webs/comic-next/$it") },
            chapters.map { it.id },
        )
        assertEquals(listOf(1f, 2f, 3f, 4f), chapters.map { it.number })
        assertTrue(chapters.all { it.volume == 0 })
        assertTrue(chapters.all { it.uploadDate > 0L })
        assertTrue(chapters.all { it.scanlator == null && it.branch == null })
        assertTrue(chapters.all { it.source == parser.source })
        assertFalse(chapters[0].title.orEmpty().startsWith("🔒"))
        assertFalse(chapters[1].title.orEmpty().startsWith("🔒"))
        assertTrue(chapters[2].title.orEmpty().startsWith("🔒 "))
        assertTrue(chapters[3].title.orEmpty().startsWith("🔒 "))
    }

    @Test
    fun `resolves topic id from supported seed urls and rejects unknown urls`() = runBlocking {
        val variants = listOf(
            "21881",
            "/web/topic/21881/",
            "/web/topic/21881",
            "https://$host/web/topic/21881/?from=search",
        )
        for (variant in variants) {
            val context = OfflineContentLoaderContext(
                fixtures = mapOf(detailUrl to "kuaikan/detail_21881.html"),
            )
            val parser = parser(context)
            val details = parser.getDetails(seed(parser, variant))
            assertEquals("错撩", details.title)
            assertEquals(detailUrl, context.requests.single())
        }

        val context = OfflineContentLoaderContext()
        val parser = parser(context)
        val invalid = assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "https://$host/about")) }
        }
        assertTrue(invalid.shortMessage?.contains("地址无法识别") == true)
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `parses nested topic info fallback and missing field errors`() {
        val parser = parser()
        val nestedTopicHtml = """
            <script>window.__NUXT__={layout:"default",data:[{res:{code:200,message:"ok",data:{topic_info:{
            id:42,title:"备用作品",tags:["悬疑","奇幻"],user:{nickname:"作者甲"},update_status:"已完结",
            description:" 简介 ",
            comics:[
            {id:1001,title:"第1话 开始",locked:false,locked_code:200},
            {id:1002,title:"",locked:true,locked_code:10103}
            ]}}}}]};</script>
        """.trimIndent()
        val nestedTopicUrl = "$baseUrl/web/topic/42/"
        val details = parser.parseDetailsPage(nestedTopicHtml, nestedTopicUrl)
        assertEquals("备用作品", details.title)
        assertEquals(parser.generateUid("/web/topic/42/"), details.id)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(setOf("作者甲"), details.authors)
        assertEquals(tags(parser, "悬疑", "奇幻"), details.tags)
        assertEquals("简介", details.description)
        assertNull(details.coverUrl)
        val chapters = requireNotNull(details.chapters)
        assertEquals(2, chapters.size)
        assertEquals(listOf("第1话 开始", "🔒 第2话"), chapters.map { it.title })
        assertEquals(listOf(1f, 2f), chapters.map { it.number })

        val seedWithCover = seed(parser, nestedTopicUrl).copy(
            coverUrl = "https://img.test/list-cover.jpg",
            largeCoverUrl = "https://img.test/list-large.jpg",
        )
        val detailsWithSeed = parser.parseDetailsPage(nestedTopicHtml, nestedTopicUrl, seedWithCover)
        assertEquals("https://img.test/list-cover.jpg", detailsWithSeed.coverUrl)
        assertEquals("https://img.test/list-large.jpg", detailsWithSeed.largeCoverUrl)

        val nestedResHtml = """
            <script>window.__NUXT__={layout:"default",data:[{res:{code:200,message:"ok",data:{
            topic_info:{id:43,title:"备选章节",user:{nickname:"作者乙"}},
            comics:[{id:2001,title:"第3话",locked_code:200,is_free:true}]
            }}}]};</script>
        """.trimIndent()
        val alt = parser.parseDetailsPage(nestedResHtml, "$baseUrl/web/topic/43/")
        val altChapters = requireNotNull(alt.chapters)
        assertEquals(1, altChapters.size)
        assertEquals(1f, altChapters.single().number)

        val missingTopicHtml = """<script>window.__NUXT__={layout:"default",data:[{comics:[]}]};</script>"""
        val missingTopic = assertThrows(ParseException::class.java) {
            parser.parseDetailsPage(missingTopicHtml, detailUrl)
        }
        assertTrue(missingTopic.shortMessage?.contains("topicInfo") == true)
        assertEquals(detailUrl, missingTopic.url)

        val missingChaptersHtml = """
            <script>window.__NUXT__={layout:"default",data:[{topicInfo:{id:21881,title:"错撩"}}]};</script>
        """.trimIndent()
        val missingChapters = assertThrows(ParseException::class.java) {
            parser.parseDetailsPage(missingChaptersHtml, detailUrl)
        }
        assertTrue(missingChapters.shortMessage?.contains("章节列表") == true)

        val missingTitleHtml = """
            <script>window.__NUXT__={layout:"default",data:[{topicInfo:{id:21881,title:""},comics:[]}]};</script>
        """.trimIndent()
        val missingTitle = assertThrows(ParseException::class.java) {
            parser.parseDetailsPage(missingTitleHtml, detailUrl)
        }
        assertTrue(missingTitle.shortMessage?.contains("标题") == true)
    }

    @Test
    fun `parse page data errors include site context and field names`() {
        val parser = parser()
        val url = "$baseUrl/web/topic/33000/"
        val noPayload = assertThrows(ParseException::class.java) {
            parser.parseDetailsPage("<html><body>没有内联数据</body></html>", url)
        }
        assertTrue(noPayload.shortMessage?.contains("快看漫画") == true)
        assertTrue(noPayload.shortMessage?.contains("网页数据解析失败") == true)
        assertTrue(noPayload.cause is KuaikanPayloadException)
        assertEquals(url, noPayload.url)

        val missingListHtml = """<script>window.__NUXT__={layout:"default",data:[{}]};</script>"""
        val missingList = assertThrows(ParseException::class.java) {
            parser.parseListPage(missingListHtml, listUrl)
        }
        assertTrue(missingList.shortMessage?.contains("dataList") == true)
        assertEquals(listUrl, missingList.url)

        val malformed = assertThrows(KuaikanPayloadException::class.java) {
            KuaikanNuxtPayload.parse(
                "<script>window.__NUXT__=(function(a){return {x:a}}(Array(10001)));</script>",
            )
        }
        assertTrue(malformed.message?.contains("Array(n)") == true)

        val tooManyArrays = assertThrows(KuaikanPayloadException::class.java) {
            KuaikanNuxtPayload.parse(
                "<script>window.__NUXT__={a:Array(6000),b:Array(6000)};</script>",
            )
        }
        assertTrue(tooManyArrays.message?.contains("累计") == true)

        val nonFinite = assertThrows(KuaikanPayloadException::class.java) {
            KuaikanNuxtPayload.parse(
                """<script>window.__NUXT__={layout:"default",data:[{rating:1e999}]};</script>""",
            )
        }
        assertTrue(nonFinite.message?.contains("浮点数") == true)
        val nonFinitePage = assertThrows(ParseException::class.java) {
            parser.parseDetailsPage(
                """<script>window.__NUXT__={layout:"default",data:[{rating:1e999}]};</script>""",
                url,
            )
        }
        assertTrue(nonFinitePage.cause is KuaikanPayloadException)
        assertEquals(url, nonFinitePage.url)

        val missingMarker = assertThrows(KuaikanPayloadException::class.java) {
            KuaikanNuxtPayload.parse("<html><body></body></html>")
        }
        assertTrue(missingMarker.message?.contains("window.__NUXT__") == true)
    }

    @Test
    fun `parses public chapter images, prefers url1280 and attaches referer`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(publicChapterUrl to "kuaikan/chapter_public_682699.html"),
        )
        val parser = parser(context)
        val chapter = chapterSeed(parser, 682699)
        val pages = parser.getPages(chapter)
        assertEquals(listOf(publicChapterUrl), context.requests)
        assertEquals(2, pages.size)

        val firstUrl = "https://hs1-p1.v3mh.com/image/c682699/240116/TNlyeXqKc.webp-t.w1280.jpg.h?sign=test&t=test"
        val secondUrl = "https://hs1-p1.v3mh.com/image/c682699/240116/tKyLoZFsD.webp-t.w1280.jpg.h?sign=test&t=test"
        assertEquals(listOf(firstUrl, secondUrl), pages.map { it.url })
        assertFalse(pages.any { it.url.contains("Fallback") })
        assertFalse(pages.any { it.url.contains("w640") })
        assertEquals(
            listOf(
                parser.generateUid("/webs/comic-next/682699#0"),
                parser.generateUid("/webs/comic-next/682699#1"),
            ),
            pages.map { it.id },
        )
        assertTrue(pages.all { it.preview == null })
        assertTrue(pages.all { it.source == parser.source })
        assertTrue(pages.all { it.headers == mapOf("Referer" to publicChapterUrl) })
        assertEquals(firstUrl, parser.getPageUrl(pages[0]))
        assertEquals(secondUrl, parser.getPageUrl(pages[1]))
    }

    @Test
    fun `rejects locked chapters before requesting images`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(lockedChapterUrl to "kuaikan/chapter_locked_682705.html"),
        )
        val parser = parser(context)
        val chapter = chapterSeed(parser, 682705, "🔒 第4话 进攻")
        val error = assertThrows(AuthRequiredException::class.java) {
            runBlocking { parser.getPages(chapter) }
        }
        assertEquals(parser.source, error.source)
        assertEquals(listOf(lockedChapterUrl), context.requests)
    }

    @Test
    fun `parses nested chapter images and rejects empty or error responses`() {
        val parser = parser()
        val pageUrl = "$baseUrl/webs/comic-next/900"
        val fallbackHtml = """
            <script>window.__NUXT__={layout:"default",data:[{
            status:200,res:{code:200,message:"ok",data:{comic_info:{
            id:900,locked:false,comic_images:[
            {width:1280,height:1000,
            url:"https:\u002F\u002Fimg.test\u002Fa640.jpg",
            url1280:"https://img.test/a1280.jpg"},
            {width:1280,height:1000,url:"https://img.test/b640.jpg"},
            {width:1280,height:1000,url:"https://img.test/c640.jpg",url1280:"javascript:void(0);"}
            ]}}}
            }]};</script>
        """.trimIndent()
        val fallbackPages = parser.parseChapterPayload(fallbackHtml, pageUrl, 900)
        assertEquals(
            listOf(
                "https://img.test/a1280.jpg",
                "https://img.test/b640.jpg",
                "https://img.test/c640.jpg",
            ),
            fallbackPages.map { it.url },
        )
        assertTrue(fallbackPages.all { it.headers?.get("Referer") == pageUrl })

        val vipStatusHtml = """
            <script>window.__NUXT__={layout:"default",data:[{
            status:10105,res:{code:200,data:{comic_info:{id:900,locked:false}}},
            comicInfo:{id:900,locked:false,comicImages:[{url:"https://img.test/vip.jpg"}]}
            }]};</script>
        """.trimIndent()
        assertThrows(AuthRequiredException::class.java) {
            parser.parseChapterPayload(vipStatusHtml, pageUrl, 900)
        }

        val resLockedHtml = """
            <script>window.__NUXT__={layout:"default",data:[{
            status:200,res:{code:10103,message:"ok",data:{comic_info:{id:900,locked:false}}},
            comicInfo:{id:900,locked:false,comicImages:[{url:"https://img.test/locked.jpg"}]}
            }]};</script>
        """.trimIndent()
        assertThrows(AuthRequiredException::class.java) {
            parser.parseChapterPayload(resLockedHtml, pageUrl, 900)
        }

        val emptyImagesHtml = """
            <script>window.__NUXT__={layout:"default",data:[{
            status:200,res:{code:200,data:{comic_info:{id:900,locked:false,comic_images:[]}}},
            comicInfo:{id:900,locked:false,comicImages:[]}
            }]};</script>
        """.trimIndent()
        val emptyError = assertThrows(ParseException::class.java) {
            parser.parseChapterPayload(emptyImagesHtml, pageUrl, 900)
        }
        assertTrue(emptyError.shortMessage?.contains("付费") == true)
        assertTrue(emptyError.shortMessage?.contains("会员") == true)
        assertEquals(pageUrl, emptyError.url)

        val errorStatusHtml = """
            <script>window.__NUXT__={layout:"default",data:[{
            status:500,res:{code:200,data:{comic_info:{id:900,locked:false}}},
            comicInfo:{id:900,locked:false,comicImages:[]}
            }]};</script>
        """.trimIndent()
        val statusError = assertThrows(ParseException::class.java) {
            parser.parseChapterPayload(errorStatusHtml, pageUrl, 900)
        }
        assertTrue(statusError.shortMessage?.contains("500") == true)

        val resCodeErrorHtml = """
            <script>window.__NUXT__={layout:"default",data:[{
            status:200,res:{code:500,message:"error",data:{comic_info:{id:900,locked:false}}},
            comicInfo:{id:900,locked:false,comicImages:[]}
            }]};</script>
        """.trimIndent()
        val resCodeError = assertThrows(ParseException::class.java) {
            parser.parseChapterPayload(resCodeErrorHtml, pageUrl, 900)
        }
        assertTrue(resCodeError.shortMessage?.contains("500") == true)
    }

    @Test
    fun `evaluates nuxt iife payload subset with assignments and escapes`() {
        val script = """
            <script>window.__NUXT__=(function(a,b,c,d,e,f,g,h,i,j){
            a[0]="first";
            a[1]=b;
            c.items[0].nested.value=42;
            f.user_id=7;
            f.nickname="作者";
            return {layout:"default",data:[{
            array:a,
            nested:{obj:c,"quoted-key":"ok","123":"number-key",bare:true,trailing:[1,2,3,],},
            text:d,
            negative:e,
            flag:g,
            voidValue:h,
            float:i,
            undef:j,
            nullVal:null,
            undefinedVal:undefined,
            voidExpr:void 0,
            notFalse:!1,
            notTrue:!0,
            }]};
            }(Array(2),"第二项\u4E2D",{items:[{nested:{value:1}}],},
            "第一行\n第二行\t\"引号\"\\反斜杠\u002F\x41\u4E2D\u{1F600}",
            -12.5,{},!0,void 0,1.5e2,undefined));</script>
        """.trimIndent()
        val payload = KuaikanNuxtPayload.parse(script)
        val data = KuaikanNuxtPayload.parsePageData(script)
        assertEquals("default", payload.getString("layout"))

        val array = data.getJSONArray("array")
        assertEquals(2, array.length())
        assertEquals("first", array.getString(0))
        assertEquals("第二项中", array.getString(1))

        val nested = data.getJSONObject("nested")
        val obj = nested.getJSONObject("obj")
        assertEquals(42, obj.getJSONArray("items").getJSONObject(0).getJSONObject("nested").getInt("value"))
        assertEquals("ok", nested.getString("quoted-key"))
        assertEquals("number-key", nested.getString("123"))
        assertTrue(nested.getBoolean("bare"))
        assertEquals(listOf(1L, 2L, 3L), nested.getJSONArray("trailing").toLongList())

        assertEquals(
            "第一行\n第二行\t\"引号\"\\反斜杠/A中😀",
            data.getString("text"),
        )
        assertEquals(-12.5, data.getDouble("negative"), 0.0)
        assertTrue(data.getBoolean("flag"))
        assertTrue(data.isNull("voidValue"))
        assertTrue(data.isNull("undef"))
        assertTrue(data.isNull("nullVal"))
        assertTrue(data.isNull("undefinedVal"))
        assertTrue(data.isNull("voidExpr"))
        assertEquals(150.0, data.getDouble("float"), 0.0)
        assertFalse(data.getBoolean("notFalse"))
        assertTrue(data.getBoolean("notTrue"))

        val payloadArray = payload.getJSONArray("data")
        assertTrue(payloadArray.length() == 1)
    }

    @Test
    fun `skips comments, handles single quotes and rejects malformed nuxt payload`() {
        val commentScript = """
            <script>window.__NUXT__=(function(a){
            // 行注释
            a[0]='单引号'; /* 块注释 */
            return {layout:"default",data:[{dataList:[{id:1,title:a[0],category:['标签']}]}]};
            }(Array(1)));</script>
        """.trimIndent()
        val list = KuaikanManhua(OfflineContentLoaderContext()).parseListPage(
            commentScript,
            listUrl,
        )
        assertEquals("单引号", list.single().title)
        assertEquals(tags(parser(), "标签"), list.single().tags)

        val missingParen = assertThrows(KuaikanPayloadException::class.java) {
            KuaikanNuxtPayload.parse(
                "<script>window.__NUXT__=(function(a){return {x:a}}(Array(1));</script>",
            )
        }
        assertTrue(missingParen.message?.contains("右括号") == true)

        val missingReturn = assertThrows(KuaikanPayloadException::class.java) {
            KuaikanNuxtPayload.parse(
                "<script>window.__NUXT__=(function(a){a[0]=1}(Array(1)));</script>",
            )
        }
        assertTrue(missingReturn.message?.contains("return") == true)
    }
}

private fun JSONArray.toLongList(): List<Long> = (0 until length()).map { getLong(it) }
