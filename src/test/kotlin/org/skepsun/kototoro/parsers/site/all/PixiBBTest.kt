package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.ContentLoaderContext
import org.skepsun.kototoro.parsers.ContentParser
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
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList

class PixiBBTest {

    private val uidParser = PixiBB(PixiFixtureContext())

    private fun baseContent(url: String): Content = Content(
        id = uidParser.generateUid(url),
        title = "示例标题",
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://pixibb.com$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = "https://pixibb.com/wp-content/uploads/fallback-cover.jpg",
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.PIXIBB,
    )

    private fun parserWithDomain(context: ContentLoaderContext, domain: String): PixiBB {
        val parser = PixiBB(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, domain)
        return parser
    }

    private fun queryParam(url: String, name: String): String? = url.toHttpUrl().queryParameter(name)

    @Test
    fun configDomainSortsHeadersAndCapabilities() {
        val parser = PixiBB(PixiFixtureContext())
        assertEquals(ContentParserSource.PIXIBB, parser.source)
        assertEquals("pixibb.com", parser.domain)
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
                SortOrder.RELEVANCE,
            ),
            parser.availableSortOrders,
        )
        assertFalse(parser.availableSortOrders.contains(SortOrder.POPULARITY))
        assertFalse(parser.availableSortOrders.contains(SortOrder.RATING))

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
        assertEquals(
            listOf(
                "pixibb.com",
                "www.pixibb.com",
                "sexy.pixibb.com",
                "cosplay.pixibb.com",
                "hub.pixibb.com",
            ),
            domainKey.presetValues.toList(),
        )
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://pixibb.com/", headers["Referer"])
        assertEquals("application/json, text/plain, */*", headers["Accept"])
        assertTrue(headers["Accept-Language"].orEmpty().startsWith("zh-CN"))
    }

    @Test
    fun listDetailAndTermsUrlsUseRestRouteQuery() {
        val parser = PixiBB(PixiFixtureContext())
        val listUrl = parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(listUrl.startsWith("https://pixibb.com/?"))
        assertFalse(listUrl.contains("/wp-json/"))
        assertEquals("/wp/v2/posts", queryParam(listUrl, "rest_route"))
        assertEquals("20", queryParam(listUrl, "per_page"))
        assertEquals("1", queryParam(listUrl, "page"))
        assertEquals("wp:featuredmedia,wp:term", queryParam(listUrl, "_embed"))
        assertNull(queryParam(listUrl, "_fields"))

        val detailUrl = parser.detailUrl(71844)
        assertEquals("https://pixibb.com/?rest_route=%2Fwp%2Fv2%2Fposts%2F71844&_embed=wp%3Afeaturedmedia%2Cwp%3Aterm", detailUrl)
        assertEquals("/wp/v2/posts/71844", queryParam(detailUrl, "rest_route"))
        assertEquals("wp:featuredmedia,wp:term", queryParam(detailUrl, "_embed"))

        val slugUrl = parser.detailBySlugUrl("king-angel-marian-nikke-43-photos")
        assertEquals("/wp/v2/posts", queryParam(slugUrl, "rest_route"))
        assertEquals("king-angel-marian-nikke-43-photos", queryParam(slugUrl, "slug"))

        val termsUrl = parser.termsUrl("tags", 2)
        assertEquals("/wp/v2/tags", queryParam(termsUrl, "rest_route"))
        assertEquals("100", queryParam(termsUrl, "per_page"))
        assertEquals("2", queryParam(termsUrl, "page"))
        assertEquals("true", queryParam(termsUrl, "hide_empty"))
        assertEquals("count", queryParam(termsUrl, "orderby"))
        assertEquals("desc", queryParam(termsUrl, "order"))
        assertEquals("id,name,slug,count", queryParam(termsUrl, "_fields"))
        assertEquals("/wp/v2/model", queryParam(parser.termsUrl("model", 1), "rest_route"))
    }

    @Test
    fun filterOptionsGroupsTermsKeysAndCaches() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val categoriesUrl = seed.termsUrl("categories", 1)
        val tagsUrl = seed.termsUrl("tags", 1)
        val modelsUrl = seed.termsUrl("model", 1)
        val context = PixiFixtureContext(
            fixtures = mapOf(
                categoriesUrl to "pixibb/categories.json",
                tagsUrl to "pixibb/tags.json",
                modelsUrl to "pixibb/models.json",
            ),
        )
        val parser = PixiBB(context)

        val options = parser.getFilterOptions()
        assertEquals(
            setOf(
                "category:112",
                "category:10",
                "category:4426",
                "category:24",
                "category:74",
                "category:119",
                "category:1",
                "category:209",
                "category:97",
                "tag:487",
                "tag:1279",
                "tag:446",
                "tag:1796",
                "tag:1248",
                "model:2129",
                "model:982",
                "model:3526",
                "model:2138",
                "model:3359",
            ),
            options.availableTags.map { it.key }.toSet(),
        )
        assertEquals(19, options.availableTags.size)
        assertEquals(listOf("分类", "标签", "模特"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.all { !it.isExclusive })
        assertEquals(
            setOf("category:112", "category:10", "category:4426", "category:24", "category:74", "category:119", "category:1", "category:209", "category:97"),
            options.tagGroups[0].tags.map { it.key }.toSet(),
        )
        assertTrue(options.tagGroups[0].tags.any { it.key == "category:1" && it.title == "Uncategorized" })
        assertTrue(options.tagGroups[0].tags.any { it.key == "category:10" && it.title == "Cosplay" })
        assertEquals(
            setOf("tag:487", "tag:1279", "tag:446", "tag:1796", "tag:1248"),
            options.tagGroups[1].tags.map { it.key }.toSet(),
        )
        assertTrue(options.tagGroups[1].tags.any { it.key == "tag:487" && it.title == "Sexy Girl" })
        assertEquals(
            setOf("model:2129", "model:982", "model:3526", "model:2138", "model:3359"),
            options.tagGroups[2].tags.map { it.key }.toSet(),
        )
        assertTrue(options.tagGroups[2].tags.any { it.key == "model:2129" && it.title == "Unknown Model" })
        assertTrue(options.tagGroups[2].tags.any { it.key == "model:982" })
        assertTrue(options.availableTags.all { it.source == ContentParserSource.PIXIBB })
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertEquals(listOf(categoriesUrl, tagsUrl, modelsUrl), context.requests)

        val cached = parser.getFilterOptions()
        assertSame(options, cached)
        assertEquals(3, context.requests.size)
    }

    @Test
    fun filterOptionsCoalescesConcurrentLoads() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val categoriesUrl = seed.termsUrl("categories", 1)
        val tagsUrl = seed.termsUrl("tags", 1)
        val modelsUrl = seed.termsUrl("model", 1)
        val context = PixiFixtureContext(
            fixtures = mapOf(
                categoriesUrl to "pixibb/categories.json",
                tagsUrl to "pixibb/tags.json",
                modelsUrl to "pixibb/models.json",
            ),
            delayMillis = 30L,
        )
        val parser = PixiBB(context)
        val results = coroutineScope {
            List(4) {
                async(Dispatchers.Default) {
                    parser.getFilterOptions()
                }
            }.awaitAll()
        }
        assertTrue(results.all { it === results.first() })
        assertEquals(3, context.requests.size)
        assertEquals(1, context.requests.count { it == categoriesUrl })
        assertEquals(1, context.requests.count { it == tagsUrl })
        assertEquals(1, context.requests.count { it == modelsUrl })
    }

    @Test
    fun filterOptionsReloadsWhenDomainChanges() = runBlocking {
        val defaultSeed = PixiBB(PixiFixtureContext())
        val defaultUrls = listOf(
            defaultSeed.termsUrl("categories", 1),
            defaultSeed.termsUrl("tags", 1),
            defaultSeed.termsUrl("model", 1),
        )
        val mirrorSeed = parserWithDomain(PixiFixtureContext(), "mirror.example")
        val mirrorUrls = listOf(
            mirrorSeed.termsUrl("categories", 1),
            mirrorSeed.termsUrl("tags", 1),
            mirrorSeed.termsUrl("model", 1),
        )
        assertTrue(mirrorUrls.all { it.startsWith("https://mirror.example/") })
        val fixtures = linkedMapOf(
            defaultUrls[0] to "pixibb/categories.json",
            defaultUrls[1] to "pixibb/tags.json",
            defaultUrls[2] to "pixibb/models.json",
            mirrorUrls[0] to "pixibb/categories.json",
            mirrorUrls[1] to "pixibb/tags.json",
            mirrorUrls[2] to "pixibb/models.json",
        )
        val context = PixiFixtureContext(fixtures = fixtures)
        val parser = PixiBB(context)
        val first = parser.getFilterOptions()
        assertEquals(3, context.requests.size)

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")
        val second = parser.getFilterOptions()
        assertNotSame(first, second)
        assertEquals(first.availableTags.map { it.key }.toSet(), second.availableTags.map { it.key }.toSet())
        assertEquals(6, context.requests.size)
        assertTrue(context.requests.containsAll(mirrorUrls))
    }

    @Test
    fun sortOrdersMapToWordPressParameters() {
        val parser = PixiBB(PixiFixtureContext())
        val expected = mapOf(
            SortOrder.NEWEST to ("date" to "desc"),
            SortOrder.NEWEST_ASC to ("date" to "asc"),
            SortOrder.UPDATED to ("modified" to "desc"),
            SortOrder.UPDATED_ASC to ("modified" to "asc"),
            SortOrder.ALPHABETICAL to ("title" to "asc"),
            SortOrder.ALPHABETICAL_DESC to ("title" to "desc"),
            SortOrder.ADDED to ("id" to "desc"),
            SortOrder.ADDED_ASC to ("id" to "asc"),
            SortOrder.RELEVANCE to ("date" to "desc"),
        )
        for ((sortOrder, pair) in expected) {
            val url = parser.listUrl(1, sortOrder, ContentListFilter.EMPTY)
            assertEquals(pair.first, queryParam(url, "orderby"), "orderby for $sortOrder")
            assertEquals(pair.second, queryParam(url, "order"), "order for $sortOrder")
            assertNull(queryParam(url, "search"))
        }
        val relevanceWithQuery = parser.listUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "Pattie"))
        assertEquals("relevance", queryParam(relevanceWithQuery, "orderby"))
        assertEquals("desc", queryParam(relevanceWithQuery, "order"))
        assertEquals("Pattie", queryParam(relevanceWithQuery, "search"))
    }

    @Test
    fun filterUrlMapsTagsExclusionsSearchAndYears() {
        val parser = PixiBB(PixiFixtureContext())
        val source = ContentParserSource.PIXIBB
        val selected = setOf(
            ContentTag("Sexy Girls", "category:112", source),
            ContentTag("Cosplay", "category:10", source),
            ContentTag("Cosplay Alt", "category:1550", source),
            ContentTag("Coser", "tag:1279", source),
            ContentTag("Tag 56", "tag:56", source),
            ContentTag("HaneAme", "model:982", source),
            ContentTag("King Angel", "model:6814", source),
            ContentTag("Ignored", "unknown:99", source),
            ContentTag("Bad Key", "tag:abc", source),
            ContentTag("Zero", "tag:0", source),
            ContentTag("Negative", "model:-5", source),
        )
        val excluded = setOf(
            ContentTag("Cosplay", "category:10", source),
            ContentTag("Sexy Cosplay", "tag:446", source),
            ContentTag("Coser", "tag:1279", source),
            ContentTag("King Angel", "model:6814", source),
            ContentTag("Ignored", "other:1", source),
        )
        val filter = ContentListFilter(
            query = "  King Angel  ",
            tags = selected,
            tagsExclude = excluded,
            year = 2024,
            yearFrom = 2020,
            yearTo = 2022,
        )
        val url = parser.listUrl(2, SortOrder.ALPHABETICAL, filter)
        assertEquals("https://pixibb.com/?rest_route=%2Fwp%2Fv2%2Fposts&per_page=20&page=2&_embed=wp%3Afeaturedmedia%2Cwp%3Aterm&orderby=title&order=asc&search=King%20Angel&categories=10%2C112%2C1550&tags=56%2C1279&model=982%2C6814&categories_exclude=10&tags_exclude=446%2C1279&model_exclude=6814&after=2024-01-01T00%3A00%3A00&before=2024-12-31T23%3A59%3A59", url)
        assertEquals("10,112,1550", queryParam(url, "categories"))
        assertEquals("56,1279", queryParam(url, "tags"))
        assertEquals("982,6814", queryParam(url, "model"))
        assertEquals("10", queryParam(url, "categories_exclude"))
        assertEquals("446,1279", queryParam(url, "tags_exclude"))
        assertEquals("6814", queryParam(url, "model_exclude"))
        assertEquals("King Angel", queryParam(url, "search"))
        assertEquals("2024-01-01T00:00:00", queryParam(url, "after"))
        assertEquals("2024-12-31T23:59:59", queryParam(url, "before"))

        val rangeUrl = parser.listUrl(
            1,
            SortOrder.NEWEST,
            ContentListFilter(yearFrom = 2022, yearTo = 2023),
        )
        assertEquals("2022-01-01T00:00:00", queryParam(rangeUrl, "after"))
        assertEquals("2023-12-31T23:59:59", queryParam(rangeUrl, "before"))
        assertNull(queryParam(rangeUrl, "search"))

        val fromOnlyUrl = parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(yearFrom = 2022))
        assertEquals("2022-01-01T00:00:00", queryParam(fromOnlyUrl, "after"))
        assertNull(queryParam(fromOnlyUrl, "before"))

        val excludedOnlyUrl = parser.listUrl(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tagsExclude = excluded),
        )
        assertEquals("10", queryParam(excludedOnlyUrl, "categories_exclude"))
        assertEquals("446,1279", queryParam(excludedOnlyUrl, "tags_exclude"))
        assertEquals("6814", queryParam(excludedOnlyUrl, "model_exclude"))
        assertNull(queryParam(excludedOnlyUrl, "categories"))
        assertNull(queryParam(excludedOnlyUrl, "tags"))
        assertNull(queryParam(excludedOnlyUrl, "model"))
    }

    @Test
    fun invalidFiltersAndPagesReturnEmptyWithoutRequests() = runBlocking {
        val context = PixiFixtureContext(
            fixtures = mapOf(
                "https://pixibb.com/?rest_route=%2Fwp%2Fv2%2Fposts&per_page=20&page=1&_embed=wp%3Afeaturedmedia%2Cwp%3Aterm&orderby=date&order=desc" to "pixibb/posts-page1.json",
            ),
        )
        val parser = PixiBB(context)
        val unknownTag = ContentTag("Unknown", "tag:abc", ContentParserSource.PIXIBB)
        val unknownOther = ContentTag("Unknown", "unknown:1", ContentParserSource.PIXIBB)

        val emptyPage = parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(emptyPage.isEmpty())
        val unknownOnly = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(unknownTag, unknownOther)))
        assertTrue(unknownOnly.isEmpty())
        val invalidYear = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(year = 9999))
        assertTrue(invalidYear.isEmpty())
        val invalidYearHigh = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(yearFrom = 10000))
        assertTrue(invalidYearHigh.isEmpty())
        val invalidRange = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(yearFrom = 2024, yearTo = 2020))
        assertTrue(invalidRange.isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun unknownExcludedTagsStillSendRequest() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val expectedUrl = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = PixiFixtureContext(fixtures = mapOf(expectedUrl to "pixibb/posts-page1.json"))
        val parser = PixiBB(context)
        val filter = ContentListFilter(
            tagsExclude = setOf(
                ContentTag("Unknown", "tag:abc", ContentParserSource.PIXIBB),
                ContentTag("Bad", "other:1", ContentParserSource.PIXIBB),
            ),
        )
        val result = parser.getListPage(1, SortOrder.NEWEST, filter)
        assertEquals(2, result.size)
        assertEquals(listOf(expectedUrl), context.requests)
    }

    @Test
    fun listPagesParsePostsFieldsAndSearch() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val page1Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val page2Url = seed.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val searchUrl = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "Pattie"))
        val garbage1Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp"))
        val garbage2Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654"))
        val context = PixiFixtureContext(
            fixtures = mapOf(
                page1Url to "pixibb/posts-page1.json",
                page2Url to "pixibb/posts-page2.json",
                searchUrl to "pixibb/search-results.json",
                garbage1Url to "pixibb/search-empty.json",
                garbage2Url to "pixibb/search-empty.json",
            ),
        )
        val parser = PixiBB(context)

        val firstPage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, firstPage.size)
        val first = firstPage.first()
        assertEquals(parser.generateUid("/wp/v2/posts/71844"), first.id)
        assertEquals("/wp/v2/posts/71844", first.url)
        assertEquals("https://pixibb.com/king-angel-marian-nikke-43-photos/", first.publicUrl)
        assertEquals("King Angel: Marian (NIKKE) (43 photos)", first.title)
        assertEquals("https://wpmedia001.pixibb.com/2026/12/King-Angel-Marian-NIKKE-PixiBB.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(ContentState.FINISHED, first.state)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentParserSource.PIXIBB, first.source)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertTrue(first.authors.isEmpty())
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.description)
        assertEquals(
            setOf("category:10", "tag:1279", "tag:692", "tag:3421", "tag:446", "model:6814"),
            first.tags.map { it.key }.toSet(),
        )
        assertTrue(first.tags.any { it.key == "tag:692" && it.title == "Goddess of Victory: Nikke" })
        assertTrue(first.tags.any { it.key == "model:6814" && it.title == "KING ANGEL" })
        assertTrue(first.tags.all { it.source == ContentParserSource.PIXIBB })

        val second = firstPage[1]
        assertEquals(parser.generateUid("/wp/v2/posts/71843"), second.id)
        assertEquals("/wp/v2/posts/71843", second.url)
        assertEquals("https://pixibb.com/king-angel-ahri-league-of-legends-18-photos/", second.publicUrl)
        assertEquals("King Angel: Ahri (League of Legends) (18 photos)", second.title)
        assertEquals("https://wpmedia001.pixibb.com/2026/12/King-Angel-Ahri-Nurse-PixiBB.jpg", second.coverUrl)
        assertEquals(
            setOf("category:10", "tag:424", "tag:1279", "tag:111", "tag:133", "tag:446", "model:6814"),
            second.tags.map { it.key }.toSet(),
        )

        val secondPage = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, secondPage.size)
        assertEquals(parser.generateUid("/wp/v2/posts/71841"), secondPage.first().id)
        assertEquals("/wp/v2/posts/71841", secondPage.first().url)
        assertEquals("https://pixibb.com/king-angel-lynae-wuthering-waves-55-photos/", secondPage.first().publicUrl)
        assertTrue(firstPage.map { it.id }.none { it in secondPage.map { item -> item.id } })

        val searchResult = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "Pattie"))
        assertEquals(1, searchResult.size)
        val pattie = searchResult.single()
        assertEquals(parser.generateUid("/wp/v2/posts/71836"), pattie.id)
        assertEquals("https://pixibb.com/pattie-cosplay-dark-magician-girl-yu-gi-oh-38-photos/", pattie.publicUrl)
        assertEquals("Pattie Cosplay: Dark Magician Girl (Yu-Gi-Oh!) (38 photos)", pattie.title)
        assertTrue(pattie.tags.any { it.key == "model:4237" && it.title == "Pattie Cosplay" })

        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty())
        assertEquals(
            listOf(page1Url, page2Url, searchUrl, garbage1Url, garbage2Url),
            context.requests,
        )
    }

    @Test
    fun listSearchDecodesHtmlEntities() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val page1Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = PixiFixtureContext(
            fixtures = mapOf(page1Url to "pixibb/posts-page1.json"),
            transformBody = { _, body ->
                body.replace(
                    "\"rendered\": \"King Angel: Marian (NIKKE) (43 photos)\"",
                    "\"rendered\": \"King &amp; Marian &#8211; Set\"",
                ).replace(
                    "\"name\": \"Coser\"",
                    "\"name\": \"Coser &amp; Friends\"",
                )
            },
        )
        val parser = PixiBB(context)
        val first = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        assertEquals("King & Marian – Set", first.title)
        assertTrue(first.tags.any { it.key == "tag:1279" && it.title == "Coser & Friends" })
    }

    @Test
    fun listErrorsOutOfRangeMalformedNotFoundAndIoAreHandled() {
        val seed = PixiBB(PixiFixtureContext())
        val page2Url = seed.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val outOfRangeContext = PixiFixtureContext(
            fixtures = mapOf(page2Url to "pixibb/out-of-range.json"),
            responseCodes = mapOf(page2Url to 400),
        )
        val outOfRangeParser = PixiBB(outOfRangeContext)
        assertTrue(runBlocking { outOfRangeParser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }.isEmpty())
        assertTrue(outOfRangeContext.requests.contains(page2Url))

        val badRequestContext = PixiFixtureContext(
            fixtures = mapOf(page2Url to "pixibb/bad-request.json"),
            responseCodes = mapOf(page2Url to 400),
        )
        val badRequestParser = PixiBB(badRequestContext)
        val badRequest = assertThrows<HttpStatusException> {
            runBlocking { badRequestParser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(400, badRequest.statusCode)
        assertTrue(badRequest.message.orEmpty().contains("rest_invalid_param"))
        assertFalse(badRequest.message.orEmpty().contains("rest_post_invalid_page_number"))
        assertTrue(badRequestContext.requests.contains(page2Url))

        val notFoundContext = PixiFixtureContext(
            fixtures = mapOf(page2Url to "pixibb/not-found.json"),
            responseCodes = mapOf(page2Url to 404),
        )
        val notFoundParser = PixiBB(notFoundContext)
        val notFound = assertThrows<NotFoundException> {
            runBlocking { notFoundParser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(404, notFound.statusCode)
        assertTrue(notFoundContext.requests.contains(page2Url))

        val failure = IOException("network down")
        val ioContext = PixiFixtureContext(failure = failure)
        val ioParser = PixiBB(ioContext)
        val ioError = assertThrows<IOException> {
            runBlocking { ioParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertTrue(ioError.message.orEmpty().contains("network down"))
        assertEquals(1, ioContext.requests.size)

        val page1Url = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val malformedContext = PixiFixtureContext(
            fixtures = mapOf(page1Url to "pixibb/posts-page1.json"),
            transformBody = { _, _ -> "{\"not\": \"an array\"}" },
        )
        val malformedParser = PixiBB(malformedContext)
        val malformed = assertThrows<ParseException> {
            runBlocking { malformedParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals("PixiBB：列表响应不是有效 JSON 数组", malformed.shortMessage)
        assertEquals(page1Url, malformed.url)
        assertTrue(malformed.message.orEmpty().contains(page1Url))

        val emptyUrl = seed.listUrl(1, SortOrder.NEWEST, ContentListFilter(query = "nothing"))
        val emptyContext = PixiFixtureContext(fixtures = mapOf(emptyUrl to "pixibb/search-empty.json"))
        val emptyParser = PixiBB(emptyContext)
        assertTrue(runBlocking { emptyParser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "nothing")) }.isEmpty())
    }

    @Test
    fun detailsChaptersAndGalleryPages() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val detailUrl = seed.detailUrl(71844)
        val context = PixiFixtureContext(fixtures = mapOf(detailUrl to "pixibb/detail.json"))
        val parser = PixiBB(context)
        val base = baseContent("/wp/v2/posts/71844")
        val details = parser.getDetails(base)
        assertEquals(parser.generateUid("/wp/v2/posts/71844"), details.id)
        assertEquals("/wp/v2/posts/71844", details.url)
        assertEquals("https://pixibb.com/king-angel-marian-nikke-43-photos/", details.publicUrl)
        assertEquals("King Angel: Marian (NIKKE) (43 photos)", details.title)
        assertEquals(
            "https://wpmedia001.pixibb.com/2026/12/King-Angel-Marian-NIKKE-PixiBB.jpg",
            details.coverUrl,
        )
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertNull(details.description)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertTrue(details.authors.isEmpty())
        assertTrue(details.altTitles.isEmpty())
        assertEquals(
            setOf("category:10", "tag:1279", "tag:692", "tag:3421", "tag:446", "model:6814"),
            details.tags.map { it.key }.toSet(),
        )
        assertTrue(details.tags.any { it.key == "category:10" && it.title == "Cosplay" })
        assertTrue(details.tags.any { it.key == "model:6814" && it.title == "KING ANGEL" })

        assertEquals(1, details.chapters.orEmpty().size)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(base.id, chapter.id)
        assertNull(chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(base.url, chapter.url)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.PIXIBB, chapter.source)
        assertEquals(listOf(detailUrl), context.requests)

        val pages = parser.getPages(chapter)
        assertEquals(
            listOf(
                "https://imgx007.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-1.jpg",
                "https://imgx007.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-2.jpg",
                "https://images01.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-3.jpg",
                "https://imgx006.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-4.jpg",
                "https://pixibb.com/wp-content/uploads/2026/12/King-Angel-Marian-(NIKKE)-PixiBB.COM-5.jpg",
                "https://imgx005.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-6.jpg",
                "https://cdn.example.org/gallery/2026/12/Extra-Set-1.webp",
            ),
            pages.map { it.url },
        )
        assertEquals(7, pages.map { it.id }.toSet().size)
        pages.forEachIndexed { index, page ->
            assertEquals(parser.generateUid("${chapter.url}#page=${index + 1}"), page.id)
            assertEquals(page.url, page.preview)
            assertEquals(mapOf("Referer" to "https://pixibb.com/"), page.headers)
            assertEquals(ContentParserSource.PIXIBB, page.source)
            assertEquals(page.url, parser.getPageUrl(page))
        }
        assertTrue(pages.none { it.url.contains("ads.example.com") })
        assertTrue(pages.none { it.url.contains("placeholder") })
        assertTrue(pages.none { it.url.contains("related-posts") })
        assertTrue(pages.none { it.url.contains("stats.wp.com") })
        assertTrue(pages.none { it.url.contains("-90.jpg") })
        assertTrue(pages.none { it.url.contains(".zip") })
        assertEquals(listOf(detailUrl, detailUrl), context.requests)
    }

    @Test
    fun detailHtmlEntitiesTitleAndExcerptAreDecoded() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val detailUrl = seed.detailUrl(71844)
        val context = PixiFixtureContext(
            fixtures = mapOf(detailUrl to "pixibb/detail.json"),
            transformBody = { _, body ->
                body.replace(
                    "\"rendered\": \"King Angel: Marian (NIKKE) (43 photos)\"",
                    "\"rendered\": \"King Angel: Marian &amp; Friends &#8211; Set\"",
                ).replaceFirst(
                    "\"rendered\": \"\"",
                    "\"rendered\": \"<p>First &amp; second &#8211; set</p>\"",
                )
            },
        )
        val parser = PixiBB(context)
        val details = parser.getDetails(baseContent("/wp/v2/posts/71844"))
        assertEquals("King Angel: Marian & Friends – Set", details.title)
        assertEquals("First & second – set", details.description)
    }

    @Test
    fun detailFallbackTagsCoverPublicUrlAndEmptyGallery() {
        val seed = PixiBB(PixiFixtureContext())
        val detailUrl = seed.detailUrl(71844)
        val context = PixiFixtureContext(fixtures = mapOf(detailUrl to "pixibb/detail-empty.json"))
        val parser = PixiBB(context)
        val base = baseContent("/wp/v2/posts/71844").copy(
            publicUrl = "https://pixibb.com/fallback/public/",
            coverUrl = "https://pixibb.com/fallback/cover.jpg",
            tags = setOf(ContentTag("Fallback", "tag:1", ContentParserSource.PIXIBB)),
            description = "Base description",
        )
        val details = runBlocking { parser.getDetails(base) }
        assertEquals("Empty Gallery", details.title)
        assertEquals(base.publicUrl, details.publicUrl)
        assertEquals(base.coverUrl, details.coverUrl)
        assertEquals(base.coverUrl, details.largeCoverUrl)
        assertEquals(base.tags, details.tags)
        assertEquals("Base description", details.description)
        assertEquals(1, details.chapters.orEmpty().size)
        assertEquals(base.id, details.chapters.orEmpty().single().id)

        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(details.chapters.orEmpty().single()) }
        }
        assertEquals("PixiBB：图集页面没有图片", error.shortMessage)
        assertEquals(detailUrl, error.url)
    }

    @Test
    fun detailSlugFallbackAndInvalidDetailUrls() {
        val seed = PixiBB(PixiFixtureContext())
        val slug = "king-angel-marian-nikke-43-photos"
        val slugUrl = seed.detailBySlugUrl(slug)
        val slugContext = PixiFixtureContext(
            fixtures = mapOf(slugUrl to "pixibb/detail.json"),
            transformBody = { _, body -> "[$body]" },
        )
        val slugParser = PixiBB(slugContext)
        val slugBase = baseContent("/$slug/")
        val details = runBlocking { slugParser.getDetails(slugBase) }
        assertEquals("King Angel: Marian (NIKKE) (43 photos)", details.title)
        assertEquals("https://pixibb.com/$slug/", details.publicUrl)
        assertEquals(slugBase.id, details.chapters.orEmpty().single().id)
        assertEquals(slugBase.url, details.chapters.orEmpty().single().url)
        val pages = runBlocking { slugParser.getPages(details.chapters.orEmpty().single()) }
        assertEquals(7, pages.size)
        assertEquals(slugParser.generateUid("/$slug/#page=1"), pages.first().id)
        assertEquals(listOf(slugUrl, slugUrl), slugContext.requests)

        val missingSlugUrl = seed.detailBySlugUrl("missing-post")
        val missingContext = PixiFixtureContext(fixtures = mapOf(missingSlugUrl to "pixibb/search-empty.json"))
        val missingParser = PixiBB(missingContext)
        val missing = assertThrows<NotFoundException> {
            runBlocking { missingParser.getDetails(baseContent("/missing-post/")) }
        }
        assertEquals(404, missing.statusCode)
        assertTrue(missing.message.orEmpty().contains("missing-post"))
        assertEquals(listOf(missingSlugUrl), missingContext.requests)

        val invalidContext = PixiFixtureContext()
        val invalidParser = PixiBB(invalidContext)
        val invalid = assertThrows<ParseException> {
            runBlocking { invalidParser.getDetails(baseContent("/not/a/post")) }
        }
        assertTrue(invalid.shortMessage.orEmpty().contains("PixiBB"))
        assertTrue(invalidContext.requests.isEmpty())

        val detailUrl = seed.detailUrl(71844)
        val malformedContext = PixiFixtureContext(
            fixtures = mapOf(detailUrl to "pixibb/detail.json"),
            transformBody = { _, _ -> "{" },
        )
        val malformedParser = PixiBB(malformedContext)
        val malformed = assertThrows<ParseException> {
            runBlocking { malformedParser.getDetails(baseContent("/wp/v2/posts/71844")) }
        }
        assertEquals("PixiBB：详情响应不是有效 JSON 对象", malformed.shortMessage)
        assertEquals(detailUrl, malformed.url)
        assertTrue(malformed.message.orEmpty().contains(detailUrl))

        val notFoundDetailContext = PixiFixtureContext(
            fixtures = mapOf(detailUrl to "pixibb/not-found.json"),
            responseCodes = mapOf(detailUrl to 404),
        )
        val notFoundDetailParser = PixiBB(notFoundDetailContext)
        val notFoundDetail = assertThrows<NotFoundException> {
            runBlocking { notFoundDetailParser.getDetails(baseContent("/wp/v2/posts/71844")) }
        }
        assertEquals(404, notFoundDetail.statusCode)
        assertTrue(notFoundDetail.message.orEmpty().isNotEmpty())
        assertEquals(listOf(detailUrl), notFoundDetailContext.requests)
    }

    @Test
    fun detailTagsRouteBackToListFilter() = runBlocking {
        val seed = PixiBB(PixiFixtureContext())
        val detailUrl = seed.detailUrl(71844)
        val detailContext = PixiFixtureContext(fixtures = mapOf(detailUrl to "pixibb/detail.json"))
        val parser = PixiBB(detailContext)
        val details = parser.getDetails(baseContent("/wp/v2/posts/71844"))
        assertEquals(
            setOf("category:10", "tag:1279", "tag:692", "tag:3421", "tag:446", "model:6814"),
            details.tags.map { it.key }.toSet(),
        )

        val routedUrl = parser.listUrl(1, SortOrder.NEWEST, ContentListFilter(tags = details.tags))
        assertEquals("10", queryParam(routedUrl, "categories"))
        assertEquals("446,692,1279,3421", queryParam(routedUrl, "tags"))
        assertEquals("6814", queryParam(routedUrl, "model"))
        val listContext = PixiFixtureContext(fixtures = mapOf(routedUrl to "pixibb/posts-page1.json"))
        val listParser = PixiBB(listContext)
        val list = listParser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = details.tags))
        assertEquals(2, list.size)
        assertEquals(details.tags.map { it.key }.toSet(), list.first().tags.map { it.key }.toSet())
        assertEquals(listOf(routedUrl), listContext.requests)
    }

    @Test
    fun customDomainIsUsedEverywhereAndPreservesCdnHosts() = runBlocking {
        val defaultSeed = PixiBB(PixiFixtureContext())
        val context = PixiFixtureContext()
        val parser = parserWithDomain(context, "mirror.example")
        val mirrorListUrl = parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val mirrorDetailUrl = parser.detailUrl(71844)
        val mirrorTermsUrls = listOf(
            parser.termsUrl("categories", 1),
            parser.termsUrl("tags", 1),
            parser.termsUrl("model", 1),
        )
        assertTrue((listOf(mirrorListUrl, mirrorDetailUrl) + mirrorTermsUrls).all { it.startsWith("https://mirror.example/") })
        assertTrue((listOf(mirrorListUrl, mirrorDetailUrl) + mirrorTermsUrls).none { it.contains("pixibb.com") })
        assertEquals("https://mirror.example/", parser.getRequestHeaders()["Referer"])

        val mirrorContext = PixiFixtureContext(
            fixtures = mapOf(
                mirrorListUrl to "pixibb/posts-page1.json",
                mirrorDetailUrl to "pixibb/detail.json",
                mirrorTermsUrls[0] to "pixibb/categories.json",
                mirrorTermsUrls[1] to "pixibb/tags.json",
                mirrorTermsUrls[2] to "pixibb/models.json",
            ),
        )
        val mirrorParser = parserWithDomain(mirrorContext, "mirror.example")
        assertEquals(mirrorListUrl, mirrorParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(mirrorDetailUrl, mirrorParser.detailUrl(71844))
        assertEquals(mirrorTermsUrls, listOf(
            mirrorParser.termsUrl("categories", 1),
            mirrorParser.termsUrl("tags", 1),
            mirrorParser.termsUrl("model", 1),
        ))

        val options = mirrorParser.getFilterOptions()
        assertEquals(19, options.availableTags.size)
        val list = mirrorParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, list.size)
        val first = list.first()
        assertEquals(defaultSeed.generateUid("/wp/v2/posts/71844"), first.id)
        assertEquals("https://mirror.example/king-angel-marian-nikke-43-photos/", first.publicUrl)
        assertEquals("https://wpmedia001.pixibb.com/2026/12/King-Angel-Marian-NIKKE-PixiBB.jpg", first.coverUrl)

        val details = mirrorParser.getDetails(baseContent("/wp/v2/posts/71844"))
        assertEquals("https://mirror.example/king-angel-marian-nikke-43-photos/", details.publicUrl)
        assertEquals("https://wpmedia001.pixibb.com/2026/12/King-Angel-Marian-NIKKE-PixiBB.jpg", details.coverUrl)
        assertEquals(first.id, details.id)
        assertEquals(1, details.chapters.orEmpty().size)
        val pages = mirrorParser.getPages(details.chapters.orEmpty().single())
        assertEquals(7, pages.size)
        assertEquals(defaultSeed.generateUid("/wp/v2/posts/71844#page=1"), pages.first().id)
        assertEquals(
            "https://mirror.example/wp-content/uploads/2026/12/King-Angel-Marian-(NIKKE)-PixiBB.COM-5.jpg",
            pages[4].url,
        )
        assertEquals("https://cdn.example.org/gallery/2026/12/Extra-Set-1.webp", pages[6].url)
        assertTrue(pages.all { it.headers.orEmpty()["Referer"] == "https://mirror.example/" })
        assertEquals(
            listOf(
                "https://imgx007.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-1.jpg",
                "https://imgx007.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-2.jpg",
                "https://images01.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-3.jpg",
                "https://imgx006.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-4.jpg",
                "https://mirror.example/wp-content/uploads/2026/12/King-Angel-Marian-(NIKKE)-PixiBB.COM-5.jpg",
                "https://imgx005.pixibb.com/2026/12/15/71844/King-Angel-Marian-(NIKKE)-PixiBB.COM-6.jpg",
                "https://cdn.example.org/gallery/2026/12/Extra-Set-1.webp",
            ),
            pages.map { it.url },
        )
        assertTrue(mirrorContext.requests.all { it.startsWith("https://mirror.example/") })
    }

    @Test
    fun galleryExtractionHandlesLazyLinksSrcsetNoiseAndRelativeUrls() {
        val parser = PixiBB(PixiFixtureContext())
        val html = """
            <div class="entry-content">
                <div class="advertisement"><img src="https://imgx007.pixibb.com/2026/12/ad-banner.jpg"></div>
                <div class="related-posts"><img src="https://imgx007.pixibb.com/2026/12/71900/related.jpg"></div>
                <img src="//imgx007.pixibb.com/2026/12/first.jpg">
                <a href="https://cosplay.pixibb.com/gallery/123/"><img src="https://imgx007.pixibb.com/2026/12/from-src.jpg"></a>
                <img src="https://imgx007.pixibb.com/2026/12/small.jpg" width="120" height="90">
                <a href="https://images01.pixibb.com/2026/12/full.jpg"><img src="https://imgx007.pixibb.com/2026/12/full-thumb.jpg" width="120" height="90"></a>
                <img src="data:image/gif;base64,AAAA" data-lazy-src="https://imgx006.pixibb.com/2026/12/lazy-src.jpg">
                <img data-lazy="https://imgx005.pixibb.com/2026/12/lazy.jpg">
                <img data-url="https://imgx005.pixibb.com/2026/12/lazy-url.jpg">
                <img data-image="https://imgx005.pixibb.com/2026/12/lazy-image.jpg">
                <img srcset="https://imgx007.pixibb.com/2026/12/srcset-480.jpg 480w, https://imgx007.pixibb.com/2026/12/srcset-1200.jpg 1200w">
                <img data-srcset="https://imgx007.pixibb.com/2026/12/data-srcset-400.jpg 400w, https://imgx007.pixibb.com/2026/12/data-srcset-1600.jpg 1600w">
                <img src="https://imgx007.pixibb.com/2026/12/placeholder.jpg">
                <img src="https://ads.example.com/2026/12/ad.jpg">
                <img src="https://stats.wp.com/pixel.gif">
                <img src="https://imgx007.pixibb.com/2026/12/file.zip">
                <img src="https://imgx007.pixibb.com/2026/12/size-thumb.jpg" class="size-thumbnail" width="800" height="800">
                <img src="https://imgx007.pixibb.com/2026/12/placeholder-300x300.jpg">
                <img src="/uploads/relative.jpg">
                <img src="https://imgx007.pixibb.com/2026/12/first.jpg">
            </div>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://imgx007.pixibb.com/2026/12/first.jpg",
                "https://imgx007.pixibb.com/2026/12/from-src.jpg",
                "https://images01.pixibb.com/2026/12/full.jpg",
                "https://imgx006.pixibb.com/2026/12/lazy-src.jpg",
                "https://imgx005.pixibb.com/2026/12/lazy.jpg",
                "https://imgx005.pixibb.com/2026/12/lazy-url.jpg",
                "https://imgx005.pixibb.com/2026/12/lazy-image.jpg",
                "https://imgx007.pixibb.com/2026/12/srcset-1200.jpg",
                "https://imgx007.pixibb.com/2026/12/data-srcset-1600.jpg",
                "https://pixibb.com/uploads/relative.jpg",
            ),
            parser.extractGalleryImageUrls(html, "https://pixibb.com/wp-json/wp/v2/posts/71844"),
        )
        assertEquals(emptyList<String>(), parser.extractGalleryImageUrls("   ", "https://pixibb.com/"))
    }

    private class PixiFixtureContext(
        private val fixtures: Map<String, String> = emptyMap(),
        private val responseCodes: Map<String, Int> = emptyMap(),
        private val transformBody: (Request, String) -> String = { _, body -> body },
        private val failure: IOException? = null,
        private val delayMillis: Long = 0L,
    ) : ContentLoaderContext() {

        val requests = CopyOnWriteArrayList<String>()

        override val cookieJar: CookieJar = CookieJar.NO_COOKIES

        override val httpClient: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            requests += url
            if (delayMillis > 0L) {
                Thread.sleep(delayMillis)
            }
            val failureError = failure
            if (failureError != null) {
                throw failureError
            }
            val resource = requireNotNull(fixtures[url]) { "Unexpected offline request: $url" }
            val raw = requireNotNull(javaClass.getResourceAsStream("/fixtures/$resource")) {
                "Missing fixture: $resource"
            }.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val body = transformBody(request, raw)
            val code = responseCodes[url] ?: 200
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 200) "OK" else "Error")
                .header("Content-Type", "application/json; charset=utf-8")
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }.build()

        override fun newParserInstance(source: ContentSource): ContentParser =
            (source as ContentParserSource).newParser(this)

        override fun getConfig(source: ContentSource) = SourceConfigMock()

        override fun getDefaultUserAgent(): String = "Offline parser test"

        override fun newLinkResolver(link: HttpUrl): LinkResolver =
            error("Browser unavailable in offline tests")

        override fun requestBrowserAction(parser: ContentParser, url: String): Nothing =
            throw UnsupportedOperationException("Browser unavailable in offline tests")

        @Deprecated("Provide a base url")
        override suspend fun evaluateJs(script: String): String? =
            error("JS unavailable in offline tests")

        override suspend fun evaluateJs(baseUrl: String, script: String): String? =
            error("JS unavailable in offline tests")

        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response =
            error("Bitmap unavailable in offline tests")

        override fun createBitmap(width: Int, height: Int): Bitmap =
            error("Bitmap unavailable in offline tests")
    }
}
