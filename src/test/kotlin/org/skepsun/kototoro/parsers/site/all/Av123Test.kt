package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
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
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.EnumSet

class Av123Test {

    private val listUrl = "https://123av.com/en/all"
    private val listPage2Url = "https://123av.com/en/all?page=2"
    private val genresUrl = "https://123av.com/en/genres"
    private val searchFc2Url = "https://123av.com/en/search?keyword=FC2&sort=release_date"
    private val detailPath = "/en/v/fc2-ppv-5022365"
    private val detailUrl = "https://123av.com$detailPath"
    private val streamApiUrl = "https://embed.example.test/stream?id=TOKEN123"
    private val authMeUrl = "https://123av.com/api/v1/auth/me"

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
    ): Pair<Av123, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            listUrl to "av123/list_all.html",
            listPage2Url to "av123/list_generic.html",
            genresUrl to "av123/genres.html",
            "https://123av.com/en/genres/creampie" to "av123/list_generic.html",
            searchFc2Url to "av123/list_search_fc2.html",
            detailUrl to "av123/detail_fc2.html",
            streamApiUrl to "av123/stream_fc2.json",
            authMeUrl to "av123/auth_anon.json",
        )
        fixtures.putAll(extra)
        val responseTypes = linkedMapOf(
            streamApiUrl to "application/json",
            authMeUrl to "application/json",
        )
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            responseTypes = responseTypes,
        )
        return Av123(context) to context
    }

    private fun tag(parser: Av123, key: String): ContentTag = ContentTag(key, key, parser.source)

    private fun Av123.filterUrl(
        page: Int = 1,
        order: SortOrder = SortOrder.NEWEST,
        filter: ContentListFilter = ContentListFilter.EMPTY,
    ): String = buildListUrl(page, order, filter)

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()

        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.NEWEST,
                SortOrder.ADDED,
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_TODAY,
                SortOrder.POPULARITY_WEEK,
                SortOrder.POPULARITY_MONTH,
                SortOrder.RELEVANCE,
            ),
            parser.availableSortOrders,
        )
        assertEquals(listOf("123av.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals("https://123av.com/en", parser.authUrl)
        assertEquals(12, parser.pageSize)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP })

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertNotNull(headers["Accept"])
        assertNotNull(headers["Accept-Language"])

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
    }

    @Test
    fun `custom domain is applied to urls and auth`() {
        val (parser, _) = parser()
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")

        assertEquals("mirror.example", parser.domain)
        assertEquals("https://mirror.example/en", parser.authUrl)
        assertEquals(
            "https://mirror.example/en/search?keyword=FC2&sort=relevant",
            parser.filterUrl(
                order = SortOrder.RELEVANCE,
                filter = ContentListFilter(query = "FC2"),
            ),
        )
        assertEquals(
            "https://mirror.example/en/genres/creampie?type=uncensored",
            parser.filterUrl(
                filter = ContentListFilter(
                    tags = setOf(
                        tag(parser, "genre:creampie"),
                        tag(parser, "type:uncensored"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `filter options expose real genres and grouped site filters`() = runBlocking {
        val (parser, context) = parser()

        val options = parser.getFilterOptions()

        assertEquals(listOf(genresUrl), context.requests)
        val genres = options.availableTags.toList()
        assertEquals(listOf("genre:creampie", "genre:amateur", "genre:blowjob"), genres.map { it.key })
        assertEquals(listOf("Creampie", "Amateur", "Blowjob"), genres.map { it.title })
        assertTrue(genres.all { it.source == parser.source })
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())

        val grouped = options.tagGroups.flatMap { it.tags }.associateBy { it.key }
        assertEquals("type:censored", grouped["type:censored"]?.key)
        assertEquals("Censored", grouped["type:censored"]?.title)
        assertEquals("Uncensored", grouped["type:uncensored"]?.title)
        assertEquals("Uncensored Leaked", grouped["type:uncensored-leaked"]?.title)
        assertEquals("actress-count:single", grouped["actress-count:single"]?.key)
        assertEquals("actress-count:multi", grouped["actress-count:multi"]?.key)
        assertEquals("Creampie", grouped["genre:creampie"]?.title)
        assertTrue(options.tagGroups.first { it.title == "分类" }.tags.containsAll(options.availableTags))
        assertTrue(options.tagGroups.first { it.title == "类型" }.isExclusive)
        assertTrue(options.tagGroups.first { it.title == "演员数量" }.isExclusive)
    }

    @Test
    fun `filter options fail with context when genres marked up incorrectly`() = runBlocking {
        val (parser, _) = parser(
            extra = mapOf(
                genresUrl to "av123/list_search_empty.html",
            ),
        )

        val error = assertThrows(ParseException::class.java) {
            runBlocking { parser.getFilterOptions() }
        }
        assertTrue(error.message.orEmpty().contains("123AV"))
        assertTrue(error.message.orEmpty().contains("genres not found"))
        assertTrue(error.message.orEmpty().contains(genresUrl))
    }

    @Test
    fun `build list urls cover browse filters and search`() {
        val (parser, _) = parser()

        assertEquals("https://123av.com/en/all", parser.filterUrl())
        assertEquals(
            "https://123av.com/en/all?sort=recent",
            parser.filterUrl(order = SortOrder.ADDED),
        )
        assertEquals(
            "https://123av.com/en/all?sort=hot",
            parser.filterUrl(order = SortOrder.POPULARITY),
        )
        assertEquals(
            "https://123av.com/en/all?sort=today",
            parser.filterUrl(order = SortOrder.POPULARITY_TODAY),
        )
        assertEquals(
            "https://123av.com/en/all?sort=week",
            parser.filterUrl(order = SortOrder.POPULARITY_WEEK),
        )
        assertEquals(
            "https://123av.com/en/all?sort=month",
            parser.filterUrl(order = SortOrder.POPULARITY_MONTH),
        )
        assertEquals(
            "https://123av.com/en/all?page=2",
            parser.filterUrl(page = 2),
        )
        assertEquals(
            "https://123av.com/en/all?sort=hot&page=2",
            parser.filterUrl(page = 2, order = SortOrder.POPULARITY),
        )
        assertEquals(
            "https://123av.com/en/all?year=2000",
            parser.filterUrl(filter = ContentListFilter(year = 2000)),
        )
        assertEquals(
            "https://123av.com/en/all?actress=multi&page=2",
            parser.filterUrl(
                page = 2,
                filter = ContentListFilter(tags = setOf(tag(parser, "actress-count:multi"))),
            ),
        )
        assertEquals(
            "https://123av.com/en/uncensored",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "type:uncensored")))),
        )
        assertEquals(
            "https://123av.com/en/all",
            parser.filterUrl(order = SortOrder.RELEVANCE),
        )

        assertEquals(
            "https://123av.com/en/genres/creampie",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "genre:creampie")))),
        )
        assertEquals(
            "https://123av.com/en/genres/creampie?sort=hot&page=2",
            parser.filterUrl(
                page = 2,
                order = SortOrder.POPULARITY,
                filter = ContentListFilter(tags = setOf(tag(parser, "genre:creampie"))),
            ),
        )
        assertEquals(
            "https://123av.com/en/genres/creampie?type=uncensored&page=2",
            parser.filterUrl(
                page = 2,
                filter = ContentListFilter(
                    tags = setOf(
                        tag(parser, "genre:creampie"),
                        tag(parser, "type:uncensored"),
                    ),
                ),
            ),
        )
        assertEquals(
            "https://123av.com/en/genres/creampie?type=uncensored&year=2020&actress=multi&sort=today&page=2",
            parser.filterUrl(
                page = 2,
                order = SortOrder.POPULARITY_TODAY,
                filter = ContentListFilter(
                    year = 2020,
                    tags = linkedSetOf(
                        tag(parser, "genre:creampie"),
                        tag(parser, "type:uncensored"),
                        tag(parser, "actress-count:multi"),
                    ),
                ),
            ),
        )
        assertEquals(
            "https://123av.com/en/tags/siro",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "tag:siro")))),
        )
        assertEquals(
            "https://123av.com/en/makers/rebecca",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "maker:rebecca")))),
        )
        assertEquals(
            "https://123av.com/en/actresses/rei-kamiki",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "actress:rei-kamiki")))),
        )
        assertEquals(
            "https://123av.com/en/series/rei-2",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "series:rei-2")))),
        )

        assertEquals(
            "https://123av.com/en/search?keyword=FC2&sort=release_date",
            parser.filterUrl(filter = ContentListFilter(query = "  FC2  ")),
        )
        assertEquals(
            "https://123av.com/en/search?keyword=FC2&sort=recent",
            parser.filterUrl(order = SortOrder.ADDED, filter = ContentListFilter(query = "FC2")),
        )
        assertEquals(
            "https://123av.com/en/search?keyword=FC2&sort=relevant",
            parser.filterUrl(order = SortOrder.RELEVANCE, filter = ContentListFilter(query = "FC2")),
        )
        assertEquals(
            "https://123av.com/en/search?keyword=FC2&sort=release_date&page=2",
            parser.filterUrl(page = 2, filter = ContentListFilter(query = "FC2")),
        )
        assertEquals(
            "https://123av.com/en/search?keyword=two+words&sort=release_date",
            parser.filterUrl(filter = ContentListFilter(query = "two words")),
        )
        // 搜索页会忽略 year/type/分类/actress 数量，不能把这些参数带进搜索地址。
        assertEquals(
            "https://123av.com/en/search?keyword=FC2&sort=release_date",
            parser.filterUrl(
                filter = ContentListFilter(
                    query = "FC2",
                    year = 2020,
                    tags = linkedSetOf(
                        tag(parser, "genre:creampie"),
                        tag(parser, "type:uncensored"),
                        tag(parser, "actress-count:single"),
                    ),
                ),
            ),
        )
    }

    @Test
    fun `build list urls reject unsupported filter combinations`() {
        val (parser, _) = parser()

        val malformed = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(tags = setOf(tag(parser, "creampie"))),
            )
        }
        assertTrue(malformed.message.orEmpty().contains("creampie"))
        assertTrue(malformed.message.orEmpty().contains("https://123av.com/en"))

        val unknown = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(tags = setOf(tag(parser, "unknown:creampie"))),
            )
        }
        assertTrue(unknown.message.orEmpty().contains("unknown:creampie"))

        val badSlug = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(tags = setOf(tag(parser, "genre:bad/slug"))),
            )
        }
        assertTrue(badSlug.message.orEmpty().contains("genre:bad/slug"))

        val badType = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(tags = setOf(tag(parser, "type:other"))),
            )
        }
        assertTrue(badType.message.orEmpty().contains("type:other"))

        val badActressCount = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(tags = setOf(tag(parser, "actress-count:many"))),
            )
        }
        assertTrue(badActressCount.message.orEmpty().contains("actress-count:many"))

        val multipleCategories = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(
                    tags = linkedSetOf(
                        tag(parser, "genre:creampie"),
                        tag(parser, "tag:siro"),
                    ),
                ),
            )
        }
        assertTrue(multipleCategories.message.orEmpty().contains("only one category"))

        val multipleTypes = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(
                    tags = linkedSetOf(
                        tag(parser, "type:censored"),
                        tag(parser, "type:uncensored"),
                    ),
                ),
            )
        }
        assertTrue(multipleTypes.message.orEmpty().contains("only one type"))

        val multipleActressCounts = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(
                    tags = linkedSetOf(
                        tag(parser, "actress-count:single"),
                        tag(parser, "actress-count:multi"),
                    ),
                ),
            )
        }
        assertTrue(multipleActressCounts.message.orEmpty().contains("actress count"))

        val exclusion = assertThrows(ParseException::class.java) {
            parser.filterUrl(
                filter = ContentListFilter(tagsExclude = setOf(tag(parser, "genre:creampie"))),
            )
        }
        assertTrue(exclusion.message.orEmpty().contains("tag exclusion"))
    }

    @Test
    fun `build list urls reject traversal whitespace control and separator slugs`() {
        val (parser, _) = parser()

        val invalidKeys = listOf(
            "genre:../x",
            "actress:..",
            "maker:bad/slug",
            "series:bad\\slug",
            "tag:bad?query",
            "tag:bad#fragment",
            "tag:bad slug",
            "tag:bad\u0000control",
        )
        for (key in invalidKeys) {
            val rejected = assertThrows(ParseException::class.java) {
                parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, key))))
            }
            assertTrue(rejected.message.orEmpty().contains(key), "missing key in error for $key")
        }

        assertEquals(
            "https://123av.com/en/actresses/%E6%97%A5%E6%9C%AC%E8%AA%9E",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "actress:日本語")))),
        )
        assertEquals(
            "https://123av.com/en/makers/_sample-maker",
            parser.filterUrl(filter = ContentListFilter(tags = setOf(tag(parser, "maker:_sample-maker")))),
        )
    }

    @Test
    fun `unicode and underscore detail tags remain clickable and encoded`() = runBlocking {
        val unicodeDetailUrl = "https://123av.com/en/v/rebd-1091"
        val actressUrl = "https://123av.com/en/actresses/%E6%97%A5%E6%9C%AC%E8%AA%9E"
        val makerUrl = "https://123av.com/en/makers/_sample-maker"
        val seriesUrl = "https://123av.com/en/series/%E3%82%B7%E3%83%AA%E3%83%BC%E3%82%BA"
        val (parser, context) = parser(
            extra = linkedMapOf(
                unicodeDetailUrl to "av123/detail_unicode.html",
                actressUrl to "av123/list_generic.html",
                makerUrl to "av123/list_generic.html",
                seriesUrl to "av123/list_generic.html",
            ),
        )
        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
            .first { it.url == "/en/v/rebd-1091" }
        val details = parser.getDetails(item)
        val tags = details.tags.associateBy { it.key }

        val actressTag = tags.getValue("actress:日本語")
        val makerTag = tags.getValue("maker:_sample-maker")
        val seriesTag = tags.getValue("series:シリーズ")
        assertEquals("日本語", actressTag.title)
        assertEquals("_Sample Maker", makerTag.title)
        assertEquals("シリーズ", seriesTag.title)

        for ((filterTag, expectedUrl) in listOf(
            actressTag to actressUrl,
            makerTag to makerUrl,
            seriesTag to seriesUrl,
        )) {
            val filter = ContentListFilter(tags = setOf(filterTag))
            assertEquals(expectedUrl, parser.filterUrl(filter = filter))
            val page = parser.getListPage(1, SortOrder.NEWEST, filter)
            assertEquals(listOf("/en/v/rebd-1091"), page.map { it.url })
        }
        assertTrue(context.requests.containsAll(listOf(actressUrl, makerUrl, seriesUrl)))
    }

    @Test
    fun `list page parses cards and uses relative urls for ids`() = runBlocking {
        val (parser, context) = parser()

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf(listUrl), context.requests)
        assertEquals(2, items.size)
        val first = items[0]
        assertEquals(parser.generateUid("/en/v/rebd-1091"), first.id)
        assertEquals("Sample Release A & More", first.title)
        assertEquals("/en/v/rebd-1091", first.url)
        assertEquals("https://123av.com/en/v/rebd-1091", first.publicUrl)
        assertEquals("https://cdn.example/av123/cover-a.jpg?token=redacted", first.coverUrl)
        assertNull(first.largeCoverUrl)
        assertEquals("时长: 1:25:18", first.description)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(parser.source, first.source)
        assertTrue(first.altTitles.isEmpty())
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertNull(first.state)
        assertNull(first.chapters)

        val second = items[1]
        assertEquals(parser.generateUid(detailPath), second.id)
        assertEquals("FC2-PPV-5022365 — Sample Redacted Event", second.title)
        assertEquals(detailPath, second.url)
        assertEquals("https://123av.com$detailPath", second.publicUrl)
        assertEquals("https://cdn.example/av123/cover-fc2.jpg?token=redacted", second.coverUrl)
        assertEquals("时长: 1:11:47", second.description)
    }

    @Test
    fun `list pagination requests page two`() = runBlocking {
        val (parser, context) = parser()

        val items = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf(listPage2Url), context.requests)
        assertEquals(1, items.size)
        assertEquals("/en/v/rebd-1091", items.single().url)
    }

    @Test
    fun `non positive pages return empty without request`() = runBlocking {
        val (parser, context) = parser()

        assertTrue(parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(-1, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `out of range page returns empty before parsing cards`() = runBlocking {
        val page3Url = "https://123av.com/en/all?page=3"
        val (parser, context) = parser(
            extra = mapOf(page3Url to "av123/list_out_of_range.html"),
        )

        val items = parser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertTrue(items.isEmpty())
        assertEquals(listOf(page3Url), context.requests)
    }

    @Test
    fun `search parses real results and drops empty state recommendations`() = runBlocking {
        val (parser, context) = parser()

        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "FC2"))
        assertEquals(listOf(searchFc2Url), context.requests)
        assertEquals(2, hits.size)
        assertEquals(detailPath, hits[0].url)

        val garbageUrl = "https://123av.com/en/search?keyword=zzqxjvkwp&sort=release_date"
        val (emptyParser, emptyContext) = parser(
            extra = mapOf(garbageUrl to "av123/list_search_empty.html"),
        )
        val empty = emptyParser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp"))
        assertTrue(empty.isEmpty())
        assertEquals(listOf(garbageUrl), emptyContext.requests)
        assertEquals(1, emptyContext.requests.size)
    }

    @Test
    fun `list errors keep site context`() = runBlocking {
        val brokerUrl = "https://123av.com/en/genres/creampie"
        val (parser, _) = parser(
            extra = mapOf(brokerUrl to "av123/genres.html"),
        )

        val error = assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, "genre:creampie"))),
                )
            }
        }
        assertTrue(error.message.orEmpty().contains("123AV"))
        assertTrue(error.message.orEmpty().contains("list grid"))
        assertTrue(error.message.orEmpty().contains(brokerUrl))
    }

    @Test
    fun `detail parses metadata tags authors chapter and cover`() = runBlocking {
        val (parser, context) = parser()
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val item = list.first { it.url == detailPath }

        val details = parser.getDetails(item)

        assertEquals(listOf(listUrl, detailUrl), context.requests)
        assertEquals("FC2-PPV-5022365 — Sample Redacted Title", details.title)
        assertEquals(setOf("FC2-PPV-5022365"), details.altTitles)
        assertEquals("https://cdn.example/av123/cover-fc2.jpg?token=redacted", details.coverUrl)
        assertEquals("https://cdn.example/av123/cover-fc2.jpg?token=redacted", details.largeCoverUrl)
        assertEquals(setOf("Rei Kamiki"), details.authors)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(parser.source, details.source)
        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertEquals(item.publicUrl, details.publicUrl)
        assertNull(details.state)

        val description = details.description.orEmpty()
        assertTrue(description.contains("番号: FC2-PPV-5022365"))
        assertTrue(description.contains("类型: Uncensored"))
        assertTrue(description.contains("发行日期: 2026-12-15"))
        assertTrue(description.contains("时长: 1:11:47"))
        assertTrue(description.contains("演员: Rei Kamiki"))
        assertTrue(description.contains("片商: Rebecca"))
        assertTrue(description.contains("系列: Rei 2"))
        assertTrue(description.contains("分类:"))
        assertTrue(description.contains("Creampie"))
        assertTrue(description.contains("Amateur"))
        assertTrue(description.contains("标签:"))
        assertTrue(description.contains("Sample Tag"))

        val tags = details.tags.associateBy { it.key }
        assertEquals(
            setOf(
                "type:uncensored",
                "actress:rei-kamiki",
                "maker:rebecca",
                "series:rei-2",
                "genre:creampie",
                "genre:amateur",
                "tag:rebd",
                "tag:sample-tag",
            ),
            tags.keys,
        )
        assertEquals("Uncensored", tags["type:uncensored"]?.title)
        assertEquals("Rei Kamiki", tags["actress:rei-kamiki"]?.title)
        assertEquals("Rebecca", tags["maker:rebecca"]?.title)
        assertEquals("Rei 2", tags["series:rei-2"]?.title)
        assertEquals("Creampie", tags["genre:creampie"]?.title)
        assertEquals("Amateur", tags["genre:amateur"]?.title)
        assertEquals("Rebd", tags["tag:rebd"]?.title)
        assertEquals("Sample Tag", tags["tag:sample-tag"]?.title)
        assertTrue(details.tags.all { it.source == parser.source })

        val chapter = details.chapters?.single()
        assertNotNull(chapter)
        requireNotNull(chapter)
        assertEquals(parser.generateUid("$detailPath|video"), chapter.id)
        assertEquals("Watch", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(detailPath, chapter.url)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(parser.source, chapter.source)
        assertEquals(
            LocalDate.parse("2026-12-15").atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            chapter.uploadDate,
        )
    }

    @Test
    fun `pages resolver extracts dynamic embed origin token and stream headers`() = runBlocking {
        val (parser, context) = parser()
        val chapter = ContentChapter(
            id = parser.generateUid("$detailPath|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = detailPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)

        assertEquals(listOf(detailUrl, streamApiUrl), context.requests)
        val page = pages.single()
        assertEquals(
            "https://stream.example.test/hls/master.m3u8?token=redacted",
            page.url,
        )
        assertEquals(page.url, parser.getPageUrl(page))
        assertEquals("https://cdn.example/av123/cover-fc2.jpg?token=redacted", page.preview)
        assertEquals(parser.generateUid(page.url), page.id)
        assertEquals(parser.source, page.source)
        val headers = page.headers
        assertNotNull(headers)
        requireNotNull(headers)
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://embed.example.test/", headers["Referer"])
        assertEquals("https://embed.example.test", headers["Origin"])
    }

    @Test
    fun `pages resolver rejects missing player malformed stream and missing media`() = runBlocking {
        val (chapterParser, _) = parser()
        val chapter = ContentChapter(
            id = chapterParser.generateUid("$detailPath|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = detailPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = chapterParser.source,
        )

        val (noPlayerParser, _) = parser(
            extra = mapOf(detailUrl to "av123/genres.html"),
        )
        val noPlayer = assertThrows(ParseException::class.java) {
            runBlocking { noPlayerParser.getPages(chapter) }
        }
        assertTrue(noPlayer.message.orEmpty().contains("123AV"))
        assertTrue(noPlayer.message.orEmpty().contains("x-data"))
        assertTrue(noPlayer.message.orEmpty().contains(detailUrl))

        val (badJsonParser, _) = parser(
            extra = mapOf(streamApiUrl to "av123/genres.html"),
        )
        val badJson = assertThrows(ParseException::class.java) {
            runBlocking { badJsonParser.getPages(chapter) }
        }
        assertTrue(badJson.message.orEmpty().contains("123AV"))
        assertTrue(badJson.message.orEmpty().contains("stream response"))
        assertTrue(badJson.message.orEmpty().contains(streamApiUrl))

        val (noMediaParser, _) = parser(
            extra = mapOf(streamApiUrl to "av123/auth_anon.json"),
        )
        val noMedia = assertThrows(ParseException::class.java) {
            runBlocking { noMediaParser.getPages(chapter) }
        }
        assertTrue(noMedia.message.orEmpty().contains("field media missing"))
        assertTrue(noMedia.message.orEmpty().contains(streamApiUrl))
    }

    @Test
    fun `pages resolver rejects non https embed origin`() = runBlocking {
        val (parser, context) = parser(
            extra = mapOf(detailUrl to "av123/detail_http_embed.html"),
        )
        val chapter = ContentChapter(
            id = parser.generateUid("$detailPath|video"),
            title = "Watch",
            number = 1f,
            volume = 0,
            url = detailPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )

        val error = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter) }
        }
        val message = error.message.orEmpty()
        assertTrue(message.contains("123AV"))
        assertTrue(message.contains("embed url"))
        assertTrue(message.contains("https"))
        assertTrue(message.contains(detailUrl))
        assertEquals(listOf(detailUrl), context.requests)
    }

    @Test
    fun `auth provider reads session api`() = runBlocking {
        val (anonymousParser, anonymousContext) = parser()

        assertFalse(anonymousParser.isAuthorized())
        assertEquals(listOf(authMeUrl), anonymousContext.requests)
        val authError = assertThrows(AuthRequiredException::class.java) {
            runBlocking { anonymousParser.getUsername() }
        }
        assertNotNull(authError)
        assertEquals(listOf(authMeUrl, authMeUrl), anonymousContext.requests)

        val (userParser, userContext) = parser(
            extra = mapOf(authMeUrl to "av123/auth_user.json"),
        )
        assertTrue(userParser.isAuthorized())
        assertEquals("fixture-user", userParser.getUsername())
        assertEquals(listOf(authMeUrl, authMeUrl), userContext.requests)
    }

    @Test
    fun `auth provider handles 401 malformed json and custom domain`() = runBlocking {
        val (unauthorizedParser, _) = parser(responseCodes = mapOf(authMeUrl to 401))
        assertFalse(unauthorizedParser.isAuthorized())
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { unauthorizedParser.getUsername() }
        }

        val (malformedParser, _) = parser(
            extra = mapOf(authMeUrl to "av123/genres.html"),
        )
        val malformed = assertThrows(ParseException::class.java) {
            runBlocking { malformedParser.isAuthorized() }
        }
        assertTrue(malformed.message.orEmpty().contains("123AV"))
        assertTrue(malformed.message.orEmpty().contains("auth response"))
        assertTrue(malformed.message.orEmpty().contains(authMeUrl))

        val mirrorAuthUrl = "https://mirror.example/api/v1/auth/me"
        val (mirrorParser, mirrorContext) = parser(
            extra = mapOf(mirrorAuthUrl to "av123/auth_user.json"),
        )
        (mirrorParser.config as SourceConfigMock).set(mirrorParser.configKeyDomain, "mirror.example")
        assertTrue(mirrorParser.isAuthorized())
        assertEquals("fixture-user", mirrorParser.getUsername())
        assertEquals(listOf(mirrorAuthUrl, mirrorAuthUrl), mirrorContext.requests)
    }
}
