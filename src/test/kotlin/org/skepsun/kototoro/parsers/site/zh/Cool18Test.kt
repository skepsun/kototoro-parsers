package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 禁忌书屋离线测试：夹具位于 `src/test/resources/fixtures/cool18/`，所有请求由
 * [OfflineContentLoaderContext] 拦截。夹具只保留站点协议和脱敏占位文本。
 */
class Cool18Test {

    private val host = "www.cool18.com"
    private val helper = Cool18(OfflineContentLoaderContext())

    private fun url(path: String, domain: String = host): String = "https://$domain$path"

    private fun threadPath(tid: String): String =
        "/bbs4/index.php?app=forum&act=threadview&tid=$tid"

    private fun seed(
        p: Cool18,
        path: String,
        title: String = "占位作品",
        tags: Set<ContentTag> = emptySet(),
        authors: Set<String> = emptySet(),
    ) = Content(
        id = p.generateUid(path),
        title = title,
        altTitles = emptySet(),
        url = path,
        publicUrl = url(path),
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = tags,
        state = null,
        authors = authors,
        source = p.source,
    )

    private fun chapter(
        p: Cool18,
        path: String,
        title: String = "测试章节",
    ) = ContentChapter(
        id = p.generateUid(path),
        title = title,
        number = 1f,
        volume = 0,
        url = path,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = p.source,
    )

    @Test
    fun `registers source config user agent and headers`() {
        assertEquals("禁忌书屋", ContentParserSource.COOL18.title)
        assertEquals("zh", ContentParserSource.COOL18.locale)
        assertEquals(ContentType.HENTAI_NOVEL, ContentParserSource.COOL18.contentType)

        val parser = Cool18(OfflineContentLoaderContext())
        assertEquals(listOf("www.cool18.com", "cool18.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("www.cool18.com", parser.configKeyDomain.defaultValue)
        assertEquals("www.cool18.com", parser.domain)
        assertEquals(65, parser.pageSize)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, userAgentKey), keys.toSet())

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(headers["Accept"].orEmpty().contains("text/html"))
        assertTrue(headers["Accept-Language"].orEmpty().contains("zh-CN"))
        assertTrue(headers["Sec-CH-UA"].orEmpty().isNotEmpty())
        assertEquals("?0", headers["Sec-CH-UA-Mobile"])
        assertTrue(headers["Sec-CH-UA-Platform"].orEmpty().isNotEmpty())

        (parser.config as SourceConfigMock).set(userAgentKey, "CustomTestUserAgent")
        assertEquals("CustomTestUserAgent", parser.getRequestHeaders()["User-Agent"])
    }

    @Test
    fun `exposes capabilities sort orders and real filter options`() = runBlocking {
        val parser = Cool18(OfflineContentLoaderContext())
        assertEquals(setOf(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.RATING), parser.availableSortOrders)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)

        val capabilities = parser.filterCapabilities
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)

        val options = parser.getFilterOptions()
        assertEquals(13, options.availableTags.size)
        assertEquals(2, options.tagGroups.size)

        val typeGroup = options.tagGroups.first()
        assertEquals("分类", typeGroup.title)
        assertTrue(typeGroup.isExclusive)
        assertEquals(12, typeGroup.tags.size)
        val typeTags = typeGroup.tags.toList()
        assertEquals("都市", typeTags.first().title)
        assertEquals("type:都市", typeTags.first().key)
        assertEquals("其他", typeTags.last().title)
        assertEquals("type:其他", typeTags.last().key)
        assertEquals(
            listOf("都市", "校园", "乡野", "古风", "异国", "玄幻", "红绿", "伦理", "独爱", "暴虐", "摄心", "其他"),
            typeTags.map { it.title },
        )

        val columnGroup = options.tagGroups.last()
        assertEquals("栏目", columnGroup.title)
        assertTrue(columnGroup.isExclusive)
        val columnTags = columnGroup.tags.toList()
        assertEquals(listOf("原创"), columnTags.map { it.title })
        assertEquals(listOf("column:original"), columnTags.map { it.key })

        assertEquals(options.availableTags, options.tagGroups.flatMap { it.tags }.toSet())
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableContentRating.isEmpty())
        assertTrue(options.availableContentTypes.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `parses page data filters announcements replies likes and paginates with ajax cursor`() = runBlocking {
        val homeUrl = helper.buildHomeUrl()
        val page2Url = helper.buildAjaxUrl(900097)
        val page3Url = helper.buildAjaxUrl(900088)
        val fixtures = mapOf(
            homeUrl to "cool18/home.html",
            page2Url to "cool18/ajax_page2.json",
            page3Url to "cool18/ajax_empty.json",
        )
        var homeFetchCount = 0
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            transformBody = { _, body ->
                if (body.contains("const _PageData") && homeFetchCount++ >= 1) {
                    body.replace("【测试都市故事】第2章", "【测试都市故事】第2章（刷新）")
                } else {
                    body
                }
            },
        )
        val parser = Cool18(context)

        val page1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(
            listOf(
                "【测试都市故事】第2章",
                "【测试校园故事】(1-3)作者：乙作者",
                "【测试古风故事】作者：丙作者",
            ),
            page1.map { it.title },
        )
        val first = page1.first()
        assertEquals(threadPath("900102"), first.url)
        assertEquals(url(threadPath("900102")), first.publicUrl)
        assertEquals(parser.generateUid(threadPath("900102")), first.id)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(setOf("作者甲"), first.authors)
        assertEquals(setOf("type:都市", "column:original"), first.tags.map { it.key }.toSet())
        assertTrue(first.tags.all { it.source == parser.source })
        assertEquals(setOf("type:校园"), page1[1].tags.map { it.key }.toSet())
        assertEquals(setOf("乙作者"), page1[1].authors)
        assertEquals(setOf("type:古风", "column:original"), page1[2].tags.map { it.key }.toSet())
        assertEquals(setOf("丙作者"), page1[2].authors)
        assertTrue(page1.none { it.title.contains("征文") })
        assertTrue(page1.none { it.url.contains("900097") })
        assertTrue(page1.none { it.title.contains("点“赞”") })
        assertTrue(page1.none { it.title.contains("普通回复") })
        assertEquals(listOf(homeUrl), context.requests)

        val page2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(
            listOf(
                "【测试玄幻故事】作者：丁作者",
                "【测试异国故事】作者：戊作者",
            ),
            page2.map { it.title },
        )
        assertEquals(setOf("type:玄幻", "column:original"), page2[0].tags.map { it.key }.toSet())
        assertEquals(setOf("type:异国"), page2[1].tags.map { it.key }.toSet())
        assertEquals(listOf(homeUrl, page2Url), context.requests)

        val page1Again = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(page1.map { it.id }, page1Again.map { it.id })
        assertEquals("【测试都市故事】第2章（刷新）", page1Again.first().title)
        assertEquals(listOf(homeUrl, page2Url, homeUrl), context.requests)

        val page2Again = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(page2.map { it.id }, page2Again.map { it.id })
        assertEquals(listOf(homeUrl, page2Url, homeUrl, page2Url), context.requests)

        assertTrue(parser.getListPage(0, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(homeUrl, page2Url, homeUrl, page2Url), context.requests)

        assertTrue(parser.getListPage(3, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(homeUrl, page2Url, homeUrl, page2Url, page3Url), context.requests)
        assertTrue(parser.getListPage(4, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(homeUrl, page2Url, homeUrl, page2Url, page3Url), context.requests)
    }

    @Test
    fun `rejects pages beyond main cache limit without extra requests and replays cold page two`() = runBlocking {
        val homeUrl = helper.buildHomeUrl()
        val page2Url = helper.buildAjaxUrl(900097)
        val fixtures = mapOf(
            homeUrl to "cool18/home.html",
            page2Url to "cool18/ajax_page2.json",
        )

        val coldContext = OfflineContentLoaderContext(fixtures = fixtures)
        val coldParser = Cool18(coldContext)
        val coldLimit = assertThrows<ParseException> {
            runBlocking { coldParser.getListPage(21, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(homeUrl, coldLimit.url)
        assertTrue(coldLimit.message.orEmpty().contains("上限"))
        assertTrue(coldContext.requests.isEmpty())

        val coldPage2 = coldParser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(
            listOf("【测试玄幻故事】作者：丁作者", "【测试异国故事】作者：戊作者"),
            coldPage2.map { it.title },
        )
        assertEquals(listOf(homeUrl, page2Url), coldContext.requests)

        val warmContext = OfflineContentLoaderContext(fixtures = fixtures)
        val warmParser = Cool18(warmContext)
        warmParser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        warmParser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val requestsBeforeLimit = warmContext.requests.size
        val warmLimit = assertThrows<ParseException> {
            runBlocking { warmParser.getListPage(21, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(warmParser.buildAjaxUrl(900088), warmLimit.url)
        assertEquals(requestsBeforeLimit, warmContext.requests.size)
    }

    @Test
    fun `concurrent main page requests share cache without duplicate fetches`() = runBlocking {
        val homeUrl = helper.buildHomeUrl()
        val page2Url = helper.buildAjaxUrl(900097)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                homeUrl to "cool18/home.html",
                page2Url to "cool18/ajax_page2.json",
            ),
        )
        val parser = Cool18(context)
        val first = async { parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        val second = async { parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        val firstPage = first.await()
        val secondPage = second.await()
        assertEquals(firstPage.map { it.id }, secondPage.map { it.id })
        assertEquals(2, firstPage.size)
        assertEquals(listOf(homeUrl, page2Url), context.requests)
    }

    @Test
    fun `extracts page data array when title contains closing bracket semicolon`() = runBlocking {
        val homeUrl = helper.buildHomeUrl()
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(homeUrl to "cool18/home.html"),
            transformBody = { _, body ->
                body.replace("【测试都市故事】第2章", "【测试】];【故事】第2章")
            },
        )
        val parser = Cool18(context)
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(3, list.size)
        assertEquals("【测试】];【故事】第2章", list.first().title)
        assertEquals(listOf(homeUrl), context.requests)
    }

    @Test
    fun `maps rating to gold ranking and popularity to hot ranking`() = runBlocking {
        val goldUrl = helper.buildGoldUrl(1)
        val goldEmptyUrl = helper.buildGoldUrl(999)
        val hotUrl = helper.buildHotUrl()
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                goldUrl to "cool18/gold.html",
                goldEmptyUrl to "cool18/gold_empty.html",
                hotUrl to "cool18/hot.html",
            ),
        )
        val parser = Cool18(context)

        val gold = parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        assertEquals(2, gold.size)
        assertEquals("【精华测试小说】作者：精华作者", gold[0].title)
        assertEquals(setOf("精华作者"), gold[0].authors)
        assertTrue(gold[0].tags.isEmpty())
        assertEquals("【精华续作】作者：精华作者二", gold[1].title)
        assertEquals(setOf("精华作者二"), gold[1].authors)
        assertEquals(setOf("column:original"), gold[1].tags.map { it.key }.toSet())
        assertTrue(gold.none { it.title.contains("征文") })
        assertTrue(gold.all { it.url.startsWith("/bbs4/index.php?") })
        assertEquals(goldUrl, context.requests.last())

        assertTrue(parser.getListPage(999, SortOrder.RATING, ContentListFilter.EMPTY).isEmpty())
        assertEquals(goldEmptyUrl, context.requests.last())

        val hot = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(2, hot.size)
        assertEquals("【人气测试小说】作者：人气作者", hot[0].title)
        assertEquals(setOf("人气作者"), hot[0].authors)
        assertEquals("【人气无作者】", hot[1].title)
        assertEquals(setOf("匿名用户"), hot[1].authors)
        assertTrue(hot.none { it.url.contains("990001") })
        assertEquals(hotUrl, context.requests.last())

        val requestsBeforeHotPage2 = context.requests.size
        assertTrue(parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertEquals(requestsBeforeHotPage2, context.requests.size)
    }

    @Test
    fun `tag filters use type search and original column urls while unknown tags stay empty`() = runBlocking {
        val cityUrl = helper.buildTypeUrl(1, "都市")
        val cityPage2Url = helper.buildTypeUrl(2, "都市")
        val originalUrl = helper.buildOriginalColumnUrl(1)
        val unknownTypeUrl = helper.buildTypeUrl(1, "不存在")
        val searchUrl = helper.buildSearchUrl(1, "测试词")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                cityUrl to "cool18/type_city.html",
                cityPage2Url to "cool18/search_page2.html",
                originalUrl to "cool18/column_original.html",
                unknownTypeUrl to "cool18/search_empty.html",
                searchUrl to "cool18/search_hit.html",
            ),
        )
        val parser = Cool18(context)
        val tags = parser.getFilterOptions().availableTags
        val cityTag = tags.first { it.key == "type:都市" }
        val originalTag = tags.first { it.key == "column:original" }

        val cityList = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(cityTag)))
        assertEquals(listOf("《都市测试一》", "《都市测试二》"), cityList.map { it.title })
        assertTrue(cityList.all { item -> item.tags.any { it.key == "type:都市" } })
        assertEquals(listOf("都市作者", "都市作者二"), cityList.map { it.authors.single() })
        assertTrue(cityList.none { it.title.contains("侧栏") })
        assertEquals(cityUrl, context.requests.last())

        val cityPage2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(tags = setOf(cityTag)))
        assertEquals(listOf("《测试第三页》"), cityPage2.map { it.title })
        assertEquals(cityPage2Url, context.requests.last())
        assertTrue(cityPage2Url.endsWith("&p=2"))

        val originalList = parser.getListPage(1, SortOrder.RATING, ContentListFilter(tags = setOf(originalTag)))
        assertEquals(listOf("《原创测试》"), originalList.map { it.title })
        assertEquals(setOf("column:original"), originalList.single().tags.map { it.key }.toSet())
        assertEquals(originalUrl, context.requests.last())
        assertTrue(originalUrl.contains("keywords=%E5%8E%9F%E5%88%9B"))
        assertTrue(originalUrl.contains("submit=%E6%A0%8F%E7%9B%AE%E6%90%9C%E7%B4%A2"))
        assertTrue(originalUrl.contains("first=1"))
        assertTrue(originalUrl.endsWith("p=0"))

        val unknownTypeList = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("不存在", "type:不存在", parser.source))),
        )
        assertTrue(unknownTypeList.isEmpty())
        assertEquals(unknownTypeUrl, context.requests.last())

        val requestsBeforeUnknownKey = context.requests.size
        val unknownKeyList = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("非法", "bogus:key", parser.source))),
        )
        assertTrue(unknownKeyList.isEmpty())
        assertEquals(requestsBeforeUnknownKey, context.requests.size)

        val queryAndTag = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "测试词", tags = setOf(cityTag)),
        )
        assertEquals(listOf("《测试小说》", "《测试第二部》"), queryAndTag.map { it.title })
        assertEquals(searchUrl, context.requests.last())
        assertTrue(queryAndTag.first().tags.none { it.key == "type:都市" })
    }

    @Test
    fun `search hits come only from result list and garbage queries return empty`() = runBlocking {
        val hitUrl = helper.buildSearchUrl(1, "测试词")
        val hitPage2Url = helper.buildSearchUrl(2, "测试词")
        val hitOutOfBoundsUrl = helper.buildSearchUrl(999, "测试词")
        val garbage1Url = helper.buildSearchUrl(1, "zzqxjvkwp")
        val garbage2Url = helper.buildSearchUrl(1, "qwertyuiop987654")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                hitUrl to "cool18/search_hit.html",
                hitPage2Url to "cool18/search_page2.html",
                hitOutOfBoundsUrl to "cool18/search_empty.html",
                garbage1Url to "cool18/search_empty.html",
                garbage2Url to "cool18/search_empty.html",
            ),
        )
        val parser = Cool18(context)
        assertTrue(hitUrl.endsWith("keywords=%E6%B5%8B%E8%AF%95%E8%AF%8D&submit=%E6%9F%A5%E8%AF%A2"))
        assertFalse(hitUrl.contains("&p="))
        assertTrue(hitPage2Url.endsWith("&p=2"))

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "测试词"))
        assertEquals(listOf("《测试小说》", "《测试第二部》"), hits.map { it.title })
        assertEquals(listOf("测试作者", "第二作者"), hits.map { it.authors.single() })
        assertEquals(setOf("column:original"), hits[1].tags.map { it.key }.toSet())
        assertTrue(hits.none { it.title.contains("侧栏推荐") })
        assertTrue(hits.all { it.contentRating == ContentRating.ADULT })
        assertEquals(hitUrl, context.requests.last())

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = garbage))
            assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回空列表")
        }

        val page2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(query = "测试词"))
        assertEquals(listOf("《测试第三页》"), page2.map { it.title })
        assertEquals(hitPage2Url, context.requests.last())

        assertTrue(parser.getListPage(999, SortOrder.UPDATED, ContentListFilter(query = "测试词")).isEmpty())
        assertEquals(hitOutOfBoundsUrl, context.requests.last())

        val hitsAgain = parser.getListPage(1, SortOrder.RATING, ContentListFilter(query = "测试词"))
        assertEquals(hits.map { it.id }, hitsAgain.map { it.id })
        assertEquals(hitUrl, context.requests.last())
    }

    @Test
    fun `details and chapter content parse metadata tags chapters and sanitize html`() = runBlocking {
        val path = threadPath("900102")
        val detailUrl = url(path)
        val childListUrl = helper.buildAChildListUrl("900102")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                detailUrl to "cool18/thread_single.html",
                childListUrl to "cool18/achild_single.json",
            ),
        )
        val parser = Cool18(context)
        val listTag = ContentTag("都市", "type:都市", parser.source)
        val details = parser.getDetails(seed(parser, path, tags = setOf(listTag)))

        assertEquals("【测试都市故事】 第2章", details.title)
        assertEquals(setOf("作者甲"), details.authors)
        assertEquals(setOf("type:都市", "column:original"), details.tags.map { it.key }.toSet())
        assertTrue(details.tags.all { it.source == parser.source })
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(parser.generateUid(path), details.id)
        assertEquals(path, details.url)
        assertEquals(detailUrl, details.publicUrl)

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val root = chapters.single()
        assertEquals("【测试都市故事】 第2章", root.title)
        assertEquals(1f, root.number)
        assertEquals(0, root.volume)
        assertEquals(path, root.url)
        assertEquals(parser.generateUid(path), root.id)
        assertEquals(parser.source, root.source)
        assertNull(root.scanlator)
        assertEquals(0L, root.uploadDate)
        assertNull(root.branch)
        assertEquals(listOf(detailUrl, childListUrl), context.requests)

        val content = parser.getChapterContent(root)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<meta charset=\"utf-8\"/>"))
        assertTrue(html.contains("<h1>【测试都市故事】 第2章</h1>"))
        assertTrue(html.contains("正文第一段。"))
        assertTrue(html.contains("第二段正常文本。"))
        assertTrue(html.contains("正文普通段落。"))
        assertTrue(html.contains("&lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(html.contains("good relative"))
        assertTrue(html.contains("href=\"/bbs4/index.php?app=forum&amp;act=threadview&amp;tid=900102\""))
        assertTrue(html.contains("src=\"https://img.example.com/ok.png\""))
        assertTrue(html.contains("referrerpolicy=\"no-referrer\""))
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains(".evil"))
        assertFalse(html.contains("evil()"))
        assertFalse(html.contains("广告内容"))
        assertFalse(html.contains("外层广告"))
        assertFalse(html.contains("请标记AI内容"))
        assertFalse(html.contains("AI反馈"))
        assertFalse(html.contains("已标注本帖为原创内容"))
        assertFalse(html.contains("内容由网友自行发布分享"))
        assertFalse(html.contains("转载授权请联系"))
        assertFalse(html.contains("隐藏元素文本"))
        assertFalse(html.contains("隐藏无障碍文本"))
        assertFalse(html.contains("javascript:", ignoreCase = true))
        assertFalse(html.contains("vbscript:", ignoreCase = true))
        assertFalse(html.contains("data:image", ignoreCase = true))
        assertFalse(html.contains("onerror", ignoreCase = true))
        assertFalse(html.contains("style=\"display:block\""))

        val images = content?.images.orEmpty()
        assertEquals(1, images.size)
        assertEquals("https://img.example.com/ok.png", images.single().url)
        assertEquals(mapOf("Referer" to "https://$host/"), images.single().headers)

        val pages = parser.getPages(root)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertTrue(page.url.startsWith("data:text/html;charset=utf-8;base64,"))
        val decoded = String(
            Base64.getDecoder().decode(page.url.substringAfter(',')),
            StandardCharsets.UTF_8,
        )
        assertEquals(html, decoded)
        assertEquals(page.url, parser.getPageUrl(page))
        assertEquals(parser.generateUid(root.url), page.id)
    }

    @Test
    fun `multi chapter thread uses same author substantial replies sorted by tid`() = runBlocking {
        val rootPath = threadPath("900200")
        val rootUrl = url(rootPath)
        val childListUrl = helper.buildAChildListUrl("900200")
        val replyPath = threadPath("900201")
        val replyUrl = url(replyPath)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                rootUrl to "cool18/thread_multi.html",
                childListUrl to "cool18/achild_multi.json",
                replyUrl to "cool18/thread_reply.html",
            ),
        )
        val parser = Cool18(context)
        val details = parser.getDetails(
            seed(
                parser,
                rootPath,
                tags = setOf(ContentTag("玄幻", "type:玄幻", parser.source)),
            ),
        )
        assertEquals("【测试多章故事】（序-4）作者：原作者", details.title)
        assertEquals(setOf("原作者"), details.authors)
        assertEquals(setOf("type:玄幻"), details.tags.map { it.key }.toSet())
        val chapters = details.chapters.orEmpty()
        assertEquals(4, chapters.size)
        assertEquals(
            listOf(
                "【测试多章故事】（序-4）作者：原作者",
                "【测试多章故事】（5-8）作者：原作者",
                "【测试多章故事】（9-11）作者：原作者",
                "【测试多章故事】（12-16）作者：原作者",
            ),
            chapters.map { it.title },
        )
        assertEquals(
            listOf("900200", "900201", "900202", "900203"),
            chapters.map { it.url.substringAfter("tid=") },
        )
        assertEquals(listOf(1f, 2f, 3f, 4f), chapters.map { it.number })
        assertTrue(chapters.all { it.url == threadPath(it.url.substringAfter("tid=")) })
        assertTrue(chapters.all { it.id == parser.generateUid(it.url) })
        assertEquals(chapters.map { it.id }.toSet().size, chapters.size)
        assertTrue(chapters.none { it.title.orEmpty().contains("作者写得好") })
        assertTrue(chapters.none { it.title.orEmpty().contains("点“赞”") })
        assertTrue(chapters.none { it.title.orEmpty().contains("谢谢支持") })
        assertEquals(listOf(rootUrl, childListUrl), context.requests)

        val secondChapter = chapters[1]
        val content = parser.getChapterContent(secondChapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("第五章正文内容。"))
        assertTrue(html.contains("这里是后续章节的正文。"))
        assertTrue(html.contains("<h1>【测试多章故事】（5-8）作者：原作者</h1>"))
        assertFalse(html.contains("回复页广告"))
        assertFalse(html.contains("已标注本帖为原创内容"))
        assertEquals(replyUrl, context.requests.last())
    }

    @Test
    fun `custom domain drives requests while content ids stay domain independent`() = runBlocking {
        val defaultParser = Cool18(OfflineContentLoaderContext())
        val expectedId = defaultParser.generateUid(threadPath("900102"))
        val mirror = "cool18.mirror.test"
        val mirrorHomeUrl = "https://$mirror/bbs4/index.php"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(mirrorHomeUrl to "cool18/home.html"),
        )
        val parser = Cool18(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        assertEquals(mirror, parser.domain)

        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf(mirrorHomeUrl), context.requests)
        assertEquals(expectedId, list.first().id)
        assertEquals("https://$mirror${threadPath("900102")}", list.first().publicUrl)
        assertTrue(parser.buildSearchUrl(1, "测试").startsWith("https://$mirror/bbs4/"))
        assertTrue(parser.buildTypeUrl(1, "都市").startsWith("https://$mirror/bbs4/"))
        assertTrue(parser.buildOriginalColumnUrl(1).startsWith("https://$mirror/bbs4/"))
        assertTrue(parser.buildGoldUrl(1).startsWith("https://$mirror/bbs4/"))
        assertTrue(parser.buildHotUrl().startsWith("https://$mirror/bbs4/"))
        assertTrue(parser.buildAjaxUrl(900097).startsWith("https://$mirror/bbs4/"))
        assertTrue(parser.buildAChildListUrl("900102").startsWith("https://$mirror/bbs4/"))
    }

    @Test
    fun `missing structures validation pages malformed json and http errors propagate`() {
        val homeUrl = helper.buildHomeUrl()
        val searchUrl = helper.buildSearchUrl(1, "测试")
        val goldUrl = helper.buildGoldUrl(1)
        val hotUrl = helper.buildHotUrl()
        val detailPath = threadPath("990404")
        val detailUrl = url(detailPath)

        val emptyParser = Cool18(
            OfflineContentLoaderContext(
                fixtures = mapOf(
                    homeUrl to "cool18/empty.html",
                    searchUrl to "cool18/empty.html",
                    goldUrl to "cool18/empty.html",
                    hotUrl to "cool18/empty.html",
                    detailUrl to "cool18/empty.html",
                ),
            ),
        )
        val homeError = assertThrows<ParseException> {
            runBlocking { emptyParser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(homeUrl, homeError.url)
        assertTrue(homeError.message.orEmpty().contains(homeUrl))

        val searchError = assertThrows<ParseException> {
            runBlocking { emptyParser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "测试")) }
        }
        assertEquals(searchUrl, searchError.url)

        val goldError = assertThrows<ParseException> {
            runBlocking { emptyParser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY) }
        }
        assertEquals(goldUrl, goldError.url)

        val hotError = assertThrows<ParseException> {
            runBlocking { emptyParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(hotUrl, hotError.url)

        val detailError = assertThrows<ParseException> {
            runBlocking { emptyParser.getDetails(seed(emptyParser, detailPath)) }
        }
        assertEquals(detailUrl, detailError.url)

        val chapterError = assertThrows<ParseException> {
            runBlocking { emptyParser.getChapterContent(chapter(emptyParser, detailPath)) }
        }
        assertEquals(detailUrl, chapterError.url)

        val blockedParser = Cool18(
            OfflineContentLoaderContext(fixtures = mapOf(homeUrl to "cool18/blocked.html")),
        )
        val blockedError = assertThrows<ParseException> {
            runBlocking { blockedParser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(homeUrl, blockedError.url)
        assertTrue(blockedError.message.orEmpty().contains("验证"))

        val badJsonPath = threadPath("900300")
        val badJsonDetailUrl = url(badJsonPath)
        val badChildListUrl = helper.buildAChildListUrl("900300")
        val badJsonParser = Cool18(
            OfflineContentLoaderContext(
                fixtures = mapOf(
                    badJsonDetailUrl to "cool18/thread_single.html",
                    badChildListUrl to "cool18/bad.json",
                ),
            ),
        )
        val badJsonError = assertThrows<ParseException> {
            runBlocking { badJsonParser.getDetails(seed(badJsonParser, badJsonPath)) }
        }
        assertEquals(badChildListUrl, badJsonError.url)

        val notFoundPath = threadPath("990404")
        val authPath = threadPath("990401")
        val serverPath = threadPath("990500")
        val errorContext = OfflineContentLoaderContext(
            fixtures = mapOf(
                url(notFoundPath) to "cool18/empty.html",
                url(authPath) to "cool18/empty.html",
                url(serverPath) to "cool18/empty.html",
            ),
            responseCodes = mapOf(
                url(notFoundPath) to 404,
                url(authPath) to 401,
                url(serverPath) to 500,
            ),
        )
        val errorParser = Cool18(errorContext)
        val notFound = assertThrows<NotFoundException> {
            runBlocking { errorParser.getDetails(seed(errorParser, notFoundPath)) }
        }
        assertEquals(404, notFound.statusCode)
        val authRequired = assertThrows<AuthRequiredException> {
            runBlocking { errorParser.getDetails(seed(errorParser, authPath)) }
        }
        assertEquals(errorParser.source, authRequired.source)
        val serverError = assertThrows<HttpStatusException> {
            runBlocking { errorParser.getDetails(seed(errorParser, serverPath)) }
        }
        assertEquals(500, serverError.statusCode)
    }

    @Test
    fun `cancellation from request path is not swallowed`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val detailUrl = url(threadPath("900102"))
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "cool18/thread_single.html"),
            transformBody = { _, body ->
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                body
            },
        )
        val parser = Cool18(context)
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            parser.getChapterContent(chapter(parser, threadPath("900102")))
        }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            deferred.cancel()
            val error = runCatching { deferred.await() }.exceptionOrNull()
            assertTrue(error is CancellationException, "Expected cancellation, got $error")
        } finally {
            release.countDown()
        }
    }
}
