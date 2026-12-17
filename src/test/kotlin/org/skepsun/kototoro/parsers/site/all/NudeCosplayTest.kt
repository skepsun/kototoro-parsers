package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import org.skepsun.kototoro.parsers.model.ContentTagGroup
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.io.IOException

internal class NudeCosplayTest {

    private val domain = "nudecosplay.biz"
    private val source = ContentParserSource.NUDECOSPLAY
    private val urlParser = NudeCosplay(OfflineContentLoaderContext())
    private val defaultListUrl = urlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
    private val detailUrl = urlParser.detailUrl("sample-aurora-set")
    private val categoriesUrl =
        "https://$domain/wp-json/wp/v2/categories?per_page=100&hide_empty=true&_fields=id,name,slug,count"
    private val tagsUrl =
        "https://$domain/wp-json/wp/v2/tags?orderby=count&order=desc&per_page=100&hide_empty=true&_fields=id,name,slug,count"

    @Test
    fun `configuration capabilities and default headers match site`() {
        val parser = NudeCosplay(OfflineContentLoaderContext())

        assertEquals(source, parser.source)
        assertEquals("NUDECOSPLAY", parser.source.name)
        assertEquals(ContentType.IMAGE_SET, parser.source.contentType)
        assertEquals(domain, parser.domain)
        assertEquals(listOf(domain, "www.$domain"), parser.configKeyDomain.presetValues.toList())
        assertEquals(
            setOf(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.ALPHABETICAL,
                SortOrder.ALPHABETICAL_DESC,
                SortOrder.RELEVANCE,
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_ASC,
                SortOrder.POPULARITY_TODAY,
                SortOrder.POPULARITY_WEEK,
                SortOrder.POPULARITY_MONTH,
                SortOrder.POPULARITY_YEAR,
            ),
            parser.availableSortOrders,
        )
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(30, parser.pageSize)

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isMultipleTagsSupported)
        assertTrue(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertTrue(configKeys.contains(parser.configKeyDomain))
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://$domain/", headers["Referer"])
        assertTrue(headers["Accept"].orEmpty().contains("application/json"))
        assertTrue(!headers["Accept-Language"].isNullOrBlank())
    }

    @Test
    fun `list page parses fields covers tags and html title`() = runBlocking {
        val context = context(mapOf(defaultListUrl to "nudecosplay/list-page1.json"))
        val parser = NudeCosplay(context)

        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf(defaultListUrl), context.requests)
        assertEquals(3, list.size)
        val first = list.first()
        assertEquals(parser.generateUid("/sample-aurora-set/"), first.id)
        assertEquals("Sample & Aurora – Set One", first.title)
        assertEquals("/sample-aurora-set/", first.url)
        assertEquals("https://$domain/sample-aurora-set/", first.publicUrl)
        assertEquals(
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-Cover.jpg",
            first.coverUrl,
        )
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertNull(first.state)
        assertTrue(first.authors.isEmpty())
        assertTrue(first.altTitles.isEmpty())
        assertEquals(
            listOf("category:100", "category:101", "tag:200", "tag:201"),
            first.tags.map { it.key },
        )
        assertEquals(
            setOf(
                ContentTag("Sample Category", "category:100", source),
                ContentTag("Sample & Extra", "category:101", source),
                ContentTag("Sample Tag", "tag:200", source),
                ContentTag("Aurora", "tag:201", source),
            ),
            first.tags,
        )

        val second = list[1]
        assertEquals("Sample 漢字 Set", second.title)
        assertEquals("/sample-%e6%bc%a2-set/", second.url)
        assertEquals("https://$domain/sample-%e6%bc%a2-set/", second.publicUrl)
        assertEquals("https://$domain/wp-content/uploads/2026/01/Sample-Hanzi-Cover.webp", second.coverUrl)

        val third = list[2]
        assertEquals("Sample Mirror Set", third.title)
        assertEquals(setOf(ContentTag("Sample Third", "tag:203", source)), third.tags)
    }

    @Test
    fun `content ids are domain independent and custom domain drives requests and headers`() = runBlocking {
        val mirror = "mirror.example"
        val mirrorUrlParser = NudeCosplay(OfflineContentLoaderContext())
        (mirrorUrlParser.config as SourceConfigMock).set(mirrorUrlParser.configKeyDomain, mirror)
        val mirrorListUrl = mirrorUrlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val mirrorDetailUrl = mirrorUrlParser.detailUrl("sample-aurora-set")
        val captured = mutableListOf<Request>()
        val context = context(
            fixtures = mapOf(
                mirrorListUrl to "nudecosplay/list-page1.json",
                mirrorDetailUrl to "nudecosplay/detail.json",
            ),
            transformBody = { request, body ->
                captured += request
                body.replace(domain, mirror)
            },
        )
        val parser = NudeCosplay(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        (parser.config as SourceConfigMock).set(userAgentKey, "Custom-UA/1.0")

        assertEquals(mirror, parser.domain)
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val item = list.first()
        assertEquals(parser.generateUid("/sample-aurora-set/"), item.id)
        assertEquals("https://$mirror/sample-aurora-set/", item.publicUrl)
        val details = parser.getDetails(item)
        val chapter = details.chapters.orEmpty().single()
        val pages = parser.getPages(chapter)

        assertEquals(3, captured.size)
        assertEquals(listOf(mirrorListUrl, mirrorDetailUrl, mirrorDetailUrl), context.requests)
        assertTrue(captured.all { it.url.toString().startsWith("https://$mirror/") })
        assertTrue(captured.all { it.header("User-Agent") == "Custom-UA/1.0" })
        assertTrue(captured.all { it.header("Referer") == "https://$mirror/" })
        assertTrue(captured.all { it.header("Accept")?.contains("application/json") == true })
        assertTrue(captured.all { !it.header("Accept-Language").isNullOrBlank() })
        assertEquals(9, pages.size)
        assertEquals(parser.generateUid("/sample-aurora-set/#page:1"), pages.first().id)
        assertEquals(parser.generateUid("/sample-aurora-set/#page:9"), pages.last().id)
        assertEquals("https://$mirror/wp-content/uploads/2026/01/Sample-Aurora-01.jpg", pages.first().url)
        assertEquals("https://$mirror/", pages.first().headers?.get("Referer"))
    }

    @Test
    fun `custom mirror accepts official and cdn upload hosts while filtering ad images`() = runBlocking {
        val mirror = "mirror.example"
        val urlParser = NudeCosplay(OfflineContentLoaderContext())
        (urlParser.config as SourceConfigMock).set(urlParser.configKeyDomain, mirror)
        val mirrorListUrl = urlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val mirrorDetailUrl = urlParser.detailUrl("sample-aurora-set")
        val cdnImage = "https://cdn.example.net/wp-content/uploads/2026/01/Sample-CDN-10.jpg"
        val context = context(
            fixtures = mapOf(
                mirrorListUrl to "nudecosplay/list-page1.json",
                mirrorDetailUrl to "nudecosplay/detail.json",
            ),
            transformBody = { _, body ->
                body.replace(
                    "</p>",
                    "<img src=\\\"$cdnImage\\\" alt=\\\"CDN\\\" /></p>",
                )
            },
        )
        val parser = NudeCosplay(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)

        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(item)
        val pages = parser.getPages(details.chapters.orEmpty().single())

        assertEquals(10, pages.size)
        assertEquals("https://$domain/wp-content/uploads/2026/01/Sample-Aurora-01.jpg", pages.first().url)
        assertEquals(cdnImage, pages.last().url)
        assertEquals(10, pages.map { it.url }.distinct().size)
        assertTrue(pages.any { it.url.startsWith("https://$domain/wp-content/uploads/") })
        assertTrue(pages.none { it.url.contains("cdn.example.com") })
    }

    @Test
    fun `search uses server side search and empty queries have no fallback`() = runBlocking {
        val parser = NudeCosplay(OfflineContentLoaderContext())
        val searchFilter = ContentListFilter(query = "  Sample Aurora  ")
        val searchUrl = parser.listUrl(1, SortOrder.NEWEST, searchFilter)
        val trimmedUrl = parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "Sample Aurora"))
        assertEquals(trimmedUrl, searchUrl)
        assertTrue(searchUrl.contains("search=Sample+Aurora"))
        assertTrue(searchUrl.contains("orderby=date&order=desc"))

        val hitContext = context(mapOf(searchUrl to "nudecosplay/list-page1.json"))
        val hits = NudeCosplay(hitContext).getListPage(1, SortOrder.NEWEST, searchFilter)
        assertEquals(3, hits.size)
        assertEquals(listOf(searchUrl), hitContext.requests)

        val emptyQueries = listOf("zzqxjvkwp", "qwertyuiop987654")
        val emptyUrls = emptyQueries.map { query ->
            parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = query))
        }
        val emptyContext = context(emptyUrls.associateWith { "nudecosplay/empty.json" })
        val emptyParser = NudeCosplay(emptyContext)
        for ((index, query) in emptyQueries.withIndex()) {
            val result = emptyParser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = query),
            )
            assertTrue(result.isEmpty(), "Garbage query should return no results: $query")
            assertEquals(emptyUrls[index], emptyContext.requests[index])
        }
        assertEquals(2, emptyContext.requests.size)
        assertTrue(emptyContext.requests.all { it.contains("search=") })

        val blankQuery = ContentListFilter(query = "   ")
        assertEquals(defaultListUrl, parser.listUrl(1, SortOrder.NEWEST, blankQuery))
    }

    @Test
    fun `tag filters support multiple values exclusion combination and reject invalid keys`() = runBlocking {
        val parser = NudeCosplay(OfflineContentLoaderContext())
        val tags = linkedSetOf(
            ContentTag("Sample Category", "category:100", source),
            ContentTag("Sample Extra", "category:101", source),
            ContentTag("Sample Tag", "tag:200", source),
            ContentTag("Duplicate Sample Tag", "tag:200", source),
        )
        val tagsExclude = linkedSetOf(
            ContentTag("Sample Page", "category:101", source),
            ContentTag("Second Tag", "tag:201", source),
        )
        val filter = ContentListFilter(
            query = "Sample",
            tags = tags,
            tagsExclude = tagsExclude,
        )
        val filterUrl = parser.listUrl(1, SortOrder.NEWEST, filter)
        assertEquals(
            "https://$domain/wp-json/wp/v2/posts?per_page=30&page=1&search=Sample" +
                "&categories=100,101&tags=200&categories_exclude=101&tags_exclude=201" +
                "&orderby=date&order=desc&_embed=wp:featuredmedia,wp:term" +
                "&_fields=id,slug,link,date,modified,title,featured_media,_links,_embedded",
            filterUrl,
        )
        val filterContext = context(mapOf(filterUrl to "nudecosplay/list-page1.json"))
        val result = NudeCosplay(filterContext).getListPage(1, SortOrder.NEWEST, filter)
        assertEquals(3, result.size)
        assertEquals(listOf(filterUrl), filterContext.requests)

        val invalidKeys = listOf(
            "bad",
            "bad:1",
            ":1",
            "category:",
            "category:abc",
            "category:0",
            "category:-1",
            "category:1:2",
            "tag:",
            "unknown:1",
        )
        for (key in invalidKeys) {
            val invalidTag = ContentTag("Bad Tag", key, source)
            val includedError = assertThrows<ParseException> {
                parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(invalidTag)))
            }
            assertTrue(includedError.shortMessage.orEmpty().contains("NudeCosplay"), key)
            assertTrue(includedError.shortMessage.orEmpty().contains(key), key)
            assertEquals("https://$domain/wp-json/wp/v2/posts", includedError.url)

            val excludedError = assertThrows<ParseException> {
                parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(tagsExclude = setOf(invalidTag)))
            }
            assertTrue(excludedError.shortMessage.orEmpty().contains("NudeCosplay"), key)
            assertEquals("https://$domain/wp-json/wp/v2/posts", excludedError.url)
        }
    }

    @Test
    fun `sort orders map to real api parameters and popularity periods`() = runBlocking {
        val parser = NudeCosplay(OfflineContentLoaderContext())
        val coreExpected = linkedMapOf(
            SortOrder.NEWEST to "orderby=date&order=desc",
            SortOrder.NEWEST_ASC to "orderby=date&order=asc",
            SortOrder.UPDATED to "orderby=modified&order=desc",
            SortOrder.UPDATED_ASC to "orderby=modified&order=asc",
            SortOrder.ALPHABETICAL to "orderby=title&order=asc",
            SortOrder.ALPHABETICAL_DESC to "orderby=title&order=desc",
            SortOrder.RELEVANCE to "orderby=date&order=desc",
        )
        for ((order, expectedOrder) in coreExpected) {
            val url = parser.listUrl(1, order, ContentListFilter.EMPTY)
            assertEquals(
                "https://$domain/wp-json/wp/v2/posts?per_page=30&page=1&$expectedOrder" +
                    "&_embed=wp:featuredmedia,wp:term" +
                    "&_fields=id,slug,link,date,modified,title,featured_media,_links,_embedded",
                url,
                order.name,
            )
        }

        val relevanceSearchUrl = parser.listUrl(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(query = "Sample"),
        )
        assertTrue(relevanceSearchUrl.contains("search=Sample&orderby=relevance&order=desc"))
        val relevanceContext = context(mapOf(relevanceSearchUrl to "nudecosplay/list-page1.json"))
        assertEquals(
            3,
            NudeCosplay(relevanceContext)
                .getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "Sample"))
                .size,
        )

        val popularityExpected = linkedMapOf(
            SortOrder.POPULARITY to ("all_time" to "desc"),
            SortOrder.POPULARITY_ASC to ("all_time" to "asc"),
            SortOrder.POPULARITY_TODAY to ("today" to "desc"),
            SortOrder.POPULARITY_WEEK to ("week" to "desc"),
            SortOrder.POPULARITY_MONTH to ("month" to "desc"),
            SortOrder.POPULARITY_YEAR to ("year" to "desc"),
        )
        val popularityTitles = mapOf(
            SortOrder.POPULARITY to "Popular All Time",
            SortOrder.POPULARITY_ASC to "Popular All Time",
            SortOrder.POPULARITY_TODAY to "Popular Today",
            SortOrder.POPULARITY_WEEK to "Popular Week",
            SortOrder.POPULARITY_MONTH to "Popular Month",
            SortOrder.POPULARITY_YEAR to "Popular Year",
        )
        val popularitySlugs = mapOf(
            SortOrder.POPULARITY to "/popular-all-time/",
            SortOrder.POPULARITY_ASC to "/popular-all-time/",
            SortOrder.POPULARITY_TODAY to "/popular-today/",
            SortOrder.POPULARITY_WEEK to "/popular-week/",
            SortOrder.POPULARITY_MONTH to "/popular-month/",
            SortOrder.POPULARITY_YEAR to "/popular-year/",
        )
        val fixtureFiles = mapOf(
            "all_time" to "nudecosplay/popular-all_time.json",
            "today" to "nudecosplay/popular-today.json",
            "week" to "nudecosplay/popular-week.json",
            "month" to "nudecosplay/popular-month.json",
            "year" to "nudecosplay/popular-year.json",
        )
        val popularityFixtures = LinkedHashMap<String, String>()
        for ((order, periodAndDirection) in popularityExpected) {
            val (period, direction) = periodAndDirection
            val url = parser.listUrl(1, order, ContentListFilter.EMPTY)
            assertEquals(
                "https://$domain/wp-json/web4t/v1/top-posts?per_page=30&page=1&period=$period" +
                    "&orderby=views&order=$direction" +
                    "&_embed=wp:featuredmedia,wp:term" +
                    "&_fields=id,slug,link,date,modified,title,featured_media,_links,_embedded",
                url,
                order.name,
            )
            popularityFixtures[url] = fixtureFiles.getValue(period)
        }
        val popularityContext = context(popularityFixtures)
        val popularityParser = NudeCosplay(popularityContext)
        for ((order, expectedTitle) in popularityTitles) {
            val result = popularityParser.getListPage(1, order, ContentListFilter.EMPTY)
            assertEquals(expectedTitle, result.single().title, order.name)
            assertEquals(popularitySlugs.getValue(order), result.single().url, order.name)
            assertEquals(
                parser.generateUid(popularitySlugs.getValue(order)),
                result.single().id,
                order.name,
            )
        }

        val searchWithPopularity = ContentListFilter(query = "Sample")
        val coreSearchUrl = parser.listUrl(1, SortOrder.POPULARITY_MONTH, searchWithPopularity)
        assertTrue(coreSearchUrl.startsWith("https://$domain/wp-json/wp/v2/posts?"))
        assertTrue(coreSearchUrl.contains("search=Sample&orderby=date&order=desc"))
        assertFalse(coreSearchUrl.contains("top-posts"))
        assertFalse(coreSearchUrl.contains("period="))

        val filter = ContentListFilter(
            tags = setOf(ContentTag("Sample Category", "category:100", source)),
            tagsExclude = setOf(ContentTag("Sample Tag", "tag:200", source)),
        )
        val filteredPopularity = parser.listUrl(1, SortOrder.POPULARITY_WEEK, filter)
        assertEquals(
            "https://$domain/wp-json/web4t/v1/top-posts?per_page=30&page=1&period=week" +
                "&categories=100&tags_exclude=200&orderby=views&order=desc" +
                "&_embed=wp:featuredmedia,wp:term" +
                "&_fields=id,slug,link,date,modified,title,featured_media,_links,_embedded",
            filteredPopularity,
        )
    }

    @Test
    fun `pagination handles page two and out of range pages safely`() = runBlocking {
        val parser = NudeCosplay(OfflineContentLoaderContext())
        val page2Url = parser.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = context(
            mapOf(
                defaultListUrl to "nudecosplay/list-page1.json",
                page2Url to "nudecosplay/list-page2.json",
            ),
        )
        val pagedParser = NudeCosplay(context)
        val page2 = pagedParser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(listOf("Sample Page Two First", "Sample Page Two Second"), page2.map { it.title })
        assertEquals(listOf(page2Url), context.requests)

        val requestsBeforeInvalidPage = context.requests.size
        assertTrue(pagedParser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(pagedParser.getListPage(-3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(requestsBeforeInvalidPage, context.requests.size)

        val paginatorContext = context(mapOf(page2Url to "nudecosplay/list-page2.json"))
        val viaPaginator = NudeCosplay(paginatorContext).getList(
            offset = 30,
            order = SortOrder.NEWEST,
            filter = ContentListFilter.EMPTY,
        )
        assertEquals(2, viaPaginator.size)
        assertEquals(listOf(page2Url), paginatorContext.requests)

        val outOfRangeUrl = parser.listUrl(999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val outOfRangeContext = context(
            fixtures = mapOf(outOfRangeUrl to "nudecosplay/out-of-range.json"),
            responseCodes = mapOf(outOfRangeUrl to 400),
        )
        assertTrue(
            NudeCosplay(outOfRangeContext)
                .getListPage(999, SortOrder.NEWEST, ContentListFilter.EMPTY)
                .isEmpty(),
        )

        val popularOutOfRangeUrl = parser.listUrl(999, SortOrder.POPULARITY_MONTH, ContentListFilter.EMPTY)
        val popularOutOfRangeContext = context(
            mapOf(popularOutOfRangeUrl to "nudecosplay/empty.json"),
        )
        assertTrue(
            NudeCosplay(popularOutOfRangeContext)
                .getListPage(999, SortOrder.POPULARITY_MONTH, ContentListFilter.EMPTY)
                .isEmpty(),
        )

        val invalidParamContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/invalid-param.json"),
            responseCodes = mapOf(defaultListUrl to 400),
        )
        val invalidParam = assertThrows<HttpStatusException> {
            NudeCosplay(invalidParamContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(400, invalidParam.statusCode)
        assertEquals(defaultListUrl, invalidParam.url)
        assertTrue(invalidParam.message.orEmpty().contains("rest_invalid_param"))
    }

    @Test
    fun `details expose one chapter and gallery pages preserve order and filters placeholders`() = runBlocking {
        val context = context(
            fixtures = mapOf(
                defaultListUrl to "nudecosplay/list-page1.json",
                detailUrl to "nudecosplay/detail.json",
            ),
        )
        val parser = NudeCosplay(context)
        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(item)

        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertEquals("Sample & Aurora – Set One", details.title)
        assertEquals("https://$domain/sample-aurora-set/", details.publicUrl)
        assertEquals(
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-Cover.jpg",
            details.coverUrl,
        )
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(item.tags, details.tags)
        assertEquals(ContentRating.ADULT, details.contentRating)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(item.id, chapter.id)
        assertNull(chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(item.url, chapter.url)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(source, chapter.source)

        val pages = parser.getPages(chapter)
        val expectedImages = listOf(
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-01.jpg",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-02.webp",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-03.png",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-04.jpeg",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-05.jpg",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-06.gif",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-07.jpg",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-08.jpg",
            "https://$domain/wp-content/uploads/2026/01/Sample-Aurora-09.JPG",
        )
        assertEquals(expectedImages, pages.map { it.url })
        assertEquals(expectedImages, pages.map { it.preview })
        assertEquals(expectedImages.size, pages.map { it.id }.toSet().size)
        for ((index, page) in pages.withIndex()) {
            assertEquals(parser.generateUid("/sample-aurora-set/#page:${index + 1}"), page.id)
            assertEquals("https://$domain/", page.headers?.get("Referer"))
            assertEquals(source, page.source)
            assertEquals(page.url, parser.getPageUrl(page))
        }
        assertEquals(listOf(defaultListUrl, detailUrl, detailUrl), context.requests)
    }

    @Test
    fun `details accept absolute urls fall back to seed fields and validate missing content`() = runBlocking {
        val absoluteSeed = seed(url = "https://$domain/sample-aurora-set/")
        val fallbackJson = """
            [{
              "id": 950001,
              "slug": "sample-aurora-set",
              "link": "https://$domain/sample-aurora-set/",
              "title": {"rendered": "Fallback Title"},
              "content": {"rendered": "<p><img src=\"/wp-content/uploads/2026/02/Fallback.jpg\"></p>"}
            }]
        """.trimIndent()
        val fallbackContext = context(
            fixtures = mapOf(detailUrl to "nudecosplay/detail.json"),
            transformBody = { _, _ -> fallbackJson },
        )
        val fallbackParser = NudeCosplay(fallbackContext)
        val fallbackDetails = fallbackParser.getDetails(absoluteSeed)
        assertEquals("Fallback Title", fallbackDetails.title)
        assertEquals("https://$domain/sample-aurora-set/", fallbackDetails.publicUrl)
        assertEquals(absoluteSeed.coverUrl, fallbackDetails.coverUrl)
        assertEquals(absoluteSeed.coverUrl, fallbackDetails.largeCoverUrl)
        assertEquals(absoluteSeed.tags, fallbackDetails.tags)
        val fallbackChapter = fallbackDetails.chapters.orEmpty().single()
        assertEquals(absoluteSeed.url, fallbackChapter.url)
        val fallbackPages = fallbackParser.getPages(fallbackChapter)
        assertEquals(
            listOf("https://$domain/wp-content/uploads/2026/02/Fallback.jpg"),
            fallbackPages.map { it.url },
        )
        assertEquals(listOf(detailUrl, detailUrl), fallbackContext.requests)

        val missingContentJson = """
            [{
              "id": 950001,
              "slug": "sample-aurora-set",
              "title": {"rendered": "Missing Content"}
            }]
        """.trimIndent()
        val missingContext = context(
            fixtures = mapOf(detailUrl to "nudecosplay/detail.json"),
            transformBody = { _, _ -> missingContentJson },
        )
        val missingError = assertThrows<ParseException> {
            NudeCosplay(missingContext).getPages(chapter())
        }
        assertTrue(missingError.shortMessage.orEmpty().contains("NudeCosplay"))
        assertTrue(missingError.shortMessage.orEmpty().contains("content is missing"))
        assertEquals(detailUrl, missingError.url)

        val emptyGalleryJson = """
            [{
              "id": 950001,
              "slug": "sample-aurora-set",
              "title": {"rendered": "Empty Gallery"},
              "content": {"rendered": "<p>No gallery here</p>"}
            }]
        """.trimIndent()
        val emptyGalleryContext = context(
            fixtures = mapOf(detailUrl to "nudecosplay/detail.json"),
            transformBody = { _, _ -> emptyGalleryJson },
        )
        val emptyGalleryError = assertThrows<ParseException> {
            NudeCosplay(emptyGalleryContext).getPages(chapter())
        }
        assertTrue(emptyGalleryError.shortMessage.orEmpty().contains("NudeCosplay"))
        assertTrue(emptyGalleryError.shortMessage.orEmpty().contains("gallery images not found"))
        assertEquals(detailUrl, emptyGalleryError.url)

        val invalidSeedError = assertThrows<ParseException> {
            NudeCosplay(OfflineContentLoaderContext()).getDetails(seed(url = "/"))
        }
        assertTrue(invalidSeedError.shortMessage.orEmpty().contains("NudeCosplay"))
        assertTrue(invalidSeedError.shortMessage.orEmpty().contains("cannot extract post slug"))
        assertEquals("https://$domain/", invalidSeedError.url)
    }

    @Test
    fun `missing detail and encoded slug handling`() = runBlocking {
        val parser = NudeCosplay(OfflineContentLoaderContext())
        assertEquals(
            parser.detailUrl("sample-漢字-set"),
            parser.detailUrl("sample-%e6%bc%a2%E5%AD%97-set"),
        )
        assertTrue(
            parser.detailUrl("sample-%e6%bc%a2-set").contains("slug=sample-%E6%BC%A2-set"),
        )

        val context = context(mapOf(detailUrl to "nudecosplay/empty.json"))
        val missingParser = NudeCosplay(context)
        val detailsError = assertThrows<NotFoundException> {
            missingParser.getDetails(seed())
        }
        assertTrue(detailsError.message.orEmpty().contains("NudeCosplay"))
        assertTrue(detailsError.message.orEmpty().contains("content not found"))
        assertEquals(detailUrl, detailsError.url)
        assertEquals(404, detailsError.statusCode)

        val pagesError = assertThrows<NotFoundException> {
            missingParser.getPages(chapter())
        }
        assertEquals(detailUrl, pagesError.url)
        assertEquals(404, pagesError.statusCode)
        assertEquals(listOf(detailUrl, detailUrl), context.requests)
    }

    @Test
    fun `filter options expose categories and popular tags and cache successful result`() = runBlocking {
        val context = context(
            mapOf(
                categoriesUrl to "nudecosplay/categories.json",
                tagsUrl to "nudecosplay/tags.json",
            ),
        )
        val parser = NudeCosplay(context)
        val options = parser.getFilterOptions()

        val categoryTags = linkedSetOf(
            ContentTag("Sample Category", "category:100", source),
            ContentTag("Sample & Extra", "category:101", source),
        )
        val popularTags = linkedSetOf(
            ContentTag("Sample Tag", "tag:200", source),
            ContentTag("Aurora", "tag:201", source),
            ContentTag("Second & Tag", "tag:202", source),
        )
        assertEquals(categoryTags + popularTags, options.availableTags)
        assertEquals(
            listOf("category:100", "category:101", "tag:200", "tag:201", "tag:202"),
            options.availableTags.map { it.key },
        )
        assertEquals(
            listOf(
                ContentTagGroup("分类", categoryTags),
                ContentTagGroup("热门标签", popularTags),
            ),
            options.tagGroups,
        )
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertEquals(listOf(categoriesUrl, tagsUrl), context.requests)

        val again = parser.getFilterOptions()
        assertEquals(options, again)
        assertEquals(2, context.requests.size)

        var failuresRemaining = 1
        val retryContext = context(
            fixtures = mapOf(
                categoriesUrl to "nudecosplay/categories.json",
                tagsUrl to "nudecosplay/tags.json",
            ),
            transformBody = { _, body ->
                if (failuresRemaining > 0) {
                    failuresRemaining--
                    throw IOException("temporary filter failure")
                }
                body
            },
        )
        val retryParser = NudeCosplay(retryContext)
        val firstFailure = assertThrows<IOException> {
            retryParser.getFilterOptions()
        }
        assertTrue(firstFailure.message.orEmpty().contains("temporary filter failure"))
        assertEquals(categoryTags + popularTags, retryParser.getFilterOptions().availableTags)
        assertEquals(listOf(categoriesUrl, categoriesUrl, tagsUrl), retryContext.requests)
        retryParser.getFilterOptions()
        assertEquals(3, retryContext.requests.size)
    }

    @Test
    fun `http io parse errors propagate with context`() = runBlocking {
        val unauthorizedContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/list-page1.json"),
            responseCodes = mapOf(defaultListUrl to 401),
        )
        val authError = assertThrows<AuthRequiredException> {
            NudeCosplay(unauthorizedContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(source, authError.source)

        val notFoundHttpContext = context(
            fixtures = mapOf(detailUrl to "nudecosplay/detail.json"),
            responseCodes = mapOf(detailUrl to 404),
        )
        val httpNotFound = assertThrows<NotFoundException> {
            NudeCosplay(notFoundHttpContext).getDetails(seed())
        }
        assertEquals(404, httpNotFound.statusCode)
        assertEquals(detailUrl, httpNotFound.url)

        val serverErrorContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/list-page1.json"),
            responseCodes = mapOf(defaultListUrl to 500),
        )
        val serverError = assertThrows<HttpStatusException> {
            NudeCosplay(serverErrorContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(500, serverError.statusCode)
        assertEquals(defaultListUrl, serverError.url)

        val ioContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/list-page1.json"),
            transformBody = { _, _ -> throw IOException("offline io failure") },
        )
        val ioError = assertThrows<IOException> {
            NudeCosplay(ioContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(ioError.message.orEmpty().contains("offline io failure"))

        val timeoutContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/list-page1.json"),
            transformBody = { _, body ->
                Thread.sleep(300)
                body
            },
        )
        assertThrows<CancellationException> {
            withTimeout(30) {
                NudeCosplay(timeoutContext)
                    .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }

        val malformedContext = context(mapOf(defaultListUrl to "nudecosplay/invalid.json"))
        val malformedError = assertThrows<ParseException> {
            NudeCosplay(malformedContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(malformedError.shortMessage.orEmpty().contains("NudeCosplay"))
        assertTrue(malformedError.shortMessage.orEmpty().contains("invalid JSON"))
        assertEquals(defaultListUrl, malformedError.url)

        val emptyBodyContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/empty.json"),
            transformBody = { _, _ -> "   " },
        )
        val emptyBodyError = assertThrows<ParseException> {
            NudeCosplay(emptyBodyContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(emptyBodyError.shortMessage.orEmpty().contains("empty JSON"))
        assertEquals(defaultListUrl, emptyBodyError.url)

        val missingSlugContext = context(
            fixtures = mapOf(defaultListUrl to "nudecosplay/empty.json"),
            transformBody = { _, _ ->
                """[{"id": 1, "title": {"rendered": "No slug"}}]"""
            },
        )
        val missingSlugError = assertThrows<ParseException> {
            NudeCosplay(missingSlugContext)
                .getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(missingSlugError.shortMessage.orEmpty().contains("NudeCosplay"))
        assertTrue(missingSlugError.shortMessage.orEmpty().contains("missing slug"))
        assertEquals(defaultListUrl, missingSlugError.url)
    }

    private fun context(
        fixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): OfflineContentLoaderContext = OfflineContentLoaderContext(
        fixtures = fixtures,
        responseCodes = responseCodes,
        responseTypes = fixtures.keys.associateWith { "application/json; charset=utf-8" },
        transformBody = transformBody,
    )

    private fun seed(
        url: String = "/sample-aurora-set/",
        id: Long = NudeCosplay(OfflineContentLoaderContext()).generateUid("/sample-aurora-set/"),
        coverUrl: String? = "https://$domain/seed-cover.jpg",
        tags: Set<ContentTag> = setOf(ContentTag("Seed Tag", "tag:900", source)),
    ): Content = Content(
        id = id,
        title = "Seed Title",
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://$domain/sample-aurora-set/",
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = coverUrl,
        tags = tags,
        state = null,
        authors = emptySet(),
        largeCoverUrl = null,
        description = null,
        chapters = null,
        source = source,
    )

    private fun chapter(url: String = "/sample-aurora-set/"): ContentChapter = ContentChapter(
        id = NudeCosplay(OfflineContentLoaderContext()).generateUid("/sample-aurora-set/"),
        title = null,
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = source,
    )
}
