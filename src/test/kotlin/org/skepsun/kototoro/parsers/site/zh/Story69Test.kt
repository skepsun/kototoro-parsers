package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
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
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 69story 离线测试：夹具位于 `src/test/resources/fixtures/story69/`，所有请求由
 * [OfflineContentLoaderContext] 拦截。夹具只保留站点 DOM 协议和脱敏占位文本。
 */
class Story69Test {

    private val host = "69story.com"

    private fun parser(
        fixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<Story69, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            transformBody = transformBody,
        )
        return Story69(context) to context
    }

    private fun url(path: String): String = "https://$host$path"

    private fun enc(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun topicUrl(name: String, suffix: String = ""): String =
        url("/topic/${enc(name)}$suffix")

    private fun pureTag(key: String): ContentTag =
        ContentTag(title = key.substringAfter(':'), key = key, source = ContentParserSource.STORY69)

    private fun seed(
        p: Story69,
        path: String,
        title: String = "占位作品",
    ) = Content(
        id = p.generateUid(path),
        title = title,
        altTitles = emptySet(),
        url = path,
        publicUrl = url(path),
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = p.source,
    )

    private fun chapter(
        p: Story69,
        path: String,
        title: String = "測試章節",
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
    fun `registers source config defaults and request headers`() {
        assertEquals("69story", ContentParserSource.STORY69.title)
        assertEquals("zh", ContentParserSource.STORY69.locale)
        assertEquals(ContentType.HENTAI_NOVEL, ContentParserSource.STORY69.contentType)

        val parser = Story69(OfflineContentLoaderContext())
        assertEquals(
            listOf("69story.com", "www.69story.com"),
            parser.configKeyDomain.presetValues.toList(),
        )
        assertEquals("69story.com", parser.configKeyDomain.defaultValue)
        assertEquals("69story.com", parser.domain)
        assertEquals(45, parser.pageSize)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, userAgentKey), keys.toSet())

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals(
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            headers["Accept"],
        )
        assertEquals("zh-TW,zh;q=0.9", headers["Accept-Language"])
        assertTrue(headers["Sec-CH-UA"].orEmpty().isNotEmpty())
        assertEquals("?0", headers["Sec-CH-UA-Mobile"])
        assertTrue(headers["Sec-CH-UA-Platform"].orEmpty().isNotEmpty())

        (parser.config as SourceConfigMock).set(userAgentKey, "CustomTestUserAgent")
        assertEquals("CustomTestUserAgent", parser.getRequestHeaders()["User-Agent"])
    }

    @Test
    fun `exposes capabilities sort orders and filter options`() = runBlocking {
        val parser = Story69(OfflineContentLoaderContext())
        assertEquals(
            setOf(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.ALPHABETICAL,
                SortOrder.ALPHABETICAL_DESC,
            ),
            parser.availableSortOrders,
        )
        assertFalse(parser.availableSortOrders.contains(SortOrder.POPULARITY))
        assertFalse(parser.availableSortOrders.contains(SortOrder.RATING))
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)

        val caps = parser.filterCapabilities
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isSearchSupported)
        assertFalse(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isOriginalLocaleSupported)
        assertFalse(caps.isAuthorSearchSupported)

        val options = parser.getFilterOptions()
        assertEquals(50, options.availableTags.size)
        assertEquals(5, options.tagGroups[0].tags.size)
        assertEquals(45, options.tagGroups[1].tags.size)
        assertEquals(listOf("分類", "主題"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.all { it.isExclusive })
        assertEquals(
            listOf(
                "category:wife",
                "category:school",
                "category:family",
                "category:bdsm-abuse",
                "category:sex-in-the-city",
            ),
            options.tagGroups[0].tags.map { it.key },
        )
        assertEquals(
            listOf("人妻熟女", "學生校園", "家庭亂倫", "強暴虐待", "都市生活"),
            options.tagGroups[0].tags.map { it.title },
        )
        assertEquals("topic:性感", options.tagGroups[1].tags.first().key)
        assertEquals("topic:屁股", options.tagGroups[1].tags.last().key)
        assertEquals(
            options.tagGroups.flatMap { it.tags }.toSet(),
            options.availableTags,
        )
        assertEquals(options.tagGroups, options.effectiveTagGroups)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableContentRating.isEmpty())
        assertTrue(options.availableContentTypes.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `list parsing skips ads cleans titles and maps metadata and pagination`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                url("/") to "story69/home.html",
                url("/page/2") to "story69/home_page2.html",
            ),
        )
        val parser = Story69(context)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(url("/"), context.requests.last())
        assertEquals(3, items.size)
        assertEquals(
            listOf("測試故事一", "測試故事二", "測試故事三"),
            items.map { it.title },
        )
        assertTrue(items.none { it.title.contains("成人小說") || it.title.contains("/") })
        assertTrue(items.none { it.title.contains("相關推薦") })
        assertEquals(
            listOf(1001L, 1002L, 1003L).map { parser.generateUid("/article/$it") },
            items.map { it.id },
        )
        assertEquals(
            listOf(
                "/article/1001-test-story-one.html",
                "/article/1002-test-story-two.html",
                "/article/1003-test-story-three.html",
            ),
            items.map { it.url },
        )
        assertEquals(
            "https://69story.com/article/1001-test-story-one.html",
            items.first().publicUrl,
        )
        for (item in items) {
            assertEquals(RATING_UNKNOWN, item.rating)
            assertEquals(ContentRating.ADULT, item.contentRating)
            assertNull(item.coverUrl)
            assertNull(item.state)
            assertTrue(item.authors.isEmpty())
            assertTrue(item.altTitles.isEmpty())
            assertEquals(parser.source, item.source)
            assertEquals("category:", item.tags.single().key.take(9))
        }
        assertEquals("category:school", items[0].tags.single().key)
        assertEquals("學生校園", items[0].tags.single().title)
        assertEquals("category:wife", items[1].tags.single().key)
        assertEquals("人妻熟女", items[1].tags.single().title)

        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(url("/page/2"), context.requests.last())
        assertEquals(listOf("測試故事四", "測試故事五"), page2.map { it.title })
        assertEquals(
            listOf(1004L, 1005L).map { parser.generateUid("/article/$it") },
            page2.map { it.id },
        )
    }

    @Test
    fun `maps every exposed sort order to wordpress query and preserves order`() = runBlocking {
        val fixtures = mapOf(
            url("/") to "story69/home.html",
            url("/?orderby=date&order=asc") to "story69/home_date_asc.html",
            url("/?orderby=modified&order=desc") to "story69/home_modified_desc.html",
            url("/?orderby=modified&order=asc") to "story69/home_modified_asc.html",
            url("/?orderby=title&order=asc") to "story69/home_title_asc.html",
            url("/?orderby=title&order=desc") to "story69/home_title_desc.html",
        )
        val context = OfflineContentLoaderContext(fixtures = fixtures)
        val parser = Story69(context)

        data class Expectation(
            val order: SortOrder,
            val requestUrl: String,
            val ids: List<Long>,
        )

        val expectations = listOf(
            Expectation(SortOrder.NEWEST, url("/"), listOf(1001, 1002, 1003)),
            Expectation(SortOrder.NEWEST_ASC, url("/?orderby=date&order=asc"), listOf(6, 8)),
            Expectation(SortOrder.UPDATED, url("/?orderby=modified&order=desc"), listOf(3001, 3002)),
            Expectation(SortOrder.UPDATED_ASC, url("/?orderby=modified&order=asc"), listOf(53, 51)),
            Expectation(SortOrder.ALPHABETICAL, url("/?orderby=title&order=asc"), listOf(638, 88)),
            Expectation(SortOrder.ALPHABETICAL_DESC, url("/?orderby=title&order=desc"), listOf(2454, 1067)),
        )
        for (expectation in expectations) {
            val items = parser.getListPage(1, expectation.order, ContentListFilter.EMPTY)
            assertEquals(expectation.requestUrl, context.requests.last())
            assertEquals(
                expectation.ids.map { parser.generateUid("/article/$it") },
                items.map { it.id },
            )
        }
    }

    @Test
    fun `filters by category and topic and detail tags round trip through list filters`() = runBlocking {
        val wifeUrl = url("/wife")
        val wifePage2Url = url("/wife/page/2")
        val wifePage2SortedUrl = url("/wife/page/2?orderby=title&order=asc")
        val schoolUrl = url("/school")
        val oralUrl = topicUrl("口交")
        val detailUrl = url("/article/1001-test-story-one.html")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                wifeUrl to "story69/category_wife.html",
                wifePage2Url to "story69/category_wife_page2.html",
                wifePage2SortedUrl to "story69/category_wife_page2.html",
                schoolUrl to "story69/category_school.html",
                oralUrl to "story69/topic_koujiao.html",
                detailUrl to "story69/detail_1001.html",
            ),
        )
        val parser = Story69(context)
        val options = parser.getFilterOptions()
        val wifeTag = options.availableTags.single { it.key == "category:wife" }
        val oralTag = options.availableTags.single { it.key == "topic:口交" }

        val wifeItems = parser.getListPage(
            page = 1,
            order = SortOrder.NEWEST,
            filter = ContentListFilter(tags = setOf(wifeTag)),
        )
        assertEquals(wifeUrl, context.requests.last())
        assertEquals(listOf("分類測試故事一", "分類測試故事二"), wifeItems.map { it.title })
        assertEquals("category:wife", wifeItems.first().tags.single().key)
        assertEquals("人妻熟女", wifeItems.first().tags.single().title)

        val wifePage2 = parser.getListPage(
            page = 2,
            order = SortOrder.NEWEST,
            filter = ContentListFilter(tags = setOf(wifeTag)),
        )
        assertEquals(wifePage2Url, context.requests.last())
        assertEquals(listOf("分類測試故事三"), wifePage2.map { it.title })

        val wifeSorted = parser.getListPage(
            page = 2,
            order = SortOrder.ALPHABETICAL,
            filter = ContentListFilter(tags = setOf(wifeTag)),
        )
        assertEquals(wifePage2SortedUrl, context.requests.last())
        assertEquals(listOf("分類測試故事三"), wifeSorted.map { it.title })

        val oralItems = parser.getListPage(
            page = 1,
            order = SortOrder.NEWEST,
            filter = ContentListFilter(tags = setOf(oralTag)),
        )
        assertEquals(oralUrl, context.requests.last())
        assertEquals(listOf("主題測試故事一", "主題測試故事二"), oralItems.map { it.title })
        assertEquals("category:sex-in-the-city", oralItems.first().tags.single().key)

        // 详情页解析出的标签 key 必须能直接回传给 getListPage。
        val details = parser.getDetails(seed(parser, "/article/1001-test-story-one.html"))
        val detailCategory = details.tags.orEmpty().single { it.key == "category:school" }
        val detailTopic = details.tags.orEmpty().single { it.key == "topic:口交" }
        val clickedCategory = parser.getListPage(
            page = 1,
            order = SortOrder.NEWEST,
            filter = ContentListFilter(tags = setOf(detailCategory)),
        )
        assertEquals(schoolUrl, context.requests.last())
        assertEquals(listOf("校園測試故事一"), clickedCategory.map { it.title })
        val clickedTopic = parser.getListPage(
            page = 1,
            order = SortOrder.NEWEST,
            filter = ContentListFilter(tags = setOf(detailTopic)),
        )
        assertEquals(oralUrl, context.requests.last())
        assertEquals(listOf("主題測試故事一", "主題測試故事二"), clickedTopic.map { it.title })
    }

    @Test
    fun `search is unsupported and never fakes results with home list`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url("/") to "story69/home.html"),
        )
        val parser = Story69(context)
        val oralTag = pureTag("topic:口交")
        assertTrue(
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "測試詞"),
            ).isEmpty(),
        )
        assertTrue(
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "測試詞", tags = setOf(oralTag)),
            ).isEmpty(),
        )
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `pagination boundaries turn page greater than one 404 into empty and keep page one errors`() = runBlocking {
        val homeUrl = url("/")
        val page999Url = url("/page/999")
        val page2ErrorUrl = url("/page/2")
        val page4EmptyUrl = url("/page/4")
        val wifePage99Url = url("/wife/page/99")
        val topicPage99Url = topicUrl("口交", "/page/99")
        val wifeTag = pureTag("category:wife")
        val topicTag = pureTag("topic:口交")

        val oobContext = OfflineContentLoaderContext(
            fixtures = mapOf(
                page999Url to "story69/not_found.html",
                page2ErrorUrl to "story69/not_found.html",
                page4EmptyUrl to "story69/empty_list.html",
                wifePage99Url to "story69/not_found.html",
                topicPage99Url to "story69/not_found.html",
            ),
            responseCodes = mapOf(
                page999Url to 404,
                wifePage99Url to 404,
                topicPage99Url to 404,
            ),
        )
        val oobParser = Story69(oobContext)
        assertTrue(oobParser.getListPage(999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(page999Url, oobContext.requests.last())
        assertTrue(
            oobParser.getListPage(
                99,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(wifeTag)),
            ).isEmpty(),
        )
        assertEquals(wifePage99Url, oobContext.requests.last())
        assertTrue(
            oobParser.getListPage(
                99,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(topicTag)),
            ).isEmpty(),
        )
        assertEquals(topicPage99Url, oobContext.requests.last())
        // HTTP 200 但返回 error404 模板，page > 1 也视为越界空列表。
        assertTrue(oobParser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(page2ErrorUrl, oobContext.requests.last())
        // 正常页面但请求页码超过分页器上限或列表为空，page > 1 返回空列表。
        assertTrue(oobParser.getListPage(4, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(page4EmptyUrl, oobContext.requests.last())

        val page1Http404 = OfflineContentLoaderContext(
            fixtures = mapOf(homeUrl to "story69/not_found.html"),
            responseCodes = mapOf(homeUrl to 404),
        )
        val page1Http404Error = assertThrows(NotFoundException::class.java) {
            runBlocking {
                Story69(page1Http404).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertEquals(404, page1Http404Error.statusCode)
        assertEquals(homeUrl, page1Http404Error.url)

        val page1TemplateContext = OfflineContentLoaderContext(
            fixtures = mapOf(homeUrl to "story69/not_found.html"),
        )
        val page1TemplateError = assertThrows(NotFoundException::class.java) {
            runBlocking {
                Story69(page1TemplateContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertEquals(404, page1TemplateError.statusCode)
        assertEquals(homeUrl, page1TemplateError.url)

        val page1EmptyContext = OfflineContentLoaderContext(
            fixtures = mapOf(homeUrl to "story69/empty_list.html"),
        )
        val parser = Story69(page1EmptyContext)
        val emptyError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(homeUrl, emptyError.url)
        assertTrue(emptyError.message.orEmpty().contains(homeUrl))
    }

    @Test
    fun `detail extracts metadata tags and single chapter`() = runBlocking {
        val detailUrl = url("/article/1001-test-story-one.html")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "story69/detail_1001.html"),
        )
        val parser = Story69(context)
        val details = parser.getDetails(
            seed(parser, "/article/1001-test-story-one.html", "舊標題"),
        )
        assertEquals(listOf(detailUrl), context.requests)
        assertEquals("測試故事一", details.title)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(parser.source, details.source)
        assertNull(details.coverUrl)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertTrue(details.authors.isEmpty())
        assertEquals(
            listOf("category:school", "topic:乳房", "topic:口交", "topic:性感"),
            details.tags.orEmpty().map { it.key },
        )
        assertEquals(
            listOf("學生校園", "乳房", "口交", "性感"),
            details.tags.orEmpty().map { it.title },
        )
        assertTrue(details.tags.orEmpty().none { it.key == "topic:學生" || it.key == "topic:家庭" })
        val chapter = details.chapters.orEmpty().single()
        assertEquals("/article/1001-test-story-one.html", chapter.url)
        assertEquals("測試故事一", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(parser.generateUid("/article/1001"), chapter.id)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(parser.source, chapter.source)
    }

    @Test
    fun `detail with 404-like words in title is parsed normally`() = runBlocking {
        val detailUrl = url("/article/1001-test-story-one.html")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "story69/detail_1001.html"),
            transformBody = { _, body ->
                body
                    .replace(
                        "<title>測試故事一 / 學生校園成人小說 | 69 成人小說網</title>",
                        "<title>很抱歉，這是正常文章 | 69 成人小說網</title>",
                    )
                    .replace(
                        "<h1 class=\"entry-title\">測試故事一</h1>",
                        "<h1 class=\"entry-title\">找不到回家的路</h1>",
                    )
            },
        )
        val parser = Story69(context)
        val details = parser.getDetails(
            seed(parser, "/article/1001-test-story-one.html", "測試故事一"),
        )
        assertEquals("找不到回家的路", details.title)
        val chapter = details.chapters.orEmpty().single()
        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        assertTrue(content?.html.orEmpty().contains("第一段占位正文。"))
    }

    @Test
    fun `detail not found and malformed pages throw context rich errors`() = runBlocking {
        val article404Url = url("/article/404-missing.html")
        val articleTemplateUrl = url("/article/405-missing.html")
        val malformedUrl = url("/article/1001-test-story-one.html")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                article404Url to "story69/not_found.html",
                articleTemplateUrl to "story69/not_found.html",
                malformedUrl to "story69/home.html",
            ),
            responseCodes = mapOf(article404Url to 404),
        )
        val parser = Story69(context)

        val http404 = assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/article/404-missing.html")) }
        }
        assertEquals(404, http404.statusCode)
        assertEquals(article404Url, http404.url)

        val template404 = assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/article/405-missing.html")) }
        }
        assertEquals(404, template404.statusCode)
        assertEquals(articleTemplateUrl, template404.url)

        val malformed = assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/article/1001-test-story-one.html")) }
        }
        assertEquals(malformedUrl, malformed.url)
        assertTrue(malformed.message.orEmpty().contains(malformedUrl))

        val invalidPath = assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/not-an-article")) }
        }
        assertTrue(invalidPath.message.orEmpty().contains("无法识别"))

        val chapter404Url = url("/article/406-missing.html")
        val chapterContext = OfflineContentLoaderContext(
            fixtures = mapOf(chapter404Url to "story69/not_found.html"),
            responseCodes = mapOf(chapter404Url to 404),
        )
        val chapterParser = Story69(chapterContext)
        val chapter404 = assertThrows(NotFoundException::class.java) {
            runBlocking {
                chapterParser.getChapterContent(chapter(chapterParser, "/article/406-missing.html"))
            }
        }
        assertEquals(404, chapter404.statusCode)
        assertEquals(chapter404Url, chapter404.url)
    }

    @Test
    fun `chapter content sanitizes dangerous markup and returns safe images and links`() = runBlocking {
        val detailUrl = url("/article/1001-test-story-one.html")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "story69/detail_1001.html"),
        )
        val parser = Story69(context)
        val chapter = chapter(parser, "/article/1001-test-story-one.html", "測試章節標題")
        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()

        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<html><head>"))
        assertTrue(html.contains("<meta charset=\"utf-8\"/>"))
        assertTrue(html.contains("<h1>測試章節標題</h1>"))
        assertTrue(html.contains("第一段占位正文。"))
        assertTrue(html.contains("第二段占位正文，保留繁體。"))
        assertTrue(html.contains("帶屬性段落"))
        assertTrue(html.contains("末段占位正文。"))
        assertTrue(html.contains("<a href=\"https://example.org/safe\">安全連結</a>"))
        assertTrue(html.contains("src=\"https://img.example/illustration.png\""))
        assertTrue(html.contains("referrerpolicy=\"no-referrer\""))

        assertFalse(html.contains("window.__bad"))
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("<iframe", ignoreCase = true))
        assertFalse(html.contains("<ins", ignoreCase = true))
        assertFalse(html.contains("ad.example"))
        assertFalse(html.contains("占位廣告"))
        assertFalse(html.contains("推廣"))
        assertFalse(html.contains("隱藏水印"))
        assertFalse(html.contains("隱藏內容"))
        assertFalse(html.contains("不可見段落"))
        assertFalse(html.contains("隱藏註解"))
        assertFalse(html.contains(" onclick", ignoreCase = true))
        assertFalse(html.contains(" onerror", ignoreCase = true))
        assertFalse(html.contains("javascript:", ignoreCase = true))
        assertFalse(html.contains(" style=", ignoreCase = true))
        assertFalse(html.contains(" data-track", ignoreCase = true))
        assertFalse(html.contains(" class=", ignoreCase = true))
        assertFalse(html.contains("alert(1)"))
        assertFalse(html.contains("69story.com", ignoreCase = true))
        assertFalse(html.contains("<img", ignoreCase = true) && html.contains("onerror"))

        val images = content?.images.orEmpty()
        assertEquals(1, images.size)
        assertEquals("https://img.example/illustration.png", images.single().url)
        assertEquals(
            mapOf("Referer" to "https://69story.com/"),
            images.single().headers,
        )
    }

    @Test
    fun `chapter content strips control characters and builds valid base64 pages`() = runBlocking {
        val detailUrl = url("/article/1001-test-story-one.html")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "story69/detail_1001.html"),
            transformBody = { _, body ->
                body
                    .replace("第一段占位正文。", "控制\u0001\u0007\u001f字元正文。")
                    .replace(
                        "src=\"https://img.example/illustration.png\"",
                        "src=\"uploads/relative-illustration.png\"",
                    )
            },
        )
        val parser = Story69(context)
        val chapter = chapter(parser, "/article/1001-test-story-one.html", "測試章節標題")
        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.contains("控制字元正文。"))
        assertTrue(html.contains("src=\"https://69story.com/uploads/relative-illustration.png\""))
        assertEquals(
            listOf("https://69story.com/uploads/relative-illustration.png"),
            content?.images.orEmpty().map { it.url },
        )
        val controls = html.filter { it.code < 0x20 || it.code in 0x7F..0x9F }.map { it.code }
        assertTrue(controls.isEmpty(), "Unexpected control characters: $controls")

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        val prefix = "data:text/html;charset=utf-8;base64,"
        assertTrue(page.url.startsWith(prefix))
        val decoded = String(
            Base64.getDecoder().decode(page.url.removePrefix(prefix)),
            StandardCharsets.UTF_8,
        )
        assertEquals(html, decoded)
        assertEquals(parser.generateUid(chapter.url), page.id)
        assertEquals(parser.source, page.source)
        assertNull(page.preview)
        assertEquals(page.url, parser.getPageUrl(page))
    }

    @Test
    fun `malformed or empty chapter content throws parse errors`() = runBlocking {
        val detailUrl = url("/article/1001-test-story-one.html")
        val missingUrl = detailUrl
        val missingContext = OfflineContentLoaderContext(
            fixtures = mapOf(missingUrl to "story69/detail_1001.html"),
            transformBody = { _, _ ->
                """
                <!DOCTYPE html><html><body>
                <article id="post-1001">
                <h1 class="entry-title">測試故事一</h1>
                <div class="other-content">正文不在預期容器</div>
                </article>
                </body></html>
                """.trimIndent()
            },
        )
        val missingParser = Story69(missingContext)
        val missing = assertThrows(ParseException::class.java) {
            runBlocking {
                missingParser.getChapterContent(chapter(missingParser, "/article/1001-test-story-one.html"))
            }
        }
        assertEquals(missingUrl, missing.url)
        assertTrue(missing.message.orEmpty().contains(missingUrl))

        val emptyContext = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "story69/detail_1001.html"),
            transformBody = { _, _ ->
                """
                <!DOCTYPE html><html><body>
                <article id="post-1001">
                <h1 class="entry-title">測試故事一</h1>
                <div class="entry-content">
                <p class="watermark">69story.com</p>
                <script>bad()</script>
                <div style="display:none">隱藏</div>
                </div>
                </article>
                </body></html>
                """.trimIndent()
            },
        )
        val emptyParser = Story69(emptyContext)
        val empty = assertThrows(ParseException::class.java) {
            runBlocking {
                emptyParser.getChapterContent(chapter(emptyParser, "/article/1001-test-story-one.html"))
            }
        }
        assertEquals(detailUrl, empty.url)
    }

    @Test
    fun `custom mirror domain drives requests while ids stay domain independent`() = runBlocking {
        val defaultParser = Story69(OfflineContentLoaderContext())
        val expectedListId = defaultParser.generateUid("/article/1001")
        val expectedChapterId = defaultParser.generateUid("/article/1001")
        val mirror = "mirror.example"
        val mirrorListUrl = "https://$mirror/"
        val mirrorDetailUrl = "https://$mirror/article/1001-test-story-one.html"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                mirrorListUrl to "story69/home.html",
                mirrorDetailUrl to "story69/detail_1001.html",
            ),
        )
        val parser = Story69(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        assertEquals(mirror, parser.domain)

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(expectedListId, items.first().id)
        assertEquals("/article/1001-test-story-one.html", items.first().url)
        assertEquals("https://$mirror/article/1001-test-story-one.html", items.first().publicUrl)

        val details = parser.getDetails(seed(parser, "/article/1001-test-story-one.html"))
        val chapter = details.chapters.orEmpty().single()
        assertEquals(expectedChapterId, chapter.id)
        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        assertTrue(content?.html.orEmpty().contains("第一段占位正文。"))
        assertEquals(
            mapOf("Referer" to "https://$mirror/"),
            content?.images.orEmpty().single().headers,
        )
        assertEquals(
            listOf(mirrorListUrl, mirrorDetailUrl, mirrorDetailUrl),
            context.requests,
        )
    }

    @Test
    fun `www preset accepts apex links but requests configured domain`() = runBlocking {
        val www = "www.69story.com"
        val wwwListUrl = "https://$www/"
        val wwwDetailUrl = "https://$www/article/1001-test-story-one.html"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                wwwListUrl to "story69/home.html",
                wwwDetailUrl to "story69/detail_1001.html",
            ),
        )
        val parser = Story69(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, www)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(wwwListUrl, context.requests.last())
        assertEquals("/article/1001-test-story-one.html", items.first().url)
        assertEquals(wwwDetailUrl, items.first().publicUrl)
        val details = parser.getDetails(items.first())
        assertEquals("測試故事一", details.title)
        assertEquals(wwwDetailUrl, context.requests.last())
    }

    @Test
    fun `io auth cancellation and server errors propagate without being swallowed`() = runBlocking {
        val listUrl = url("/")
        val detailUrl = url("/article/1001-test-story-one.html")
        val ioContext = OfflineContentLoaderContext(
            fixtures = mapOf(listUrl to "story69/home.html"),
            transformBody = { _, _ -> throw IOException("offline io failure") },
        )
        val ioParser = Story69(ioContext)
        val ioError = assertThrows(IOException::class.java) {
            runBlocking { ioParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertTrue(ioError.message.orEmpty().contains("offline io failure"))

        val authContext = OfflineContentLoaderContext(
            fixtures = mapOf(listUrl to "story69/home.html"),
            transformBody = { _, _ -> throw AuthRequiredException(ContentParserSource.STORY69) },
        )
        val authParser = Story69(authContext)
        val authError = assertThrows(AuthRequiredException::class.java) {
            runBlocking { authParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(ContentParserSource.STORY69, authError.source)

        val serverContext = OfflineContentLoaderContext(
            fixtures = mapOf(listUrl to "story69/home.html"),
            responseCodes = mapOf(listUrl to 500),
        )
        val serverParser = Story69(serverContext)
        val serverError = assertThrows(ParseException::class.java) {
            runBlocking { serverParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertTrue(serverError.message.orEmpty().contains("HTTP 500"))
        assertEquals(listUrl, serverError.url)

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelContext = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "story69/detail_1001.html"),
            transformBody = { _, body ->
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                body
            },
        )
        val cancelParser = Story69(cancelContext)
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            cancelParser.getChapterContent(chapter(cancelParser, "/article/1001-test-story-one.html"))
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
