package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.Demographic
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.Locale

class KoreanBjTest {

    private val base = "https://ww1.koreanbj.club"
    private val mirror = "https://mirror.example"

    private val defaultFixtures = linkedMapOf(
        "$base/?filter=latest" to "koreanbj/list_latest.html",
        "$base/page/2/?filter=latest" to "koreanbj/list_page2.html",
        "$base/page/9999/?filter=latest" to "koreanbj/not_found.html",
        "$base/?filter=most-viewed" to "koreanbj/list_popular.html",
        "$base/category/korean-bj/?filter=latest" to "koreanbj/category.html",
        "$base/category/korean-bj/page/2/?filter=latest" to "koreanbj/category_page2.html",
        "$base/category/korean-bj/?filter=most-viewed" to "koreanbj/category.html",
        "$base/tag/sooplive/?filter=latest" to "koreanbj/tag.html",
        "$base/tag/sooplive/page/2/?filter=latest" to "koreanbj/tag_page2.html",
        "$base/tag/sooplive/?filter=most-viewed" to "koreanbj/tag.html",
        "$base/tag/%ea%b3%a0%ed%99%94%ec%a7%88/?filter=latest" to "koreanbj/tag.html",
        "$base/category/vip/?filter=latest" to "koreanbj/category.html",
        "$base/category/missing/?filter=latest" to "koreanbj/not_found.html",
        "$base/category/missing/page/2/?filter=latest" to "koreanbj/not_found.html",
        "$base/tag/missing/?filter=latest" to "koreanbj/not_found.html",
        "$base/categories/" to "koreanbj/categories.html",
        "$base/tags/" to "koreanbj/tags.html",
        "$base/?s=sample&filter=latest" to "koreanbj/search_hits.html",
        "$base/?s=%EC%84%B9%EC%8B%9C&filter=latest" to "koreanbj/search_hits.html",
        "$base/?s=teen+sample&filter=latest" to "koreanbj/search_hits.html",
        "$base/?s=sample&filter=most-viewed" to "koreanbj/search_hits.html",
        "$base/page/2/?s=sample&filter=latest" to "koreanbj/search_page2.html",
        "$base/page/9999/?s=sample&filter=latest" to "koreanbj/not_found.html",
        "$base/?s=zzqxjvkwp&filter=latest" to "koreanbj/search_empty.html",
        "$base/?s=qwertyuiop987654&filter=latest" to "koreanbj/search_empty.html",
        "$base/page/2/?s=zzqxjvkwp&filter=latest" to "koreanbj/not_found.html",
        "$base/page/2/?s=qwertyuiop987654&filter=latest" to "koreanbj/not_found.html",
        "$base/category/korean-bj/?s=sample&filter=latest" to "koreanbj/combined_search.html",
        "$base/category/korean-bj/page/2/?s=sample&filter=latest" to "koreanbj/combined_search_page2.html",
        "$base/category/korean-bj/?s=sample&filter=most-viewed" to "koreanbj/combined_search.html",
        "$base/tag/sooplive/?s=sample&filter=latest" to "koreanbj/combined_search.html",
        "$base/video/sample-one/" to "koreanbj/detail.html",
        "$base/video/sample-two/" to "koreanbj/detail_direct.html",
        "$base/video/sample-fallback/" to "koreanbj/detail_embed_fallback.html",
        "$base/video/sample-hls/" to "koreanbj/detail_hls.html",
        "$base/video/sample-voe/" to "koreanbj/detail_voe.html",
        "$base/video/sample-inline/" to "koreanbj/detail_inline_embed.html",
        "$base/video/sample-bad-embed/" to "koreanbj/detail_bad_embed.html",
        "$base/video/sample-no-media/" to "koreanbj/detail_no_media.html",
        "$base/video/missing/" to "koreanbj/not_found.html",
        "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback" to
            "koreanbj/embed_jwplayer.html",
        "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Fhls" to
            "koreanbj/embed_hls.html",
        "https://io12379storege.xyz/e/abc123/" to "koreanbj/embed_voe.html",
    )

    private val defaultCodes = mapOf(
        "$base/page/9999/?filter=latest" to 404,
        "$base/category/missing/?filter=latest" to 404,
        "$base/category/missing/page/2/?filter=latest" to 404,
        "$base/tag/missing/?filter=latest" to 404,
        "$base/page/9999/?s=sample&filter=latest" to 404,
        "$base/page/2/?s=zzqxjvkwp&filter=latest" to 404,
        "$base/page/2/?s=qwertyuiop987654&filter=latest" to 404,
        "$base/video/missing/" to 404,
    )

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        codes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): Pair<KoreanBj, OfflineContentLoaderContext> {
        val fixtures = LinkedHashMap(defaultFixtures)
        fixtures.putAll(extra)
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = defaultCodes + codes,
            transformBody = transformBody,
        )
        return KoreanBj(context) to context
    }

    private fun userAgentKey(parser: KoreanBj): ConfigKey.UserAgent {
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        return keys.filterIsInstance<ConfigKey.UserAgent>().single()
    }

    private fun tag(parser: KoreanBj, key: String, title: String = key) =
        ContentTag(title = title, key = key, source = parser.source)

    private fun stubContent(
        parser: KoreanBj,
        url: String = "/video/sample-one/",
        publicUrl: String = "$base/video/sample-one/",
        title: String = "Stub Title",
    ): Content = Content(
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

    private fun stubChapter(parser: KoreanBj, url: String = "/video/sample-one/"): ContentChapter =
        ContentChapter(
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
    fun `metadata capabilities headers and config match site`() {
        val (parser, _) = parser()
        assertEquals(ContentParserSource.KOREANBJ, parser.source)
        assertEquals("KOREANBJ", parser.source.name)
        val source = parser.source as ContentParserSource
        assertEquals("KoreanBJ.club", source.title)
        assertEquals("ko", source.locale)
        assertEquals(ContentType.HENTAI_VIDEO, source.contentType)
        assertFalse(source.isBroken)
        assertEquals("ww1.koreanbj.club", parser.domain)
        assertEquals(listOf("ww1.koreanbj.club"), parser.configKeyDomain.presetValues.toList())
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(SortOrder.NEWEST, SortOrder.POPULARITY),
            parser.availableSortOrders,
        )
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any {
            it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP
        })
        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertTrue(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isAuthorSearchSupported)
        assertFalse(caps.isOriginalLocaleSupported)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals(
            "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            headers["Accept"],
        )
        assertTrue(headers["Accept-Language"].orEmpty().contains("en-US"))
        assertTrue(headers["Accept-Language"].orEmpty().contains("ko;q=0.8"))
        assertEquals("$base/", headers["Referer"])

        (parser.config as SourceConfigMock).set(userAgentKey(parser), "KoreanBjTestAgent")
        assertEquals("KoreanBjTestAgent", parser.getRequestHeaders()["User-Agent"])
    }

    @Test
    fun `list parses main cards with domain independent ids`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(listOf("$base/?filter=latest"), context.requests)
        assertEquals(2, items.size)
        val first = items.first()
        assertEquals("Sample one title", first.title)
        assertEquals("/video/sample-one/", first.url)
        assertEquals("$base/video/sample-one/", first.publicUrl)
        assertEquals(with(parser) { generateUid("/video/sample-one/") }, first.id)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals("时长: 12:34 · 观看: 1K", first.description)
        assertEquals("$base/wp-content/uploads/sample-one.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(ContentParserSource.KOREANBJ, first.source)

        val second = items[1]
        assertEquals("Encoded sample title", second.title)
        assertTrue(second.url.startsWith("/video/%"))
        assertTrue(second.url.contains("%ea%b8%80-%ec%98%88%ec%8b%9c", ignoreCase = true))
        assertEquals("$base${second.url}", second.publicUrl)
        assertEquals(with(parser) { generateUid(second.url) }, second.id)
        assertEquals("$base/wp-content/uploads/sample-two.webp", second.coverUrl)
        assertTrue(items.none { it.url.contains("sidebar-decoy") })
        assertTrue(items.none { it.url.contains("placeholder-only") })
    }

    @Test
    fun `pagination sort orders and page zero behave correctly`() = runBlocking {
        val (parser, context) = parser()
        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals("/video/sample-three/", page2.single().url)
        val popular = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals("/video/popular-first/", popular.single().url)
        assertEquals(
            listOf(
                "$base/page/2/?filter=latest",
                "$base/?filter=most-viewed",
            ),
            context.requests,
        )
        val (zeroParser, zeroContext) = parser()
        assertTrue(zeroParser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(zeroParser.getListPage(-1, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(zeroContext.requests.isEmpty())
        assertTrue(parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
    }

    @Test
    fun `build list url maps exact paths queries and slugs`() {
        val (parser, _) = parser()
        assertEquals(
            "$base/?filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/page/2/?filter=latest",
            parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/?filter=most-viewed",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        val category = tag(parser, "cat:korean-bj", "KBJ")
        val tag = tag(parser, "tag:sooplive", "SoopLive")
        assertEquals(
            "$base/category/korean-bj/?filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))),
        )
        assertEquals(
            "$base/category/korean-bj/page/2/?filter=latest",
            parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))),
        )
        assertEquals(
            "$base/tag/sooplive/?filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag))),
        )
        val encodedTag = tag(parser, "tag:%ea%b3%a0%ed%99%94%ec%a7%88", "고화질")
        assertEquals(
            "$base/tag/%ea%b3%a0%ed%99%94%ec%a7%88/?filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(encodedTag))),
        )
        val mixedCase = tag(parser, "cat:Sample_Slug", "Sample")
        assertEquals(
            "$base/category/Sample_Slug/?filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(mixedCase))),
        )
        assertEquals(
            "$base/?s=sample&filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = " sample ")),
        )
        assertEquals(
            "$base/?s=%EC%84%B9%EC%8B%9C&filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "섹시")),
        )
        assertEquals(
            "$base/?s=teen+sample&filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "teen sample")),
        )
        assertEquals(
            "$base/category/korean-bj/page/2/?s=sample&filter=most-viewed",
            parser.buildListUrl(
                2,
                SortOrder.POPULARITY,
                ContentListFilter(query = "sample", tags = setOf(category)),
            ),
        )
        assertEquals(
            "$base/tag/sooplive/?s=sample&filter=latest",
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "sample", tags = setOf(tag)),
            ),
        )
        assertEquals(
            "$base/?filter=latest",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "   ")),
        )
        assertEquals(
            "$base/category/korean-bj/?filter=latest",
            parser.buildListUrl(
                0,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(category)),
            ),
        )
    }

    @Test
    fun `unsupported sorts and filters throw before any request`() {
        val (parser, context) = parser()
        for (order in listOf(
            SortOrder.UPDATED,
            SortOrder.UPDATED_ASC,
            SortOrder.POPULARITY_ASC,
            SortOrder.ALPHABETICAL,
            SortOrder.NEWEST_ASC,
            SortOrder.RATING,
        )) {
            assertThrows<ParseException> {
                runBlocking { parser.getListPage(1, order, ContentListFilter.EMPTY) }
            }
            assertThrows<ParseException> {
                parser.buildListUrl(1, order, ContentListFilter.EMPTY)
            }
        }
        val validTag = tag(parser, "cat:korean-bj")
        for (filter in listOf(
            ContentListFilter(tags = setOf(validTag, tag(parser, "cat:twitch"))),
            ContentListFilter(tagsExclude = setOf(validTag)),
            ContentListFilter(locale = Locale.ENGLISH),
            ContentListFilter(originalLocale = Locale.KOREAN),
            ContentListFilter(states = setOf(ContentState.ONGOING)),
            ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
            ContentListFilter(types = setOf(ContentType.MANGA)),
            ContentListFilter(demographics = setOf(Demographic.SEINEN)),
            ContentListFilter(year = 2024),
            ContentListFilter(yearFrom = 2020),
            ContentListFilter(yearTo = 2024),
            ContentListFilter(author = "someone"),
            ContentListFilter(query = "a".repeat(101)),
        )) {
            assertThrows<ParseException> {
                runBlocking { parser.getListPage(1, SortOrder.NEWEST, filter) }
            }
        }
        for (key in listOf(
            "bogus",
            "cat:",
            "cat:../x",
            "cat:a b",
            "tag:a/b",
            "genre:anal",
            "CAT:korean-bj",
            "cat:.",
            "cat:..",
            "cat:%2e",
            "cat:%2e%2e",
        )) {
            assertThrows<ParseException> {
                runBlocking {
                    parser.getListPage(
                        1,
                        SortOrder.NEWEST,
                        ContentListFilter(tags = setOf(tag(parser, key))),
                    )
                }
            }
        }
        assertTrue(context.requests.isEmpty())
        // 合法边界：100 字查询与显式支持的评分/类型不报错。
        parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(query = "a".repeat(100)))
        parser.buildListUrl(
            1,
            SortOrder.NEWEST,
            ContentListFilter(
                contentRating = setOf(ContentRating.ADULT),
                types = setOf(ContentType.HENTAI_VIDEO),
            ),
        )
    }

    @Test
    fun `filter options merge curated categories and tags with cache and cap`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        assertEquals(listOf("$base/categories/", "$base/tags/"), context.requests)
        assertEquals(
            listOf("cat:korean-bj", "cat:twitch", "cat:sns", "cat:adultcontent"),
            options.tagGroups[0].tags.map { it.key },
        )
        assertEquals("分类", options.tagGroups[0].title)
        assertTrue(options.tagGroups[0].isExclusive)
        assertEquals("分类", options.tagGroups[0].title)
        assertEquals(
            listOf("tag:sooplive", "tag:av19"),
            options.tagGroups[1].tags.take(2).map { it.key },
        )
        val encoded = options.tagGroups[1].tags.last()
        assertTrue(encoded.key.equals("tag:%ea%b3%a0%ed%99%94%ec%a7%88", ignoreCase = true))
        assertEquals("고화질", encoded.title)
        assertEquals("标签", options.tagGroups[1].title)
        assertTrue(options.tagGroups[1].isExclusive)
        assertEquals(7, options.availableTags.size)
        assertEquals(
            options.tagGroups.flatMap { it.tags }.map { it.key },
            options.availableTags.map { it.key },
        )
        assertEquals(7, options.availableTags.map { it.key }.distinct().size)
        assertTrue(options.availableTags.none { it.key.contains("decoy") })
        assertTrue(options.availableTags.none { it.key.contains("not-a-category") })
        assertTrue(options.availableTags.all { it.source == ContentParserSource.KOREANBJ })
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertEquals("KBJ", options.availableTags.first { it.key == "cat:korean-bj" }.title)
        assertEquals("Twitch", options.availableTags.first { it.key == "cat:twitch" }.title)
        assertEquals("AdultContent", options.availableTags.first { it.key == "cat:adultcontent" }.title)
        assertEquals("SoopLive", options.availableTags.first { it.key == "tag:sooplive" }.title)
        assertEquals("#av19", options.availableTags.first { it.key == "tag:av19" }.title)
        parser.getFilterOptions()
        assertEquals(1, context.requests.count { it == "$base/categories/" })
        assertEquals(1, context.requests.count { it == "$base/tags/" })
        assertEquals(2, context.requests.size)
    }

    @Test
    fun `filter options cap total tags at 120 and fail when categories empty`() = runBlocking {
        val extraTags = (1..130).joinToString("\n") {
            """<a href="/tag/tag-$it/" class="tag-cloud-link">Tag $it</a>"""
        }
        val (parser, context) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == "$base/tags/") {
                    body.replace(
                        """<div class="tag-cloud">""",
                        """<div class="tag-cloud">$extraTags""",
                    )
                } else {
                    body
                }
            },
        )
        val options = parser.getFilterOptions()
        assertEquals(120, options.availableTags.size)
        assertEquals(4, options.tagGroups[0].tags.size)
        assertEquals(116, options.tagGroups[1].tags.size)
        assertTrue(options.availableTags.any { it.key == "tag:tag-1" })
        assertTrue(options.availableTags.any { it.key == "tag:tag-116" })
        assertFalse(options.availableTags.any { it.key == "tag:tag-117" })
        assertEquals(listOf("$base/categories/", "$base/tags/"), context.requests)

        val (broken, brokenContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == "$base/categories/") {
                    "<!DOCTYPE html><html><body><main id=\"main\"><div class=\"videos-list\"></div>" +
                        "</main></body></html>"
                } else {
                    body
                }
            },
        )
        assertThrows<ParseException> {
            runBlocking { broken.getFilterOptions() }
        }
        assertEquals(listOf("$base/categories/"), brokenContext.requests)
    }

    @Test
    fun `category and tag routes list pages and missing archives`() = runBlocking {
        val (parser, context) = parser()
        val category = tag(parser, "cat:korean-bj", "KBJ")
        val tag = tag(parser, "tag:sooplive", "SoopLive")
        assertEquals(
            "/video/category-card/",
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
                .single().url,
        )
        assertEquals(
            "/video/category-card-two/",
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
                .single().url,
        )
        assertEquals(
            "/video/tag-card/",
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag))).single().url,
        )
        assertEquals(
            "/video/tag-card-two/",
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag))).single().url,
        )
        val encodedTag = tag(parser, "tag:%ea%b3%a0%ed%99%94%ec%a7%88", "고화질")
        parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(encodedTag)))
        assertEquals(
            listOf(
                "$base/category/korean-bj/?filter=latest",
                "$base/category/korean-bj/page/2/?filter=latest",
                "$base/tag/sooplive/?filter=latest",
                "$base/tag/sooplive/page/2/?filter=latest",
                "$base/tag/%ea%b3%a0%ed%99%94%ec%a7%88/?filter=latest",
            ),
            context.requests,
        )

        assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, "cat:missing"))),
                )
            }
        }
        assertTrue(
            parser.getListPage(
                2,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(tag(parser, "cat:missing"))),
            ).isEmpty(),
        )
        assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, "tag:missing"))),
                )
            }
        }
    }

    @Test
    fun `list errors and malformed pages are handled strictly`() = runBlocking {
        val (home, homeContext) = parser()
        assertThrows<NotFoundException> {
            runBlocking {
                parser(
                    extra = mapOf("$base/?filter=latest" to "koreanbj/not_found.html"),
                    codes = mapOf("$base/?filter=latest" to 404),
                ).first.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            }
        }
        assertTrue(homeContext.requests.isEmpty())
        val (page2NotFound, _) = parser(
            extra = mapOf("$base/page/2/?filter=latest" to "koreanbj/not_found.html"),
        )
        assertTrue(page2NotFound.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        val (page2Error, _) = parser(
            extra = mapOf("$base/page/2/?filter=latest" to "koreanbj/not_found.html"),
            codes = mapOf("$base/page/2/?filter=latest" to 404),
        )
        assertTrue(page2Error.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        val (home200Error, _) = parser(
            extra = mapOf("$base/?filter=latest" to "koreanbj/not_found.html"),
        )
        assertThrows<NotFoundException> {
            runBlocking { home200Error.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        val (missing200, _) = parser(
            extra = mapOf("$base/category/unknown/?filter=latest" to "koreanbj/not_found.html"),
        )
        assertThrows<ParseException> {
            runBlocking {
                missing200.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(missing200, "cat:unknown"))),
                )
            }
        }

        val (broken, brokenContext) = parser(
            extra = mapOf("$base/category/broken/?filter=latest" to "koreanbj/broken.html"),
        )
        assertThrows<ParseException> {
            runBlocking {
                broken.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(broken, "cat:broken"))),
                )
            }
        }
        assertEquals(listOf("$base/category/broken/?filter=latest"), brokenContext.requests)

        val emptyPage = "<!DOCTYPE html><html><body><main id=\"main\">" +
            "<div class=\"videos-list\"></div></main></body></html>"
        val (empty, emptyContext) = parser(
            extra = mapOf(
                "$base/category/empty/?filter=latest" to "koreanbj/category.html",
                "$base/category/empty/page/2/?filter=latest" to "koreanbj/category_page2.html",
            ),
            transformBody = { _, body -> emptyPage },
        )
        assertThrows<ParseException> {
            runBlocking {
                empty.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(empty, "cat:empty"))),
                )
            }
        }
        assertTrue(
            empty.getListPage(
                2,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(tag(empty, "cat:empty"))),
            ).isEmpty(),
        )
        assertEquals(
            listOf(
                "$base/category/empty/?filter=latest",
                "$base/category/empty/page/2/?filter=latest",
            ),
            emptyContext.requests,
        )
    }

    @Test
    fun `search combines filters sorts paginates and drops empty state recommendations`() = runBlocking {
        val (parser, context) = parser()
        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "sample"))
        assertEquals("/video/search-hit/", hits.single().url)
        assertEquals(
            "/video/search-hit/",
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "섹시")).single().url,
        )
        assertEquals(
            "/video/search-hit/",
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "teen sample"))
                .single().url,
        )
        assertEquals(
            "/video/search-hit-two/",
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = "sample"))
                .single().url,
        )
        val category = tag(parser, "cat:korean-bj", "KBJ")
        val tag = tag(parser, "tag:sooplive", "SoopLive")
        assertEquals(
            "/video/combined-card/",
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "sample", tags = setOf(category)),
            ).single().url,
        )
        assertEquals(
            "/video/combined-card-two/",
            parser.getListPage(
                2,
                SortOrder.NEWEST,
                ContentListFilter(query = "sample", tags = setOf(category)),
            ).single().url,
        )
        assertEquals(
            "/video/combined-card/",
            parser.getListPage(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(query = "sample", tags = setOf(category)),
            ).single().url,
        )
        assertEquals(
            "/video/combined-card/",
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "sample", tags = setOf(tag)),
            ).single().url,
        )
        assertEquals(
            listOf(
                "$base/?s=sample&filter=latest",
                "$base/?s=%EC%84%B9%EC%8B%9C&filter=latest",
                "$base/?s=teen+sample&filter=latest",
                "$base/page/2/?s=sample&filter=latest",
                "$base/category/korean-bj/?s=sample&filter=latest",
                "$base/category/korean-bj/page/2/?s=sample&filter=latest",
                "$base/category/korean-bj/?s=sample&filter=most-viewed",
                "$base/tag/sooplive/?s=sample&filter=latest",
            ),
            context.requests,
        )
        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            assertTrue(
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage)).isEmpty(),
                garbage,
            )
            assertTrue(
                parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = garbage)).isEmpty(),
                garbage,
            )
        }
        assertTrue(
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(query = "sample")).isEmpty(),
        )
        assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(query = "a".repeat(101)),
                )
            }
        }

        val (unwrapped, unwrappedContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == "$base/?s=sample&filter=latest") {
                    body.replace("<div class=\"videos-list\">", "")
                        .replace("</div>\n</main>", "</main>")
                } else {
                    body
                }
            },
        )
        val unwrappedHits = unwrapped.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "sample"),
        )
        assertEquals("/video/search-hit/", unwrappedHits.single().url)
        assertEquals(listOf("$base/?s=sample&filter=latest"), unwrappedContext.requests)

        val (emptyFallback, _) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == "$base/?s=zzqxjvkwp&filter=latest") {
                    body.replace("search-no-results", "search-results")
                        .replace("<h1 class=\"widget-title\">Nothing found</h1>", "")
                } else {
                    body
                }
            },
        )
        assertTrue(
            emptyFallback.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp"))
                .isEmpty(),
        )
    }

    @Test
    fun `detail parsing cleans titles tags chapters and dates`() = runBlocking {
        val (parser, context) = parser()
        val listed = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(listed.copy(title = "Stale list title"))
        assertEquals(listed.id, details.id)
        assertEquals("Sample one title", details.title)
        assertEquals("/video/sample-one/", details.url)
        assertEquals("$base/video/sample-one/", details.publicUrl)
        assertEquals("$base/wp-content/uploads/sample-one.jpg", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals("Sample description & notes for offline tests.", details.description)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertTrue(details.authors.isEmpty())
        assertEquals(setOf("cat:korean-bj", "cat:vip"), details.tags.map { it.key }.toSet())
        assertEquals("KBJ", details.tags.first { it.key == "cat:korean-bj" }.title)
        assertEquals("VIP", details.tags.first { it.key == "cat:vip" }.title)
        assertTrue(details.tags.all { it.source == ContentParserSource.KOREANBJ })

        val chapter = details.chapters?.singleOrNull() ?: throw AssertionError("chapter missing")
        assertEquals(with(parser) { generateUid("/video/sample-one/|video") }, chapter.id)
        assertEquals("Watch", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("/video/sample-one/", chapter.url)
        assertEquals(
            OffsetDateTime.parse("2026-12-17T08:22:42+00:00").toInstant().toEpochMilli(),
            chapter.uploadDate,
        )
        assertEquals(ContentParserSource.KOREANBJ, chapter.source)
        assertEquals(
            listOf("$base/?filter=latest", "$base/video/sample-one/"),
            context.requests,
        )
    }

    @Test
    fun `detail fallback title cleaning normalization and invalid urls`() = runBlocking {
        val (titleParser, titleContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == "$base/video/sample-one/") {
                    body.replace(Regex("""<h2[^>]*>.*?</h2>"""), "")
                        .replace(
                            "content=\"Sample one title Recording - Korean BJ\"",
                            "content=\"Suffix title — Korean BJ\"",
                        )
                } else {
                    body
                }
            },
        )
        val details = titleParser.getDetails(
            stubContent(titleParser, url = "/video/sample-one", publicUrl = "$base/video/x/"),
        )
        assertEquals("Suffix title", details.title)
        assertEquals("/video/sample-one/", details.url)
        assertEquals("$base/video/sample-one/", details.publicUrl)
        assertEquals(
            listOf("$base/video/sample-one/"),
            titleContext.requests,
        )

        val (absParser, absContext) = parser()
        val absDetails = absParser.getDetails(
            stubContent(
                absParser,
                url = "$base/video/sample-one/?utm_source=test",
                publicUrl = "$base/video/sample-one/",
            ),
        )
        assertEquals("/video/sample-one/", absDetails.url)
        assertEquals("$base/video/sample-one/", absDetails.publicUrl)
        assertEquals(listOf("$base/video/sample-one/"), absContext.requests)

        val (fallbackParser, fallbackContext) = parser()
        val fallbackDetails = fallbackParser.getDetails(
            stubContent(
                fallbackParser,
                url = "",
                publicUrl = "$base/video/sample-one/",
            ),
        )
        assertEquals("/video/sample-one/", fallbackDetails.url)
        assertEquals(
            OffsetDateTime.parse("2026-12-17T08:22:42+00:00").toInstant().toEpochMilli(),
            fallbackDetails.chapters?.single()?.uploadDate,
        )
        assertEquals(
            listOf("$base/video/sample-one/"),
            fallbackContext.requests,
        )

        val (invalidParser, invalidContext) = parser()
        for (bad in listOf(
            "/photo/1/",
            "/video/",
            "/video/../x/",
            "/video/%2e/",
            "/video/%2e%2e/",
            "/video/bad slug/",
            "$base/watch/1/",
            "",
        )) {
            assertThrows<ParseException> {
                runBlocking {
                    invalidParser.getDetails(
                        stubContent(invalidParser, url = bad, publicUrl = ""),
                    )
                }
            }
        }
        assertTrue(invalidContext.requests.isEmpty())
    }

    @Test
    fun `detail errors propagate not found and missing title throws`() = runBlocking {
        val (missing, missingContext) = parser()
        assertThrows<NotFoundException> {
            runBlocking {
                missing.getDetails(
                    stubContent(missing, url = "/video/missing/", publicUrl = "$base/video/missing/"),
                )
            }
        }
        assertEquals(listOf("$base/video/missing/"), missingContext.requests)

        val (error200, errorContext) = parser(
            extra = mapOf("$base/video/error-200/" to "koreanbj/not_found.html"),
        )
        assertThrows<NotFoundException> {
            runBlocking {
                error200.getDetails(
                    stubContent(
                        error200,
                        url = "/video/error-200/",
                        publicUrl = "$base/video/error-200/",
                    ),
                )
            }
        }
        assertEquals(listOf("$base/video/error-200/"), errorContext.requests)

        val (noTitle, _) = parser(
            transformBody = { _, body ->
                body.replace(Regex("""<h2[^>]*>.*?</h2>"""), "")
                    .replace(Regex("""<meta property="og:title"[^>]*>"""), "")
                    .replace(Regex("""<title>.*?</title>"""), "")
            },
        )
        assertThrows<ParseException> {
            runBlocking {
                noTitle.getDetails(
                    stubContent(noTitle, title = "", url = "/video/sample-one/"),
                )
            }
        }
    }

    @Test
    fun `pages resolve direct mp4 and kbj iframe mp4 without embed fetch`() = runBlocking {
        val (parser, context) = parser()
        val chapter = stubChapter(parser, "/video/sample-one/")
        val page = parser.getPages(chapter).single()
        assertEquals("https://media.example/videos/kbj_1001.mp4", page.url)
        assertEquals("$base/wp-content/uploads/sample-one.jpg", page.preview)
        assertEquals(
            with(parser) { generateUid("/video/sample-one/|media") },
            page.id,
        )
        assertEquals(
            mapOf(
                "User-Agent" to UserAgents.CHROME_DESKTOP,
                "Referer" to "$base/video/sample-one/",
            ),
            page.headers,
        )
        assertEquals(ContentParserSource.KOREANBJ, page.source)
        assertEquals("https://media.example/videos/kbj_1001.mp4", parser.getPageUrl(page))
        assertEquals(listOf("$base/video/sample-one/"), context.requests)

        val (direct, directContext) = parser()
        val directPage = direct.getPages(stubChapter(direct, "/video/sample-two/")).single()
        assertEquals("https://media.example/videos/1002.mp4", directPage.url)
        assertEquals("$base/wp-content/uploads/direct.jpg", directPage.preview)
        assertEquals(listOf("$base/video/sample-two/"), directContext.requests)
        (direct.config as SourceConfigMock).set(userAgentKey(direct), "CustomPageAgent")
        val customPage = direct.getPages(stubChapter(direct, "/video/sample-two/")).single()
        assertEquals("CustomPageAgent", customPage.headers?.get("User-Agent"))
        assertEquals("$base/video/sample-two/", customPage.headers?.get("Referer"))
    }

    @Test
    fun `pages parse jwplayer and hls embed fallbacks and allowed token embed`() = runBlocking {
        val (parser, context) = parser()
        val fallback = parser.getPages(stubChapter(parser, "/video/sample-fallback/")).single()
        assertEquals("https://cdn.example/self/data/clip_1.mp4", fallback.url)
        assertEquals("$base/wp-content/uploads/fallback.jpg", fallback.preview)
        assertEquals("$base/video/sample-fallback/", fallback.headers?.get("Referer"))
        assertEquals(
            listOf(
                "$base/video/sample-fallback/",
                "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback",
            ),
            context.requests,
        )

        val (hls, hlsContext) = parser()
        val hlsPage = hls.getPages(stubChapter(hls, "/video/sample-hls/")).single()
        assertEquals("https://cdn.example/self/data/hls_token.m3u8", hlsPage.url)
        assertEquals("$base/video/sample-hls/", hlsPage.headers?.get("Referer"))
        assertEquals(
            listOf(
                "$base/video/sample-hls/",
                "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Fhls",
            ),
            hlsContext.requests,
        )

        val tokenEmbed = "$base/embed/player-6w.php?token=sampletoken"
        val (tokenParser, tokenContext) = parser(
            extra = mapOf(
                "$base/video/sample-token/" to "koreanbj/detail_embed_fallback.html",
                tokenEmbed to "koreanbj/embed_jwplayer.html",
            ),
            transformBody = { request, body ->
                if (request.url.toString() == "$base/video/sample-token/") {
                    body.replace(
                        "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback",
                        tokenEmbed,
                    )
                } else {
                    body
                }
            },
        )
        val tokenPage = tokenParser.getPages(stubChapter(tokenParser, "/video/sample-token/")).single()
        assertEquals("https://cdn.example/self/data/clip_1.mp4", tokenPage.url)
        assertEquals("$base/video/sample-token/", tokenPage.headers?.get("Referer"))
        assertEquals(
            listOf("$base/video/sample-token/", tokenEmbed),
            tokenContext.requests,
        )
    }

    @Test
    fun `pages decode voe inline embed and skip manifest fetch`() = runBlocking {
        val (parser, context) = parser()
        val page = parser.getPages(stubChapter(parser, "/video/sample-voe/")).single()
        assertEquals("https://cdn.example/hls/master.m3u8", page.url)
        assertEquals("$base/wp-content/uploads/voe.jpg", page.preview)
        assertEquals("https://io12379storege.xyz/e/abc123/", page.headers?.get("Referer"))
        assertEquals(
            listOf("$base/video/sample-voe/", "https://io12379storege.xyz/e/abc123/"),
            context.requests,
        )

        val (inline, inlineContext) = parser()
        val inlinePage = inline.getPages(stubChapter(inline, "/video/sample-inline/")).single()
        assertEquals("https://cdn.example/hls/master.m3u8", inlinePage.url)
        assertEquals("https://io12379storege.xyz/e/abc123/", inlinePage.headers?.get("Referer"))
        assertEquals(
            listOf("$base/video/sample-inline/", "https://io12379storege.xyz/e/abc123/"),
            inlineContext.requests,
        )
    }

    @Test
    fun `pages reject missing invalid and forbidden media without leaking urls`() = runBlocking {
        val (noMedia, noMediaContext) = parser()
        val noMediaError = assertThrows<ParseException> {
            runBlocking { noMedia.getPages(stubChapter(noMedia, "/video/sample-no-media/")) }
        }
        assertTrue(noMediaError.shortMessage.orEmpty().contains("KoreanBj"))
        assertEquals("$base/video/sample-no-media/", noMediaError.url)
        assertFalse(noMediaError.message.orEmpty().contains("cdn.example"))
        assertEquals(listOf("$base/video/sample-no-media/"), noMediaContext.requests)

        val (badEmbed, badContext) = parser()
        val badEmbedError = assertThrows<ParseException> {
            runBlocking { badEmbed.getPages(stubChapter(badEmbed, "/video/sample-bad-embed/")) }
        }
        assertTrue(badEmbedError.shortMessage.orEmpty().contains("KoreanBj"))
        assertEquals("$base/video/sample-bad-embed/", badEmbedError.url)
        assertEquals(listOf("$base/video/sample-bad-embed/"), badContext.requests)

        val emptyEmbed = "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Fempty"
        val (emptyParser, emptyContext) = parser(
            extra = mapOf(emptyEmbed to "koreanbj/embed_empty.html"),
            transformBody = { request, body ->
                if (request.url.toString() == "$base/video/sample-fallback/") {
                    body.replace(
                        "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback",
                        emptyEmbed,
                    )
                } else {
                    body
                }
            },
        )
        val emptyError = assertThrows<ParseException> {
            runBlocking { emptyParser.getPages(stubChapter(emptyParser, "/video/sample-fallback/")) }
        }
        assertTrue(emptyError.shortMessage.orEmpty().contains("KoreanBj"))
        assertEquals(emptyEmbed, emptyError.url)
        assertFalse(emptyError.message.orEmpty().contains("cdn.example"))
        assertEquals(
            listOf("$base/video/sample-fallback/", emptyEmbed),
            emptyContext.requests,
        )

        val invalidEmbed = "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Finvalid"
        val (invalidParser, invalidContext) = parser(
            extra = mapOf(invalidEmbed to "koreanbj/embed_invalid.html"),
            transformBody = { request, body ->
                if (request.url.toString() == "$base/video/sample-fallback/") {
                    body.replace(
                        "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback",
                        invalidEmbed,
                    )
                } else {
                    body
                }
            },
        )
        val invalidError = assertThrows<ParseException> {
            runBlocking {
                invalidParser.getPages(stubChapter(invalidParser, "/video/sample-fallback/"))
            }
        }
        assertTrue(invalidError.shortMessage.orEmpty().contains("KoreanBj"))
        assertEquals(invalidEmbed, invalidError.url)
        assertEquals(
            listOf("$base/video/sample-fallback/", invalidEmbed),
            invalidContext.requests,
        )

        val badSchemeEmbed = invalidEmbed
        val (schemeParser, _) = parser(
            extra = mapOf(badSchemeEmbed to "koreanbj/embed_jwplayer.html"),
            transformBody = { request, body ->
                when (request.url.toString()) {
                    "$base/video/sample-fallback/" -> body.replace(
                        "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback",
                        badSchemeEmbed,
                    )
                    badSchemeEmbed -> body.replace("https:\\/\\/cdn.example", "http:\\/\\/cdn.example")
                    else -> body
                }
            },
        )
        val schemeError = assertThrows<ParseException> {
            runBlocking { schemeParser.getPages(stubChapter(schemeParser, "/video/sample-fallback/")) }
        }
        assertEquals(badSchemeEmbed, schemeError.url)
        assertFalse(schemeError.shortMessage.orEmpty().contains("cdn.example"))

        val (badDirect, badDirectContext) = parser(
            transformBody = { request, body ->
                if (request.url.toString() == "$base/video/sample-two/") {
                    body.replace("https://media.example/videos/1002.mp4", "http://media.example/videos/1002.mp4")
                } else {
                    body
                }
            },
        )
        val directError = assertThrows<ParseException> {
            runBlocking { badDirect.getPages(stubChapter(badDirect, "/video/sample-two/")) }
        }
        assertEquals("$base/video/sample-two/", directError.url)
        assertEquals(listOf("$base/video/sample-two/"), badDirectContext.requests)

        val (invalidChapter, chapterContext) = parser()
        assertThrows<ParseException> {
            runBlocking { invalidChapter.getPages(stubChapter(invalidChapter, "/video/../x/")) }
        }
        assertTrue(chapterContext.requests.isEmpty())
    }

    @Test
    fun `pages propagate embed not found errors`() = runBlocking {
        val embed = "https://player.example/embed/kbj.php?url=https%3A%2F%2Fmedia.example%2Fwatch%2Ffallback"
        val (parser, context) = parser(
            codes = mapOf(embed to 404),
        )
        assertThrows<NotFoundException> {
            runBlocking { parser.getPages(stubChapter(parser, "/video/sample-fallback/")) }
        }
        assertEquals(listOf("$base/video/sample-fallback/", embed), context.requests)

        val (error200, errorContext) = parser(
            extra = mapOf(embed to "koreanbj/not_found.html"),
        )
        assertThrows<NotFoundException> {
            runBlocking { error200.getPages(stubChapter(error200, "/video/sample-fallback/")) }
        }
        assertEquals(listOf("$base/video/sample-fallback/", embed), errorContext.requests)
    }

    @Test
    fun `custom domain mirror is used for all requests and cache is domain keyed`() = runBlocking {
        val (parser, context) = parser(
            extra = mapOf(
                "$mirror/?filter=latest" to "koreanbj/list_latest.html",
                "$mirror/video/sample-one/" to "koreanbj/detail.html",
                "$mirror/categories/" to "koreanbj/categories.html",
                "$mirror/tags/" to "koreanbj/tags.html",
            ),
        )
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")
        assertEquals("mirror.example", parser.domain)
        assertEquals("$mirror/", parser.getRequestHeaders()["Referer"])

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals("$mirror/video/sample-one/", items.first().publicUrl)
        assertEquals("$mirror/wp-content/uploads/sample-one.jpg", items.first().coverUrl)
        assertEquals(with(parser) { generateUid("/video/sample-one/") }, items.first().id)

        val details = parser.getDetails(
            stubContent(
                parser,
                url = "/video/sample-one/",
                publicUrl = "$mirror/video/sample-one/",
            ),
        )
        assertEquals("$mirror/video/sample-one/", details.publicUrl)
        val page = parser.getPages(stubChapter(parser, "/video/sample-one/")).single()
        assertEquals("$mirror/video/sample-one/", page.headers?.get("Referer"))
        assertEquals("https://media.example/videos/kbj_1001.mp4", page.url)

        val (cacheParser, cacheContext) = parser(
            extra = mapOf(
                "$mirror/categories/" to "koreanbj/categories.html",
                "$mirror/tags/" to "koreanbj/tags.html",
            ),
        )
        cacheParser.getFilterOptions()
        assertEquals(
            listOf("$base/categories/", "$base/tags/"),
            cacheContext.requests,
        )
        (cacheParser.config as SourceConfigMock).set(cacheParser.configKeyDomain, "mirror.example")
        val mirrorOptions = cacheParser.getFilterOptions()
        assertNotNull(mirrorOptions.availableTags.firstOrNull { it.key == "cat:korean-bj" })
        assertEquals(
            listOf(
                "$base/categories/",
                "$base/tags/",
                "$mirror/categories/",
                "$mirror/tags/",
            ),
            cacheContext.requests,
        )
        assertEquals(
            listOf(
                "$mirror/?filter=latest",
                "$mirror/video/sample-one/",
                "$mirror/video/sample-one/",
            ),
            context.requests,
        )
    }
}
