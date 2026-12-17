package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

class PornhubShortiesTest {

    private val base = "https://www.pornhub.com"

    private fun fixtures(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val fixtures = linkedMapOf(
            "$base/shorties" to "pornhubshorties/home_straight.html",
            "$base/shorties/get?seed=111222333&offset=10&token=fixture-token-straight&orientation=straight" to
                "pornhubshorties/page2.json",
            "$base/shorties/get?seed=111222333&offset=20&token=fixture-token-straight&orientation=straight" to
                "pornhubshorties/page3.json",
            "$base/gay/shorties" to "pornhubshorties/home_gay.html",
            "$base/shorties/get?seed=444555666&offset=10&token=fixture-token-gay&orientation=gay" to
                "pornhubshorties/gay_page2.json",
            "$base/shorties/aa11bb22cc33d" to "pornhubshorties/detail_aa11bb22cc33d.html",
        )
        fixtures.putAll(extra)
        return fixtures
    }

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<PornhubShorties, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(
            fixtures = fixtures(extra),
            responseCodes = responseCodes,
            transformBody = transformBody,
        )
        return PornhubShorties(context) to context
    }

    private fun chapter(url: String, parser: PornhubShorties): ContentChapter = ContentChapter(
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

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()
        assertEquals(SortOrder.RELEVANCE, parser.defaultSortOrder)
        assertEquals(setOf(SortOrder.RELEVANCE), parser.availableSortOrders)
        assertEquals(listOf("www.pornhub.com", "cn.pornhub.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP })
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        assertNotNull(parser.getRequestHeaders()["Accept-Language"])
        val caps = parser.filterCapabilities
        assertFalse(caps.isSearchSupported)
        assertFalse(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isOriginalLocaleSupported)
        assertFalse(caps.isAuthorSearchSupported)
    }

    @Test
    fun `filter options expose bounded orientation tags only`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        assertTrue(context.requests.isEmpty())
        assertEquals(setOf("straight", "gay"), options.availableTags.map { it.key }.toSet())
        assertEquals(setOf("Straight", "Gay"), options.availableTags.map { it.title }.toSet())
        assertTrue(options.availableTags.size <= 120)
        val group = options.tagGroups.single()
        assertEquals("Orientation", group.title)
        assertTrue(group.isExclusive)
        assertEquals(options.availableTags, group.tags)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
    }

    @Test
    fun `invalid multiple and excluded tags throw ParseException`() {
        val (parser, context) = parser()
        val bad = ContentTag("Bad", "bad-key", parser.source)
        val straight = ContentTag("Straight", "straight", parser.source)
        val gay = ContentTag("Gay", "gay", parser.source)
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(bad)))
            }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(straight, gay)))
            }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tagsExclude = setOf(gay)))
            }
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `search is disabled and never hits the network`() = runBlocking {
        val (parser, context) = parser()
        assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "qwertyuiop987654")).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "   ")).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `first page parses JSON_SHORTIES and mints stable ids`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(listOf("$base/shorties"), context.requests)
        assertEquals(
            listOf(
                "Fixture Shortie One",
                "Fixture Shortie Two",
                "Fixture Shortie Three",
                "Fixture Shortie Four",
                "Fixture Shortie Five",
            ),
            items.map { it.title },
        )
        val first = items.first()
        val firstVkey = "aa11bb22cc33d"
        assertEquals("/shorties/$firstVkey", first.url)
        assertEquals("$base/shorties/$firstVkey", first.publicUrl)
        assertEquals(parser.generateUid(firstVkey), first.id)
        assertEquals("https://cdn.example.test/shorties/one-large.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(setOf("Fixture Uploader One"), first.authors)
        assertEquals("Fixture shortie one description.", first.description)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(parser.source, first.source)
        assertTrue(items.none { it.title == "Skipped Blank Cover" })
    }

    @Test
    fun `second and third pages follow session cursor without overlap`() = runBlocking {
        val (parser, context) = parser()
        val page1 = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        val page2 = parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(
            listOf(
                "$base/shorties",
                "$base/shorties/get?seed=111222333&offset=10&token=fixture-token-straight&orientation=straight",
            ),
            context.requests,
        )
        assertEquals(5, page2.size)
        assertEquals("Fixture Page Two One", page2.first().title)
        assertTrue(page1.map { it.url }.toSet().intersect(page2.map { it.url }.toSet()).isEmpty())

        val page3 = parser.getListPage(3, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(
            "$base/shorties/get?seed=111222333&offset=20&token=fixture-token-straight&orientation=straight",
            context.requests.last(),
        )
        assertEquals(5, page3.size)
        assertEquals("Fixture Page Three One", page3.first().title)
        assertTrue(page2.map { it.url }.toSet().intersect(page3.map { it.url }.toSet()).isEmpty())

        // 首页必须重新抓取并重置游标，随后的第 2 页从 offset=10 开始。
        val refreshed = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(5, refreshed.size)
        assertEquals(2, context.requests.count { it == "$base/shorties" })
        val page2Again = parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(5, page2Again.size)
        assertEquals(
            2,
            context.requests.count {
                it.endsWith("offset=10&token=fixture-token-straight&orientation=straight")
            },
        )
    }

    @Test
    fun `cold instance page two initializes from landing before advancing`() = runBlocking {
        val (parser, context) = parser()
        val page2 = parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals("Fixture Page Two One", page2.first().title)
        assertEquals(
            listOf(
                "$base/shorties",
                "$base/shorties/get?seed=111222333&offset=10&token=fixture-token-straight&orientation=straight",
            ),
            context.requests,
        )
    }

    @Test
    fun `out of range pages return empty without requests`() = runBlocking {
        val (parser, context) = parser()
        assertTrue(parser.getListPage(0, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(-3, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(100_000, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `exhausted feed stops issuing requests`() = runBlocking {
        val (parser, context) = parser(
            transformBody = { request, body ->
                if (request.url.encodedPath == "/shorties/get") {
                    body.replace("\"isEmpty\": false", "\"isEmpty\": true")
                } else {
                    body
                }
            },
        )
        parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertTrue(parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        val requestCount = context.requests.size
        assertTrue(parser.getListPage(3, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        assertEquals(requestCount, context.requests.size)
    }

    @Test
    fun `orientation filter routes gay feed and sends session headers`() = runBlocking {
        val seenRequests = mutableListOf<Request>()
        val (parser, context) = parser(
            transformBody = { request, body ->
                seenRequests += request
                body
            },
        )
        val gayTag = parser.getFilterOptions().availableTags.first { it.key == "gay" }
        val filter = ContentListFilter(tags = setOf(gayTag))
        val page1 = parser.getListPage(1, SortOrder.RELEVANCE, filter)
        assertEquals("Fixture Gay Shortie One", page1.first().title)
        assertEquals(listOf("$base/gay/shorties"), context.requests)
        val page2 = parser.getListPage(2, SortOrder.RELEVANCE, filter)
        assertEquals(2, page2.size)
        assertEquals(
            "$base/shorties/get?seed=444555666&offset=10&token=fixture-token-gay&orientation=gay",
            context.requests.last(),
        )
        val landing = seenRequests.first { it.url.encodedPath == "/gay/shorties" }
        assertEquals(UserAgents.CHROME_DESKTOP, landing.header("User-Agent"))
        assertNotNull(landing.header("Accept-Language"))
        val api = seenRequests.first { it.url.encodedPath == "/shorties/get" }
        assertEquals("fixture-token-gay", api.header("X-Request-Token"))
        assertEquals("$base/gay/shorties", api.header("Referer"))
        assertEquals("XMLHttpRequest", api.header("X-Requested-With"))
        assertTrue(api.header("Accept").orEmpty().startsWith("application/json"))
        assertEquals(UserAgents.CHROME_DESKTOP, api.header("User-Agent"))
    }

    @Test
    fun `switching orientation restarts from that orientation landing`() = runBlocking {
        val (parser, context) = parser()
        parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        val gayTag = parser.getFilterOptions().availableTags.first { it.key == "gay" }
        val page2 = parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(gayTag)))
        assertEquals("Fixture Gay Page Two One", page2.first().title)
        assertEquals(
            listOf(
                "$base/shorties",
                "$base/gay/shorties",
                "$base/shorties/get?seed=444555666&offset=10&token=fixture-token-gay&orientation=gay",
            ),
            context.requests,
        )
    }

    @Test
    fun `details expose uploader description and single chapter`() = runBlocking {
        val (parser, context) = parser()
        val item = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(item)
        assertEquals("Fixture Shortie One", details.title)
        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertEquals("$base/shorties/aa11bb22cc33d", details.publicUrl)
        assertEquals("https://cdn.example.test/shorties/one-large.jpg", details.coverUrl)
        assertEquals(setOf("Fixture Uploader One"), details.authors)
        assertEquals("Fixture shortie one description.", details.description)
        assertEquals(ContentRating.ADULT, details.contentRating)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(item.url, chapter.url)
        assertEquals(parser.source, chapter.source)
        assertEquals("$base/shorties/aa11bb22cc33d", context.requests.last())
    }

    @Test
    fun `pages fetch fresh signed HLS urls with referer and user agent`() = runBlocking {
        var detailHits = 0
        val (parser, context) = parser(
            transformBody = { request, body ->
                if (request.url.encodedPath == "/shorties/aa11bb22cc33d") {
                    detailHits += 1
                    body.replace("sig=fixture-b", "sig=fresh-$detailHits")
                } else {
                    body
                }
            },
        )
        val chapter = chapter("/shorties/aa11bb22cc33d", parser)
        val pages = parser.getPages(chapter)
        assertEquals(2, pages.size)
        assertTrue(pages[0].url.endsWith("/1080/hls.m3u8?sig=fresh-1"))
        assertTrue(pages[1].url.endsWith("/720/hls.m3u8?sig=fixture-a"))
        assertEquals(pages.size, pages.map { it.id }.toSet().size)
        assertEquals(parser.generateUid("aa11bb22cc33d|hls|1080"), pages[0].id)
        assertEquals(parser.generateUid("aa11bb22cc33d|hls|720"), pages[1].id)
        assertTrue(pages.none { it.url.contains(".mp4") || it.url.contains("insecure") })
        for (page in pages) {
            assertEquals("$base/shorties/aa11bb22cc33d", page.headers?.get("Referer"))
            assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
            assertEquals("https://cdn.example.test/shorties/one-large.jpg", page.preview)
            assertEquals(parser.source, page.source)
        }
        assertEquals(1, detailHits)
        assertEquals(1, context.requests.count { it == "$base/shorties/aa11bb22cc33d" })

        val freshPages = parser.getPages(chapter)
        assertEquals(2, detailHits)
        assertEquals(2, context.requests.count { it == "$base/shorties/aa11bb22cc33d" })
        assertTrue(freshPages[0].url.endsWith("/1080/hls.m3u8?sig=fresh-2"))
    }

    @Test
    fun `invalid chapter urls fail with context before network`() {
        val (parser, context) = parser()
        for (url in listOf("/shorties", "/shorties/BAD!", "/shorties/abc")) {
            val chapter = chapter(url, parser)
            assertThrows(ParseException::class.java) {
                runBlocking { parser.getPages(chapter) }
            }
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `missing detail data target or HLS streams fail clearly`() {
        val (parser, _) = parser(
            extra = mapOf(
                "$base/shorties/missingjson1" to "pornhubshorties/detail_no_json.html",
                "$base/shorties/zz99yy88xx77w" to "pornhubshorties/detail_aa11bb22cc33d.html",
                "$base/shorties/nohls12345abc" to "pornhubshorties/detail_no_hls.html",
            ),
        )
        val item = Content(
            id = 1L,
            title = "Fixture",
            altTitles = emptySet(),
            url = "/shorties/aa11bb22cc33d",
            publicUrl = "$base/shorties/aa11bb22cc33d",
            rating = 0f,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = parser.source,
        )
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(item.copy(url = "/shorties/missingjson1")) }
        }
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter("/shorties/missingjson1", parser)) }
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(item.copy(url = "/shorties/zz99yy88xx77w")) }
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getPages(chapter("/shorties/zz99yy88xx77w", parser)) }
        }
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter("/shorties/nohls12345abc", parser)) }
        }
    }

    @Test
    fun `HTTP errors are not swallowed`() {
        val (rateLimited, _) = parser(
            responseCodes = mapOf("$base/shorties" to 403),
        )
        assertThrows(HttpStatusException::class.java) {
            runBlocking { rateLimited.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        }
        val (notFound, _) = parser(
            extra = mapOf("$base/shorties/aaaaa11111" to "pornhubshorties/detail_no_json.html"),
            responseCodes = mapOf("$base/shorties/aaaaa11111" to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { notFound.getPages(chapter("/shorties/aaaaa11111", notFound)) }
        }
    }

    @Test
    fun `JSON_SHORTIES scanner is iterative and handles strings braces and escapes`() {
        val (parser, _) = parser()
        val html = """
            if (typeof JSON_SHORTIES !== 'undefined') {}
            JSON_SHORTIES = insertAfterNthPosition([
                {"videoTitle": "a \" ] b [ c", "nested": [[1, 2], [3]]}
            ]);
        """.trimIndent()
        val array = parser.extractShortiesArray(html, base)
        assertEquals(1, array.length())
        assertEquals("a \" ] b [ c", array.getJSONObject(0).getString("videoTitle"))
        assertEquals(2, array.getJSONObject(0).getJSONArray("nested").length())

        assertThrows(ParseException::class.java) {
            parser.extractShortiesArray(
                "JSON_SHORTIES = insertAfterNthPosition([\"" + "a".repeat(200_000),
                base,
            )
        }
        assertThrows(ParseException::class.java) {
            parser.extractShortiesArray("JSON_SHORTIES = notAnArray; JSON_SHORTIES = [1];", base)
        }
        assertThrows(ParseException::class.java) {
            parser.extractShortiesArray("<html>no data</html>", base)
        }
        assertThrows(ParseException::class.java) {
            parser.extractShortiesArray("JSON_SHORTIES = [{\"vkey\": }];", base)
        }
        val simple = "JSON_SHORTIES = [{\"vkey\": \"abcde\"}];"
        assertEquals(1, parser.extractShortiesArray(simple, base).length())
    }
}
