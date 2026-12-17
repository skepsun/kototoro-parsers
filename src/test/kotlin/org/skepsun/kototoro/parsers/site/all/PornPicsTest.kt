package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

internal class PornPicsTest {

    private val domain = "www.pornpics.com"
    private val base = "https://$domain"
    private val jsonType = "application/json; charset=utf-8"
    private val homeUrl = "$base/"
    private val detailUrl = "$base/galleries/sample-gallery-1001/"
    private val detailNoImagesUrl = "$base/galleries/no-images-4001/"

    private val previewUrls = listOf(
        "https://cdni.pornpics.com/460/1/2/1001/1001_001_aaaa.jpg",
        "https://cdni.pornpics.com/460/1/2/1001/1001_002_bbbb.jpg",
        "https://cdni.pornpics.com/460/1/2/1001/1001_003_cccc.jpg",
    )
    private val hdUrls = listOf(
        "https://cdni.pornpics.com/1280/1/2/1001/1001_001_aaaa.jpg",
        "https://cdni.pornpics.com/1280/1/2/1001/1001_002_bbbb.jpg",
        "https://cdni.pornpics.com/1280/1/2/1001/1001_003_cccc.jpg",
    )

    private fun sortUrl(order: SortOrder, offset: Int = 0): String {
        val (categoryId, period) = when (order) {
            SortOrder.POPULARITY -> 2586 to 3
            SortOrder.NEWEST -> 2587 to 0
            SortOrder.RATING -> 3296 to 1
            SortOrder.POPULARITY_WEEK -> 3297 to 1
            SortOrder.POPULARITY_MONTH -> 3295 to 2
            SortOrder.POPULARITY_YEAR -> 3294 to 3
            else -> error("Unexpected sort order: $order")
        }
        return "$base/popular/api/galleries/list/" +
            "?category_id=$categoryId&lang=en&period=$period" +
            "&orientation=straight&offset=$offset&limit=20"
    }

    private fun searchUrl(query: String, offset: Int = 0): String {
        val encoded = query.replace(" ", "+")
        return "$base/search/srch.php?q=$encoded&limit=20&offset=$offset&lang=en"
    }

    private fun baseFixtures(): LinkedHashMap<String, String> {
        val fixtures = linkedMapOf<String, String>()
        fixtures[homeUrl] = "pornpics/categories.html"
        for (order in listOf(
            SortOrder.POPULARITY,
            SortOrder.NEWEST,
            SortOrder.RATING,
            SortOrder.POPULARITY_WEEK,
            SortOrder.POPULARITY_MONTH,
            SortOrder.POPULARITY_YEAR,
        )) {
            fixtures[sortUrl(order)] = "pornpics/list_popular_page1.json"
        }
        fixtures[sortUrl(SortOrder.POPULARITY, 20)] = "pornpics/list_page2.json"
        fixtures[sortUrl(SortOrder.POPULARITY, 40)] = "pornpics/list_empty.json"

        fixtures[searchUrl("sample hit")] = "pornpics/search_hit.json"
        fixtures[searchUrl("sample hit", 20)] = "pornpics/list_page2.json"
        fixtures[searchUrl("zzqxjvkwp")] = "pornpics/search_empty.json"
        fixtures[searchUrl("qwertyuiop987654")] = "pornpics/search_empty.json"
        fixtures[searchUrl("nothing-here")] = "pornpics/search_recommendations.json"

        fixtures["$base/sample-category/"] = "pornpics/category_page1.html"
        fixtures["$base/sample-category/?offset=20&limit=20"] = "pornpics/category_page2.json"
        fixtures["$base/sample-category/?offset=40&limit=20"] = "pornpics/list_empty.json"
        fixtures["$base/tags/sample-tag/"] = "pornpics/tag_page1.html"
        fixtures["$base/tags/sample-tag/?offset=20&limit=20"] = "pornpics/tag_page2.json"
        fixtures["$base/tags/sample-tag/?offset=40&limit=20"] = "pornpics/list_empty.json"

        fixtures[searchUrl("sample channel")] = "pornpics/search_hit.json"
        fixtures[searchUrl("sample model")] = "pornpics/search_hit.json"
        fixtures[searchUrl("test star")] = "pornpics/search_hit.json"

        fixtures[detailUrl] = "pornpics/detail.html"
        fixtures[detailNoImagesUrl] = "pornpics/detail_no_images.html"
        fixtures[searchUrl("malformed")] = "pornpics/malformed.json"
        fixtures[searchUrl("error")] = "pornpics/error.json"
        return fixtures
    }

    private fun context(
        extra: Map<String, String> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): OfflineContentLoaderContext {
        val fixtures = baseFixtures()
        fixtures.putAll(extra)
        val jsonUrls = fixtures.filterValues { it.endsWith(".json") }.keys
        return OfflineContentLoaderContext(
            fixtures = fixtures,
            responseTypes = jsonUrls.associateWith { jsonType },
            transformBody = transformBody,
        )
    }

    private fun seed(parser: PornPics, path: String = "/galleries/sample-gallery-1001/"): Content {
        return Content(
            id = parser.generateUid("galleries/1001"),
            title = "Old title",
            altTitles = emptySet(),
            url = path,
            publicUrl = "$base$path",
            rating = RATING_UNKNOWN,
            contentRating = null,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = parser.source,
        )
    }

    @Test
    fun `metadata config capabilities and headers match site`() {
        val parser = PornPics(context())
        val source = parser.source as ContentParserSource

        assertEquals(ContentParserSource.PORNPICS, source)
        assertEquals("PornPics", source.title)
        assertEquals(ContentType.IMAGE_SET, source.contentType)
        assertEquals(domain, parser.domain)
        assertEquals(listOf("www.pornpics.com", "www.pornpics.de"), parser.configKeyDomain.presetValues.toList())
        assertEquals(20, parser.pageSize)
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(
            setOf(
                SortOrder.POPULARITY,
                SortOrder.NEWEST,
                SortOrder.RATING,
                SortOrder.POPULARITY_WEEK,
                SortOrder.POPULARITY_MONTH,
                SortOrder.POPULARITY_YEAR,
            ),
            parser.availableSortOrders,
        )

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP })

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://www.pornpics.com/", headers["Referer"])
        assertTrue(headers["Accept"].orEmpty().startsWith("text/html"))
        assertTrue(headers["Accept-Language"].orEmpty().contains("en-US"))

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
    }

    @Test
    fun `filter options expose categories and tags with stable route keys`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)

        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.size in 1..120)
        assertEquals(
            listOf("category:sample-category", "category:test-category", "tag:sample-tag", "tag:test-tag"),
            options.availableTags.map { it.key },
        )
        assertEquals(
            listOf("Sample Category", "Test Category", "Sample Tag", "Test Tag"),
            options.availableTags.map { it.title },
        )
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertEquals(listOf("Categories", "Tags"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.all { it.isExclusive })
        assertEquals(
            listOf("category:sample-category", "category:test-category"),
            options.tagGroups[0].tags.map { it.key },
        )
        assertEquals(
            listOf("tag:sample-tag", "tag:test-tag"),
            options.tagGroups[1].tags.map { it.key },
        )
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertEquals(listOf(homeUrl), ctx.requests)

        assertEquals(options.availableTags, parser.getFilterOptions().availableTags)
        assertEquals(listOf(homeUrl), ctx.requests)
    }

    @Test
    fun `filter options cap categories and tags on large home tile lists`() = runBlocking {
        val html = buildString {
            append("<!DOCTYPE html><html><body><ul id=\"tiles\">")
            repeat(180) { index ->
                append("<li class=\"thumbwook\"><a class=\"rel-link\" href=\"/category-$index/\">")
                append("<span class=\"h2\">Category $index</span></a></li>")
            }
            repeat(40) { index ->
                append("<li class=\"thumbwook\"><a class=\"rel-link\" href=\"/tags/tag-$index/\">")
                append("<span class=\"h2\">Tag $index</span></a></li>")
            }
            append("</ul></body></html>")
        }
        val ctx = context(transformBody = { _, _ -> html })
        val parser = PornPics(ctx)

        val options = parser.getFilterOptions()
        val categories = options.tagGroups.first { it.title == "Categories" }.tags
        val tags = options.tagGroups.first { it.title == "Tags" }.tags

        assertEquals(96, categories.size)
        assertEquals(24, tags.size)
        assertEquals(120, options.availableTags.size)
        assertTrue(options.availableTags.size in 1..120)
        assertEquals("category:category-0", categories.first().key)
        assertEquals("tag:tag-0", tags.first().key)
        assertEquals(listOf(homeUrl), ctx.requests)
    }

    @Test
    fun `filter options cache is scoped per domain`() = runBlocking {
        val mirror = "mirror.example"
        val ctx = context(extra = mapOf("https://$mirror/" to "pornpics/categories.html"))
        val parser = PornPics(ctx)

        val first = parser.getFilterOptions()
        assertEquals(listOf(homeUrl), ctx.requests)
        assertEquals(first.availableTags, parser.getFilterOptions().availableTags)
        assertEquals(listOf(homeUrl), ctx.requests)

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        val mirrored = parser.getFilterOptions()
        assertEquals(listOf(homeUrl, "https://$mirror/"), ctx.requests)
        assertEquals(first.availableTags.map { it.key }, mirrored.availableTags.map { it.key })
        assertTrue(mirrored.availableTags.all { it.source == parser.source })
    }

    @Test
    fun `sort orders map to real endpoints and pagination works`() = runBlocking {
        val requests = mutableListOf<Request>()
        val ctx = context(transformBody = { request, body ->
            requests += request
            body
        })
        val parser = PornPics(ctx)
        val orders = listOf(
            SortOrder.POPULARITY,
            SortOrder.NEWEST,
            SortOrder.RATING,
            SortOrder.POPULARITY_WEEK,
            SortOrder.POPULARITY_MONTH,
            SortOrder.POPULARITY_YEAR,
        )

        for (order in orders) {
            assertEquals(sortUrl(order), parser.listUrl(1, order, ContentListFilter.EMPTY))
            val list = parser.getListPage(1, order, ContentListFilter.EMPTY)
            assertEquals(2, list.size)
            assertTrue(list.all { it.source == parser.source })
        }

        val expectedRequests = orders.map { sortUrl(it) }.toMutableList()
        assertEquals(expectedRequests, requests.map { it.url.toString() })
        val firstRequest = requests.first()
        assertEquals("application/json", firstRequest.header("Accept"))
        assertEquals("https://www.pornpics.com/", firstRequest.header("Referer"))
        assertEquals(UserAgents.CHROME_DESKTOP, firstRequest.header("User-Agent"))
        assertTrue(firstRequest.header("Accept-Language").orEmpty().contains("en-US"))

        val first = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()
        assertEquals(parser.generateUid("galleries/1001"), first.id)
        assertEquals("Sample Gallery", first.title)
        assertEquals("/galleries/sample-gallery-1001/", first.url)
        assertEquals("$base/galleries/sample-gallery-1001/", first.publicUrl)
        assertEquals("https://cdni.pornpics.com/460/1/2/1001/1001_001.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertEquals(null, first.state)

        val page2 = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf(parser.generateUid("galleries/1003"), parser.generateUid("galleries/1004")), page2.map { it.id })
        assertEquals("Third Sample Gallery", page2.first().title)
        assertEquals(sortUrl(SortOrder.POPULARITY, 20), ctx.requests.last())
        assertEquals(sortUrl(SortOrder.NEWEST, 20), parser.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY))

        val page3 = parser.getListPage(3, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(page3.isEmpty())
        assertEquals(sortUrl(SortOrder.POPULARITY, 40), ctx.requests.last())

        val beforePageZero = ctx.requests.size
        assertTrue(parser.getListPage(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertEquals(beforePageZero, ctx.requests.size)
    }

    @Test
    fun `search uses server api and filters recommendation fallback`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)
        val searchFilter = ContentListFilter(query = "sample hit")

        val hit = parser.getListPage(1, SortOrder.POPULARITY, searchFilter)
        assertEquals(2, hit.size)
        assertEquals("Sample Hit Gallery", hit[0].title)
        assertEquals("Second Hit Gallery", hit[1].title)
        assertEquals("/galleries/sample-hit-gallery-3001/", hit[0].url)
        assertEquals("$base/galleries/sample-hit-gallery-3001/", hit[0].publicUrl)
        assertEquals(parser.generateUid("galleries/3001"), hit[0].id)
        assertEquals("https://cdni.pornpics.com/460/1/2/3001/3001_001.jpg", hit[0].coverUrl)
        assertEquals(
            "https://www.pornpics.com/search/srch.php?q=sample+hit&limit=20&offset=0&lang=en",
            ctx.requests.first(),
        )

        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val garbage = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = query))
            assertTrue(garbage.isEmpty(), "Garbage query must return empty: $query")
        }

        val recommendations = parser.getListPage(
            1,
            SortOrder.POPULARITY,
            ContentListFilter(query = "nothing-here"),
        )
        assertTrue(recommendations.isEmpty())

        val page2 = parser.getListPage(2, SortOrder.POPULARITY, searchFilter)
        assertEquals(listOf(parser.generateUid("galleries/1003"), parser.generateUid("galleries/1004")), page2.map { it.id })

        assertEquals(
            listOf(
                searchUrl("sample hit"),
                searchUrl("zzqxjvkwp"),
                searchUrl("qwertyuiop987654"),
                searchUrl("nothing-here"),
                searchUrl("sample hit", 20),
            ),
            ctx.requests,
        )
    }

    @Test
    fun `search desc trailing gallery id is stripped only when it matches gid`() = runBlocking {
        val url = searchUrl("edge")
        val body = """
            [
              {
                "g_url": "https://www.pornpics.com/galleries/alpha-title-18500867/",
                "desc": "Alpha title 18500867",
                "gid": "18500867"
              },
              {
                "g_url": "https://www.pornpics.com/galleries/beta-year-3002/",
                "desc": "Beta released in 2024",
                "gid": "3002"
              },
              {
                "g_url": "https://www.pornpics.com/galleries/gamma-title-3003/",
                "desc": "Gamma title 3003   ",
                "gid": "3003"
              }
            ]
        """.trimIndent()
        val ctx = OfflineContentLoaderContext(
            fixtures = mapOf(url to "pornpics/list_empty.json"),
            responseTypes = mapOf(url to jsonType),
            transformBody = { _, _ -> body },
        )
        val parser = PornPics(ctx)

        val result = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "edge"))

        assertEquals(
            listOf("Alpha title", "Beta released in 2024", "Gamma title"),
            result.map { it.title },
        )
    }

    @Test
    fun `category and tag filters use html first page then json chunks`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)
        val categoryTag = ContentTag("Sample Category", "category:sample-category", parser.source)
        val tagTag = ContentTag("Sample Tag", "tag:sample-tag", parser.source)

        val categoryFilter = ContentListFilter(tags = setOf(categoryTag))
        val categoryPage1 = parser.getListPage(1, SortOrder.POPULARITY, categoryFilter)
        assertEquals(2, categoryPage1.size)
        assertEquals("Category First Gallery", categoryPage1[0].title)
        assertEquals("Category Second Gallery", categoryPage1[1].title)
        assertEquals("/galleries/category-first-gallery-2001/", categoryPage1[0].url)
        assertEquals("https://cdni.pornpics.com/460/1/2/2001/2001_001.jpg", categoryPage1[0].coverUrl)
        assertEquals(parser.generateUid("galleries/2001"), categoryPage1[0].id)

        val categoryPage2 = parser.getListPage(2, SortOrder.POPULARITY, categoryFilter)
        assertEquals(listOf("Category Third Gallery", "Category Fourth Gallery"), categoryPage2.map { it.title })
        assertEquals(listOf(parser.generateUid("galleries/2003"), parser.generateUid("galleries/2004")), categoryPage2.map { it.id })
        assertTrue(parser.getListPage(3, SortOrder.POPULARITY, categoryFilter).isEmpty())

        val tagFilter = ContentListFilter(tags = setOf(tagTag))
        val tagPage1 = parser.getListPage(1, SortOrder.POPULARITY, tagFilter)
        assertEquals(2, tagPage1.size)
        assertEquals("Tag First Gallery", tagPage1[0].title)
        assertEquals("Tag Second Gallery", tagPage1[1].title)
        assertEquals(parser.generateUid("galleries/2101"), tagPage1[0].id)

        val tagPage2 = parser.getListPage(2, SortOrder.POPULARITY, tagFilter)
        assertEquals(listOf("Tag Third Gallery", "Tag Fourth Gallery"), tagPage2.map { it.title })
        assertEquals(listOf(parser.generateUid("galleries/2103"), parser.generateUid("galleries/2104")), tagPage2.map { it.id })
        assertTrue(parser.getListPage(3, SortOrder.POPULARITY, tagFilter).isEmpty())

        assertEquals(
            listOf(
                "$base/sample-category/",
                "$base/sample-category/?offset=20&limit=20",
                "$base/sample-category/?offset=40&limit=20",
                "$base/tags/sample-tag/",
                "$base/tags/sample-tag/?offset=20&limit=20",
                "$base/tags/sample-tag/?offset=40&limit=20",
            ),
            ctx.requests,
        )
    }

    @Test
    fun `channel and model keys route to search and bare key routes to category`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)
        val cases = listOf(
            ContentTag("Sample Channel", "channel:sample-channel", parser.source) to searchUrl("sample channel"),
            ContentTag("Sample Model", "model:sample-model", parser.source) to searchUrl("sample model"),
            ContentTag("Test Star", "model:test-star", parser.source) to searchUrl("test star"),
            ContentTag("Test Star Alias", "pornstar:test-star-1", parser.source) to searchUrl("test star"),
        )
        for ((tag, expectedUrl) in cases) {
            assertEquals(expectedUrl, parser.listUrl(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag))))
            val result = parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(tag)),
            )
            assertEquals(2, result.size)
            assertEquals("Sample Hit Gallery", result.first().title)
        }

        val bareTag = ContentTag("Sample Category", "sample-category", parser.source)
        val bare = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bareTag)))
        assertEquals(2, bare.size)
        assertEquals("Category First Gallery", bare.first().title)

        val queryWithTag = ContentListFilter(
            query = "sample hit",
            tags = setOf(ContentTag("Sample Model", "model:sample-model", parser.source)),
        )
        assertEquals(searchUrl("sample hit"), parser.listUrl(1, SortOrder.POPULARITY, queryWithTag))
        assertEquals(2, parser.getListPage(1, SortOrder.POPULARITY, queryWithTag).size)

        assertEquals(
            listOf(
                searchUrl("sample channel"),
                searchUrl("sample model"),
                searchUrl("test star"),
                searchUrl("test star"),
                "$base/sample-category/",
                searchUrl("sample hit"),
            ),
            ctx.requests,
        )
    }

    @Test
    fun `details expose one gallery chapter tags authors and hd images`() = runBlocking {
        val requests = mutableListOf<Request>()
        val ctx = context(transformBody = { request, body ->
            requests += request
            body
        })
        val parser = PornPics(ctx)

        val details = parser.getDetails(seed(parser))
        assertEquals("Sample Gallery 1001", details.title)
        assertEquals("/galleries/sample-gallery-1001/", details.url)
        assertEquals(detailUrl, details.publicUrl)
        assertEquals("Sample gallery description", details.description)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(previewUrls.first(), details.coverUrl)
        assertEquals(previewUrls.first(), details.largeCoverUrl)
        assertEquals(
            listOf(
                "channel:sample-channel",
                "model:sample-model",
                "model:test-star",
                "category:sample-category",
                "tag:sample-tag",
            ),
            details.tags.map { it.key },
        )
        assertEquals(
            listOf("Sample Channel", "Sample Model", "Test Star", "Sample Category", "Sample Tag"),
            details.tags.map { it.title },
        )
        assertTrue(details.tags.all { it.source == parser.source })
        assertEquals(setOf("Sample Model", "Test Star"), details.authors)

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(parser.generateUid("/galleries/sample-gallery-1001/"), chapter.id)
        assertEquals("Gallery", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("/galleries/sample-gallery-1001/", chapter.url)
        assertEquals(null, chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertEquals(null, chapter.branch)
        assertEquals(parser.source, chapter.source)

        val pages = parser.getPages(chapter)
        assertEquals(hdUrls, pages.map { it.url })
        assertTrue(pages.all { it.url.contains("/1280/") })
        assertEquals(previewUrls, pages.map { it.preview })
        assertEquals(parser.source, pages.first().source)
        assertEquals(
            listOf(
                parser.generateUid("/galleries/sample-gallery-1001#p=1"),
                parser.generateUid("/galleries/sample-gallery-1001#p=2"),
                parser.generateUid("/galleries/sample-gallery-1001#p=3"),
            ),
            pages.map { it.id },
        )
        assertTrue(pages.all { it.headers?.get("Referer") == detailUrl })
        assertTrue(pages.all { it.headers?.get("User-Agent") == UserAgents.CHROME_DESKTOP })
        assertEquals(hdUrls[1], parser.getPageUrl(pages[1]))

        assertEquals(ensureNotNull(ctx.requests.first()), detailUrl)
        assertEquals(listOf(detailUrl, detailUrl), ctx.requests)
        assertEquals(2, requests.size)
        for (request in requests) {
            assertEquals(detailUrl, request.url.toString())
            assertEquals(UserAgents.CHROME_DESKTOP, request.header("User-Agent"))
            assertEquals("https://www.pornpics.com/", request.header("Referer"))
            assertTrue(request.header("Accept").orEmpty().startsWith("text/html,application/xhtml+xml"))
            assertTrue(request.header("Accept-Language").orEmpty().contains("en-US"))
        }
    }

    @Test
    fun `detail page without images throws parse exception with url`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)
        val path = "/galleries/no-images-4001/"
        val item = seed(parser, path).copy(publicUrl = "$base$path")

        val details = parser.getDetails(item)
        assertEquals("No Images", details.title)
        assertEquals(1, details.chapters?.size)
        val chapter = details.chapters.orEmpty().single()
        val error = assertThrows<ParseException> {
            parser.getPages(chapter)
        }
        assertEquals(detailNoImagesUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("PornPics"))
        assertTrue(error.shortMessage.orEmpty().contains("images"))
        assertTrue(error.message.orEmpty().contains(detailNoImagesUrl))
    }

    @Test
    fun `custom domain applies to list search details and image headers`() = runBlocking {
        val mirror = "mirror.example"
        val mirrorListUrl = "https://$mirror/popular/api/galleries/list/" +
            "?category_id=2586&lang=en&period=3&orientation=straight&offset=0&limit=20"
        val mirrorSearchUrl = "https://$mirror/search/srch.php?q=sample+hit&limit=20&offset=0&lang=en"
        val mirrorDetailUrl = "https://$mirror/galleries/sample-gallery-1001/"
        val ctx = context(
            extra = mapOf(
                mirrorListUrl to "pornpics/list_popular_page1.json",
                mirrorSearchUrl to "pornpics/search_hit.json",
                mirrorDetailUrl to "pornpics/detail.html",
            ),
        )
        val parser = PornPics(ctx)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)

        assertEquals(mirror, parser.domain)
        assertEquals("https://$mirror/", parser.getRequestHeaders()["Referer"])
        assertEquals(mirrorListUrl, parser.listUrl(1, parser.defaultSortOrder, ContentListFilter.EMPTY))

        val list = parser.getListPage(1, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertEquals(mirrorListUrl, ctx.requests.first())
        assertEquals(parser.generateUid("galleries/1001"), list.first().id)
        assertEquals("/galleries/sample-gallery-1001/", list.first().url)
        assertEquals(mirrorDetailUrl, list.first().publicUrl)

        val hits = parser.getListPage(1, parser.defaultSortOrder, ContentListFilter(query = "sample hit"))
        assertEquals(2, hits.size)
        assertEquals("https://$mirror/galleries/sample-hit-gallery-3001/", hits.first().publicUrl)

        val details = parser.getDetails(list.first())
        assertEquals("Sample Gallery 1001", details.title)
        assertEquals(mirrorDetailUrl, details.publicUrl)
        val chapter = details.chapters.orEmpty().single()
        assertEquals("/galleries/sample-gallery-1001/", chapter.url)
        assertEquals(parser.generateUid("/galleries/sample-gallery-1001/"), chapter.id)

        val pages = parser.getPages(chapter)
        assertEquals(3, pages.size)
        assertTrue(pages.all { it.url.contains("/1280/") })
        assertTrue(pages.all { it.headers?.get("Referer") == mirrorDetailUrl })
        assertEquals(listOf(mirrorListUrl, mirrorSearchUrl, mirrorDetailUrl, mirrorDetailUrl), ctx.requests)

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "www.pornpics.de")
        assertTrue(
            parser.listUrl(1, parser.defaultSortOrder, ContentListFilter.EMPTY)
                .startsWith("https://www.pornpics.de/popular/api/galleries/list/"),
        )
        assertTrue(
            parser.listUrl(1, parser.defaultSortOrder, ContentListFilter(query = "sample hit"))
                .startsWith("https://www.pornpics.de/search/srch.php?"),
        )
    }

    @Test
    fun `malformed json and api errors throw parse exception with url context`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)
        val malformedUrl = searchUrl("malformed")
        val malformed = assertThrows<ParseException> {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "malformed"))
        }
        assertEquals(malformedUrl, malformed.url)
        assertTrue(malformed.shortMessage.orEmpty().contains("invalid JSON"))
        assertTrue(malformed.message.orEmpty().contains(malformedUrl))
        assertTrue(malformed.cause is JSONException)

        val errorUrl = searchUrl("error")
        val apiError = assertThrows<ParseException> {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "error"))
        }
        assertEquals(errorUrl, apiError.url)
        assertTrue(apiError.shortMessage.orEmpty().contains("sample error"))
        assertTrue(apiError.message.orEmpty().contains(errorUrl))
        assertEquals(null, apiError.cause)

        val htmlUrl = searchUrl("html")
        val htmlContext = OfflineContentLoaderContext(
            fixtures = mapOf(htmlUrl to "pornpics/list_popular_page1.json"),
            responseTypes = mapOf(htmlUrl to jsonType),
            transformBody = { _, _ -> "<!DOCTYPE html><title>Not JSON</title>" },
        )
        val htmlError = assertThrows<ParseException> {
            PornPics(htmlContext).getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "html"))
        }
        assertEquals(htmlUrl, htmlError.url)
        assertTrue(htmlError.shortMessage.orEmpty().contains("unexpected response format"))
    }

    @Test
    fun `unsupported filter combinations throw parse exception before requests`() = runBlocking {
        val ctx = context()
        val parser = PornPics(ctx)
        val categoryTag = ContentTag("Sample Category", "category:sample-category", parser.source)
        val tagTag = ContentTag("Sample Tag", "tag:sample-tag", parser.source)
        val baseUrl = "https://www.pornpics.com/"

        val excludeError = assertThrows<ParseException> {
            parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tagsExclude = setOf(tagTag)),
            )
        }
        assertEquals(baseUrl, excludeError.url)
        assertTrue(excludeError.shortMessage.orEmpty().contains("exclusion"))

        val multipleError = assertThrows<ParseException> {
            parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(categoryTag, tagTag)),
            )
        }
        assertEquals(baseUrl, multipleError.url)
        assertTrue(multipleError.shortMessage.orEmpty().contains("one tag"))

        val unsupportedError = assertThrows<ParseException> {
            parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("Unknown", "unknown:sample", parser.source))),
            )
        }
        assertEquals(baseUrl, unsupportedError.url)
        assertTrue(unsupportedError.shortMessage.orEmpty().contains("unsupported"))

        val invalidError = assertThrows<ParseException> {
            parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("Bad", "category:bad/slug", parser.source))),
            )
        }
        assertEquals(baseUrl, invalidError.url)
        assertTrue(invalidError.shortMessage.orEmpty().contains("invalid"))

        val emptyError = assertThrows<ParseException> {
            parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("Empty", "category:", parser.source))),
            )
        }
        assertEquals(baseUrl, emptyError.url)
        assertTrue(emptyError.shortMessage.orEmpty().contains("empty"))

        assertTrue(ctx.requests.isEmpty())
    }

    private fun ensureNotNull(value: String?): String {
        assertNotNull(value)
        return value.orEmpty()
    }
}
