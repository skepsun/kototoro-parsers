package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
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
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.util.EnumSet
import java.util.Locale

/**
 * CAM4 离线回归覆盖。
 *
 * 夹具均为按真实 GraphQL 与 streamInfo 响应裁剪、脱敏的合成数据；
 * 真实网络冒烟见 [Cam4IntegrationTest]，本类不访问网络。
 */
class Cam4Test {

    private companion object {
        const val GRAPH_URL = "https://www.cam4.com/graph"
        const val JSON_TYPE = "application/json; charset=utf-8"

        fun streamUrl(username: String): String =
            "https://www.cam4.com/rest/v1.0/profile/$username/streamInfo"

        fun readFixture(path: String): String =
            Cam4Test::class.java.getResourceAsStream("/fixtures/$path")
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?: error("Missing fixture: $path")
    }

    /**
     * 所有 GraphQL 请求都指向同一个 `/graph` URL，由请求体分派到不同夹具；
     * 请求体与请求头会记录下来供断言。
     */
    private class RecordingContext(
        private val graphFixture: (JSONObject) -> String = { "cam4/list_page1.json" },
        extraFixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        private val bodyOverride: ((Request) -> String?)? = null,
    ) {
        val requestBodies = mutableListOf<JSONObject>()
        val requestHeaders = mutableListOf<Headers>()
        val context: OfflineContentLoaderContext

        init {
            val fixtures = linkedMapOf(GRAPH_URL to "cam4/list_page1.json").apply {
                putAll(extraFixtures)
            }
            val responseTypes = fixtures.keys.associateWith { JSON_TYPE }
            context = OfflineContentLoaderContext(
                fixtures = fixtures,
                responseCodes = responseCodes,
                responseTypes = responseTypes,
                transformBody = { request, body ->
                    val isGraph = request.url.encodedPath == "/graph"
                    val requestJson = if (isGraph) {
                        val raw = Buffer().also { buffer -> request.body?.writeTo(buffer) }.readUtf8()
                        JSONObject(raw).also { requestBodies += it }
                    } else {
                        null
                    }
                    requestHeaders += request.headers
                    val override = bodyOverride?.invoke(request)
                    when {
                        override != null -> override
                        requestJson != null -> readFixture(graphFixture(requestJson))
                        else -> body
                    }
                },
            )
        }

        fun parser(): Cam4 = Cam4(context)
        fun requests(): List<String> = context.requests
    }

    private fun JSONArray.strings(): List<String> =
        (0 until length()).map { getString(it) }

    private fun Cam4.chapter(url: String): ContentChapter = ContentChapter(
        id = generateUid("$url/live"),
        title = "Live",
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = source,
    )

    private fun Cam4.seedContent(url: String, title: String = "Fixture"): Content = Content(
        id = generateUid(url),
        title = title,
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://www.cam4.com$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = "https://cdn.cam4.test/posters/seed.jpg",
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        largeCoverUrl = "https://cdn.cam4.test/posters/seed_large.jpg",
        description = "Seed description",
        source = source,
    )

    @Test
    fun `capabilities domain config and headers match site`() {
        val parser = RecordingContext().parser()

        assertEquals(ContentParserSource.CAM4, parser.source)
        assertEquals("www.cam4.com", parser.domain)
        assertEquals(listOf("www.cam4.com", "cam4.com"), parser.configKeyDomain.presetValues.toList())
        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertTrue(configKeys.contains(parser.configKeyDomain))
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("application/json, text/plain, */*", headers["Accept"])
        assertEquals("en", headers["Accept-Language"])
        assertEquals("https://www.cam4.com/", headers["Referer"])
        assertEquals("https://www.cam4.com", headers["Origin"])

        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(
            setOf(SortOrder.POPULARITY, SortOrder.POPULARITY_ASC, SortOrder.NEWEST),
            parser.availableSortOrders,
        )
        assertTrue(parser.availableSortOrders.isNotEmpty())

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
    }

    @Test
    fun `list keeps only public rooms and maps fields`() = runBlocking {
        val recording = RecordingContext()
        val parser = recording.parser()

        val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)

        assertEquals(listOf("fixture_public", "fixture_nocover"), list.map { it.title })
        assertEquals(listOf(GRAPH_URL), recording.requests())
        val first = list.first()
        assertEquals(ContentParserSource.CAM4, first.source)
        assertEquals(parser.generateUid("fixture_public"), first.id)
        assertEquals("/u/fixture_public", first.url)
        assertEquals("https://www.cam4.com/u/fixture_public", first.publicUrl)
        assertEquals("fixture_public", first.title)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentState.ONGOING, first.state)
        assertEquals(setOf("fixture_public"), first.authors)
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.description)
        assertEquals("https://cdn.cam4.test/posters/fixture_public.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(
            setOf("gender:female", "tag:milf", "tag:big-tits"),
            first.tags.map { it.key }.toSet(),
        )
        assertEquals("Female", first.tags.first { it.key == "gender:female" }.title)
        assertEquals("Milf", first.tags.first { it.key == "tag:milf" }.title)
        assertEquals("Big Tits", first.tags.first { it.key == "tag:big-tits" }.title)
        assertTrue(first.tags.all { it.source == parser.source })

        val second = list[1]
        assertNull(second.coverUrl)
        assertNull(second.largeCoverUrl)
        assertEquals(setOf("gender:male"), second.tags.map { it.key }.toSet())
        assertTrue(list.none { it.title == "fixture_private" })

        val body = recording.requestBodies.single()
        assertTrue(body.isNull("operationName"))
        val input = body.getJSONObject("variables").getJSONObject("input")
        assertEquals("trending", input.getString("orderBy"))
        assertTrue(input.getJSONArray("filters").isEmpty)
        assertFalse(input.has("gender"))
        assertFalse(input.has("tag"))
        val cursor = input.getJSONObject("cursor")
        assertEquals(60, cursor.getInt("first"))
        assertEquals(0, cursor.getInt("offset"))

        val headers = recording.requestHeaders.single()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://www.cam4.com/", headers["Referer"])
        assertEquals("https://www.cam4.com", headers["Origin"])
        assertEquals("application/json, text/plain, */*", headers["Accept"])
    }

    @Test
    fun `domain change updates request urls but keeps stable ids`() = runBlocking {
        val defaultItem = RecordingContext().parser()
            .getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            .first()

        val mirror = "mirror.cam4.test"
        val graphUrl = "https://$mirror/graph"
        val streamUrl = "https://$mirror/rest/v1.0/profile/fixture_public/streamInfo"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                graphUrl to "cam4/list_page1.json",
                streamUrl to "cam4/stream_info_hls.json",
            ),
            responseTypes = mapOf(
                graphUrl to JSON_TYPE,
                streamUrl to JSON_TYPE,
            ),
        )
        val parser = Cam4(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)

        val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        val item = list.first()
        assertEquals(defaultItem.id, item.id)
        assertEquals("/u/fixture_public", item.url)
        assertEquals("https://$mirror/u/fixture_public", item.publicUrl)
        assertEquals("https://$mirror/", parser.getRequestHeaders()["Referer"])
        assertEquals("https://$mirror", parser.getRequestHeaders()["Origin"])
        assertEquals(graphUrl, parser.graphUrl())
        assertEquals(streamUrl, parser.streamInfoUrl("fixture_public"))

        val page = parser.getPages(parser.chapter(item.url)).single()
        assertEquals(parser.generateUid("fixture_public"), page.id)
        assertEquals("https://hls.cam4.test/live/fixture_public/index.m3u8", page.url)
        assertEquals("https://$mirror/", page.headers?.get("Referer"))
        assertEquals(listOf(graphUrl, streamUrl), context.requests)
    }

    @Test
    fun `list request maps sort filters gender tag and locale`() = runBlocking {
        val recording = RecordingContext()
        val parser = recording.parser()
        val filter = ContentListFilter(
            tags = linkedSetOf(
                ContentTag("Female", "gender:female", parser.source),
                ContentTag("English", "filter:english", parser.source),
                ContentTag("Brazil", "filter:brazil", parser.source),
                ContentTag("Milf", "tag:milf", parser.source),
                ContentTag("Big Tits", "tag:big-tits", parser.source),
            ),
            locale = Locale.forLanguageTag("bn"),
        )

        parser.getListPage(1, SortOrder.POPULARITY, filter)

        val input = recording.requestBodies.single()
            .getJSONObject("variables").getJSONObject("input")
        assertEquals("trending", input.getString("orderBy"))
        assertEquals(listOf("english", "brazil", "bengali"), input.getJSONArray("filters").strings())
        assertEquals("female", input.getString("gender"))
        assertEquals("milf", input.getString("tag"))
        assertEquals(60, input.getJSONObject("cursor").getInt("first"))
        assertEquals(0, input.getJSONObject("cursor").getInt("offset"))

        val expectedOrders = linkedMapOf(
            SortOrder.POPULARITY to "trending",
            SortOrder.POPULARITY_ASC to "leastViewers",
            SortOrder.NEWEST to "recent",
            SortOrder.UPDATED to "trending",
        )
        val orderRecording = RecordingContext()
        val orderParser = orderRecording.parser()
        for ((order, _) in expectedOrders) {
            orderParser.getListPage(1, order, ContentListFilter.EMPTY)
        }
        assertEquals(
            expectedOrders.values.toList(),
            orderRecording.requestBodies.map {
                it.getJSONObject("variables").getJSONObject("input").getString("orderBy")
            },
        )
        assertTrue(
            orderRecording.requestBodies.all {
                it.getJSONObject("variables").getJSONObject("input").getJSONArray("filters").isEmpty
            },
        )

        val localeRecording = RecordingContext()
        val localeParser = localeRecording.parser()
        localeParser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(locale = Locale.ENGLISH),
        )
        val localeInput = localeRecording.requestBodies.single()
            .getJSONObject("variables").getJSONObject("input")
        assertEquals(listOf("english"), localeInput.getJSONArray("filters").strings())
        assertEquals("recent", localeInput.getString("orderBy"))
    }

    @Test
    fun `pagination uses offset and guards out of range pages`() = runBlocking {
        val recording = RecordingContext(
            graphFixture = { body ->
                val offset = body.getJSONObject("variables")
                    .getJSONObject("input")
                    .getJSONObject("cursor")
                    .getInt("offset")
                if (offset == 60) "cam4/list_page2.json" else "cam4/list_page1.json"
            },
        )
        val parser = recording.parser()

        val page1 = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        val page2 = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf("fixture_public", "fixture_nocover"), page1.map { it.title })
        assertEquals(listOf("fixture_page2"), page2.map { it.title })
        val offsets = recording.requestBodies.map {
            val cursor = it.getJSONObject("variables").getJSONObject("input").getJSONObject("cursor")
            assertEquals(60, cursor.getInt("first"))
            cursor.getInt("offset")
        }
        assertEquals(listOf(0, 60), offsets)

        val outOfRangeRecording = RecordingContext()
        val outOfRangeParser = outOfRangeRecording.parser()
        assertTrue(
            outOfRangeParser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty(),
        )
        assertEquals(1, outOfRangeRecording.requests().size)
        assertEquals(
            60,
            outOfRangeRecording.requestBodies.single()
                .getJSONObject("variables").getJSONObject("input")
                .getJSONObject("cursor").getInt("offset"),
        )

        val emptyRecording = RecordingContext(graphFixture = { "cam4/list_empty.json" })
        assertTrue(
            emptyRecording.parser().getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty(),
        )
        assertEquals(1, emptyRecording.requests().size)

        val skippedRecording = RecordingContext()
        val skippedParser = skippedRecording.parser()
        assertTrue(skippedParser.getListPage(0, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertTrue(skippedParser.getListPage(-1, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty())
        assertTrue(skippedRecording.requests().isEmpty())
    }

    @Test
    fun `search sends native query caches cursor and filters public rooms`() = runBlocking {
        val recording = RecordingContext(
            graphFixture = { body ->
                if (body.optString("operationName") == "getLiveSearchResults") {
                    val variables = body.getJSONObject("variables")
                    val cursor = if (variables.has("cursor") && !variables.isNull("cursor")) {
                        variables.getString("cursor")
                    } else {
                        null
                    }
                    when {
                        cursor == "cursor_page_2" -> "cam4/search_page2.json"
                        variables.getString("term") == "zzqxjvbnmk" -> "cam4/search_empty.json"
                        else -> "cam4/search_page1.json"
                    }
                } else {
                    "cam4/list_page1.json"
                }
            },
        )
        val parser = recording.parser()

        val first = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "Rin"))
        assertEquals(listOf("fixture_search_public"), first.map { it.title })
        assertEquals(
            setOf("gender:female", "tag:milf"),
            first.single().tags.map { it.key }.toSet(),
        )
        assertEquals("https://cdn.cam4.test/posters/fixture_search_public.jpg", first.single().coverUrl)
        val firstBody = recording.requestBodies.single()
        assertEquals("getLiveSearchResults", firstBody.getString("operationName"))
        assertTrue(firstBody.getString("query").contains("getLiveSearchResults"))
        val firstVariables = firstBody.getJSONObject("variables")
        assertEquals("Rin", firstVariables.getString("term"))
        assertEquals(50, firstVariables.getInt("size"))
        assertEquals("all", firstVariables.getString("genderPreference"))
        assertFalse(firstVariables.has("cursor"))
        assertEquals(listOf(GRAPH_URL), recording.requests())

        val second = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter(query = "Rin"))
        assertEquals(listOf("fixture_search_public2"), second.map { it.title })
        val secondVariables = recording.requestBodies[1].getJSONObject("variables")
        assertEquals("Rin", secondVariables.getString("term"))
        assertEquals("cursor_page_2", secondVariables.getString("cursor"))
        assertEquals(50, secondVariables.getInt("size"))
        assertEquals("all", secondVariables.getString("genderPreference"))
        assertEquals(2, recording.requests().size)

        assertTrue(parser.getListPage(3, SortOrder.POPULARITY, ContentListFilter(query = "Rin")).isEmpty())
        assertEquals(2, recording.requests().size)

        assertTrue(
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "zzqxjvbnmk")).isEmpty(),
        )
        assertEquals("zzqxjvbnmk", recording.requestBodies[2].getJSONObject("variables").getString("term"))
        assertEquals(3, recording.requests().size)

        val shortRecording = RecordingContext()
        val shortParser = shortRecording.parser()
        assertTrue(shortParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "ab")).isEmpty())
        assertTrue(shortParser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "   ")).isEmpty())
        assertTrue(shortParser.getListPage(0, SortOrder.POPULARITY, ContentListFilter(query = "Rin")).isEmpty())
        assertTrue(shortRecording.requests().isEmpty())
    }

    @Test
    fun `cold search parser replays cursors to reach requested page`() = runBlocking {
        val recording = RecordingContext(
            graphFixture = { body ->
                if (body.optString("operationName") == "getLiveSearchResults") {
                    val variables = body.getJSONObject("variables")
                    val cursor = if (variables.has("cursor") && !variables.isNull("cursor")) {
                        variables.getString("cursor")
                    } else {
                        null
                    }
                    if (cursor == "cursor_page_2") {
                        "cam4/search_page2.json"
                    } else {
                        "cam4/search_page1.json"
                    }
                } else {
                    "cam4/list_page1.json"
                }
            },
        )
        val parser = recording.parser()

        val page2 = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter(query = "Rin"))

        assertEquals(listOf("fixture_search_public2"), page2.map { it.title })
        assertEquals(2, recording.requestBodies.size)
        assertFalse(recording.requestBodies[0].getJSONObject("variables").has("cursor"))
        assertEquals(
            "cursor_page_2",
            recording.requestBodies[1].getJSONObject("variables").getString("cursor"),
        )

        val noNextRecording = RecordingContext(
            graphFixture = { body ->
                if (body.optString("operationName") == "getLiveSearchResults") {
                    "cam4/search_empty.json"
                } else {
                    "cam4/list_page1.json"
                }
            },
        )
        assertTrue(
            noNextRecording.parser()
                .getListPage(2, SortOrder.POPULARITY, ContentListFilter(query = "Rin"))
                .isEmpty(),
        )
        assertEquals(1, noNextRecording.requestBodies.size)

        val deepRecording = RecordingContext()
        val deepError = assertThrows<ParseException> {
            runBlocking {
                deepRecording.parser()
                    .getListPage(100, SortOrder.POPULARITY, ContentListFilter(query = "Rin"))
            }
        }
        assertTrue(deepError.shortMessage.orEmpty().contains("page 100"))
        assertEquals(GRAPH_URL, deepError.url)
        assertTrue(deepRecording.requests().isEmpty())
    }

    @Test
    fun `search cursor cache bounds LRU groups and expires entries`() {
        var now = 1_000L
        val cache = Cam4SearchCursorCache(
            maxGroups = 2,
            ttlMillis = 1_000L,
            now = { now },
        )

        cache.put("a", 2, "cursor_a")
        cache.put("b", 2, "cursor_b")
        assertEquals("cursor_a", cache.get("a", 2))
        cache.put("c", 2, "cursor_c")
        assertNull(cache.get("b", 2))
        assertEquals("cursor_a", cache.get("a", 2))
        assertEquals("cursor_c", cache.get("c", 2))

        now += 1_000L
        assertNull(cache.get("a", 2))
        assertNull(cache.get("c", 2))
    }

    @Test
    fun `search maps single gender preference and ignores other filters`() = runBlocking {
        val recording = RecordingContext(
            graphFixture = { body ->
                if (body.optString("operationName") == "getLiveSearchResults") {
                    "cam4/search_page1.json"
                } else {
                    "cam4/list_page1.json"
                }
            },
        )
        val parser = recording.parser()
        val filter = ContentListFilter(
            query = "Rin",
            tags = linkedSetOf(
                ContentTag("Male", "gender:male", parser.source),
                ContentTag("Taiwan", "filter:taiwan", parser.source),
                ContentTag("Milf", "tag:milf", parser.source),
            ),
            locale = Locale.ENGLISH,
        )

        val result = parser.getListPage(1, SortOrder.POPULARITY, filter)
        assertEquals(listOf("fixture_search_public"), result.map { it.title })
        val body = recording.requestBodies.single()
        val variables = body.getJSONObject("variables")
        assertEquals("male", variables.getString("genderPreference"))
        assertEquals(setOf("genderPreference", "size", "term"), variables.keySet())
        assertFalse(variables.has("filters"))
        assertFalse(variables.has("tag"))
        assertFalse(variables.has("gender"))
        assertFalse(body.getString("query").contains("broadcasts"))
    }

    @Test
    fun `search malformed response throws contextual parse error`() {
        val recording = RecordingContext(
            bodyOverride = { request ->
                if (request.url.encodedPath == "/graph") {
                    """{"data":{"search":{}}}"""
                } else {
                    null
                }
            },
        )
        val parser = recording.parser()
        val error = assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "Rin"))
            }
        }
        assertTrue(error.shortMessage.orEmpty().contains("search"))
        assertEquals(GRAPH_URL, error.url)
    }

    @Test
    fun `filter options expose real groups locales and are cached`() = runBlocking {
        val recording = RecordingContext(
            graphFixture = { body ->
                if (body.getString("query").contains("FilterOptions")) {
                    "cam4/filters.json"
                } else {
                    "cam4/list_page1.json"
                }
            },
        )
        val parser = recording.parser()

        val options = parser.getFilterOptions()

        assertEquals(
            listOf("Gender", "Popular Filters", "Language", "Country", "Tags"),
            options.tagGroups.map { it.title },
        )
        assertTrue(options.tagGroups.none { it.title == "Show Type" })
        val tagsByKey = options.availableTags.associateBy { it.key }
        assertEquals(options.availableTags.size, tagsByKey.size)
        assertEquals(
            listOf("gender:female", "gender:male", "gender:transgender", "gender:couple"),
            options.tagGroups.first { it.title == "Gender" }.tags.map { it.key },
        )
        assertEquals("Female", tagsByKey.getValue("gender:female").title)
        assertEquals("Couple", tagsByKey.getValue("gender:couple").title)
        assertTrue(options.tagGroups.first { it.title == "Gender" }.isExclusive)
        assertFalse(options.tagGroups.first { it.title == "Popular Filters" }.isExclusive)
        assertFalse(options.tagGroups.first { it.title == "Language" }.isExclusive)
        assertFalse(options.tagGroups.first { it.title == "Country" }.isExclusive)
        assertTrue(options.tagGroups.first { it.title == "Tags" }.isExclusive)
        assertEquals(
            listOf("filter:taiwan", "filter:c2c"),
            options.tagGroups.first { it.title == "Popular Filters" }.tags.map { it.key },
        )
        assertEquals(
            listOf("filter:english", "filter:japanese", "filter:bengali"),
            options.tagGroups.first { it.title == "Language" }.tags.map { it.key },
        )
        assertEquals(
            listOf("filter:brazil"),
            options.tagGroups.first { it.title == "Country" }.tags.map { it.key },
        )
        assertEquals(
            listOf("tag:milf", "tag:big-tits", "tag:c2c"),
            options.tagGroups.first { it.title == "Tags" }.tags.map { it.key },
        )
        assertEquals("Taiwan", tagsByKey.getValue("filter:taiwan").title)
        assertEquals("English", tagsByKey.getValue("filter:english").title)
        assertEquals("Bengali", tagsByKey.getValue("filter:bengali").title)
        assertEquals("Brazil", tagsByKey.getValue("filter:brazil").title)
        assertEquals("milf", tagsByKey.getValue("tag:milf").title)
        assertEquals("Big Tits", tagsByKey.getValue("tag:big-tits").title)
        assertEquals("C2C", tagsByKey.getValue("tag:c2c").title)
        assertTrue(options.availableTags.all { it.source == parser.source })

        assertEquals(
            setOf(Locale.ENGLISH, Locale.JAPANESE, Locale.forLanguageTag("bn")),
            options.availableLocales,
        )
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())

        val cached = parser.getFilterOptions()
        assertSame(options, cached)
        assertEquals(listOf(GRAPH_URL), recording.requests())
        val input = recording.requestBodies.single()
            .getJSONObject("variables").getJSONObject("input")
        assertEquals("trending", input.getString("orderBy"))
        assertFalse(input.has("filters"))
        val cursor = input.getJSONObject("cursor")
        assertEquals(1, cursor.getInt("first"))
        assertEquals(0, cursor.getInt("offset"))
    }

    @Test
    fun `filter options persist language slug mapping for list filters`() = runBlocking {
        val recording = RecordingContext(
            graphFixture = { body ->
                if (body.getString("query").contains("FilterOptions")) {
                    "cam4/filters_language_map.json"
                } else {
                    "cam4/list_page1.json"
                }
            },
        )
        val parser = recording.parser()
        val locale = Locale.forLanguageTag("zh")

        val options = parser.getFilterOptions()
        assertTrue(locale in options.availableLocales)

        parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(locale = locale))

        val input = recording.requestBodies.last()
            .getJSONObject("variables").getJSONObject("input")
        assertEquals(listOf("mandarin"), input.getJSONArray("filters").strings())
    }

    @Test
    fun `details and pages expose hls metadata and request headers`(): Unit = runBlocking {
        val recording = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_public") to "cam4/stream_info_hls.json"),
        )
        val parser = recording.parser()
        val item = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)

        assertEquals(item.id, details.id)
        assertEquals("fixture_public", details.title)
        assertEquals("/u/fixture_public", details.url)
        assertEquals("https://www.cam4.com/u/fixture_public", details.publicUrl)
        assertEquals(ContentParserSource.CAM4, details.source)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentState.ONGOING, details.state)
        assertEquals(setOf("fixture_public"), details.authors)
        assertEquals(item.coverUrl, details.coverUrl)
        assertEquals(item.coverUrl, details.largeCoverUrl)
        assertEquals(item.tags, details.tags)
        assertNull(details.description)
        assertEquals(1, details.chapters?.size)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("fixture_public/live"), chapter.id)
        assertEquals("Live", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(item.url, chapter.url)
        assertEquals(parser.source, chapter.source)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(0L, chapter.uploadDate)

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(parser.generateUid("fixture_public"), page.id)
        assertEquals("https://hls.cam4.test/live/fixture_public/index.m3u8", page.url)
        assertNull(page.preview)
        assertEquals(parser.source, page.source)
        assertEquals(
            mapOf(
                "User-Agent" to UserAgents.CHROME_DESKTOP,
                "Referer" to "https://www.cam4.com/",
            ),
            page.headers,
        )
        assertEquals(
            listOf(GRAPH_URL, streamUrl("fixture_public"), streamUrl("fixture_public")),
            recording.requests(),
        )
        val streamHeaders = recording.requestHeaders[1]
        assertEquals(UserAgents.CHROME_DESKTOP, streamHeaders["User-Agent"])
        assertEquals("https://www.cam4.com/", streamHeaders["Referer"])
        assertEquals("https://www.cam4.com", streamHeaders["Origin"])
        assertEquals("application/json, text/plain, */*", streamHeaders["Accept"])
        assertEquals(recording.requestHeaders[1], recording.requestHeaders[2])
    }

    @Test
    fun `details and pages accept alternate url forms and edge fallback`(): Unit = runBlocking {
        val recording = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_edge") to "cam4/stream_info_edge.json"),
        )
        val parser = recording.parser()
        val forms = listOf(
            "/u/fixture_edge",
            "/profile/fixture_edge",
            "fixture_edge",
            "https://www.cam4.com/u/fixture_edge",
        )
        for (form in forms) {
            val page = parser.getPages(parser.chapter(form)).single()
            assertEquals(parser.generateUid("fixture_edge"), page.id)
            assertEquals("https://hls.cam4.test/live/fixture_edge/index.m3u8", page.url)
        }
        assertEquals(List(forms.size) { streamUrl("fixture_edge") }, recording.requests())

        val detailsRecording = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_edge") to "cam4/stream_info_edge.json"),
        )
        val detailsParser = detailsRecording.parser()
        val details = detailsParser.getDetails(
            detailsParser.seedContent("/profile/fixture_edge", title = "Old Title"),
        )
        assertEquals("fixture_edge", details.title)
        assertEquals("/profile/fixture_edge", details.url)
        assertEquals("https://www.cam4.com/u/fixture_edge", details.publicUrl)
        assertEquals(setOf("fixture_edge"), details.authors)
        assertEquals("https://cdn.cam4.test/posters/seed.jpg", details.coverUrl)
        assertEquals("https://cdn.cam4.test/posters/seed_large.jpg", details.largeCoverUrl)
        assertEquals("Seed description", details.description)
        assertEquals(listOf(streamUrl("fixture_edge")), detailsRecording.requests())
    }

    @Test
    fun `unavailable offline and malformed streams throw contextual errors`() {
        val noHls = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_nohls") to "cam4/stream_info_no_hls.json"),
        )
        val noHlsParser = noHls.parser()
        val noHlsError = assertThrows<ParseException> {
            runBlocking { noHlsParser.getPages(noHlsParser.chapter("/u/fixture_nohls")) }
        }
        assertTrue(noHlsError.shortMessage.orEmpty().contains("HLS"))
        assertEquals(streamUrl("fixture_nohls"), noHlsError.url)

        val detailsNoHls = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_nohls") to "cam4/stream_info_no_hls.json"),
        )
        val detailsNoHlsParser = detailsNoHls.parser()
        val detailsError = assertThrows<ParseException> {
            runBlocking {
                detailsNoHlsParser.getDetails(detailsNoHlsParser.seedContent("/u/fixture_nohls"))
            }
        }
        assertEquals(streamUrl("fixture_nohls"), detailsError.url)
        assertEquals(listOf(streamUrl("fixture_nohls")), detailsNoHls.requests())

        val empty = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_empty") to "cam4/stream_info_hls.json"),
            responseCodes = mapOf(streamUrl("fixture_empty") to 204),
            bodyOverride = { request ->
                if (request.url.toString() == streamUrl("fixture_empty")) "" else null
            },
        )
        val emptyParser = empty.parser()
        val emptyError = assertThrows<ParseException> {
            runBlocking { emptyParser.getPages(emptyParser.chapter("/u/fixture_empty")) }
        }
        assertTrue(emptyError.shortMessage.orEmpty().contains("empty"))
        assertEquals(streamUrl("fixture_empty"), emptyError.url)
        assertEquals(listOf(streamUrl("fixture_empty")), empty.requests())

        val malformed = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_bad") to "cam4/stream_info_hls.json"),
            bodyOverride = { request ->
                if (request.url.toString() == streamUrl("fixture_bad")) "{not-json" else null
            },
        )
        val malformedParser = malformed.parser()
        val malformedError = assertThrows<ParseException> {
            runBlocking { malformedParser.getPages(malformedParser.chapter("/u/fixture_bad")) }
        }
        assertTrue(malformedError.cause is JSONException)
        assertEquals(streamUrl("fixture_bad"), malformedError.url)
    }

    @Test
    fun `invalid urls graph errors and http failures preserve semantics`() {
        val invalidRecording = RecordingContext()
        val invalidParser = invalidRecording.parser()
        val contentError = assertThrows<ParseException> {
            runBlocking { invalidParser.getDetails(invalidParser.seedContent("/u")) }
        }
        assertTrue(contentError.shortMessage.orEmpty().contains("username"))
        assertEquals("https://www.cam4.com/u", contentError.url)
        val chapterError = assertThrows<ParseException> {
            runBlocking { invalidParser.getPages(invalidParser.chapter("/profile/")) }
        }
        assertTrue(chapterError.shortMessage.orEmpty().contains("username"))
        assertEquals("/profile/", chapterError.url)
        assertTrue(invalidRecording.requests().isEmpty())

        val graphMalformed = RecordingContext(
            bodyOverride = { request ->
                if (request.url.encodedPath == "/graph") "{not-json" else null
            },
        )
        val malformedError = assertThrows<ParseException> {
            runBlocking {
                graphMalformed.parser().getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }
        }
        assertTrue(malformedError.cause is JSONException)
        assertEquals(GRAPH_URL, malformedError.url)

        val graphErrors = RecordingContext(graphFixture = { "cam4/graph_error.json" })
        val errorsError = assertThrows<ParseException> {
            runBlocking {
                graphErrors.parser().getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }
        }
        assertTrue(errorsError.shortMessage.orEmpty().contains("GraphQL error"))
        assertTrue(errorsError.shortMessage.orEmpty().contains("Synthetic GraphQL failure"))
        assertEquals(GRAPH_URL, errorsError.url)

        val missingFields = RecordingContext(graphFixture = { "cam4/list_missing_fields.json" })
        val missingError = assertThrows<ParseException> {
            runBlocking {
                missingFields.parser().getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }
        }
        assertTrue(missingError.shortMessage.orEmpty().contains("total"))
        assertEquals(GRAPH_URL, missingError.url)

        val filtersError = RecordingContext(graphFixture = { "cam4/list_missing_fields.json" })
        val missingOptionsError = assertThrows<ParseException> {
            runBlocking { filtersError.parser().getFilterOptions() }
        }
        assertTrue(missingOptionsError.shortMessage.orEmpty().contains("filter"))
        assertEquals(GRAPH_URL, missingOptionsError.url)

        val notFound = RecordingContext(responseCodes = mapOf(GRAPH_URL to 404))
        assertThrows<NotFoundException> {
            runBlocking {
                notFound.parser().getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }
        }
        val unauthorized = RecordingContext(responseCodes = mapOf(GRAPH_URL to 401))
        assertThrows<AuthRequiredException> {
            runBlocking {
                unauthorized.parser().getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
            }
        }

        val streamNotFound = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_public") to "cam4/stream_info_hls.json"),
            responseCodes = mapOf(streamUrl("fixture_public") to 404),
        )
        val streamNotFoundParser = streamNotFound.parser()
        assertThrows<NotFoundException> {
            runBlocking {
                streamNotFoundParser.getPages(streamNotFoundParser.chapter("/u/fixture_public"))
            }
        }
        val streamUnauthorized = RecordingContext(
            extraFixtures = mapOf(streamUrl("fixture_public") to "cam4/stream_info_hls.json"),
            responseCodes = mapOf(streamUrl("fixture_public") to 401),
        )
        val streamUnauthorizedParser = streamUnauthorized.parser()
        assertThrows<AuthRequiredException> {
            runBlocking {
                streamUnauthorizedParser.getPages(streamUnauthorizedParser.chapter("/u/fixture_public"))
            }
        }
    }
}
