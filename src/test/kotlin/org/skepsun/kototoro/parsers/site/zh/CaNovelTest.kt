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
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * CA情色小说离线测试：夹具位于 `src/test/resources/fixtures/canovel/`，所有请求由
 * [OfflineContentLoaderContext] 拦截。夹具只保留站点协议和脱敏占位文本。
 */
class CaNovelTest {

    private val host = "canovel.com"

    private fun parser(
        fixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<CaNovel, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            transformBody = transformBody,
        )
        return CaNovel(context) to context
    }

    private fun url(path: String): String = "https://$host$path"

    private fun enc(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun seed(
        p: CaNovel,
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
        p: CaNovel,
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
        assertEquals("CA情色小说", ContentParserSource.CANOVEL.title)
        assertEquals("zh", ContentParserSource.CANOVEL.locale)
        assertEquals(ContentType.HENTAI_NOVEL, ContentParserSource.CANOVEL.contentType)

        val parser = CaNovel(OfflineContentLoaderContext())
        assertEquals(
            listOf("canovel.com", "www.canovel.com"),
            parser.configKeyDomain.presetValues.toList(),
        )
        assertEquals("canovel.com", parser.configKeyDomain.defaultValue)
        assertEquals("canovel.com", parser.domain)
        assertEquals(20, parser.pageSize)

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
    fun `exposes capabilities sort orders and filter options`() = runBlocking {
        val parser = CaNovel(OfflineContentLoaderContext())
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
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)

        val options = parser.getFilterOptions()
        assertEquals(55, options.availableTags.size)
        assertEquals(2, options.tagGroups.size)

        val categoryGroup = options.tagGroups.first()
        assertEquals("分類", categoryGroup.title)
        assertFalse(categoryGroup.isExclusive)
        assertEquals(10, categoryGroup.tags.size)
        val categories = categoryGroup.tags.toList()
        assertEquals("亂倫小說" to "category:亂倫小說", categories.first().title to categories.first().key)
        assertEquals("都市小品" to "category:都市小品", categories.last().title to categories.last().key)

        val tagGroup = options.tagGroups.last()
        assertEquals("標籤", tagGroup.title)
        assertFalse(tagGroup.isExclusive)
        assertEquals(45, tagGroup.tags.size)
        val tags = tagGroup.tags.toList()
        assertEquals("3P" to "tag:3p", tags.first().title to tags.first().key)
        assertEquals("迷" to "tag:迷", tags.last().title to tags.last().key)

        assertEquals(options.availableTags, options.tagGroups.flatMap { it.tags }.toSet())
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableContentRating.isEmpty())
        assertTrue(options.availableContentTypes.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `list pages parse cards and guard pagination`() = runBlocking {
        val homeUrl = url("/")
        val page2Url = url("/page/2")
        val oobUrl = url("/page/99999")
        val emptyPage3Url = url("/page/3")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                homeUrl to "canovel/home.html",
                page2Url to "canovel/page2.html",
                oobUrl to "canovel/not_found.html",
                emptyPage3Url to "canovel/empty.html",
            ),
            responseCodes = mapOf(oobUrl to 404),
        )
        val parser = CaNovel(context)

        val first = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(listOf("測試短篇一", "測試短篇二"), first.map { it.title })
        val novel = first.first()
        assertEquals(parser.generateUid("/article/1001"), novel.id)
        assertEquals("/article/1001", novel.url)
        assertEquals(url("/article/1001"), novel.publicUrl)
        assertEquals(setOf("測試作者"), novel.authors)
        assertEquals(setOf(ContentTag("都市小品", "category:都市小品", parser.source)), novel.tags)
        assertEquals("第一則占位摘要，僅用於測試列表解析。", novel.description)
        assertEquals(ContentRating.ADULT, novel.contentRating)
        assertEquals(parser.source, novel.source)
        assertEquals(RATING_UNKNOWN, novel.rating)
        assertNull(novel.coverUrl)
        assertNull(novel.largeCoverUrl)
        assertTrue(first.none { it.title.contains("推薦") })
        assertEquals(listOf(homeUrl), context.requests)

        val second = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(listOf("測試短篇三", "測試短篇四"), second.map { it.title })
        assertEquals(setOf("測試作者二"), second.first().authors)
        assertEquals(page2Url, context.requests.last())

        val beforePageZero = context.requests.size
        assertEquals(emptyList<Content>(), parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(beforePageZero, context.requests.size)

        assertEquals(emptyList<Content>(), parser.getListPage(99999, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(oobUrl, context.requests.last())

        assertEquals(emptyList<Content>(), parser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(emptyPage3Url, context.requests.last())

        val mismatchUrl = url("/article/category/abc")
        val mismatchContext = OfflineContentLoaderContext(
            fixtures = mapOf(mismatchUrl to "canovel/category_page2.html"),
        )
        val mismatchParser = CaNovel(mismatchContext)
        val mismatchTag = ContentTag("abc", "category:abc", mismatchParser.source)
        assertEquals(
            emptyList<Content>(),
            mismatchParser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(mismatchTag))),
        )
        assertEquals(mismatchUrl, mismatchContext.requests.last())
    }

    @Test
    fun `http errors and malformed list pages surface without swallowing`() = runBlocking {
        val notFoundUrl = url("/")
        val notFoundContext = OfflineContentLoaderContext(
            fixtures = mapOf(notFoundUrl to "canovel/not_found.html"),
            responseCodes = mapOf(notFoundUrl to 404),
        )
        val notFoundParser = CaNovel(notFoundContext)
        val notFound = assertThrows(NotFoundException::class.java) {
            runBlocking { notFoundParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(404, notFound.statusCode)

        val forbiddenUrl = url("/page/2")
        val forbiddenContext = OfflineContentLoaderContext(
            fixtures = mapOf(forbiddenUrl to "canovel/empty.html"),
            responseCodes = mapOf(forbiddenUrl to 403),
        )
        val forbiddenParser = CaNovel(forbiddenContext)
        val forbidden = assertThrows(HttpStatusException::class.java) {
            runBlocking { forbiddenParser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(403, forbidden.statusCode)

        val malformedUrl = url("/")
        val malformedContext = OfflineContentLoaderContext(
            fixtures = mapOf(malformedUrl to "canovel/empty.html"),
        )
        val malformedParser = CaNovel(malformedContext)
        val malformed = assertThrows(ParseException::class.java) {
            runBlocking { malformedParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(malformedUrl, malformed.url)
        assertTrue(malformed.message.orEmpty().contains(malformedUrl))

        val staleNotFoundContext = OfflineContentLoaderContext(
            fixtures = mapOf(malformedUrl to "canovel/not_found.html"),
        )
        val staleNotFoundParser = CaNovel(staleNotFoundContext)
        assertEquals(
            emptyList<Content>(),
            staleNotFoundParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
    }

    @Test
    fun `search returns hits and rejects garbage without recommended cards`() = runBlocking {
        val hitUrl = url("/?s=${enc("老婆")}")
        val garbageUrl = url("/?s=zzqxjvkwp")
        val otherGarbageUrl = url("/?s=qwertyuiop987654")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                hitUrl to "canovel/search_hit.html",
                garbageUrl to "canovel/search_empty.html",
                otherGarbageUrl to "canovel/search_empty.html",
            ),
        )
        val parser = CaNovel(context)

        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = " 老婆 "))
        assertEquals(listOf("測試短篇一", "測試短篇二"), hits.map { it.title })
        assertTrue(hits.none { it.title.contains("推薦") })
        assertEquals(hitUrl, context.requests.last())

        val garbage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp"))
        assertEquals(emptyList<Content>(), garbage)
        assertEquals(garbageUrl, context.requests.last())

        val otherGarbage = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "qwertyuiop987654"),
        )
        assertEquals(emptyList<Content>(), otherGarbage)
        assertEquals(otherGarbageUrl, context.requests.last())

        val homeContext = OfflineContentLoaderContext(
            fixtures = mapOf(url("/") to "canovel/home.html"),
        )
        val homeParser = CaNovel(homeContext)
        assertEquals(
            2,
            homeParser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "   ")).size,
        )
        assertEquals(url("/"), homeContext.requests.last())
    }

    @Test
    fun `maps supported sort orders and ignores unsupported sort parameters`() = runBlocking {
        val expectedPaths = linkedMapOf(
            SortOrder.NEWEST to "/",
            SortOrder.NEWEST_ASC to "/?orderby=date&order=asc",
            SortOrder.UPDATED to "/?orderby=modified&order=desc",
            SortOrder.UPDATED_ASC to "/?orderby=modified&order=asc",
            SortOrder.ALPHABETICAL to "/?orderby=title&order=asc",
            SortOrder.ALPHABETICAL_DESC to "/?orderby=title&order=desc",
        )
        val context = OfflineContentLoaderContext(
            fixtures = expectedPaths.values.associate { url(it) to "canovel/home.html" } +
                mapOf(
                    url("/") to "canovel/home.html",
                ),
        )
        val parser = CaNovel(context)
        for ((order, path) in expectedPaths) {
            val result = parser.getListPage(1, order, ContentListFilter.EMPTY)
            assertEquals(2, result.size, "排序 $order 应返回首页夹具条目")
            assertEquals(url(path), context.requests.last(), "排序 $order 的请求地址不符")
        }

        val unsupported = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(2, unsupported.size)
        assertEquals(url("/"), context.requests.last())
    }

    @Test
    fun `filters build wordpress urls for categories tags searches and combinations`() = runBlocking {
        val categorySlug = enc("人妻熟女")
        val otherCategorySlug = enc("都市小品")
        val query = enc("測試詞")
        val spouse = enc("老婆")
        val oral = enc("口交")
        val catUrl = url("/article/category/$categorySlug")
        val catPage2SearchSortUrl =
            url("/article/category/$categorySlug/page/2?s=$query&orderby=title&order=asc")
        val catTagUrl = url("/article/category/$categorySlug?tag=3p")
        val catTagSearchSortUrl =
            url("/article/category/$categorySlug?s=$spouse&tag=3p&orderby=date&order=asc")
        val tagUrl = url("/article/tag/3p")
        val tagPage2Url = url("/article/tag/3p/page/2")
        val tagSearchUrl = url("/article/tag/3p?s=$spouse")
        val multiCategoryUrl = url("/?category_name=$categorySlug,$otherCategorySlug")
        val multiTagUrl = url("/?tag=3p,$oral")
        val multiTagPage2Url = url("/page/2?tag=3p,$oral")
        val multiCategoryTagUrl =
            url("/?category_name=$categorySlug,$otherCategorySlug&tag=3p,$oral")
        val searchMultiUrl =
            url("/?s=$query&category_name=$categorySlug,$otherCategorySlug&tag=3p,$oral" +
                "&orderby=modified&order=desc")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                catUrl to "canovel/category.html",
                catPage2SearchSortUrl to "canovel/category_page2.html",
                catTagUrl to "canovel/category.html",
                catTagSearchSortUrl to "canovel/category.html",
                tagUrl to "canovel/tag.html",
                tagPage2Url to "canovel/tag_page2.html",
                tagSearchUrl to "canovel/tag.html",
                multiCategoryUrl to "canovel/home.html",
                multiTagUrl to "canovel/home.html",
                multiTagPage2Url to "canovel/page2.html",
                multiCategoryTagUrl to "canovel/category.html",
                searchMultiUrl to "canovel/search_hit.html",
            ),
        )
        val parser = CaNovel(context)
        val category = ContentTag("人妻熟女", "category:人妻熟女", parser.source)
        val otherCategory = ContentTag("都市小品", "category:都市小品", parser.source)
        val tag3p = ContentTag("3P", "tag:3p", parser.source)
        val tagOral = ContentTag("口交", "tag:口交", parser.source)

        val byCategory = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(category)),
        )
        assertEquals(listOf("/article/2001", "/article/2002"), byCategory.map { it.url })
        assertEquals(catUrl, context.requests.last())

        val categoryPage2 = parser.getListPage(
            2,
            SortOrder.ALPHABETICAL,
            ContentListFilter(query = "測試詞", tags = setOf(category)),
        )
        assertEquals(listOf("分類第二頁測試"), categoryPage2.map { it.title })
        assertEquals(catPage2SearchSortUrl, context.requests.last())

        val byTag = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tag3p)),
        )
        assertEquals(listOf("標籤測試一", "標籤測試二"), byTag.map { it.title })
        assertEquals(tagUrl, context.requests.last())

        val tagPage2 = parser.getListPage(
            2,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tag3p)),
        )
        assertEquals(listOf("標籤第二頁測試"), tagPage2.map { it.title })
        assertEquals(tagPage2Url, context.requests.last())

        val tagSearch = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "老婆", tags = setOf(tag3p)),
        )
        assertEquals(2, tagSearch.size)
        assertEquals(tagSearchUrl, context.requests.last())

        val categoryAndTag = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(category, tag3p)),
        )
        assertEquals(2, categoryAndTag.size)
        assertEquals(catTagUrl, context.requests.last())

        val categoryTagSearchAsc = parser.getListPage(
            1,
            SortOrder.NEWEST_ASC,
            ContentListFilter(query = "老婆", tags = setOf(category, tag3p)),
        )
        assertEquals(2, categoryTagSearchAsc.size)
        assertEquals(catTagSearchSortUrl, context.requests.last())

        val multiCategory = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(otherCategory, category)),
        )
        assertEquals(2, multiCategory.size)
        assertEquals(multiCategoryUrl, context.requests.last())

        val multiTag = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tagOral, tag3p)),
        )
        assertEquals(2, multiTag.size)
        assertEquals(multiTagUrl, context.requests.last())

        val multiTagPage2 = parser.getListPage(
            2,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tag3p, tagOral)),
        )
        assertEquals(2, multiTagPage2.size)
        assertEquals(multiTagPage2Url, context.requests.last())

        val multiCategoryTag = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(category, otherCategory, tag3p, tagOral)),
        )
        assertEquals(2, multiCategoryTag.size)
        assertEquals(multiCategoryTagUrl, context.requests.last())

        val searchWithFilters = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(
                query = "測試詞",
                tags = setOf(category, otherCategory, tag3p, tagOral),
            ),
        )
        assertEquals(2, searchWithFilters.size)
        assertEquals(searchMultiUrl, context.requests.last())
    }

    @Test
    fun `detail extracts metadata and builds single and multi page chapters`() = runBlocking {
        val singleUrl = url("/article/1001")
        val multiP1Url = url("/article/2807")
        val multiP2Url = url("/article/2807/2")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                singleUrl to "canovel/detail_single.html",
                multiP1Url to "canovel/detail_multi_p1.html",
                multiP2Url to "canovel/detail_multi_p2.html",
            ),
        )
        val parser = CaNovel(context)

        val details = parser.getDetails(seed(parser, "/article/1001", "舊標題"))
        assertEquals("測試短篇一", details.title)
        assertEquals(setOf("測試作者"), details.authors)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(parser.source, details.source)
        assertEquals(
            setOf("category:都市小品", "tag:3p", "tag:口交", "tag:迷"),
            details.tags.mapTo(linkedSetOf()) { it.key },
        )
        assertEquals(
            setOf("都市小品", "3P", "口交", "迷"),
            details.tags.mapTo(linkedSetOf()) { it.title },
        )
        val singleChapter = details.chapters.orEmpty().single()
        assertEquals("/article/1001", singleChapter.url)
        assertEquals("測試短篇一", singleChapter.title)
        assertEquals(1f, singleChapter.number)
        assertEquals(0, singleChapter.volume)
        assertEquals(parser.generateUid("/article/1001"), singleChapter.id)
        assertNull(singleChapter.scanlator)
        assertEquals(0L, singleChapter.uploadDate)
        assertNull(singleChapter.branch)
        assertEquals(parser.source, singleChapter.source)
        assertEquals(listOf(singleUrl), context.requests)

        val multi = parser.getDetails(seed(parser, "/article/2807", "舊標題"))
        assertEquals("測試長篇", multi.title)
        assertEquals(setOf("測試作者"), multi.authors)
        assertEquals(
            setOf("category:都市小品", "tag:偷情", "tag:口交"),
            multi.tags.mapTo(linkedSetOf()) { it.key },
        )
        val chapters = multi.chapters.orEmpty()
        assertEquals(2, chapters.size)
        assertEquals("/article/2807", chapters[0].url)
        assertEquals("第 1 頁", chapters[0].title)
        assertEquals(1f, chapters[0].number)
        assertEquals(parser.generateUid("/article/2807"), chapters[0].id)
        assertEquals("/article/2807/2", chapters[1].url)
        assertEquals("第 2 頁", chapters[1].title)
        assertEquals(2f, chapters[1].number)
        assertEquals(parser.generateUid("/article/2807/2"), chapters[1].id)
        assertEquals(multiP1Url, context.requests.last())

        val normalized = parser.getDetails(seed(parser, "/article/2807/2", "舊標題"))
        assertEquals(2, normalized.chapters.orEmpty().size)
        assertEquals("/article/2807", normalized.chapters.orEmpty()[0].url)
        assertEquals("/article/2807/2", normalized.chapters.orEmpty()[1].url)
        assertEquals(multiP2Url, context.requests.last())
    }

    @Test
    fun `detail and chapter not found or malformed pages throw expected errors`() = runBlocking {
        val article404Url = url("/article/404")
        val articleStaleUrl = url("/article/404-stale")
        val malformedArticleUrl = url("/article/missing")
        val chapterMissingUrl = url("/article/missing-chapter")
        val chapterStaleUrl = url("/article/missing-stale")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                article404Url to "canovel/not_found.html",
                articleStaleUrl to "canovel/not_found.html",
                malformedArticleUrl to "canovel/empty.html",
                chapterMissingUrl to "canovel/empty.html",
                chapterStaleUrl to "canovel/not_found.html",
            ),
            responseCodes = mapOf(article404Url to 404),
        )
        val parser = CaNovel(context)

        val http404 = assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/article/404")) }
        }
        assertEquals(404, http404.statusCode)
        assertEquals(article404Url, http404.url)

        val stale404 = assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/article/404-stale")) }
        }
        assertEquals(404, stale404.statusCode)
        assertEquals(articleStaleUrl, stale404.url)

        val malformedArticle = assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(seed(parser, "/article/missing")) }
        }
        assertEquals(malformedArticleUrl, malformedArticle.url)
        assertTrue(malformedArticle.message.orEmpty().contains(malformedArticleUrl))

        val missingChapter = assertThrows(ParseException::class.java) {
            runBlocking { parser.getChapterContent(chapter(parser, "/article/missing-chapter")) }
        }
        assertEquals(chapterMissingUrl, missingChapter.url)
        assertTrue(missingChapter.message.orEmpty().contains(chapterMissingUrl))

        val staleChapter = assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getChapterContent(chapter(parser, "/article/missing-stale")) }
        }
        assertEquals(404, staleChapter.statusCode)
        assertEquals(chapterStaleUrl, staleChapter.url)
    }

    @Test
    fun `chapter content sanitizes ads watermarks unsafe links and images`() = runBlocking {
        val chapterUrl = url("/article/1001")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(chapterUrl to "canovel/detail_single.html"),
        )
        val parser = CaNovel(context)
        val chapter = chapter(parser, "/article/1001", "測試章節標題")
        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()

        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertTrue(html.contains("<html><head>"))
        assertTrue(html.contains("<h1>測試章節標題</h1>"))
        assertTrue(html.contains("第一段測試正文。"))
        assertTrue(html.contains("第二段測試正文仍應保留。"))
        assertFalse(html.contains("正文canovel.com"), "内联域名水印应被清除")
        assertFalse(html.contains("隱藏水印"))
        assertFalse(html.contains("另一段隱藏水印"))
        assertFalse(html.contains("txtads"))
        assertFalse(html.contains("adsbyjuicy", ignoreCase = true))
        assertFalse(html.contains("JuicyAds", ignoreCase = true))
        assertFalse(html.contains("jads.js"))
        assertFalse(html.contains("adzone"))
        assertFalse(html.contains("sponsor-block"))
        assertFalse(html.contains("Pjhrjpxe"))
        assertFalse(html.contains("qaISHfWo"))
        assertFalse(html.contains("more-1001"))
        assertFalse(html.contains("d-none"))
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("<ins", ignoreCase = true))
        assertFalse(html.contains("<iframe", ignoreCase = true))
        assertFalse(html.contains("<object", ignoreCase = true))
        assertFalse(html.contains("<embed", ignoreCase = true))
        assertFalse(html.contains("<nav", ignoreCase = true))
        assertFalse(html.contains("http-equiv", ignoreCase = true))
        assertFalse(html.contains("javascript:", ignoreCase = true))
        assertFalse(html.contains("data:image", ignoreCase = true))
        assertFalse(html.contains("onerror", ignoreCase = true))
        assertFalse(html.contains("onclick", ignoreCase = true))
        assertFalse(html.contains("class="))
        assertFalse(html.contains("style=\""))
        assertFalse(html.contains("危險圖片一"))
        assertFalse(html.contains("危險圖片二"))
        assertTrue(html.contains("href=\"https://example.org/read\""))
        assertTrue(html.contains("href=\"/article/1002\""))
        assertTrue(html.contains("src=\"https://example.org/safe.jpg\""))
        assertTrue(html.contains("src=\"https://canovel.com/wp-content/uploads/safe.png\""))
        assertTrue(html.contains("referrerpolicy=\"no-referrer\""))
        assertTrue(html.contains("安全圖片"))
        assertTrue(html.contains("站內圖片"))

        val controls = html.filter { it.code < 0x20 || it.code in 0x7f..0x9f }.map { it.code }
        assertTrue(controls.isEmpty(), "Unexpected control characters: $controls")

        val images = content?.images.orEmpty()
        assertEquals(2, images.size)
        assertEquals(
            listOf(
                "https://example.org/safe.jpg",
                "https://canovel.com/wp-content/uploads/safe.png",
            ),
            images.map { it.url },
        )
        assertTrue(images.all { it.headers["Referer"] == "https://canovel.com/" })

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
        assertEquals(parser.generateUid("/article/1001"), page.id)
        assertEquals(parser.source, page.source)
        assertEquals(page.url, parser.getPageUrl(page))
    }

    @Test
    fun `short chapter text resembling an ad marker does not delete the container`() = runBlocking {
        val chapterUrl = url("/article/short")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(chapterUrl to "canovel/empty.html"),
            transformBody = { _, _ ->
                """
                <!DOCTYPE html>
                <html>
                <body>
                <article>
                <h1 class="post-title entry-title">短篇</h1>
                <div class="entry-inner">txtads 短正文仍應保留</div>
                </article>
                </body>
                </html>
                """.trimIndent()
            },
        )
        val parser = CaNovel(context)
        val content = parser.getChapterContent(chapter(parser, "/article/short", "短篇"))
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.contains("txtads 短正文仍應保留"))
    }

    @Test
    fun `multi page chapter content loads each page and strips control characters`() = runBlocking {
        val page2Url = url("/article/2807/2")
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                page2Url to "canovel/detail_multi_p2.html",
                url("/article/1001") to "canovel/detail_single.html",
            ),
            transformBody = { request, body ->
                if (request.url.toString() == url("/article/1001")) {
                    body.replace("第一段測試正文", "控制字元\u0001\u0007\u001f測試正文")
                } else {
                    body
                }
            },
        )
        val parser = CaNovel(context)
        val second = parser.getChapterContent(chapter(parser, "/article/2807/2", "第 2 頁"))
        assertNotNull(second)
        val secondHtml = second?.html.orEmpty()
        assertTrue(secondHtml.startsWith("<!DOCTYPE html>"))
        assertTrue(secondHtml.contains("<h1>第 2 頁</h1>"))
        assertTrue(secondHtml.contains("第二頁測試正文。"))
        assertFalse(secondHtml.contains("第一頁測試正文。"))
        assertFalse(secondHtml.contains("上一頁"))
        assertFalse(secondHtml.contains("<nav", ignoreCase = true))
        assertEquals(page2Url, context.requests.last())

        val single = parser.getChapterContent(chapter(parser, "/article/1001", "測試章節標題"))
        assertNotNull(single)
        val singleHtml = single?.html.orEmpty()
        assertTrue(singleHtml.contains("控制字元測試正文。"))
        val controls = singleHtml.filter { it.code < 0x20 || it.code in 0x7f..0x9f }.map { it.code }
        assertTrue(controls.isEmpty(), "Unexpected control characters: $controls")
    }

    @Test
    fun `custom domain drives requests and ids remain domain independent`() = runBlocking {
        val defaultParser = CaNovel(OfflineContentLoaderContext())
        val expectedListId = defaultParser.generateUid("/article/1001")
        val expectedChapterId = defaultParser.generateUid("/article/1001")
        val mirror = "www.canovel.com"
        val mirrorListUrl = "https://$mirror/"
        val mirrorArticleUrl = "https://$mirror/article/1001"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                mirrorListUrl to "canovel/home.html",
                mirrorArticleUrl to "canovel/detail_single.html",
            ),
        )
        val parser = CaNovel(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        assertEquals(mirror, parser.domain)

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(expectedListId, items.first().id)
        assertEquals("https://$mirror/article/1001", items.first().publicUrl)
        assertEquals("/article/1001", items.first().url)

        val details = parser.getDetails(seed(parser, "/article/1001"))
        val chapter = details.chapters.orEmpty().single()
        assertEquals(expectedChapterId, chapter.id)
        val content = parser.getChapterContent(chapter)
        assertTrue(content?.html.orEmpty().contains("第一段測試正文。"))
        assertEquals(
            listOf(mirrorListUrl, mirrorArticleUrl, mirrorArticleUrl),
            context.requests,
        )
    }

    @Test
    fun `io failures and cancellation are not swallowed`() = runBlocking {
        val chapterUrl = url("/article/1001")
        val ioContext = OfflineContentLoaderContext(
            fixtures = mapOf(chapterUrl to "canovel/detail_single.html"),
            transformBody = { _, _ -> throw IOException("offline io failure") },
        )
        val ioParser = CaNovel(ioContext)
        val ioError = assertThrows(IOException::class.java) {
            runBlocking { ioParser.getChapterContent(chapter(ioParser, "/article/1001")) }
        }
        assertTrue(ioError.message.orEmpty().contains("offline io failure"))

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cancelContext = OfflineContentLoaderContext(
            fixtures = mapOf(chapterUrl to "canovel/detail_single.html"),
            transformBody = { _, body ->
                started.countDown()
                release.await(5, TimeUnit.SECONDS)
                body
            },
        )
        val cancelParser = CaNovel(cancelContext)
        val deferred = async(start = CoroutineStart.UNDISPATCHED) {
            cancelParser.getChapterContent(chapter(cancelParser, "/article/1001"))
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
