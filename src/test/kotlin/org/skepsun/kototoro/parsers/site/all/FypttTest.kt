package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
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
import java.time.OffsetDateTime
import java.util.EnumSet

class FypttTest {

    private val base = "https://fyptt.to"
    private val homeUrl = "$base/"
    private val detailPath = "/12345/sample-video-one/"
    private val detailUrl = "$base$detailPath"
    private val embedUrl = "$base/fypttstr.php?fileid=testfile&mainurl=12345"

    private val defaultFixtures = linkedMapOf(
        homeUrl to "fyptt/home.html",
        "$base/page/2/" to "fyptt/home.html",
        "$base/page/9999/" to "fyptt/search_empty.html",
        "$base/tiktok-nudes/" to "fyptt/home.html",
        "$base/tiktok-nudes/page/2/" to "fyptt/home.html",
        "$base/tiktok-nudes/page/9999/" to "fyptt/not_found.html",
        "$base/tiktok-ass/" to "fyptt/home.html",
        "$base/?s=girl&orderby=date&order=desc" to "fyptt/home.html",
        "$base/page/2/?s=girl&orderby=date&order=desc" to "fyptt/home.html",
        "$base/?s=girl" to "fyptt/home.html",
        "$base/?s=girl&orderby=modified&order=desc" to "fyptt/home.html",
        "$base/?s=big+ass&orderby=date&order=desc" to "fyptt/home.html",
        "$base/?s=zzqxjvkwp&orderby=date&order=desc" to "fyptt/search_empty.html",
        "$base/?s=qwertyuiop987654&orderby=date&order=desc" to "fyptt/search_empty.html",
        "$base/page/2/?s=zzqxjvkwp&orderby=date&order=desc" to "fyptt/not_found.html",
        "$base/page/9999/?s=girl&orderby=date&order=desc" to "fyptt/not_found.html",
        "$base/tiktok-nudes/?s=girl&orderby=date&order=desc" to "fyptt/home.html",
        "$base/tiktok-nudes/page/2/?s=girl&orderby=date&order=desc" to "fyptt/home.html",
        "$base/?orderby=date&order=asc" to "fyptt/sorted_home.html",
        "$base/?orderby=modified&order=desc" to "fyptt/sorted_home.html",
        "$base/?orderby=modified&order=asc" to "fyptt/sorted_home.html",
        "$base/?orderby=id&order=desc" to "fyptt/sorted_home.html",
        "$base/?orderby=id&order=asc" to "fyptt/sorted_home.html",
        "$base/?orderby=title&order=asc" to "fyptt/sorted_home.html",
        "$base/?orderby=title&order=desc" to "fyptt/sorted_home.html",
        "$base/?orderby=comment_count&order=desc" to "fyptt/sorted_home.html",
        "$base/?orderby=comment_count&order=asc" to "fyptt/sorted_home.html",
        "$base/page/2/?orderby=modified&order=desc" to "fyptt/sorted_home.html",
        "$base/page/9999/?orderby=date&order=asc" to "fyptt/not_found.html",
        "$base/tiktok-nudes/page/2/?orderby=id&order=desc" to "fyptt/home.html",
        detailUrl to "fyptt/detail.html",
        embedUrl to "fyptt/embed.html",
        "$base/99999/missing/" to "fyptt/not_found.html",
    )

    private val defaultCodes = mapOf(
        "$base/tiktok-nudes/page/9999/" to 404,
        "$base/page/2/?s=zzqxjvkwp&orderby=date&order=desc" to 404,
        "$base/page/9999/?s=girl&orderby=date&order=desc" to 404,
        "$base/page/9999/?orderby=date&order=asc" to 404,
        "$base/99999/missing/" to 404,
    )

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        codes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<Fyptt, OfflineContentLoaderContext> {
        val fixtures = LinkedHashMap(defaultFixtures)
        fixtures.putAll(extra)
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = defaultCodes + codes,
            transformBody = transformBody,
        )
        return Fyptt(context) to context
    }

    private fun tag(parser: Fyptt, key: String, title: String = key) =
        ContentTag(title = title, key = key, source = parser.source)

    private fun stubContent(
        parser: Fyptt,
        url: String = detailPath,
        publicUrl: String = detailUrl,
        title: String = "Stub Title",
    ): Content =
        Content(
            id = 1L,
            title = title,
            altTitles = emptySet(),
            url = url,
            publicUrl = publicUrl,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            largeCoverUrl = null,
            description = null,
            chapters = null,
            source = parser.source,
        )

    private fun stubChapter(parser: Fyptt, url: String = detailPath): ContentChapter = ContentChapter(
        id = 1L,
        title = "Watch",
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = parser.source,
    )

    private fun assertMediaUrl(url: String?, expectedHost: String, expectedPath: String, expectedToken: String) {
        val httpUrl = url?.toHttpUrlOrNull()
        if (httpUrl == null) {
            throw AssertionError("Fyptt test: media url is not a valid http(s) url")
        }
        assertEquals("https", httpUrl.scheme, "Fyptt test: media scheme")
        assertEquals(expectedHost, httpUrl.host, "Fyptt test: media host")
        assertEquals(expectedPath, httpUrl.encodedPath, "Fyptt test: media path")
        assertEquals(expectedToken, httpUrl.queryParameter("token"), "Fyptt test: media token")
    }

    @Test
    fun `metadata capabilities headers and config match site`() {
        val (parser, _) = parser()
        assertEquals(ContentParserSource.FYPTT, parser.source)
        assertEquals("FYPTT", parser.source.name)
        assertEquals(ContentType.HENTAI_VIDEO, parser.source.contentType)
        assertEquals("fyptt.to", parser.domain)
        assertEquals(listOf("fyptt.to"), parser.configKeyDomain.presetValues.toList())
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.ADDED,
                SortOrder.ADDED_ASC,
                SortOrder.ALPHABETICAL,
                SortOrder.ALPHABETICAL_DESC,
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_ASC,
                SortOrder.RELEVANCE,
            ),
            parser.availableSortOrders,
        )
        assertEquals(30, parser.pageSize)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(headers["Accept"].orEmpty().contains("text/html"))
        assertEquals("en-US,en;q=0.9", headers["Accept-Language"])
        assertEquals("https://fyptt.to/", headers["Referer"])

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertEquals(setOf("domain", "user_agent"), configKeys.map { it.key }.toSet())

        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertTrue(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isAuthorSearchSupported)
        assertFalse(caps.isOriginalLocaleSupported)
    }

    @Test
    fun `list url builder covers pagination search categories and sort orders`() {
        val (parser, _) = parser()
        val categoryFilter = ContentListFilter(tags = setOf(tag(parser, "cat:tiktok-nudes", "Nudes")))

        assertEquals(homeUrl, parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals("$base/page/2/", parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(homeUrl, parser.buildListUrl(0, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals("$base/tiktok-nudes/", parser.buildListUrl(1, SortOrder.NEWEST, categoryFilter))
        assertEquals("$base/tiktok-nudes/page/2/", parser.buildListUrl(2, SortOrder.NEWEST, categoryFilter))
        assertEquals(
            "$base/?s=girl&orderby=date&order=desc",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "girl")),
        )
        assertEquals(
            "$base/page/2/?s=girl&orderby=date&order=desc",
            parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter(query = "  girl  ")),
        )
        assertEquals(
            "$base/?s=girl",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "girl")),
        )
        assertEquals(homeUrl, parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY))
        assertEquals(
            "$base/?s=big+ass&orderby=date&order=desc",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "big ass")),
        )
        assertEquals(
            "$base/tiktok-nudes/?s=girl&orderby=date&order=desc",
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "girl", tags = setOf(tag(parser, "cat:tiktok-nudes"))),
            ),
        )
        assertEquals(
            "$base/tiktok-nudes/page/2/?s=girl&orderby=date&order=desc",
            parser.buildListUrl(
                2,
                SortOrder.NEWEST,
                ContentListFilter(query = "girl", tags = setOf(tag(parser, "cat:tiktok-nudes"))),
            ),
        )
        assertEquals(
            "$base/tiktok-nudes/?orderby=id&order=desc",
            parser.buildListUrl(1, SortOrder.ADDED, categoryFilter),
        )

        val expectedSorts = mapOf(
            SortOrder.NEWEST_ASC to "date=asc",
            SortOrder.UPDATED to "modified=desc",
            SortOrder.UPDATED_ASC to "modified=asc",
            SortOrder.ADDED to "id=desc",
            SortOrder.ADDED_ASC to "id=asc",
            SortOrder.ALPHABETICAL to "title=asc",
            SortOrder.ALPHABETICAL_DESC to "title=desc",
            SortOrder.POPULARITY to "comment_count=desc",
            SortOrder.POPULARITY_ASC to "comment_count=asc",
        )
        for ((order, query) in expectedSorts) {
            val params = query.split('=').let { (orderby, direction) ->
                "orderby=${orderby}&order=${direction}"
            }
            assertEquals(
                "$base/?$params",
                parser.buildListUrl(1, order, ContentListFilter.EMPTY),
                "Fyptt test: home sort $order",
            )
            assertEquals(
                "$base/?s=girl&$params",
                parser.buildListUrl(1, order, ContentListFilter(query = "girl")),
                "Fyptt test: search sort $order",
            )
        }

        assertThrows<ParseException>("Fyptt test: unsupported sort") {
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY)
        }
        assertThrows<ParseException>("Fyptt test: unsupported sort") {
            parser.buildListUrl(1, SortOrder.POPULARITY_WEEK, ContentListFilter.EMPTY)
        }
        assertThrows<ParseException>("Fyptt test: overlong query") {
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "a".repeat(101)))
        }
    }

    @Test
    fun `invalid filter keys fail before any network request`() {
        val (parser, context) = parser()
        val invalidKeys = listOf(
            "bogus",
            "cat:",
            "cat:../x",
            "cat:a b",
            "cat:A B",
            "cat:TikTok",
            "tiktok-ass",
            "",
            "cat:" + "a".repeat(64),
        )
        for (key in invalidKeys) {
            assertThrows<ParseException>("Fyptt test: invalid key '$key'") {
                runBlocking {
                    parser.getListPage(
                        1,
                        SortOrder.NEWEST,
                        ContentListFilter(tags = setOf(tag(parser, key))),
                    )
                }
            }
        }
        assertThrows<ParseException>("Fyptt test: multiple tags") {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(
                        tags = setOf(tag(parser, "cat:tiktok-nudes"), tag(parser, "cat:tiktok-ass")),
                    ),
                )
            }
        }
        assertThrows<ParseException>("Fyptt test: excluded tags") {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tagsExclude = setOf(tag(parser, "cat:tiktok-nudes"))),
                )
            }
        }
        assertThrows<ParseException>("Fyptt test: overlong query before request") {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(query = "a".repeat(101)),
                )
            }
        }
        assertTrue(context.requests.isEmpty(), "Fyptt test: invalid filters must not perform requests")
    }

    @Test
    fun `home list parses grid cards with preferred images and entity titles`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf("Sample Video One", "Sample Video Two & More"), items.map { it.title })
        assertEquals(listOf(homeUrl), context.requests)

        val first = items[0]
        assertEquals(parser.generateUid("id:12345"), first.id)
        assertEquals("/12345/sample-video-one/", first.url)
        assertEquals("$base/12345/sample-video-one/", first.publicUrl)
        assertEquals("https://fyptt.to/wp-content/uploads/2026/01/sample-one.webp", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentParserSource.FYPTT, first.source)
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.state)
        assertNull(first.chapters)
        assertNull(first.description)

        val second = items[1]
        assertEquals(parser.generateUid("id:12346"), second.id)
        assertEquals("/12346/sample-video-two/", second.url)
        assertEquals("$base/12346/sample-video-two/", second.publicUrl)
        assertEquals("https://fyptt.to/wp-content/uploads/2026/01/sample-two.jpg", second.coverUrl)
        assertEquals(second.coverUrl, second.largeCoverUrl)
    }

    @Test
    fun `pagination empty states missing containers and 404 handling`() = runBlocking {
        val (parser, context) = parser()
        assertEquals(2, parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).size)
        assertEquals("$base/page/2/", context.requests.last())
        assertTrue(parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals("$base/page/9999/", context.requests.last())

        assertTrue(
            parser.getListPage(
                9999,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(tag(parser, "cat:tiktok-nudes"))),
            ).isEmpty(),
        )
        assertEquals("$base/tiktok-nudes/page/9999/", context.requests.last())

        val before = context.requests.size
        val list = parser.getList(0, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, list.size)
        assertEquals(listOf(homeUrl), context.requests.drop(before))

        val searchBefore = context.requests.size
        val searchPage2 = parser.getList(
            24,
            SortOrder.NEWEST,
            ContentListFilter(query = "girl"),
        )
        assertEquals(2, searchPage2.size)
        assertEquals(
            listOf("$base/page/2/?s=girl&orderby=date&order=desc"),
            context.requests.drop(searchBefore),
        )

        // 仅含 .fl-post-grid 而没有卡片的空态也视为空列表。
        val (gridOnly, gridContext) = parser(
            extra = mapOf("$base/page/3/" to "fyptt/home.html"),
            transformBody = { request, body ->
                if (request.url.toString() == "$base/page/3/") {
                    "<html><body><div class=\"fl-post-grid\"></div></body></html>"
                } else {
                    body
                }
            },
        )
        assertTrue(gridOnly.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf("$base/page/3/"), gridContext.requests)

        val missingUrl = "$base/page/4/"
        val (broken, brokenContext) = parser(
            extra = mapOf(missingUrl to "fyptt/not_found.html"),
        )
        val error = assertThrows<ParseException> {
            runBlocking { broken.getListPage(4, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(missingUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("Fyptt"))
        assertEquals(listOf(missingUrl), brokenContext.requests)
    }

    @Test
    fun `page one 404 is not swallowed while later page 404 is empty`() = runBlocking {
        val (homeBroken, homeContext) = parser(codes = mapOf(homeUrl to 404))
        assertThrows<NotFoundException> {
            runBlocking { homeBroken.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(listOf(homeUrl), homeContext.requests)

        val (page2Broken, page2Context) = parser(codes = mapOf("$base/page/2/" to 404))
        assertTrue(page2Broken.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf("$base/page/2/"), page2Context.requests)
    }

    @Test
    fun `unknown category throws parse exception on first page and returns empty later`() = runBlocking {
        val unknownKey = "cat:zzqxjvkwp-not-a-category"
        val unknownPath = "$base/zzqxjvkwp-not-a-category/"
        val unknownPage2 = "$base/zzqxjvkwp-not-a-category/page/2/"
        val (parser, context) = parser(
            extra = mapOf(
                unknownPath to "fyptt/not_found.html",
                unknownPage2 to "fyptt/not_found.html",
            ),
            codes = mapOf(unknownPath to 404, unknownPage2 to 404),
        )
        val error = assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, unknownKey))),
                )
            }
        }
        assertEquals(unknownPath, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("unknown category"))
        assertEquals(listOf(unknownPath), context.requests)

        val before = context.requests.size
        val items = parser.getListPage(
            2,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tag(parser, unknownKey))),
        )
        assertTrue(items.isEmpty())
        assertEquals(listOf(unknownPage2), context.requests.drop(before))
    }

    @Test
    fun `category and search routes parse and combine`() = runBlocking {
        val (parser, context) = parser()
        val category = tag(parser, "cat:tiktok-nudes", "Nudes")
        val categoryItems = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        assertEquals(2, categoryItems.size)
        assertEquals("$base/tiktok-nudes/", context.requests.last())

        val searchHits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "girl"))
        assertEquals(2, searchHits.size)
        assertEquals("$base/?s=girl&orderby=date&order=desc", context.requests.last())

        val relevanceHits = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "girl"))
        assertEquals(2, relevanceHits.size)
        assertEquals("$base/?s=girl", context.requests.last())

        val updatedHits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "girl"))
        assertEquals(2, updatedHits.size)
        assertEquals("$base/?s=girl&orderby=modified&order=desc", context.requests.last())

        val combined = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "girl", tags = setOf(category)),
        )
        assertEquals(2, combined.size)
        assertEquals("$base/tiktok-nudes/?s=girl&orderby=date&order=desc", context.requests.last())

        val combinedPage2 = parser.getListPage(
            2,
            SortOrder.NEWEST,
            ContentListFilter(query = "girl", tags = setOf(category)),
        )
        assertEquals(2, combinedPage2.size)
        assertEquals("$base/tiktok-nudes/page/2/?s=girl&orderby=date&order=desc", context.requests.last())
    }

    @Test
    fun `garbage searches return empty and out of range search page returns empty`() = runBlocking {
        val (parser, context) = parser()
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = query))
            assertTrue(result.isEmpty(), "Fyptt test: garbage query '$query' returned results")
        }
        assertTrue(parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(query = "girl")).isEmpty())
        assertEquals(
            listOf(
                "$base/?s=zzqxjvkwp&orderby=date&order=desc",
                "$base/?s=qwertyuiop987654&orderby=date&order=desc",
                "$base/page/2/?s=zzqxjvkwp&orderby=date&order=desc",
                "$base/page/9999/?s=girl&orderby=date&order=desc",
            ),
            context.requests,
        )
    }

    @Test
    fun `legacy article template is parsed for sorted listings`() = runBlocking {
        val (parser, context) = parser()
        val legacyOrders = listOf(
            SortOrder.NEWEST_ASC,
            SortOrder.UPDATED,
            SortOrder.UPDATED_ASC,
            SortOrder.ADDED,
            SortOrder.ADDED_ASC,
            SortOrder.ALPHABETICAL,
            SortOrder.ALPHABETICAL_DESC,
            SortOrder.POPULARITY,
            SortOrder.POPULARITY_ASC,
        )
        for (order in legacyOrders) {
            val items = parser.getListPage(1, order, ContentListFilter.EMPTY)
            assertEquals(listOf("Sorted Video One", "Sorted Video Two"), items.map { it.title }, "Fyptt test: $order")
            val first = items.first()
            assertEquals("/20001/sorted-video-one/", first.url, "Fyptt test: $order")
            assertEquals("$base/20001/sorted-video-one/", first.publicUrl, "Fyptt test: $order")
            assertEquals("https://fyptt.to/wp-content/uploads/2026/01/sorted-one.jpg", first.coverUrl)
            assertEquals(parser.generateUid("id:20001"), first.id)
        }
        assertEquals(homeUrl, parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).size)

        val before = context.requests.size
        assertEquals(2, parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY).size)
        assertEquals("$base/page/2/?orderby=modified&order=desc", context.requests.last())
        assertTrue(context.requests.drop(before).isNotEmpty())

        assertTrue(parser.getListPage(9999, SortOrder.NEWEST_ASC, ContentListFilter.EMPTY).isEmpty())
        assertEquals("$base/page/9999/?orderby=date&order=asc", context.requests.last())
    }

    @Test
    fun `filter options parse navigation categories only and are cached`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        val expected = linkedMapOf(
            "cat:tiktok-nudes" to "Nudes",
            "cat:tiktok-porn" to "TikTok",
            "cat:tiktok-boobs" to "Boobs",
            "cat:instagram-porn" to "Instagram",
            "cat:tiktok-sex" to "Sex",
            "cat:nsfw-tiktok" to "NSFW",
            "cat:tiktok-xxx" to "XXX",
            "cat:tiktok-ass" to "Ass",
            "cat:tiktok-pussy" to "Pussy",
            "cat:tiktok-live" to "Live",
            "cat:sexy-tiktok" to "Sexy",
            "cat:tiktok-thots" to "Thots",
        )
        assertEquals(12, options.availableTags.size)
        assertEquals(expected, options.availableTags.associate { it.key to it.title })
        assertTrue(options.availableTags.all { it.source == ContentParserSource.FYPTT })
        assertTrue(options.availableTags.all { it.key.startsWith("cat:") })
        assertFalse(
            options.availableTags.any {
                it.key.contains("example") ||
                    it.key == "cat:" ||
                    it.key in setOf("cat:contact-us", "cat:privacy-policy", "cat:dmca")
            },
        )
        val group = options.tagGroups.single()
        assertEquals("Categories", group.title)
        assertTrue(group.isExclusive)
        assertEquals(options.availableTags, group.tags)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())

        parser.getFilterOptions()
        parser.getFilterOptions()
        assertEquals(1, context.requests.count { it == homeUrl })
    }

    @Test
    fun `filter options fail when navigation has no categories`() {
        val (parser, context) = parser(extra = mapOf(homeUrl to "fyptt/not_found.html"))
        val error = assertThrows<ParseException> {
            runBlocking { parser.getFilterOptions() }
        }
        assertEquals(homeUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("Fyptt"))
        assertEquals(listOf(homeUrl), context.requests)
    }

    @Test
    fun `details parse metadata tags chapter and route tag back to list`() = runBlocking {
        val (parser, context) = parser()
        val listed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val before = context.requests.size
        val details = parser.getDetails(listed)

        assertEquals(listOf(detailUrl), context.requests.drop(before))
        assertEquals("Sample Video One", details.title)
        assertEquals(detailPath, details.url)
        assertEquals(detailUrl, details.publicUrl)
        assertEquals(listed.id, details.id)
        assertEquals("https://fyptt.to/wp-content/uploads/2026/01/sample-one.webp", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals("Sample description & notes for offline tests.", details.description)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentParserSource.FYPTT, details.source)
        assertTrue(details.authors.isEmpty())
        assertNull(details.state)

        val tag = details.tags.single()
        assertEquals("cat:tiktok-nudes", tag.key)
        assertEquals("Nudes", tag.title)
        assertEquals(ContentParserSource.FYPTT, tag.source)
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.contains(tag), "Fyptt test: detail tag must match filter options")

        val chapter = details.chapters?.single()
            ?: throw AssertionError("Fyptt test: expected exactly one chapter")
        assertEquals(parser.generateUid("$detailPath|video"), chapter.id)
        assertEquals("Watch", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(detailPath, chapter.url)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.FYPTT, chapter.source)
        assertEquals(
            OffsetDateTime.parse("2026-12-15T08:16:09+00:00").toInstant().toEpochMilli(),
            chapter.uploadDate,
        )

        val tagBefore = context.requests.size
        val byTag = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        assertEquals(2, byTag.size)
        assertEquals(listOf("$base/tiktok-nudes/"), context.requests.drop(tagBefore))
    }

    @Test
    fun `details normalize urls and reject invalid urls without requests`() = runBlocking {
        val (parser, context) = parser()
        val fullUrlDetails = parser.getDetails(
            stubContent(parser, url = "$base$detailPath?utm_source=test", publicUrl = detailUrl),
        )
        assertEquals(detailPath, fullUrlDetails.url)
        assertEquals(1, context.requests.count { it == detailUrl })

        val fallbackUrlDetails = parser.getDetails(
            stubContent(parser, url = "", publicUrl = detailUrl),
        )
        assertEquals(detailPath, fallbackUrlDetails.url)
        assertEquals(2, context.requests.count { it == detailUrl })

        val noTrailingSlash = parser.getDetails(stubContent(parser, url = "/12345/sample-video-one"))
        assertEquals(detailPath, noTrailingSlash.url)
        assertEquals(3, context.requests.count { it == detailUrl })

        val (invalidParser, invalidContext) = parser()
        val invalidStubs = listOf(
            stubContent(invalidParser, url = "not-a-url", publicUrl = detailUrl),
            stubContent(invalidParser, url = "/abc/", publicUrl = detailUrl),
            stubContent(invalidParser, url = "/123/slug/extra/", publicUrl = detailUrl),
            stubContent(invalidParser, url = "", publicUrl = "$base/not-found"),
        )
        for (stub in invalidStubs) {
            assertThrows<ParseException>("Fyptt test: invalid detail url '${stub.url}'") {
                runBlocking { invalidParser.getDetails(stub) }
            }
        }
        assertTrue(invalidContext.requests.isEmpty(), "Fyptt test: invalid detail urls must not request")
    }

    @Test
    fun `unknown detail returns not found`() {
        val (parser, context) = parser()
        assertThrows<NotFoundException> {
            runBlocking { parser.getDetails(stubContent(parser, url = "/99999/missing/")) }
        }
        assertEquals(listOf("$base/99999/missing/"), context.requests)
    }

    @Test
    fun `detail title falls back to og title then stub title and errors when missing`() = runBlocking {
        val h1 = "<h1 class=\"fl-heading\"><span class=\"fl-heading-text\">Sample Video One</span></h1>"
        val ogTitle = "<meta property=\"og:title\" content=\"Sample Video One - FYPTT\">"
        val withoutH1 = { body: String -> body.replace(h1, "") }
        val withoutTitleMeta = { body: String -> withoutH1(body).replace(ogTitle, "") }

        val (ogParser, _) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == detailUrl) withoutH1(body) else body
            },
        )
        val ogDetails = ogParser.getDetails(stubContent(ogParser, title = "Stub Title"))
        assertEquals("Sample Video One", ogDetails.title)

        val (stubParser, _) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == detailUrl) withoutTitleMeta(body) else body
            },
        )
        val stubDetails = stubParser.getDetails(stubContent(stubParser, title = "Stub Title"))
        assertEquals("Stub Title", stubDetails.title)

        val (missingParser, missingContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == detailUrl) withoutTitleMeta(body) else body
            },
        )
        val error = assertThrows<ParseException> {
            runBlocking {
                missingParser.getDetails(stubContent(missingParser, title = "   "))
            }
        }
        assertEquals(detailUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("Fyptt"))
        assertEquals(listOf(detailUrl), missingContext.requests)
    }

    @Test
    fun `pages parse embed mp4 with headers and refetch signed token each time`() = runBlocking {
        val (parser, context) = parser()
        val chapter = stubChapter(parser)
        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(parser.generateUid("$detailPath|media"), page.id)
        assertMediaUrl(page.url, "stream.fyptt.to", "/testfile.mp4", "TEST_TOKEN")
        assertTrue(page.url.contains("expires=1700000000"))
        assertNull(page.preview)
        assertEquals(ContentParserSource.FYPTT, page.source)
        assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
        assertEquals("https://fyptt.to/", page.headers?.get("Referer"))
        assertEquals(listOf(detailUrl, embedUrl), context.requests)

        var embedCalls = 0
        val (refreshParser, refreshContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == embedUrl) {
                    embedCalls++
                    if (embedCalls >= 2) body.replace("TEST_TOKEN", "TEST_TOKEN_REFRESHED") else body
                } else {
                    body
                }
            },
        )
        val refreshChapter = stubChapter(refreshParser)
        val first = refreshParser.getPages(refreshChapter).single()
        val second = refreshParser.getPages(refreshChapter).single()
        assertMediaUrl(first.url, "stream.fyptt.to", "/testfile.mp4", "TEST_TOKEN")
        assertMediaUrl(second.url, "stream.fyptt.to", "/testfile.mp4", "TEST_TOKEN_REFRESHED")
        assertFalse(first.url == second.url, "Fyptt test: media token must be refreshed")
        assertEquals(listOf(detailUrl, embedUrl, detailUrl, embedUrl), refreshContext.requests)
    }

    @Test
    fun `pages reject missing iframes invalid paths and invalid chapter urls`() = runBlocking {
        val noIframePath = "/12346/sample-video-two/"
        val noIframeUrl = "$base$noIframePath"
        val (noIframe, noIframeContext) = parser(extra = mapOf(noIframeUrl to "fyptt/detail_no_iframe.html"))
        val noIframeError = assertThrows<ParseException> {
            runBlocking { noIframe.getPages(stubChapter(noIframe, url = noIframePath)) }
        }
        assertEquals(noIframeUrl, noIframeError.url)
        assertTrue(noIframeError.shortMessage.orEmpty().contains("Fyptt"))
        assertEquals(listOf(noIframeUrl), noIframeContext.requests)

        val (badPath, badPathContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == detailUrl) {
                    body.replace("/fypttstr.php", "/other.php")
                } else {
                    body
                }
            },
        )
        val badPathError = assertThrows<ParseException> {
            runBlocking { badPath.getPages(stubChapter(badPath)) }
        }
        assertEquals(detailUrl, badPathError.url)
        assertEquals(listOf(detailUrl), badPathContext.requests)

        val (invalidParser, invalidContext) = parser()
        for (badUrl in listOf("not-a-url", "/abc/", "/123/slug/extra/", "")) {
            assertThrows<ParseException>("Fyptt test: invalid chapter url '$badUrl'") {
                runBlocking { invalidParser.getPages(stubChapter(invalidParser, url = badUrl)) }
            }
        }
        assertTrue(invalidContext.requests.isEmpty(), "Fyptt test: invalid chapter urls must not request")
    }

    @Test
    fun `pages reject empty and invalid media sources without leaking media urls`() = runBlocking {
        val cases = mapOf("empty" to "fyptt/embed_empty.html", "invalid" to "fyptt/embed_invalid.html")
        for ((fileId, fixture) in cases) {
            val embed = "$base/fypttstr.php?fileid=$fileId&mainurl=12345"
            val (parser, context) = parser(
                extra = mapOf(embed to fixture),
                transformBody = { request, body ->
                    if (request.url.toString() == detailUrl) {
                        body.replace("fileid=testfile", "fileid=$fileId")
                    } else {
                        body
                    }
                },
            )
            val error = assertThrows<ParseException>("Fyptt test: embed $fixture") {
                runBlocking { parser.getPages(stubChapter(parser)) }
            }
            assertEquals(embed, error.url)
            assertTrue(error.shortMessage.orEmpty().contains("Fyptt"))
            assertFalse(error.message.orEmpty().contains("token="), "Fyptt test: media token leaked")
            assertEquals(listOf(detailUrl, embed), context.requests)
        }
    }

    @Test
    fun `pages support hls embed iframe path and m3u8 source`() = runBlocking {
        val hlsEmbed = "$base/fypttjwstrhls.php?fileid=testfile&mainurl=12345"
        val (parser, context) = parser(
            extra = mapOf(hlsEmbed to "fyptt/embed_hls.html"),
            transformBody = { request, body ->
                if (request.url.toString() == detailUrl) {
                    body.replace("/fypttstr.php", "/fypttjwstrhls.php")
                } else {
                    body
                }
            },
        )
        val page = parser.getPages(stubChapter(parser)).single()
        assertMediaUrl(page.url, "stream.fyptt.to", "/hls/testfile.m3u8", "TEST_HLS_TOKEN")
        assertEquals(listOf(detailUrl, hlsEmbed), context.requests)
    }

    @Test
    fun `pages propagate not found for detail and embed pages`() {
        val (missingDetail, missingDetailContext) = parser()
        assertThrows<NotFoundException> {
            runBlocking {
                missingDetail.getPages(stubChapter(missingDetail, url = "/99999/missing/"))
            }
        }
        assertEquals(listOf("$base/99999/missing/"), missingDetailContext.requests)

        val (missingEmbed, missingEmbedContext) = parser(
            extra = mapOf(embedUrl to "fyptt/not_found.html"),
            codes = mapOf(embedUrl to 404),
        )
        assertThrows<NotFoundException> {
            runBlocking { missingEmbed.getPages(stubChapter(missingEmbed)) }
        }
        assertEquals(listOf(detailUrl, embedUrl), missingEmbedContext.requests)
    }
}
