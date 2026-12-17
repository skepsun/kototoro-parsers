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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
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
 * 色文网离线测试：夹具位于 `src/test/resources/fixtures/book18/`，所有请求由
 * [OfflineContentLoaderContext] 拦截。夹具只保留站点协议和脱敏占位文本。
 */
class Book18Test {

    private val host = "www.book18.org"

    private fun parser(
        fixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<Book18, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            transformBody = transformBody,
        )
        return Book18(context) to context
    }

    private fun url(path: String): String = "https://$host$path"

    private fun seed(
        p: Book18,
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
        p: Book18,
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
    fun `registers source config and defaults`() {
        assertEquals("色文网", ContentParserSource.BOOK18.title)
        assertEquals("zh", ContentParserSource.BOOK18.locale)
        assertEquals(ContentType.HENTAI_NOVEL, ContentParserSource.BOOK18.contentType)

        val parser = Book18(OfflineContentLoaderContext())
        assertEquals(listOf("www.book18.org", "book18.org"), parser.configKeyDomain.presetValues.toList())
        assertEquals("www.book18.org", parser.configKeyDomain.defaultValue)
        assertEquals("www.book18.org", parser.domain)
        assertEquals(50, parser.pageSize)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(setOf(parser.configKeyDomain, userAgentKey), keys.toSet())

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(headers["Accept"].orEmpty().contains("text/html"))
        assertTrue(headers["Accept-Language"].orEmpty().contains("zh-TW"))
        assertTrue(headers["Sec-CH-UA"].orEmpty().isNotEmpty())
        assertEquals("?0", headers["Sec-CH-UA-Mobile"])
        assertTrue(headers["Sec-CH-UA-Platform"].orEmpty().isNotEmpty())

        (parser.config as SourceConfigMock).set(userAgentKey, "CustomTestUserAgent")
        assertEquals("CustomTestUserAgent", parser.getRequestHeaders()["User-Agent"])
    }

    @Test
    fun `exposes capabilities sort orders categories and sections`() = runBlocking {
        val parser = Book18(OfflineContentLoaderContext())
        assertEquals(setOf(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.RATING), parser.availableSortOrders)
        assertEquals(SortOrder.UPDATED, parser.defaultSortOrder)
        val capabilities = parser.filterCapabilities
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)

        val options = parser.getFilterOptions()
        assertEquals(30, options.availableTags.size)
        assertEquals(2, options.tagGroups.size)
        val group = options.tagGroups.first()
        assertEquals("分類", group.title)
        assertTrue(group.isExclusive)
        assertEquals(28, group.tags.size)
        val tags = group.tags.toList()
        assertEquals("都市激情", tags.first().title)
        assertEquals("category:15", tags.first().key)
        assertEquals("亂倫文章", tags.last().title)
        assertEquals("category:19", tags.last().key)
        assertTrue(tags.all { it.source == parser.source })
        assertTrue(tags.none { it.title.contains('(') || it.title.contains('（') })

        val sectionGroup = options.tagGroups.last()
        assertEquals("分區", sectionGroup.title)
        assertTrue(sectionGroup.isExclusive)
        assertEquals(
            listOf("長篇" to "section:long", "短篇" to "section:short"),
            sectionGroup.tags.map { it.title to it.key },
        )
        assertEquals(options.availableTags, options.tagGroups.flatMap { it.tags }.toSet())
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableContentRating.isEmpty())
        assertTrue(options.availableContentTypes.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `list page maps sort orders and paginates with bounds guards`() = runBlocking {
        val page1 = url("/?page=1&per-page=50&sort=modified")
        val page2 = url("/?page=2&per-page=50&sort=modified")
        val pageScore = url("/?page=1&per-page=50&sort=score")
        val pageViews = url("/?page=1&per-page=50&sort=views")
        val oob = url("/?page=99999&per-page=50&sort=modified")
        val noPaginationPage = url("/?page=3&per-page=50&sort=modified")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                page1 to "book18/list_long.html",
                page2 to "book18/list_long_page2.html",
                pageScore to "book18/list_long.html",
                pageViews to "book18/list_long.html",
                oob to "book18/list_oob.html",
                noPaginationPage to "book18/search_empty.html",
            ),
        )
        val parser = Book18(context)

        val first = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("測試小說A", "測試小說B"), first.map { it.title })
        val novel = first.first()
        assertEquals(parser.generateUid("/chapters/test-novel-a"), novel.id)
        assertEquals("/chapters/test-novel-a", novel.url)
        assertEquals(url("/chapters/test-novel-a"), novel.publicUrl)
        assertEquals(ContentRating.ADULT, novel.contentRating)
        assertEquals(parser.source, novel.source)
        assertEquals(RATING_UNKNOWN, novel.rating)
        assertEquals(listOf(page1), context.requests)

        val second = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("測試小說C"), second.map { it.title })
        assertEquals(page2, context.requests.last())

        val rated = parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        assertEquals(2, rated.size)
        assertEquals(pageScore, context.requests.last())
        val popular = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(2, popular.size)
        assertEquals(pageViews, context.requests.last())

        assertEquals(emptyList<Content>(), parser.getListPage(99999, SortOrder.UPDATED, ContentListFilter.EMPTY))
        assertEquals(oob, context.requests.last())

        val before = context.requests.size
        assertEquals(emptyList<Content>(), parser.getListPage(0, SortOrder.UPDATED, ContentListFilter.EMPTY))
        assertEquals(before, context.requests.size)

        assertEquals(emptyList<Content>(), parser.getListPage(3, SortOrder.UPDATED, ContentListFilter.EMPTY))
        assertEquals(noPaginationPage, context.requests.last())
    }

    @Test
    fun `search returns hits and filters recommended blocks for garbage queries`() = runBlocking {
        val hitUrl = url("/?q=%E6%B8%AC%E8%A9%A6%E8%A9%9E&page=1&per-page=50&sort=modified")
        val hitScoreUrl = url("/?q=%E6%B8%AC%E8%A9%A6%E8%A9%9E&page=1&per-page=50&sort=score")
        val garbageUrl = url("/?q=zzqxjvkwp&page=1&per-page=50&sort=modified")
        val otherGarbageUrl = url("/?q=qwertyuiop987654&page=1&per-page=50&sort=modified")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                hitUrl to "book18/search_hit.html",
                hitScoreUrl to "book18/search_hit.html",
                garbageUrl to "book18/search_empty.html",
                otherGarbageUrl to "book18/search_empty.html",
            ),
        )
        val parser = Book18(context)

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "測試詞"))
        assertEquals(listOf("測試小說A", "測試小說B"), hits.map { it.title })
        assertTrue(hits.none { it.title.contains("推薦") })
        assertEquals(hitUrl, context.requests.last())

        val sortedHits = parser.getListPage(1, SortOrder.RATING, ContentListFilter(query = " 測試詞 "))
        assertEquals(2, sortedHits.size)
        assertEquals(hitScoreUrl, context.requests.last())

        val garbage = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzqxjvkwp"))
        assertEquals(emptyList<Content>(), garbage)
        assertEquals(garbageUrl, context.requests.last())

        val otherGarbage = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "qwertyuiop987654"))
        assertEquals(emptyList<Content>(), otherGarbage)
        assertEquals(otherGarbageUrl, context.requests.last())

        val emptyUrls = listOf(
            url("/category/15?q=zzqxjvkwp&page=1&per-page=50"),
            url("/k/zzqxjvkwp?page=1&per-page=50"),
            url("/article/index?q=zzqxjvkwp&page=1&per-page=50"),
        )
        val emptyContext = OfflineContentLoaderContext(
            fixtures = emptyUrls.associateWith { "book18/search_empty.html" },
        )
        val emptyParser = Book18(emptyContext)
        val emptyFilters = listOf(
            ContentListFilter(
                query = "zzqxjvkwp",
                tags = setOf(ContentTag("都市激情", "category:15", emptyParser.source)),
            ),
            ContentListFilter(
                tags = setOf(ContentTag("zzqxjvkwp", "keyword:zzqxjvkwp", emptyParser.source)),
            ),
            ContentListFilter(
                query = "zzqxjvkwp",
                tags = setOf(ContentTag("短篇", "section:short", emptyParser.source)),
            ),
        )
        emptyFilters.forEachIndexed { index, filter ->
            assertEquals(
                emptyList<Content>(),
                emptyParser.getListPage(1, SortOrder.UPDATED, filter),
                "空结果页不应抛出 ParseException: ${emptyUrls[index]}",
            )
            assertEquals(emptyUrls[index], emptyContext.requests.last())
        }
    }

    @Test
    fun `section filters open long and short lists and short paths ignore sort`() = runBlocking {
        val longUrl = url("/?page=1&per-page=50&sort=modified")
        val longSearchUrl = url("/?q=%E6%B8%AC%E8%A9%A6%E8%A9%9E&page=1&per-page=50&sort=score")
        val shortUrl = url("/article/index?page=1&per-page=50")
        val shortSearchUrl = url("/article/index?q=%E6%B8%AC%E8%A9%A6%E8%A9%9E&page=1&per-page=50")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                longUrl to "book18/list_long.html",
                longSearchUrl to "book18/search_hit.html",
                shortUrl to "book18/list_long.html",
                shortSearchUrl to "book18/search_hit.html",
            ),
        )
        val parser = Book18(context)
        val longTag = ContentTag("長篇", "section:long", parser.source)
        val shortTag = ContentTag("短篇", "section:short", parser.source)

        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(tags = setOf(longTag)),
            ).size,
        )
        assertEquals(longUrl, context.requests.last())

        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(query = "測試詞", tags = setOf(longTag)),
            ).size,
        )
        assertEquals(longSearchUrl, context.requests.last())

        // 短篇路径忽略排序参数，即使传入 RATING 也不应带 sort=score。
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(shortTag)),
            ).size,
        )
        assertEquals(shortUrl, context.requests.last())

        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(query = "測試詞", tags = setOf(shortTag)),
            ).size,
        )
        assertEquals(shortSearchUrl, context.requests.last())
    }

    @Test
    fun `category keyword and combined filters build site urls`() = runBlocking {
        val categoryUrl = url("/category/15?page=1&per-page=50")
        val categorySearchUrl = url("/category/15?q=%E6%B8%AC%E8%A9%A6%E8%A9%9E&page=1&per-page=50")
        val keywordUrl = url("/k/%E6%B8%AC%E8%A9%A6%E8%A9%9E?page=1&per-page=50")
        val keywordCategoryUrl =
            url("/k/%E6%B8%AC%E8%A9%A6%E8%A9%9E?category_id=15&page=1&per-page=50")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                categoryUrl to "book18/category.html",
                categorySearchUrl to "book18/category_search.html",
                keywordUrl to "book18/keyword.html",
                keywordCategoryUrl to "book18/keyword.html",
            ),
        )
        val parser = Book18(context)
        val category = ContentTag("都市激情", "category:15", parser.source)
        val keyword = ContentTag("測試詞", "keyword:測試詞", parser.source)

        val categoryItems = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(category)),
        )
        assertEquals(listOf("/article/1001", "/article/1002"), categoryItems.map { it.url })
        assertEquals(categoryUrl, context.requests.last())

        val searchInCategory = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "測試詞", tags = setOf(category)),
        )
        assertEquals(listOf("/article/1003"), searchInCategory.map { it.url })
        assertEquals(categorySearchUrl, context.requests.last())

        val keywordItems = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(keyword)),
        )
        assertEquals(listOf("/article/1004"), keywordItems.map { it.url })
        assertEquals(keywordUrl, context.requests.last())

        val keywordInCategory = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(keyword, category)),
        )
        assertEquals(listOf("/article/1004"), keywordInCategory.map { it.url })
        assertEquals(keywordCategoryUrl, context.requests.last())

        // 分类与关键词短篇路径同样忽略排序参数。
        assertEquals(
            categoryItems,
            parser.getListPage(1, SortOrder.RATING, ContentListFilter(tags = setOf(category))),
        )
        assertEquals(categoryUrl, context.requests.last())
        assertEquals(
            keywordItems,
            parser.getListPage(1, SortOrder.RATING, ContentListFilter(tags = setOf(keyword))),
        )
        assertEquals(keywordUrl, context.requests.last())
    }

    @Test
    fun `directory page yields chapter list with authors and ignores recommendations`() = runBlocking {
        val directoryUrl = url("/chapters/test-novel")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(directoryUrl to "book18/directory.html"),
        )
        val parser = Book18(context)
        val details = parser.getDetails(seed(parser, "/chapters/test-novel", "舊標題"))

        assertEquals("測試長篇小說", details.title)
        assertEquals(setOf("測試作者"), details.authors)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(2, details.chapters.orEmpty().size)
        val chapters = details.chapters.orEmpty()
        assertEquals("/100001", chapters[0].url)
        assertEquals("測試長篇小說(1-2)", chapters[0].title)
        assertEquals(parser.generateUid("/100001"), chapters[0].id)
        assertEquals(1f, chapters[0].number)
        assertEquals(0, chapters[0].volume)
        assertNull(chapters[0].scanlator)
        assertEquals("/100002", chapters[1].url)
        assertEquals("測試長篇小說(3)", chapters[1].title)
        assertEquals(2f, chapters[1].number)
        assertTrue(chapters.none { it.url == "/999999" })
        assertEquals(listOf(directoryUrl), context.requests)
    }

    @Test
    fun `article page becomes single chapter and extracts deduplicated tags`() = runBlocking {
        val articleUrl = url("/article/1001")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(articleUrl to "book18/article.html"),
        )
        val parser = Book18(context)
        val details = parser.getDetails(seed(parser, "/article/1001", "舊短篇"))

        assertEquals("測試短篇", details.title)
        assertEquals(ContentRating.ADULT, details.contentRating)
        val chapter = details.chapters.orEmpty().single()
        assertEquals("/article/1001", chapter.url)
        assertEquals("測試短篇", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(parser.generateUid("/article/1001"), chapter.id)
        assertEquals(setOf("都市激情", "測試詞", "其他詞"), details.tags.mapTo(linkedSetOf()) { it.title })
        assertEquals(
            setOf("category:15", "keyword:測試詞", "keyword:其他詞"),
            details.tags.mapTo(linkedSetOf()) { it.key },
        )
        assertTrue(details.authors.isEmpty())
        assertEquals(listOf(articleUrl), context.requests)

        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("第一段測試正文"))
        assertTrue(html.contains("第二段測試正文"))
        assertFalse(html.contains("book18.org"))
        assertFalse(html.contains("d-none"))
    }

    @Test
    fun `chapter content sanitizes html art and control characters`() = runBlocking {
        val chapterUrl = url("/100001")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(chapterUrl to "book18/chapter.html"),
            transformBody = { _, body ->
                body.replace("控制字符測試", "控制字符\u0001\u0007\u001f測試")
            },
        )
        val parser = Book18(context)
        val chapter = chapter(parser, "/100001", "測試章節標題")
        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()

        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<h1>測試章節標題</h1>"))
        assertTrue(html.contains("第一段測試正文"))
        assertTrue(html.contains("控制字符測試"))
        assertFalse(html.contains("book18.org"))
        assertFalse(html.contains("隱藏水印"))
        assertFalse(html.contains("隱藏文本"))
        assertFalse(html.contains("隱藏內容"))
        assertFalse(html.contains("d-none"))
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("alert('x')"))
        assertFalse(html.contains("<iframe", ignoreCase = true))
        assertFalse(html.contains("<object", ignoreCase = true))
        assertFalse(html.contains("<embed", ignoreCase = true))
        assertFalse(html.contains("<form", ignoreCase = true))
        assertFalse(html.contains("<svg", ignoreCase = true))
        assertFalse(html.contains("http-equiv", ignoreCase = true))
        assertFalse(html.contains("evil.example"))
        assertFalse(html.contains("javascript:", ignoreCase = true))
        assertFalse(html.contains("vbscript:", ignoreCase = true))
        assertFalse(html.contains("data:image", ignoreCase = true))
        assertFalse(html.contains("relative.png"))
        assertFalse(html.contains("onerror", ignoreCase = true))
        assertFalse(html.contains("onclick", ignoreCase = true))
        assertFalse(html.contains("onmouseover", ignoreCase = true))
        assertFalse(html.contains("隱藏"))
        assertTrue(html.contains("href=\"/relative/path\""))
        assertTrue(html.contains("href=\"https://example.com/ok\""))
        assertTrue(html.contains("href=\"http://example.com/ok\""))
        assertTrue(html.contains("src=\"https://example.com/pic.png\""))
        assertTrue(html.contains("referrerpolicy=\"no-referrer\""))
        val controls = html.filter { it.code < 0x20 || it.code in 0x7f..0x9f }.map { it.code }
        assertTrue(controls.isEmpty(), "Unexpected control characters: $controls")

        val images = content?.images.orEmpty()
        assertEquals(1, images.size)
        assertEquals("https://example.com/pic.png", images.single().url)
        assertEquals("https://www.book18.org/", images.single().headers["Referer"])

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
        assertEquals(parser.generateUid("/100001"), page.id)
        assertEquals(parser.source, page.source)
        assertEquals(page.url, parser.getPageUrl(page))
    }

    @Test
    fun `missing structures and blocked responses throw parse exceptions with url`() = runBlocking {
        val listUrl = url("/?page=1&per-page=50&sort=modified")
        val directoryUrl = url("/chapters/missing")
        val chapterUrl = url("/missing-chapter")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listUrl to "book18/empty.html",
                directoryUrl to "book18/empty.html",
                chapterUrl to "book18/empty.html",
            ),
        )
        val parser = Book18(context)

        val listError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl, listError.url)
        assertTrue(listError.message.orEmpty().contains(listUrl))

        val detailError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/chapters/missing")) }
        }
        assertEquals(directoryUrl, detailError.url)
        assertTrue(detailError.message.orEmpty().contains(directoryUrl))

        val chapterError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getChapterContent(chapter(parser, "/missing-chapter")) }
        }
        assertEquals(chapterUrl, chapterError.url)
        assertTrue(chapterError.message.orEmpty().contains(chapterUrl))
    }

    @Test
    fun `anti crawl page and http errors become parse exceptions`() = runBlocking {
        val blockedUrl = url("/?page=1&per-page=50&sort=modified")
        val blockedChapterUrl = url("/blocked-chapter")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                blockedUrl to "book18/blocked.html",
                blockedChapterUrl to "book18/blocked.html",
            ),
        )
        val parser = Book18(context)
        val listError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY) }
        }
        assertEquals(blockedUrl, listError.url)
        assertTrue(listError.message.orEmpty().contains("goto2.cc/block"))
        assertTrue(listError.message.orEmpty().contains(blockedUrl))

        val chapterError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getChapterContent(chapter(parser, "/blocked-chapter")) }
        }
        assertEquals(blockedChapterUrl, chapterError.url)
        assertTrue(chapterError.message.orEmpty().contains("goto2.cc/block"))

        val nestedGuardUrl = url("/100001")
        val nestedGuardContext = OfflineContentLoaderContext(
            fixtures = mapOf(nestedGuardUrl to "book18/chapter.html"),
        )
        val nestedGuardParser = Book18(nestedGuardContext)
        val nestedGuardContent = nestedGuardParser.getChapterContent(
            chapter(nestedGuardParser, "/100001"),
        )
        assertNotNull(nestedGuardContent)
        assertFalse(nestedGuardContent?.html.orEmpty().contains("goto2.cc/block"))

        val trailingBlockUrl = url("/100002")
        val trailingBlockContext = OfflineContentLoaderContext(
            fixtures = mapOf(trailingBlockUrl to "book18/chapter.html"),
            transformBody = { _, body ->
                body.replace(
                    "</body>",
                    "<script>location.href='https://goto2.cc/block?url=https://www.book18.org/';</script></body>",
                )
            },
        )
        val trailingBlockParser = Book18(trailingBlockContext)
        val trailingBlockError = assertThrows(ParseException::class.java) {
            runBlocking {
                trailingBlockParser.getChapterContent(chapter(trailingBlockParser, "/100002"))
            }
        }
        assertEquals(trailingBlockUrl, trailingBlockError.url)
        assertTrue(trailingBlockError.message.orEmpty().contains("goto2.cc/block"))

        val forbiddenUrl = url("/chapters/forbidden")
        val notFoundUrl = url("/article/not-found")
        val errorContext = OfflineContentLoaderContext(
            fixtures = mapOf(
                forbiddenUrl to "book18/empty.html",
                notFoundUrl to "book18/empty.html",
            ),
            responseCodes = mapOf(forbiddenUrl to 403, notFoundUrl to 404),
        )
        val errorParser = Book18(errorContext)
        val forbidden = assertThrows(HttpStatusException::class.java) {
            runBlocking { errorParser.getDetails(seed(errorParser, "/chapters/forbidden")) }
        }
        assertEquals(403, forbidden.statusCode)
        assertTrue(forbidden.message.orEmpty().contains("403"))
        val notFound = assertThrows(NotFoundException::class.java) {
            runBlocking { errorParser.getDetails(seed(errorParser, "/article/not-found")) }
        }
        assertEquals(404, notFound.statusCode)
    }

    @Test
    fun `custom domain drives requests and content ids stay domain independent`() = runBlocking {
        val defaultParser = Book18(OfflineContentLoaderContext())
        val expectedId = defaultParser.generateUid("/chapters/test-novel-a")
        val mirror = "book18.org"
        val mirrorListUrl = "https://$mirror/?page=1&per-page=50&sort=modified"
        val mirrorDirectoryUrl = "https://$mirror/chapters/test-novel"
        val mirrorChapterUrl = "https://$mirror/100001"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                mirrorListUrl to "book18/list_long.html",
                mirrorDirectoryUrl to "book18/directory.html",
                mirrorChapterUrl to "book18/chapter.html",
            ),
        )
        val parser = Book18(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        assertEquals(mirror, parser.domain)

        val items = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(expectedId, items.first().id)
        assertEquals("https://$mirror/chapters/test-novel-a", items.first().publicUrl)

        val details = parser.getDetails(seed(parser, "/chapters/test-novel"))
        assertEquals(2, details.chapters.orEmpty().size)
        val firstChapter = details.chapters.orEmpty().first()
        assertEquals(defaultParser.generateUid("/100001"), firstChapter.id)
        val content = parser.getChapterContent(firstChapter)
        assertTrue(content?.html.orEmpty().contains("第一段測試正文"))
        assertEquals(listOf(mirrorListUrl, mirrorDirectoryUrl, mirrorChapterUrl), context.requests)
    }

    @Test
    fun `cancellation from request path is not swallowed`() = runBlocking {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val chapterUrl = url("/100001")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(chapterUrl to "book18/chapter.html"),
            transformBody = { _, body ->
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                body
            },
        )
        val parser = Book18(context)
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            parser.getChapterContent(chapter(parser, "/100001"))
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
