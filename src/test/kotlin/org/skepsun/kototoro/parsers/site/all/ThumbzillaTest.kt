package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.time.OffsetDateTime

class ThumbzillaTest {

    private val base = "https://www.thumbzilla.com"
    private val detailPath = "/watch/213989851/"

    private fun parser(
        fixtures: Map<String, String>,
        codes: Map<String, Int> = emptyMap(),
        types: Map<String, String> = emptyMap(),
    ): Pair<Thumbzilla, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = codes,
            responseTypes = types,
        )
        return Thumbzilla(context) to context
    }

    private fun filter(query: String? = null, vararg tags: ContentTag) =
        ContentListFilter(query = query, tags = tags.toSet())

    private fun category(key: String, parser: Thumbzilla) = ContentTag("Category", key, parser.source)

    private fun chapter(parser: Thumbzilla, videoId: String = "213989851") = ContentChapter(
        id = 1L,
        title = "Watch",
        number = 1f,
        volume = 0,
        url = "/watch/$videoId/",
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = parser.source,
    )

    private fun sampleContent(parser: Thumbzilla, url: String = detailPath): Content = Content(
        id = parser.generateUid("213989851"),
        title = "fallback",
        altTitles = emptySet(),
        url = url,
        publicUrl = "$base$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = parser.source,
    )

    @Test
    fun `metadata capabilities config and headers match site`() {
        val (parser, _) = parser(emptyMap())
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(
            setOf(SortOrder.RELEVANCE, SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RATING),
            parser.availableSortOrders,
        )
        assertEquals(listOf("www.thumbzilla.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent })
        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("$base/", headers["Referer"])
        assertEquals("en-US,en;q=0.9", headers["Accept-Language"])
        assertTrue(headers["Accept"]?.contains("text/html") == true)
        assertEquals(ContentType.HENTAI_VIDEO, parser.source.contentType)

        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertFalse(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isOriginalLocaleSupported)
        assertFalse(caps.isAuthorSearchSupported)
    }

    @Test
    fun `buildListUrl covers browse search category tag and paging`() {
        val (parser, _) = parser(emptyMap())
        val cat = category("cat:anal", parser)
        val tag = category("tag:panties", parser)
        fun url(page: Int = 1, order: SortOrder = SortOrder.RELEVANCE, f: ContentListFilter = ContentListFilter.EMPTY) =
            parser.buildListUrl(page, order, f)

        assertEquals("$base/most_viewed/", url())
        assertEquals("$base/most_viewed/", url(order = SortOrder.POPULARITY))
        assertEquals("$base/browse/time/", url(order = SortOrder.NEWEST))
        assertEquals("$base/top_rated/", url(order = SortOrder.RATING))
        assertEquals("$base/most_viewed/?page=2", url(page = 2, order = SortOrder.POPULARITY))
        assertEquals("$base/top_rated/?page=3", url(page = 3, order = SortOrder.RATING))

        assertEquals("$base/search/?query=cat+fight", url(f = filter("cat fight")))
        assertEquals("$base/search/?query=panties", url(order = SortOrder.RELEVANCE, f = filter("panties")))
        assertEquals("$base/search/views/?query=panties", url(order = SortOrder.POPULARITY, f = filter("panties")))
        assertEquals("$base/search/rating/?query=panties", url(order = SortOrder.RATING, f = filter("panties")))
        assertEquals("$base/search/date/?query=panties", url(order = SortOrder.NEWEST, f = filter("panties")))
        assertEquals(
            "$base/search/?query=cat+fight&page=2",
            url(page = 2, order = SortOrder.RELEVANCE, f = filter("cat fight")),
        )
        assertEquals("$base/most_viewed/", url(f = filter("   ")))

        assertEquals("$base/category/anal/", url(f = filter(null, cat)))
        assertEquals("$base/category/anal/views/", url(order = SortOrder.POPULARITY, f = filter(null, cat)))
        assertEquals("$base/category/anal/rating/", url(order = SortOrder.RATING, f = filter(null, cat)))
        assertEquals("$base/category/anal/time/", url(order = SortOrder.NEWEST, f = filter(null, cat)))
        assertEquals("$base/category/anal/time/?page=2", url(2, SortOrder.NEWEST, filter(null, cat)))

        assertEquals("$base/porntags/panties/", url(f = filter(null, tag)))
        assertEquals("$base/porntags/panties/views/", url(order = SortOrder.POPULARITY, f = filter(null, tag)))
        assertEquals("$base/porntags/panties/rating/", url(order = SortOrder.RATING, f = filter(null, tag)))
        assertEquals("$base/porntags/panties/time/", url(order = SortOrder.NEWEST, f = filter(null, tag)))
        assertEquals("$base/porntags/panties/views/?page=2", url(2, SortOrder.POPULARITY, filter(null, tag)))
    }

    @Test
    fun `invalid tag filters throw ParseException`() {
        val (parser, _) = parser(emptyMap())
        val cat = category("cat:anal", parser)
        val invalidKeys = listOf(
            "q:foo", "/evil?c=1", "cat:", "tag:", "cat:Upper", "cat:has space", "cat:bad/slug", "tag:../x",
        )
        for (key in invalidKeys) {
            assertThrows(ParseException::class.java) {
                parser.buildListUrl(1, SortOrder.RELEVANCE, filter(null, category(key, parser)))
            }
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.RELEVANCE,
                ContentListFilter(tagsExclude = setOf(cat)),
            )
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.RELEVANCE,
                filter(null, cat, category("cat:teens", parser)),
            )
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.RELEVANCE, filter("panties", cat))
        }
    }

    @Test
    fun `browse list parses only videoListing cards and dedupes`() = runBlocking {
        val (parser, ctx) = parser(mapOf("$base/most_viewed/" to "thumbzilla/list_browse.html"))
        val items = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf("$base/most_viewed/"), ctx.requests)
        assertEquals(
            listOf("Sample Video One", "Sample Video Two", "Aria Only Title"),
            items.map { it.title },
        )
        assertTrue(items.none { it.title.contains("Recommended") || it.title.contains("Duplicate") })

        val first = items[0]
        assertEquals("/watch/213989851/", first.url)
        assertEquals("$base/watch/213989851/", first.publicUrl)
        assertEquals(parser.generateUid("213989851"), first.id)
        assertEquals("https://pix-cdn77.ypncdn.com/thumb1.jpg?w=320&h=180", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals("时长: 25:19", first.description)
        assertEquals(setOf("comatozze"), first.authors)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(parser.source, first.source)
        assertNull(first.chapters)
        assertTrue(first.tags.isEmpty())

        val second = items[1]
        assertEquals("https://pix-cdn77.ypncdn.com/thumb2.jpg", second.coverUrl)
        assertEquals("时长: 07:12", second.description)
        assertEquals(setOf("Niks Indian"), second.authors)

        val third = items[2]
        assertEquals("https://cdn.example/thumb3.jpg", third.coverUrl)
        assertNull(third.description)
        assertTrue(third.authors.isEmpty())
    }

    @Test
    fun `category list uses recommendedCategoryVideoListing and ignores recommendations`() = runBlocking {
        val url = "$base/category/anal/views/"
        val (parser, _) = parser(mapOf(url to "thumbzilla/list_category.html"))
        val items = parser.getListPage(1, SortOrder.POPULARITY, filter(null, category("cat:anal", parser)))
        assertEquals(listOf("Category Video One", "Category Video Two"), items.map { it.title })
        assertEquals(setOf("alice"), items[0].authors)
        assertEquals(setOf("bob"), items[1].authors)
        assertTrue(items.none { it.title.contains("Recommended") })
    }

    @Test
    fun `tag list uses searchResults container`() = runBlocking {
        val url = "$base/porntags/panties/"
        val (parser, _) = parser(mapOf(url to "thumbzilla/list_tag.html"))
        val items = parser.getListPage(1, SortOrder.RELEVANCE, filter(null, category("tag:panties", parser)))
        assertEquals(listOf("Tag Video One", "Tag Video Two"), items.map { it.title })
        assertTrue(items.none { it.title.contains("Recommended") })
    }

    @Test
    fun `search uses query parameter path and searchResults container`() = runBlocking {
        val url = "$base/search/?query=panties"
        val (parser, ctx) = parser(mapOf(url to "thumbzilla/search_panties.html"))
        val items = parser.getListPage(1, SortOrder.RELEVANCE, filter("panties"))
        assertEquals(listOf(url), ctx.requests)
        assertEquals(
            listOf("Panties Sample A", "Panties Sample B", "Panties Sample C"),
            items.map { it.title },
        )
        assertTrue(items.none { it.title.contains("Recommended") })
        assertEquals(setOf("creator"), items[0].authors)
    }

    @Test
    fun `empty search container returns empty without falling back to recommendations`() = runBlocking {
        val url = "$base/search/?query=none"
        val (parser, _) = parser(mapOf(url to "thumbzilla/search_empty_container.html"))
        assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, filter("none")).isEmpty())
    }

    @Test
    fun `junk queries and 200 not-found pages return empty list despite recommendation cards`() = runBlocking {
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val url = "$base/search/?query=$query"
            val (p404, _) = parser(
                mapOf(url to "thumbzilla/empty_404.html"),
                mapOf(url to 404),
            )
            assertTrue(p404.getListPage(1, SortOrder.RELEVANCE, filter(query)).isEmpty(), query)
            val (p200, _) = parser(mapOf(url to "thumbzilla/empty_404.html"))
            assertTrue(p200.getListPage(1, SortOrder.RELEVANCE, filter(query)).isEmpty(), query)
        }
    }

    @Test
    fun `out of range pages are empty while first page 404 throws NotFound`() = runBlocking {
        val browseUrl = "$base/most_viewed/"
        val page2Url = "$base/top_rated/?page=2"
        val page99999Url = "$base/most_viewed/?page=99999"
        val (browse404, _) = parser(
            mapOf(browseUrl to "thumbzilla/empty_404.html"),
            mapOf(browseUrl to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { browse404.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        val (page2, _) = parser(
            mapOf(page2Url to "thumbzilla/empty_404.html"),
            mapOf(page2Url to 404),
        )
        assertTrue(page2.getListPage(2, SortOrder.RATING, ContentListFilter.EMPTY).isEmpty())
        val (page99999, _) = parser(
            mapOf(page99999Url to "thumbzilla/empty_404.html"),
            mapOf(page99999Url to 404),
        )
        assertTrue(page99999.getListPage(99999, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        val (page0, ctx) = parser(emptyMap())
        assertTrue(page0.getListPage(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertTrue(page0.getListPage(-1, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertTrue(ctx.requests.isEmpty())
    }

    @Test
    fun `missing category and tag first pages throw NotFound`() = runBlocking {
        val categoryUrl = "$base/category/zzzqq/"
        val tagUrl = "$base/porntags/zzzqq/"
        val (catParser, _) = parser(
            mapOf(categoryUrl to "thumbzilla/empty_404.html"),
            mapOf(categoryUrl to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                catParser.getListPage(1, SortOrder.RELEVANCE, filter(null, category("cat:zzzqq", catParser)))
            }
        }
        val (tagParser, _) = parser(
            mapOf(tagUrl to "thumbzilla/empty_404.html"),
            mapOf(tagUrl to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                tagParser.getListPage(1, SortOrder.RELEVANCE, filter(null, category("tag:zzzqq", tagParser)))
            }
        }
    }

    @Test
    fun `details parse metadata tags uploader duration views date and chapter`() = runBlocking {
        val detailUrl = "$base$detailPath"
        val (parser, ctx) = parser(mapOf(detailUrl to "thumbzilla/detail_213989851.html"))
        val details = parser.getDetails(sampleContent(parser))
        assertEquals(listOf(detailUrl), ctx.requests)
        assertEquals("Sample Panties Title", details.title)
        assertEquals(detailPath, details.url)
        assertEquals(detailUrl, details.publicUrl)
        assertEquals("https://pix-cdn77.ypncdn.com/detail-cover.jpg?w=1280&h=720", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals("时长: 25:19 · 播放: 1404617", details.description)
        assertEquals(setOf("comatozze"), details.authors)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(
            listOf("cat:teens", "cat:amateur", "cat:bigass", "tag:panties", "tag:18-year-old"),
            details.tags.map { it.key },
        )
        assertEquals(
            listOf("18-25", "Amateur", "Big Ass", "panties", "18 year old"),
            details.tags.map { it.title },
        )
        assertTrue(details.tags.none { it.key.contains("header") || it.key.contains("related") })

        val chapter = requireNotNull(details.chapters).single()
        assertEquals(parser.generateUid("213989851|video"), chapter.id)
        assertEquals("Watch", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(detailPath, chapter.url)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(parser.source, chapter.source)
        assertEquals(
            OffsetDateTime.parse("2026-03-06T10:03:02+00:00").toInstant().toEpochMilli(),
            chapter.uploadDate,
        )
    }

    @Test
    fun `details reject unknown or unparseable video urls`() {
        val (parser, ctx) = parser(emptyMap())
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(sampleContent(parser, url = "/not-a-watch-page/")) }
        }
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getDetails(sampleContent(parser, url = "/watch/notnumeric/")) }
        }
        assertTrue(ctx.requests.isEmpty())
    }

    @Test
    fun `pages prefer mp4 definitions fetch media endpoint and return quality sorted pages`() = runBlocking {
        val detailUrl = "$base$detailPath"
        val mediaUrl = "$base/media/mp4/?s=testtoken"
        val (parser, ctx) = parser(
            fixtures = mapOf(
                detailUrl to "thumbzilla/detail_213989851.html",
                mediaUrl to "thumbzilla/media_mp4.json",
            ),
            types = mapOf(mediaUrl to "application/json"),
        )
        val pages = parser.getPages(chapter(parser))
        assertEquals(listOf(detailUrl, mediaUrl), ctx.requests)
        assertEquals(3, pages.size)
        assertEquals(
            listOf(
                "https://cdn.example/videos/1080.mp4?hash=ghi",
                "https://cdn.example/videos/720.mp4?hash=def",
                "https://cdn.example/videos/480.mp4?hash=abc",
            ),
            pages.map { it.url },
        )
        assertEquals(
            listOf(
                parser.generateUid("213989851|mp4|1080"),
                parser.generateUid("213989851|mp4|720"),
                parser.generateUid("213989851|mp4|480"),
            ),
            pages.map { it.id },
        )
        assertEquals(3, pages.map { it.id }.toSet().size)
        for (page in pages) {
            assertEquals("https://pix-cdn77.ypncdn.com/detail-cover.jpg?w=1280&h=720", page.preview)
            assertEquals(detailUrl, page.headers?.get("Referer"))
            assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
            assertEquals(parser.source, page.source)
        }
        assertTrue(pages.none { it.url.contains("singulartoken") || it.url.contains("m3u8") })
    }

    @Test
    fun `pages fall back to hls endpoint only when no mp4 definition exists`() = runBlocking {
        val detailUrl = "$base/watch/213989852/"
        val mediaUrl = "$base/media/hls/?s=hlstoken"
        val (parser, ctx) = parser(
            fixtures = mapOf(
                detailUrl to "thumbzilla/detail_hls_only.html",
                mediaUrl to "thumbzilla/media_hls.json",
            ),
            types = mapOf(mediaUrl to "application/json"),
        )
        val pages = parser.getPages(chapter(parser, videoId = "213989852"))
        assertEquals(listOf(detailUrl, mediaUrl), ctx.requests)
        assertEquals(
            listOf(
                "https://cdn.example/hls/720/master.m3u8?hash=2",
                "https://cdn.example/hls/480/master.m3u8?hash=1",
            ),
            pages.map { it.url },
        )
        assertEquals(
            listOf(
                parser.generateUid("213989852|hls|720"),
                parser.generateUid("213989852|hls|480"),
            ),
            pages.map { it.id },
        )
        assertTrue(pages.all { it.preview == "https://cdn.example/hls-cover.jpg" })
        assertTrue(pages.all { it.headers?.get("Referer") == detailUrl })
        assertTrue(ctx.requests.none { it.contains("/media/mp4/") })
    }

    @Test
    fun `pages fail clearly for missing empty unsupported or malformed media definitions`() = runBlocking {
        data class Case(val id: String, val fixture: String)
        val cases = listOf(
            Case("213989853", "detail_no_media.html"),
            Case("213989855", "detail_empty_media.html"),
            Case("213989854", "detail_bad_media.html"),
            Case("213989856", "detail_invalid_json_media.html"),
            Case("213989857", "detail_no_supported_media.html"),
        )
        for (case in cases) {
            val detailUrl = "$base/watch/${case.id}/"
            val (parser, ctx) = parser(mapOf(detailUrl to "thumbzilla/${case.fixture}"))
            assertThrows(ParseException::class.java) {
                runBlocking { parser.getPages(chapter(parser, videoId = case.id)) }
            }
            assertEquals(listOf(detailUrl), ctx.requests, case.fixture)
        }
    }

    @Test
    fun `pages fail clearly for malformed object or empty media responses without leaking token`() = runBlocking {
        val detailUrl = "$base$detailPath"
        val mediaUrl = "$base/media/mp4/?s=testtoken"
        for (fixture in listOf("media_mp4_bad.json", "media_mp4_object.json", "media_mp4_empty.json")) {
            val (parser, ctx) = parser(
                fixtures = mapOf(
                    detailUrl to "thumbzilla/detail_213989851.html",
                    mediaUrl to "thumbzilla/$fixture",
                ),
                types = mapOf(mediaUrl to "application/json"),
            )
            val error = assertThrows(ParseException::class.java) {
                runBlocking { parser.getPages(chapter(parser)) }
            }
            assertEquals(listOf(detailUrl, mediaUrl), ctx.requests, fixture)
            assertFalse(error.message.orEmpty().contains("testtoken"), fixture)
            assertEquals(detailUrl, error.url, fixture)
        }
    }

    @Test
    fun `extractMediaDefinitions prefers plural handles escaped strings nesting and malformed input`() {
        val (parser, _) = parser(emptyMap())
        val plural = parser.extractMediaDefinitions(
            """
            <script>
                window.page_params = {video: {mediaDefinition: [
                    {"format": "hls", "videoUrl": "https://hls/a"}
                ]}};
            </script>
            <script>
                {"mediaDefinitions":[
                    {"format":"mp4","videoUrl":"https://cdn.example/v.mp4?a=1&b=2",
                     "note":"a ] bracket [ and \"quote\" and {brace}"},
                    {"format":"hls","videoUrl":"https://hls/b"}
                ]}
            </script>
            """.trimIndent(),
        )
        assertNotNull(plural)
        assertEquals(2, plural!!.length())
        assertEquals("mp4", plural.getJSONObject(0).getString("format"))
        assertEquals("a ] bracket [ and \"quote\" and {brace}", plural.getJSONObject(0).getString("note"))

        val singular = parser.extractMediaDefinitions(
            """<script>var mediaDefinition = []; var x = {"mediaDefinition":[{"format":"hls"}]};</script>""",
        )
        assertNotNull(singular)
        assertEquals(1, singular!!.length())
        assertEquals("hls", singular.getJSONObject(0).getString("format"))

        assertNull(parser.extractMediaDefinitions("<html><body>nothing here</body></html>"))
        assertNull(
            parser.extractMediaDefinitions(
                """{"myMediaDefinitions":[1],"mediaDefinitionsExtra":[2],"mediaDefinitionReference":{"x":1}}""",
            ),
        )
        assertThrows(ParseException::class.java) {
            parser.extractMediaDefinitions("""{"mediaDefinitions":[{"format":"mp4","videoUrl":"https://x"}""")
        }
        assertThrows(ParseException::class.java) {
            parser.extractMediaDefinitions("""{"mediaDefinitions":[{"format": }]}""")
        }
        assertThrows(ParseException::class.java) {
            parser.extractMediaDefinitions("""{"mediaDefinitions":{"format":"mp4"}}""")
        }
    }

    @Test
    fun `filter options parse categories dedupe and cache`() = runBlocking {
        val url = "$base/categories/"
        val (parser, ctx) = parser(mapOf(url to "thumbzilla/categories.html"))
        val options = parser.getFilterOptions()
        assertEquals(listOf(url), ctx.requests)
        assertEquals(
            listOf(
                "cat:anal" to "Anal",
                "cat:big-ass" to "Big Ass",
                "cat:teens" to "18-25",
                "cat:amateur" to "Amateur",
            ),
            options.availableTags.map { it.key to it.title },
        )
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        val group = options.tagGroups.single()
        assertEquals("Categories", group.title)
        assertTrue(group.isExclusive)
        assertEquals(options.availableTags, group.tags)

        val second = parser.getFilterOptions()
        assertSame(options, second)
        assertEquals(1, ctx.requests.size)
    }

    @Test
    fun `filter options cap categories at 120 and fail clearly when none found`() = runBlocking {
        val (parser, _) = parser(emptyMap())
        val links = (0 until 130).joinToString("") { index ->
            """<a class="categoryBox" href="/category/cat-$index/">""" +
                """<span class="categoryTitle">Category $index</span></a>"""
        }
        val parsed = parser.parseCategories(Jsoup.parse("<html><body>$links</body></html>"))
        assertEquals(120, parsed.size)
        assertEquals("cat:cat-0", parsed.first().key)
        assertEquals("Category 0", parsed.first().title)
        assertEquals("cat:cat-119", parsed.last().key)

        val protocolRelative = parser(emptyMap()).first.parseCategories(
            Jsoup.parse(
                """<html><body>
                    <a href="//www.thumbzilla.com/category/proto-cat/">Proto Cat</a>
                    <a href="https://www.thumbzilla.com/porntags/ignored/">Ignored</a>
                </body></html>""",
            ),
        )
        assertEquals(listOf("cat:proto-cat" to "Proto Cat"), protocolRelative.map { it.key to it.title })

        val url = "$base/categories/"
        val (emptyParser, _) = parser(mapOf(url to "thumbzilla/detail_no_media.html"))
        val error = assertThrows(ParseException::class.java) {
            runBlocking { emptyParser.getFilterOptions() }
        }
        assertTrue(error.shortMessage.orEmpty().contains("no categories"))
    }
}
