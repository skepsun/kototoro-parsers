package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParser
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.bitmap.Bitmap
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.newParser
import org.skepsun.kototoro.parsers.util.LinkResolver
import org.skepsun.kototoro.parsers.util.generateUid
import java.io.IOException
import java.time.Instant
import java.util.EnumSet

class XiurenTest {

    private fun baseContent(url: String): Content = Content(
        id = ContentParserSource.XIUREN.name.hashCode().toLong(),
        title = "示例标题",
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://xiuren.biz$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = "https://xiuren.biz/wp-content/uploads/2026/12/fallback-cover.jpg",
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.XIUREN,
    )

    private fun jsonTypes(vararg urls: String): Map<String, String> =
        urls.associateWith { "application/json; charset=utf-8" }

    @Test
    fun configDomainSortsAndHeaders() {
        val parser = Xiuren(OfflineContentLoaderContext())
        assertEquals(ContentParserSource.XIUREN, parser.source)
        assertEquals("xiuren.biz", parser.domain)
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.ALPHABETICAL,
                SortOrder.ALPHABETICAL_DESC,
                SortOrder.ADDED,
                SortOrder.ADDED_ASC,
            ),
            parser.availableSortOrders,
        )

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isMultipleTagsSupported)
        assertTrue(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isYearSupported)
        assertTrue(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertEquals(parser.configKeyDomain, configKeys.filterIsInstance<ConfigKey.Domain>().single())
        val domainKey = parser.configKeyDomain as ConfigKey.Domain
        assertEquals(listOf("xiuren.biz", "www.xiuren.biz"), domainKey.presetValues.toList())
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://xiuren.biz/", headers["Referer"])
        assertEquals("application/json, text/plain, */*", headers["Accept"])
        assertTrue(headers["Accept-Language"].orEmpty().startsWith("zh-CN"))
    }

    @Test
    fun filterOptionsGroupsTermsKeysAndCaches() = runBlocking {
        val seed = Xiuren(OfflineContentLoaderContext())
        val categoriesUrl = seed.termsUrl("categories", 1)
        val tagsUrl = seed.termsUrl("tags", 1)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                categoriesUrl to "xiuren/categories.json",
                tagsUrl to "xiuren/tags.json",
            ),
            responseTypes = jsonTypes(categoriesUrl, tagsUrl),
        )
        val parser = Xiuren(context)

        val options = parser.getFilterOptions()
        assertEquals(
            setOf("category:57", "category:23", "category:1550", "tag:56", "tag:254", "tag:1549", "tag:1200"),
            options.availableTags.map { it.key }.toSet(),
        )
        assertEquals(listOf("分类", "标签"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.all { !it.isExclusive })
        val categoryGroup = options.tagGroups[0]
        assertEquals(
            setOf("category:57", "category:23", "category:1550"),
            categoryGroup.tags.map { it.key }.toSet(),
        )
        assertTrue(categoryGroup.tags.any { it.title == "XiuRen" && it.key == "category:57" })
        val tagGroup = options.tagGroups[1]
        assertEquals(
            setOf("tag:56", "tag:254", "tag:1549", "tag:1200"),
            tagGroup.tags.map { it.key }.toSet(),
        )
        assertTrue(tagGroup.tags.any { it.title == "安然" && it.key == "tag:254" })
        assertTrue(tagGroup.tags.all { it.source == ContentParserSource.XIUREN })
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertEquals(listOf(categoriesUrl, tagsUrl), context.requests)

        val cached = parser.getFilterOptions()
        assertSame(options, cached)
        assertEquals(2, context.requests.size)
    }

    @Test
    fun filterOptionsLoadsAllTagPagesFromHeader() = runBlocking {
        val seed = Xiuren(OfflineContentLoaderContext())
        val categoriesUrl = seed.termsUrl("categories", 1)
        val tagsPage1Url = seed.termsUrl("tags", 1)
        val tagsPage2Url = seed.termsUrl("tags", 2)
        val context = HeaderFixtureContext(
            fixtures = mapOf(
                categoriesUrl to "xiuren/categories.json",
                tagsPage1Url to "xiuren/tags_page1.json",
                tagsPage2Url to "xiuren/tags_page2.json",
            ),
            responseHeaders = mapOf(
                tagsPage1Url to mapOf("X-WP-TotalPages" to "2"),
                tagsPage2Url to mapOf("X-WP-TotalPages" to "2"),
            ),
        )
        val parser = Xiuren(context)

        val options = parser.getFilterOptions()
        assertEquals(
            setOf("category:57", "category:23", "category:1550", "tag:56", "tag:254", "tag:1549"),
            options.availableTags.map { it.key }.toSet(),
        )
        assertEquals(listOf(categoriesUrl, tagsPage1Url, tagsPage2Url), context.requests)
    }

    @Test
    fun listPagesFieldsAndPagination() = runBlocking {
        val seed = Xiuren(OfflineContentLoaderContext())
        val page1Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val page2Url = seed.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val blankUrl = seed.listUrl(3, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val searchUrl = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "安然"))
        val garbage1Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp"))
        val garbage2Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654"))
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                page1Url to "xiuren/posts_page1.json",
                page2Url to "xiuren/posts_page2.json",
                blankUrl to "xiuren/empty_response.txt",
                searchUrl to "xiuren/posts_page1.json",
                garbage1Url to "xiuren/search_empty.json",
                garbage2Url to "xiuren/search_empty.json",
            ),
            responseTypes = jsonTypes(page1Url, page2Url, searchUrl, garbage1Url, garbage2Url),
        )
        val parser = Xiuren(context)

        val firstPage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(3, firstPage.size)
        val first = firstPage.first()
        assertEquals(parser.generateUid("/wp-json/wp/v2/posts/1461154"), first.id)
        assertEquals("/wp-json/wp/v2/posts/1461154", first.url)
        assertEquals("https://xiuren.biz/xiuren-extra-fw0980-%e5%ae%89%e7%84%b6/", first.publicUrl)
        assertEquals("XiuRen Extra FW0980 安然", first.title)
        assertEquals(
            "https://xiuren.biz/wp-content/uploads/2026/12/merged-featured-1461154-1797458517.webp",
            first.coverUrl,
        )
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(ContentState.FINISHED, first.state)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentParserSource.XIUREN, first.source)
        assertTrue(first.authors.isEmpty())
        assertEquals(
            setOf("category:1550", "tag:56", "tag:1549", "tag:254"),
            first.tags.map { it.key }.toSet(),
        )
        assertTrue(first.tags.first { it.key == "category:1550" }.title == "XiuRen Extra")
        assertEquals("XiuRen Extra FW0981 白衬衫 & 黑丝", firstPage[1].title)
        assertNull(firstPage[2].coverUrl)
        assertTrue(firstPage[2].tags.isNotEmpty())

        val secondPage = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, secondPage.size)
        assertEquals(parser.generateUid("/wp-json/wp/v2/posts/1461140"), secondPage.first().id)

        assertTrue(parser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "安然")).isNotEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty())
        assertTrue(context.requests.containsAll(listOf(page1Url, page2Url, blankUrl, searchUrl, garbage1Url, garbage2Url)))
    }

    @Test
    fun sortOrdersMapToWordPressParameters() {
        val parser = Xiuren(OfflineContentLoaderContext())
        val expected = mapOf(
            SortOrder.NEWEST to ("date" to "desc"),
            SortOrder.NEWEST_ASC to ("date" to "asc"),
            SortOrder.UPDATED to ("modified" to "desc"),
            SortOrder.UPDATED_ASC to ("modified" to "asc"),
            SortOrder.ALPHABETICAL to ("title" to "asc"),
            SortOrder.ALPHABETICAL_DESC to ("title" to "desc"),
            SortOrder.ADDED to ("id" to "desc"),
            SortOrder.ADDED_ASC to ("id" to "asc"),
        )
        for ((order, pair) in expected) {
            val url = parser.listUrl(1, order, ContentListFilter.EMPTY).toHttpUrl()
            assertEquals(pair.first, url.queryParameter("orderby"), "orderby for $order")
            assertEquals(pair.second, url.queryParameter("order"), "order for $order")
            assertEquals("20", url.queryParameter("per_page"))
            assertEquals("1", url.queryParameter("page"))
            assertEquals("wp:term,wp:featuredmedia", url.queryParameter("_embed"))
        }
    }

    @Test
    fun filtersSearchExclusionAndYearParameters() {
        val parser = Xiuren(OfflineContentLoaderContext())
        val selectedTags = setOf(
            ContentTag("XiuRen Extra", "category:1550", parser.source),
            ContentTag("Hot Girl", "category:23", parser.source),
            ContentTag("XiuRen", "category:57", parser.source),
            ContentTag("安然", "tag:254", parser.source),
            ContentTag("Xiuren", "tag:56", parser.source),
            ContentTag("XiuRen Extra", "tag:1549", parser.source),
            ContentTag("未知", "origin:unknown", parser.source),
        )
        val excludedTags = setOf(
            ContentTag("XiuRen Extra", "category:1550", parser.source),
            ContentTag("Xiuren", "tag:56", parser.source),
            ContentTag("未知", "post_tag:abc", parser.source),
        )
        val filter = ContentListFilter(
            query = " 安然 ",
            tags = selectedTags,
            tagsExclude = excludedTags,
            year = 2025,
        )
        val url = parser.listUrl(1, SortOrder.ALPHABETICAL, filter).toHttpUrl()
        assertEquals("安然", url.queryParameter("search"))
        assertEquals("23,57,1550", url.queryParameter("categories"))
        assertEquals("56,254,1549", url.queryParameter("tags"))
        assertEquals("1550", url.queryParameter("categories_exclude"))
        assertEquals("56", url.queryParameter("tags_exclude"))
        assertEquals("2025-01-01T00:00:00", url.queryParameter("after"))
        assertEquals("2025-12-31T23:59:59", url.queryParameter("before"))
        assertEquals("title", url.queryParameter("orderby"))
        assertEquals("asc", url.queryParameter("order"))

        val rangeFilter = ContentListFilter(yearFrom = 2022, yearTo = 2023)
        val rangeUrl = parser.listUrl(2, SortOrder.NEWEST, rangeFilter).toHttpUrl()
        assertEquals("2", rangeUrl.queryParameter("page"))
        assertEquals("2022-01-01T00:00:00", rangeUrl.queryParameter("after"))
        assertEquals("2023-12-31T23:59:59", rangeUrl.queryParameter("before"))
        assertNull(rangeUrl.queryParameter("search"))

        val queryOnlyFilter = ContentListFilter(query = "安然", year = 2025)
        assertEquals(
            "安然",
            parser.listUrl(1, SortOrder.NEWEST, queryOnlyFilter).toHttpUrl().queryParameter("search"),
        )
    }

    @Test
    fun unknownOnlyTagFilterReturnsEmptyWithoutRequest() = runBlocking {
        val context = OfflineContentLoaderContext()
        val parser = Xiuren(context)
        val filter = ContentListFilter(
            tags = setOf(ContentTag("未知", "unknown:123", parser.source)),
        )
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, filter).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun galleryKeepsThirdPartyCdnAndFallsBackFromInvalidHref() {
        val parser = Xiuren(OfflineContentLoaderContext())
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")
        val html = """
            <p><a href="https://xiuren.biz/promo.jpg"><img src="/wp-content/uploads/2026/12/fallback.jpg" /></a></p>
            <p><img src="wp-content/uploads/2026/12/relative.jpg" /></p>
            <p><img src="https://www.xiuren.biz/wp-content/uploads/2026/12/legacy.jpg" /></p>
            <p><img src="https://cdn.example.net/wp-content/uploads/2026/12/cdn.jpg" /></p>
        """.trimIndent()
        val images = parser.extractGalleryImageUrls(
            html,
            "https://mirror.example/wp-json/wp/v2/posts/1461154",
        )
        assertEquals(
            listOf(
                "https://mirror.example/wp-content/uploads/2026/12/fallback.jpg",
                "https://mirror.example/wp-content/uploads/2026/12/relative.jpg",
                "https://mirror.example/wp-content/uploads/2026/12/legacy.jpg",
                "https://cdn.example.net/wp-content/uploads/2026/12/cdn.jpg",
            ),
            images,
        )
    }

    @Test
    fun outOfBoundsPageIsEmptyButOtherHttpErrorsPropagate() = runBlocking {
        val seed = Xiuren(OfflineContentLoaderContext())
        val oobUrl = seed.listUrl(99999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val badRequestUrl = seed.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                oobUrl to "xiuren/oob_400.json",
                badRequestUrl to "xiuren/bad_request.json",
            ),
            responseCodes = mapOf(oobUrl to 400, badRequestUrl to 400),
            responseTypes = jsonTypes(oobUrl, badRequestUrl),
        )
        val parser = Xiuren(context)
        assertTrue(parser.getListPage(99999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(context.requests.contains(oobUrl))

        val error = assertThrows<HttpStatusException> {
            runBlocking {
                parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertEquals(400, error.statusCode)
        assertTrue(error.message.orEmpty().contains("rest_invalid_param"))
        assertFalse(error.message.orEmpty().contains("rest_post_invalid_page_number"))
        assertTrue(context.requests.contains(badRequestUrl))
    }

    @Test
    fun notFoundAndIoExceptionsAreNotSwallowed() {
        val seed = Xiuren(OfflineContentLoaderContext())
        val notFoundUrl = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(notFoundUrl to "xiuren/search_empty.json"),
            responseCodes = mapOf(notFoundUrl to 404),
            responseTypes = jsonTypes(notFoundUrl),
        )
        val parser = Xiuren(context)
        val notFound = assertThrows<NotFoundException> {
            runBlocking {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertEquals(404, notFound.statusCode)

        val failingContext = HeaderFixtureContext(failure = IOException("network down"))
        val failingParser = Xiuren(failingContext)
        val ioError = assertThrows<IOException> {
            runBlocking {
                failingParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertEquals("network down", ioError.message)
    }

    @Test
    fun detailAndGalleryParsing() = runBlocking {
        val seed = Xiuren(OfflineContentLoaderContext())
        val detailUrl = seed.detailUrl(1461154)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "xiuren/detail.json"),
            responseTypes = jsonTypes(detailUrl),
        )
        val parser = Xiuren(context)
        val base = baseContent("/wp-json/wp/v2/posts/1461154")
        val details = parser.getDetails(base)

        assertEquals(base.id, details.id)
        assertEquals(base.url, details.url)
        assertEquals("XiuRen Extra FW0980 安然", details.title)
        assertEquals("https://xiuren.biz/xiuren-extra-fw0980-%e5%ae%89%e7%84%b6/", details.publicUrl)
        assertEquals(
            "https://xiuren.biz/wp-content/uploads/2026/12/merged-featured-1461154-1797458517.webp",
            details.coverUrl,
        )
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentParserSource.XIUREN, details.source)
        assertTrue(details.authors.isEmpty())
        assertNull(details.description)
        assertEquals(
            setOf("category:1550", "tag:56", "tag:1549", "tag:254"),
            details.tags.map { it.key }.toSet(),
        )
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(parser.generateUid("/wp-json/wp/v2/posts/1461154#chapter"), chapter.id)
        assertEquals(base.url, chapter.url)
        assertEquals("XiuRen Extra FW0980 安然", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.XIUREN, chapter.source)
        assertEquals(Instant.parse("2026-12-16T18:38:43Z").toEpochMilli(), chapter.uploadDate)

        val pages = parser.getPages(chapter)
        val expectedImages = listOf(
            "https://xiuren.biz/wp-content/uploads/2026/12/fw0980-001.jpg",
            "https://xiuren.biz/wp-content/uploads/2026/12/fw0980-002.jpg",
            "https://xiuren.biz/wp-content/uploads/2026/12/fw0980-003.webp",
            "https://xiuren.biz/wp-content/uploads/2026/12/fw0980-004.jpg",
        )
        assertEquals(expectedImages, pages.map { it.url })
        assertEquals(expectedImages, pages.map { it.preview })
        for ((index, page) in pages.withIndex()) {
            assertEquals(
                parser.generateUid("/wp-json/wp/v2/posts/1461154#page=${index + 1}"),
                page.id,
            )
            assertEquals(mapOf("Referer" to "https://xiuren.biz/"), page.headers)
            assertEquals(ContentParserSource.XIUREN, page.source)
            assertEquals(expectedImages[index], parser.getPageUrl(page))
        }
        assertEquals(listOf(detailUrl, detailUrl), context.requests)
    }

    @Test
    fun detailTagsRouteBackToListFilter() = runBlocking {
        val seed = Xiuren(OfflineContentLoaderContext())
        val detailUrl = seed.detailUrl(1461154)
        val detailContext = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "xiuren/detail.json"),
            responseTypes = jsonTypes(detailUrl),
        )
        val parser = Xiuren(detailContext)
        val details = parser.getDetails(baseContent("/wp-json/wp/v2/posts/1461154"))
        val filter = ContentListFilter(tags = details.tags)
        val routedUrl = seed.listUrl(1, SortOrder.NEWEST, filter)
        val listContext = OfflineContentLoaderContext(
            fixtures = mapOf(routedUrl to "xiuren/posts_page1.json"),
            responseTypes = jsonTypes(routedUrl),
        )
        val listParser = Xiuren(listContext)
        val list = listParser.getListPage(1, SortOrder.NEWEST, filter)
        assertTrue(list.isNotEmpty())
        assertEquals(listOf(routedUrl), listContext.requests)
        val routed = routedUrl.toHttpUrl()
        assertEquals("1550", routed.queryParameter("categories"))
        assertEquals("56,254,1549", routed.queryParameter("tags"))
    }

    @Test
    fun customDomainIsUsedForRequestsPublicUrlsAndImages() = runBlocking {
        val defaultSeed = Xiuren(OfflineContentLoaderContext())
        val mirrorSeed = Xiuren(OfflineContentLoaderContext())
        (mirrorSeed.config as SourceConfigMock).set(mirrorSeed.configKeyDomain, "mirror.example")
        assertEquals("mirror.example", mirrorSeed.domain)
        val listUrl = mirrorSeed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val detailUrl = mirrorSeed.detailUrl(1461154)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listUrl to "xiuren/posts_page1.json",
                detailUrl to "xiuren/detail.json",
            ),
            responseTypes = jsonTypes(listUrl, detailUrl),
        )
        val parser = Xiuren(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")

        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val first = list.first()
        assertEquals(defaultSeed.generateUid("/wp-json/wp/v2/posts/1461154"), first.id)
        assertTrue(first.publicUrl.startsWith("https://mirror.example/"))
        assertEquals(
            "https://mirror.example/wp-content/uploads/2026/12/merged-featured-1461154-1797458517.webp",
            first.coverUrl,
        )
        val details = parser.getDetails(first)
        assertTrue(details.publicUrl.startsWith("https://mirror.example/"))
        assertEquals(first.coverUrl, details.coverUrl)
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(defaultSeed.generateUid("/wp-json/wp/v2/posts/1461154#chapter"), chapter.id)
        val pages = parser.getPages(chapter)
        assertEquals(4, pages.size)
        assertTrue(pages.all { it.url.startsWith("https://mirror.example/wp-content/uploads/") })
        assertTrue(pages.all { it.preview == it.url })
        assertTrue(pages.all { it.headers == mapOf("Referer" to "https://mirror.example/") })
        assertEquals(defaultSeed.generateUid("/wp-json/wp/v2/posts/1461154#page=1"), pages.first().id)
        assertEquals(listOf(listUrl, detailUrl, detailUrl), context.requests)
        assertTrue(context.requests.all { it.startsWith("https://mirror.example/") })
    }

    @Test
    fun emptyGalleryFallsBackCoverAndPagesThrowParseException() {
        val seed = Xiuren(OfflineContentLoaderContext())
        val detailUrl = seed.detailUrl(1461000)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(detailUrl to "xiuren/detail_empty_gallery.json"),
            responseTypes = jsonTypes(detailUrl),
        )
        val parser = Xiuren(context)
        val base = baseContent("/wp-json/wp/v2/posts/1461000")
        val details = runBlocking { parser.getDetails(base) }
        assertEquals("XiuRen Empty Gallery", details.title)
        assertEquals(base.coverUrl, details.coverUrl)
        assertTrue(details.tags.isEmpty())
        val chapter = details.chapters.orEmpty().single()
        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter) }
        }
        assertEquals(detailUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("秀人网"))
    }

    @Test
    fun malformedJsonAndInvalidPostUrlReportParseException() {
        val seed = Xiuren(OfflineContentLoaderContext())
        val listUrl = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val detailUrl = seed.detailUrl(1461154)
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                listUrl to "xiuren/malformed.json",
                detailUrl to "xiuren/malformed.json",
            ),
            responseTypes = jsonTypes(listUrl, detailUrl),
        )
        val parser = Xiuren(context)

        val listError = assertThrows<ParseException> {
            runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl, listError.url)
        assertTrue(listError.shortMessage.orEmpty().contains("秀人网"))

        val detailError = assertThrows<ParseException> {
            runBlocking { parser.getDetails(baseContent("/wp-json/wp/v2/posts/1461154")) }
        }
        assertEquals(detailUrl, detailError.url)

        val invalidUrlError = assertThrows<ParseException> {
            runBlocking { parser.getDetails(baseContent("/not/a/post")) }
        }
        assertEquals("/not/a/post", invalidUrlError.url)
    }
}

private class HeaderFixtureContext(
    private val fixtures: Map<String, String> = emptyMap(),
    private val responseHeaders: Map<String, Map<String, String>> = emptyMap(),
    private val failure: IOException? = null,
) : ContentLoaderContext() {

    val requests = mutableListOf<String>()
    override val cookieJar: CookieJar = CookieJar.NO_COOKIES
    override val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val request: Request = chain.request()
        val url = request.url.toString()
        requests += url
        val failureError = failure
        if (failureError != null) {
            throw failureError
        }
        val resource = requireNotNull(fixtures[url]) { "Unexpected offline request: $url" }
        val body = requireNotNull(javaClass.getResourceAsStream("/fixtures/$resource")) {
            "Missing fixture: $resource"
        }.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "application/json; charset=utf-8")
        responseHeaders[url]?.forEach { (name, value) -> builder.header(name, value) }
        builder.body(body.toResponseBody("application/json; charset=utf-8".toMediaType())).build()
    }.build()

    override fun newParserInstance(source: ContentSource) = (source as ContentParserSource).newParser(this)
    override fun getConfig(source: ContentSource) = SourceConfigMock()
    override fun getDefaultUserAgent() = "Offline parser test"
    override fun newLinkResolver(link: HttpUrl): LinkResolver = error("Browser unavailable in offline tests")
    override fun requestBrowserAction(parser: ContentParser, url: String): Nothing {
        throw UnsupportedOperationException("Browser unavailable in offline tests")
    }
    override suspend fun evaluateJs(script: String): String? = error("JS unavailable in offline tests")
    override suspend fun evaluateJs(baseUrl: String, script: String): String? = error("JS unavailable in offline tests")
    override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response =
        error("Bitmap unavailable in offline tests")
    override fun createBitmap(width: Int, height: Int): Bitmap = error("Bitmap unavailable in offline tests")
}
