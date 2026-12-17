package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONException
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
import org.skepsun.kototoro.parsers.config.ContentSourceConfig
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.newParser
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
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
import org.skepsun.kototoro.parsers.util.LinkResolver
import org.skepsun.kototoro.parsers.util.generateUid
import java.net.URLDecoder
import java.util.EnumSet

/**
 * XloveCam 离线回归覆盖。
 *
 * 夹具是依据站点公开列表/详情/app-data 结构裁剪并脱敏的合成响应，所有 URL 均为测试专用
 * `.test` 主机，不含真实昵称、图片、令牌或签名流地址；不发真实网络请求。
 */
class XloveCamTest {

    private companion object {
        const val JSON_TYPE = "application/json; charset=utf-8"
        const val HOME = "https://www.xlovecam.com/en/"

        fun listUrl(offset: Int): String =
            "https://www.xlovecam.com/en/performerAction/onlineList/?x-req=1&x-off-s=$offset"

        fun detailUrl(slug: String): String =
            "https://www.xlovecam.com/en/model/$slug/"

        fun jsonTypes(vararg urls: String): Map<String, String> =
            urls.associateWith { JSON_TYPE }
    }

    private fun seedContent(
        parser: XloveCam,
        url: String,
        title: String,
        id: Long = 1L,
    ): Content = Content(
        id = id,
        title = title,
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://www.xlovecam.com$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = "https://img.xlovecam.test/fallback.webp",
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        largeCoverUrl = "https://img.xlovecam.test/fallback.webp",
        description = "Seed description",
        source = parser.source,
    )

    private fun chapter(parser: XloveCam, url: String): ContentChapter = ContentChapter(
        id = 1L,
        title = null,
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = parser.source,
    )

    private fun bodyText(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun capturedContext(
        fixtures: Map<String, String>,
        responseTypes: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        bodies: MutableList<String>,
    ): OfflineContentLoaderContext = OfflineContentLoaderContext(
        fixtures = fixtures,
        responseTypes = responseTypes,
        responseCodes = responseCodes,
        transformBody = { request, body ->
            if (request.body != null) {
                bodies += bodyText(request)
            }
            body
        },
    )

    private fun newContext(
        fixtures: Map<String, String>,
        responseTypes: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
    ): OfflineContentLoaderContext = OfflineContentLoaderContext(
        fixtures = fixtures,
        responseTypes = responseTypes,
        responseCodes = responseCodes,
    )

    private fun parseForm(body: String): List<Pair<String, String>> = body
        .split('&')
        .filter { it.isNotEmpty() }
        .map { part ->
            val key = part.substringBefore('=')
            val value = part.substringAfter('=', "")
            URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
        }

    private fun formMap(body: String): Map<String, String> = parseForm(body).toMap()

    private fun filterGroups(body: String): Map<String, List<String>> = parseForm(body)
        .filter { it.first.startsWith("config[filter][") }
        .groupBy(
            keySelector = { it.first.substringAfter("config[filter][").substringBefore(']') },
            valueTransform = { it.second },
        )

    private fun filterPairCount(body: String): Int = parseForm(body)
        .count { it.first.startsWith("config[filter][") }

    @Test
    fun `config exposes domain presets user agent and real capabilities`() {
        val context = newContext(emptyMap())
        val parser = XloveCam(context)

        assertEquals(ContentParserSource.XLOVECAM, parser.source)
        assertEquals("www.xlovecam.com", parser.domain)
        assertEquals(
            listOf("www.xlovecam.com", "xlovecam.com"),
            parser.configKeyDomain.presetValues.toList(),
        )
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(parser.configKeyDomain in keys)
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(headers["Accept"].orEmpty().startsWith("application/json"))
        assertEquals("XMLHttpRequest", headers["X-Requested-With"])
        assertEquals("https://www.xlovecam.com/en/", headers["Referer"])
        assertEquals("https://www.xlovecam.com", headers["Origin"])

        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_WEEK,
                SortOrder.RATING,
                SortOrder.NEWEST,
                SortOrder.UPDATED,
                SortOrder.ALPHABETICAL,
                SortOrder.POPULARITY_MONTH,
                SortOrder.RATING_ASC,
                SortOrder.POPULARITY_YEAR,
            ),
            parser.availableSortOrders,
        )
        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertFalse(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertEquals(HOME, parser.filterOptionsUrl())
        assertEquals(listUrl(100), parser.listUrl(100))
    }

    private class ConfiguredOfflineContext(
        private val config: SourceConfigMock,
        private val fixtures: Map<String, String>,
        private val responseTypes: Map<String, String> = emptyMap(),
    ) : ContentLoaderContext() {
        val requests = mutableListOf<Request>()
        override val cookieJar: CookieJar = CookieJar.NO_COOKIES

        override val httpClient: OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val url = request.url.toString()
            val resource = requireNotNull(fixtures[url]) { "Unexpected offline request: $url" }
            val html = requireNotNull(javaClass.getResourceAsStream("/fixtures/$resource")) {
                "Missing fixture: $resource"
            }.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val contentType = responseTypes[url] ?: "text/html; charset=utf-8"
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", contentType)
                .body(html.toResponseBody(contentType.toMediaType()))
                .build()
        }.build()

        override fun getConfig(source: ContentSource): ContentSourceConfig = config
        override fun newParserInstance(source: ContentSource) = (source as ContentParserSource).newParser(this)
        override fun getDefaultUserAgent(): String = "Configured offline parser test"
        override fun newLinkResolver(link: HttpUrl): LinkResolver = error("Browser unavailable in offline tests")
        override fun requestBrowserAction(parser: ContentParser, url: String): Nothing =
            error("Browser unavailable in offline tests")

        @Deprecated("Provide a base url")
        override suspend fun evaluateJs(script: String): String? = error("JS unavailable in offline tests")
        override suspend fun evaluateJs(baseUrl: String, script: String): String? =
            error("JS unavailable in offline tests")

        override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response =
            error("Bitmap unavailable in offline tests")

        override fun createBitmap(width: Int, height: Int): Bitmap =
            error("Bitmap unavailable in offline tests")
    }

    @Test
    fun `custom domain and user agent are used for requests while ids stay stable`() = runBlocking {
        val config = SourceConfigMock()
        val mirror = "mirror.xlovecam.test"
        val mirrorList = "https://$mirror/en/performerAction/onlineList/?x-req=1&x-off-s=0"
        val mirrorDetail = "https://$mirror/en/model/auroratest/"
        val context = ConfiguredOfflineContext(
            config = config,
            fixtures = mapOf(
                mirrorList to "xlovecam/list_page1.json",
                mirrorDetail to "xlovecam/detail_public.html",
            ),
            responseTypes = jsonTypes(mirrorList),
        )
        val parser = XloveCam(context)
        config.set(parser.configKeyDomain, mirror)
        val userAgentKey = mutableListOf<ConfigKey<*>>().also { parser.onCreateConfig(it) }
            .filterIsInstance<ConfigKey.UserAgent>().single()
        config.set(userAgentKey, "CustomXloveAgent/1.0")

        assertEquals(mirror, parser.domain)
        assertEquals("https://$mirror/en/", parser.getRequestHeaders()["Referer"])

        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertEquals(listOf("AuroraTest", "BeaconTest", "PlainModel"), list.map { it.title })
        val first = list.first()
        assertEquals(parser.generateUid("model/1001"), first.id)
        assertEquals("/en/model/auroratest/", first.url)
        assertEquals("https://$mirror/en/model/auroratest/", first.publicUrl)

        val listRequest = context.requests.first()
        assertEquals("CustomXloveAgent/1.0", listRequest.header("User-Agent"))
        assertEquals("https://$mirror/en/", listRequest.header("Referer"))
        assertEquals("https://$mirror", listRequest.header("Origin"))
        assertEquals("XMLHttpRequest", listRequest.header("X-Requested-With"))

        val details = parser.getDetails(first)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("model/1001/live"), chapter.id)
        val page = parser.getPages(chapter).single()
        assertEquals(parser.generateUid("model/1001/live/stream"), page.id)
        assertEquals(
            "https://hls.xlovecam.test/free/synthetic-show-1/playlist.m3u8?token=synthetic",
            page.url,
        )
        assertEquals(
            mapOf(
                "User-Agent" to "CustomXloveAgent/1.0",
                "Referer" to "https://$mirror/",
                "Origin" to "https://$mirror",
            ),
            page.headers,
        )
        val detailRequest = context.requests[1]
        assertEquals("CustomXloveAgent/1.0", detailRequest.header("User-Agent"))
        assertEquals("https://$mirror/en/", detailRequest.header("Referer"))
        assertNull(detailRequest.header("X-Requested-With"))
    }

    @Test
    fun `all real sort orders map to their site ids and unknown order falls back to default`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_page1.json"),
            responseTypes = jsonTypes(listUrl(0)),
            bodies = bodies,
        )
        val parser = XloveCam(context)
        val expected = mapOf(
            SortOrder.POPULARITY to 35,
            SortOrder.POPULARITY_WEEK to 22,
            SortOrder.RATING to 5,
            SortOrder.NEWEST to 19,
            SortOrder.UPDATED to 20,
            SortOrder.ALPHABETICAL to 13,
            SortOrder.POPULARITY_MONTH to 6,
            SortOrder.RATING_ASC to 11,
            SortOrder.POPULARITY_YEAR to 29,
        )
        assertEquals(expected.keys, parser.availableSortOrders)
        for (order in expected.keys) {
            parser.getListPage(1, order, ContentListFilter.EMPTY)
        }
        val actualIds = bodies.map { formMap(it).getValue("config[sort][id]").toInt() }
        assertEquals(expected.values.toList(), actualIds)
        assertTrue(bodies.all { formMap(it)["config[nickname]"] == "" })
        assertTrue(bodies.all { formMap(it)["config[favorite]"] == "0" })
        assertTrue(bodies.all { formMap(it)["config[recent]"] == "0" })
        assertTrue(bodies.all { formMap(it)["config[vip]"] == "0" })
        assertTrue(bodies.all { formMap(it)["origin"] == "void" })
        assertTrue(bodies.all { formMap(it)["stat"] == "0" })

        val fallback = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertTrue(fallback.isNotEmpty())
        assertEquals("35", formMap(bodies.last())["config[sort][id]"])
    }

    @Test
    fun `filter options expose all site groups with stable keys and are cached`() = runBlocking {
        val context = newContext(
            fixtures = mapOf(HOME to "xlovecam/home.html"),
        )
        val parser = XloveCam(context)

        val options = parser.getFilterOptions()

        assertEquals(16, options.tagGroups.size)
        val groupTitles = options.tagGroups.map { it.title }
        assertEquals(
            listOf(
                "Discover",
                "Categories",
                "Ethnic Group",
                "Body Type",
                "Hair Colour",
                "Bust",
                "Sex Parts",
                "Rates",
                "Actions Panel",
                "Language",
                "Chat type",
                "Age",
                "Hair Length",
                "Eye Colour",
                "Height",
                "Weight",
            ),
            groupTitles,
        )
        assertTrue(options.tagGroups.all { !it.isExclusive })
        assertEquals(75, options.availableTags.size)
        assertEquals(options.availableTags.size, options.availableTags.map { it.key }.toSet().size)
        assertTrue(options.availableTags.all { it.source == parser.source })

        val byKey = options.availableTags.associateBy { it.key }
        assertEquals("Blonde", byKey.getValue("/en/models/blond/").title)
        assertEquals("Young women", byKey.getValue("/en/models/girls/").title)
        assertEquals("English", byKey.getValue("/en/models/speak-english/").title)
        assertEquals("Average boobs", byKey.getValue("101:2").title)
        assertEquals("< €1.00", byKey.getValue("203:1").title)
        assertEquals("> €4.00", byKey.getValue("203:5").title)
        assertEquals("Free chat", byKey.getValue("2:1").title)
        assertFalse(byKey.containsKey("2:2"))
        assertEquals(
            listOf("Free chat"),
            options.tagGroups.first { it.title == "Chat type" }.tags.map { it.title },
        )
        assertEquals(8, options.tagGroups.first { it.title == "Categories" }.tags.size)
        assertTrue(byKey.keys.none { it == "/en/" })

        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())

        assertSame(options, parser.getFilterOptions())
        val privateTagList = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(tags = setOf(ContentTag("Private shows", "2:2", parser.source))),
        )
        assertTrue(privateTagList.isEmpty())
        assertEquals(listOf(HOME), context.requests)
    }

    @Test
    fun `malformed filter home responses become contextual parse errors`() {
        val malformed = newContext(
            fixtures = mapOf(HOME to "xlovecam/home_malformed.html"),
        )
        val error = assertThrows<ParseException> {
            runBlocking { XloveCam(malformed).getFilterOptions() }
        }
        assertEquals(HOME, error.url)
        assertTrue(error.cause is JSONException)

        val missing = newContext(
            fixtures = mapOf(HOME to "xlovecam/home_missing_filter.html"),
        )
        val missingError = assertThrows<ParseException> {
            runBlocking { XloveCam(missing).getFilterOptions() }
        }
        assertEquals(HOME, missingError.url)
        assertTrue(missingError.shortMessage.orEmpty().contains("online.filter"))
    }

    @Test
    fun `browse adds implicit free chat filter and keeps only public live rooms`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(
                listUrl(0) to "xlovecam/list_page1.json",
                listUrl(100) to "xlovecam/list_page2.json",
            ),
            responseTypes = jsonTypes(listUrl(0), listUrl(100)),
            bodies = bodies,
        )
        val parser = XloveCam(context)

        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)

        assertEquals(listOf("AuroraTest", "BeaconTest", "PlainModel"), list.map { it.title })
        assertEquals(listOf(listUrl(0)), context.requests)
        val first = list.first()
        assertEquals(parser.generateUid("model/1001"), first.id)
        assertEquals("AuroraTest", first.title)
        assertTrue(first.altTitles.isEmpty())
        assertEquals("/en/model/auroratest/", first.url)
        assertEquals("https://www.xlovecam.com/en/model/auroratest/", first.publicUrl)
        assertEquals(0.9f, first.rating, 0.0001f)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals("https://img.xlovecam.test/models/1001.webp", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertTrue(first.tags.isEmpty())
        assertEquals(ContentState.ONGOING, first.state)
        assertEquals(setOf("AuroraTest"), first.authors)
        assertNull(first.description)
        assertNull(first.chapters)
        assertEquals(parser.source, first.source)

        val second = list[1]
        assertEquals(RATING_UNKNOWN, second.rating)
        assertNull(second.coverUrl)
        assertNull(second.largeCoverUrl)
        val third = list[2]
        assertNull(third.coverUrl)
        assertEquals("/en/model/plainmodel/", third.url)

        val firstForm = formMap(bodies.single())
        assertEquals("", firstForm["config[nickname]"])
        assertEquals("0", firstForm["config[favorite]"])
        assertEquals("0", firstForm["config[recent]"])
        assertEquals("0", firstForm["config[vip]"])
        assertEquals("35", firstForm["config[sort][id]"])
        assertEquals("0", firstForm["offset[from]"])
        assertEquals("100", firstForm["offset[length]"])
        assertEquals("void", firstForm["origin"])
        assertEquals("0", firstForm["stat"])
        assertEquals(mapOf("2" to listOf("1")), filterGroups(bodies.single()))
        assertEquals(1, filterPairCount(bodies.single()))

        val page2 = parser.getList(100, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertEquals(listOf("CinderTest"), page2.map { it.title })
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)
        assertEquals("100", formMap(bodies[1])["offset[from]"])
        assertEquals("100", formMap(bodies[1])["offset[length]"])
        assertEquals(mapOf("2" to listOf("1")), filterGroups(bodies[1]))

        val outOfRange = parser.getList(200, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(outOfRange.isEmpty())
        assertTrue(parser.getList(300, parser.defaultSortOrder, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)
    }

    @Test
    fun `mixed fixture response is client filtered and malformed list errors carry url`() {
        runBlocking {
            val context = newContext(
                fixtures = mapOf(listUrl(0) to "xlovecam/list_mixed.json"),
                responseTypes = jsonTypes(listUrl(0)),
            )
            val parser = XloveCam(context)
            val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
            assertEquals(listOf("MixedPublic"), list.map { it.title })
            assertEquals(listOf(listUrl(0)), context.requests)
        }

        val malformed = newContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_malformed.json"),
            responseTypes = jsonTypes(listUrl(0)),
        )
        val parseError = assertThrows<ParseException> {
            runBlocking { XloveCam(malformed).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl(0), parseError.url)
        assertTrue(parseError.cause is JSONException)

        val missingContent = newContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_missing_content.json"),
            responseTypes = jsonTypes(listUrl(0)),
        )
        val contentError = assertThrows<ParseException> {
            runBlocking { XloveCam(missingContent).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl(0), contentError.url)
        assertTrue(contentError.shortMessage.orEmpty().contains("content"))

        val missingList = newContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_missing_performer_list.json"),
            responseTypes = jsonTypes(listUrl(0)),
        )
        val listError = assertThrows<ParseException> {
            runBlocking { XloveCam(missingList).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl(0), listError.url)
        assertTrue(listError.shortMessage.orEmpty().contains("performerList"))
    }

    @Test
    fun `http errors propagate while invalid json becomes parse exception`() {
        val malformed = OfflineContentLoaderContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_page1.json"),
            responseTypes = jsonTypes(listUrl(0)),
            transformBody = { _, _ -> "{not-json" },
        )
        val parseError = assertThrows<ParseException> {
            runBlocking { XloveCam(malformed).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl(0), parseError.url)
        assertTrue(parseError.cause is JSONException)

        val notFoundContext = newContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_page1.json"),
            responseTypes = jsonTypes(listUrl(0)),
            responseCodes = mapOf(listUrl(0) to 404),
        )
        val notFound = assertThrows<NotFoundException> {
            runBlocking { XloveCam(notFoundContext).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(listUrl(0), notFound.url)

        val authContext = newContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_page1.json"),
            responseTypes = jsonTypes(listUrl(0)),
            responseCodes = mapOf(listUrl(0) to 401),
        )
        assertThrows<AuthRequiredException> {
            runBlocking { XloveCam(authContext).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
    }

    @Test
    fun `search sends only query and sort filters out non public rooms and paginates`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(
                listUrl(0) to "xlovecam/list_page1.json",
                listUrl(100) to "xlovecam/list_page2.json",
            ),
            responseTypes = jsonTypes(listUrl(0), listUrl(100)),
            bodies = bodies,
        )
        val parser = XloveCam(context)
        val filter = ContentListFilter(
            query = " auro ",
            tags = setOf(
                ContentTag("English", "/en/models/speak-english/", parser.source),
                ContentTag("Unknown", "unknown:tag", parser.source),
            ),
            tagsExclude = setOf(ContentTag("Blonde", "/en/models/blond/", parser.source)),
            states = setOf(ContentState.FINISHED),
        )

        val hit = parser.getList(0, parser.defaultSortOrder, filter)

        assertEquals(listOf("AuroraTest", "BeaconTest", "PlainModel"), hit.map { it.title })
        assertEquals(listOf(listUrl(0)), context.requests)
        val searchForm = formMap(bodies.single())
        assertEquals("auro", searchForm["config[nickname]"])
        assertEquals("35", searchForm["config[sort][id]"])
        assertEquals("0", searchForm["offset[from]"])
        assertEquals("100", searchForm["offset[length]"])
        assertTrue(filterGroups(bodies.single()).isEmpty())
        assertTrue(bodies.single().filterNot { it == '&' }.isNotEmpty())

        val page2 = parser.getList(100, parser.defaultSortOrder, filter)
        assertEquals(listOf("CinderTest"), page2.map { it.title })
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)
        assertEquals("auro", formMap(bodies[1])["config[nickname]"])
        assertEquals("100", formMap(bodies[1])["offset[from]"])
        assertTrue(filterGroups(bodies[1]).isEmpty())

        val outOfRange = parser.getList(200, parser.defaultSortOrder, filter)
        assertTrue(outOfRange.isEmpty())
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)
    }

    @Test
    fun `search hit fixture filters private and offline items`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_search_hit.json"),
            responseTypes = jsonTypes(listUrl(0)),
            bodies = bodies,
        )
        val parser = XloveCam(context)
        val hit = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "auro"))
        assertEquals(listOf("AuroraTest"), hit.map { it.title })
        assertEquals("auro", formMap(bodies.single())["config[nickname]"])
        assertTrue(filterGroups(bodies.single()).isEmpty())
        assertEquals(listOf(listUrl(0)), context.requests)
    }

    @Test
    fun `garbage search queries return empty without recommendations`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(listUrl(0) to "xlovecam/list_search_empty.json"),
            responseTypes = jsonTypes(listUrl(0)),
            bodies = bodies,
        )
        val parser = XloveCam(context)

        val first = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "zzqxjvkwp"),
        )
        val second = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "qwertyuiop987654"),
        )

        assertTrue(first.isEmpty())
        assertTrue(second.isEmpty())
        assertEquals(listOf(listUrl(0), listUrl(0)), context.requests)
        assertEquals(listOf("zzqxjvkwp", "qwertyuiop987654"), bodies.map { formMap(it)["config[nickname]"] })
        assertTrue(bodies.all { filterGroups(it).isEmpty() })
    }

    @Test
    fun `terminal page cache expires after ttl`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(
                listUrl(0) to "xlovecam/list_search_empty.json",
                listUrl(100) to "xlovecam/list_search_empty.json",
            ),
            responseTypes = jsonTypes(listUrl(0), listUrl(100)),
        )
        val parser = XloveCam(context)
        var now = 1_000L
        parser.cacheClock = { now }
        val filter = ContentListFilter(query = "dynamic")

        assertTrue(parser.getList(0, parser.defaultSortOrder, filter).isEmpty())
        assertTrue(parser.getList(100, parser.defaultSortOrder, filter).isEmpty())
        assertEquals(listOf(listUrl(0)), context.requests)

        now += 60_000L
        assertTrue(parser.getList(100, parser.defaultSortOrder, filter).isEmpty())
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)

        // TTL 过期后重新记录的终止页仍能阻止更后面的分页请求。
        assertTrue(parser.getList(200, parser.defaultSortOrder, filter).isEmpty())
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)
    }

    @Test
    fun `reloading first page clears stale terminal page`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(
                listUrl(0) to "xlovecam/list_page1.json",
                listUrl(100) to "xlovecam/list_page2.json",
            ),
            responseTypes = jsonTypes(listUrl(0), listUrl(100)),
        )
        val parser = XloveCam(context)

        parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        parser.getList(100, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(parser.getList(200, parser.defaultSortOrder, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(listUrl(0), listUrl(100)), context.requests)

        parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        parser.getList(100, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertEquals(
            listOf(listUrl(0), listUrl(100), listUrl(0), listUrl(100)),
            context.requests,
        )
    }

    @Test
    fun `terminal page cache evicts least recently used signatures`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(
                listUrl(0) to "xlovecam/list_search_empty.json",
                listUrl(100) to "xlovecam/list_search_empty.json",
            ),
            responseTypes = jsonTypes(listUrl(0), listUrl(100)),
        )
        val parser = XloveCam(context)
        parser.cacheClock = { 1_000L }

        repeat(128) { index ->
            parser.getList(
                0,
                parser.defaultSortOrder,
                ContentListFilter(query = "key$index"),
            )
        }
        assertEquals(128, context.requests.size)

        // 访问 key0 使其成为最近使用项，随后插入 key128 应淘汰最久未用的 key1。
        parser.getList(100, parser.defaultSortOrder, ContentListFilter(query = "key0"))
        assertEquals(128, context.requests.size)
        parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "key128"))
        assertEquals(129, context.requests.size)

        parser.getList(100, parser.defaultSortOrder, ContentListFilter(query = "key0"))
        assertEquals(129, context.requests.size)
        parser.getList(100, parser.defaultSortOrder, ContentListFilter(query = "key1"))
        assertEquals(130, context.requests.size)
        assertEquals(listUrl(100), context.requests.last())
    }

    @Test
    fun `tag filters send repeated group values and implicit free chat when needed`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(
                HOME to "xlovecam/home.html",
                listUrl(0) to "xlovecam/list_tag.json",
            ),
            responseTypes = jsonTypes(listUrl(0)),
            bodies = bodies,
        )
        val parser = XloveCam(context)
        val options = parser.getFilterOptions()
        val byKey = options.availableTags.associateBy { it.key }
        val blond = byKey.getValue("/en/models/blond/")
        val brunette = byKey.getValue("/en/models/brown-hair/")
        val youngWomen = byKey.getValue("/en/models/girls/")
        val lowRates = byKey.getValue("203:1")
        val freeChat = byKey.getValue("2:1")
        val averageBoobs = byKey.getValue("101:2")

        bodies.clear()
        val filtered = parser.getListPage(
            1,
            parser.defaultSortOrder,
            ContentListFilter(tags = setOf(blond, youngWomen, lowRates)),
        )
        assertEquals(listOf("TagMatch"), filtered.map { it.title })
        assertEquals(
            mapOf(
                "2" to listOf("1"),
                "10" to listOf("1"),
                "106" to listOf("1"),
                "203" to listOf("1"),
            ),
            filterGroups(bodies.last()),
        )

        parser.getListPage(
            1,
            parser.defaultSortOrder,
            ContentListFilter(tags = setOf(blond, brunette)),
        )
        assertEquals(
            mapOf(
                "2" to listOf("1"),
                "106" to listOf("1", "4"),
            ),
            filterGroups(bodies.last()),
        )

        parser.getListPage(
            1,
            parser.defaultSortOrder,
            ContentListFilter(tags = setOf(freeChat)),
        )
        assertEquals(mapOf("2" to listOf("1")), filterGroups(bodies.last()))
        assertEquals(1, filterPairCount(bodies.last()))

        parser.getListPage(
            1,
            parser.defaultSortOrder,
            ContentListFilter(tags = setOf(averageBoobs)),
        )
        assertEquals(
            mapOf(
                "2" to listOf("1"),
                "101" to listOf("2"),
            ),
            filterGroups(bodies.last()),
        )

        val unknownContext = newContext(
            fixtures = mapOf(
                HOME to "xlovecam/home.html",
                listUrl(0) to "xlovecam/list_tag.json",
            ),
            responseTypes = jsonTypes(listUrl(0)),
        )
        val unknownParser = XloveCam(unknownContext)
        val unknown = unknownParser.getListPage(
            1,
            unknownParser.defaultSortOrder,
            ContentListFilter(tags = setOf(ContentTag("Bogus", "bogus:tag", unknownParser.source))),
        )
        assertTrue(unknown.isEmpty())
        assertEquals(listOf(HOME), unknownContext.requests)
        val excluded = unknownParser.getListPage(
            1,
            unknownParser.defaultSortOrder,
            ContentListFilter(tagsExclude = setOf(blond)),
        )
        assertTrue(excluded.isEmpty())
        assertEquals(listOf(HOME), unknownContext.requests)
    }

    @Test
    fun `details expose public room metadata tags and stable live chapter`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(
                listUrl(0) to "xlovecam/list_page1.json",
                detailUrl("auroratest") to "xlovecam/detail_public.html",
            ),
            responseTypes = jsonTypes(listUrl(0)),
        )
        val parser = XloveCam(context)
        val item = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)

        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertEquals(item.publicUrl, details.publicUrl)
        assertEquals("AuroraTest", details.title)
        assertTrue(details.altTitles.isEmpty())
        assertEquals("Synthetic public room bio.", details.description)
        assertEquals("https://img.xlovecam.test/models/1001.webp", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(0.9f, details.rating, 0.0001f)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentState.ONGOING, details.state)
        assertEquals(setOf("AuroraTest"), details.authors)
        assertEquals(parser.source, details.source)
        assertEquals(
            mapOf(
                "/en/models/girls/" to "Young women",
                "/en/models/speak-english/" to "English",
                "/en/models/brown-hair/" to "Brunette",
                "/en/models/speak-french/" to "French",
                "/en/models/average-body/" to "Average",
            ),
            details.tags.associate { it.key to it.title },
        )
        assertTrue(details.tags.all { it.source == parser.source })
        assertTrue(details.tags.none { it.key.startsWith("/words/") })

        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("model/1001/live"), chapter.id)
        assertEquals("Live", chapter.title)
        assertEquals(1f, chapter.number, 0f)
        assertEquals(0, chapter.volume)
        assertEquals("/en/model/auroratest/", chapter.url)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(parser.source, chapter.source)

        val page = parser.getPages(chapter).single()
        assertEquals(parser.generateUid("model/1001/live/stream"), page.id)
        assertEquals(
            "https://hls.xlovecam.test/free/synthetic-show-1/playlist.m3u8?token=synthetic",
            page.url,
        )
        assertNull(page.preview)
        assertEquals(parser.source, page.source)
        assertEquals(
            mapOf(
                "User-Agent" to UserAgents.CHROME_DESKTOP,
                "Referer" to "https://www.xlovecam.com/",
                "Origin" to "https://www.xlovecam.com",
            ),
            page.headers,
        )
        assertEquals(listOf(listUrl(0), detailUrl("auroratest"), detailUrl("auroratest")), context.requests)
    }

    @Test
    fun `detail tags can drive list filtering through loaded filter catalog`(): Unit = runBlocking {
        val bodies = mutableListOf<String>()
        val context = capturedContext(
            fixtures = mapOf(
                detailUrl("auroratest") to "xlovecam/detail_public.html",
                HOME to "xlovecam/home.html",
                listUrl(0) to "xlovecam/list_tag.json",
            ),
            responseTypes = jsonTypes(listUrl(0)),
            bodies = bodies,
        )
        val parser = XloveCam(context)
        val details = parser.getDetails(seedContent(parser, "/en/model/auroratest/", "AuroraTest"))
        val filtered = parser.getListPage(
            1,
            parser.defaultSortOrder,
            ContentListFilter(tags = details.tags),
        )
        assertEquals(listOf("TagMatch"), filtered.map { it.title })
        assertEquals(
            mapOf(
                "2" to listOf("1"),
                "7" to listOf("1", "6"),
                "10" to listOf("1"),
                "106" to listOf("4"),
                "112" to listOf("2"),
            ),
            filterGroups(bodies.last()),
        )
        assertEquals(
            listOf(detailUrl("auroratest"), HOME, listUrl(0)),
            context.requests,
        )
    }

    @Test
    fun `offline detail keeps metadata uses scoped html tags and rejects playback`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(detailUrl("freyjatest") to "xlovecam/detail_offline.html"),
        )
        val parser = XloveCam(context)
        val seeded = seedContent(
            parser = parser,
            url = "/en/model/freyjatest/",
            title = "FreyjaTest",
            id = parser.generateUid("model/2001"),
        )

        val details = parser.getDetails(seeded)

        assertEquals(seeded.id, details.id)
        assertEquals(seeded.url, details.url)
        assertEquals(seeded.publicUrl, details.publicUrl)
        assertEquals("FreyjaTest", details.title)
        assertEquals("Synthetic offline bio.", details.description)
        assertEquals("https://img.xlovecam.test/og/freyja.webp", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(setOf("FreyjaTest"), details.authors)
        assertEquals(
            mapOf(
                "/en/models/girls/" to "Young women",
                "/en/models/brown-hair/" to "Brunette",
                "/en/models/athletic-body/" to "Athletic",
                "/en/models/big-boobs/" to "Big boobs",
                "/en/models/hairy-sex/" to "Hairy sex",
                "/en/models/white/" to "White",
                "/en/models/speak-english/" to "English",
            ),
            details.tags.associate { it.key to it.title },
        )
        assertTrue(details.tags.none { it.key == "/en/models/not-a-filter/" })
        assertTrue(details.tags.none { it.key == "/en/models/another-nav/" })
        assertTrue(details.tags.none { it.key.startsWith("/words/") })

        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("model/2001/live"), chapter.id)
        assertEquals("Offline", chapter.title)
        assertEquals("/en/model/freyjatest/", chapter.url)
        assertEquals(parser.source, chapter.source)

        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter) }
        }
        assertTrue(error.shortMessage.orEmpty().contains("offline", ignoreCase = true))
        assertEquals(detailUrl("freyjatest"), error.url)
        assertEquals(listOf(detailUrl("freyjatest"), detailUrl("freyjatest")), context.requests)
    }

    @Test
    fun `private detail is restricted and never returns free playlist fallback`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(detailUrl("privatetest") to "xlovecam/detail_private.html"),
        )
        val parser = XloveCam(context)
        val seeded = seedContent(parser, "/en/model/privatetest/", "PrivateTest")

        val details = parser.getDetails(seeded)

        assertEquals("PrivateTest", details.title)
        assertEquals("Synthetic private room.", details.description)
        assertEquals("https://img.xlovecam.test/models/3001.webp", details.coverUrl)
        assertEquals(ContentState.RESTRICTED, details.state)
        assertEquals(
            mapOf("/en/models/girls/" to "Young women"),
            details.tags.associate { it.key to it.title },
        )
        val chapter = details.chapters.orEmpty().single()
        assertEquals("Private", chapter.title)
        assertEquals(parser.generateUid("model/3001/live"), chapter.id)

        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter) }
        }
        assertTrue(error.shortMessage.orEmpty().contains("not public"))
        assertTrue(error.shortMessage.orEmpty().contains("private", ignoreCase = true))
        assertEquals(detailUrl("privatetest"), error.url)
        assertEquals(
            listOf(detailUrl("privatetest"), detailUrl("privatetest")),
            context.requests,
        )
    }

    @Test
    fun `online public room without stream is restricted and playback reports missing stream`(): Unit = runBlocking {
        val context = newContext(
            fixtures = mapOf(detailUrl("nostreamtest") to "xlovecam/detail_no_stream.html"),
        )
        val parser = XloveCam(context)
        val seeded = seedContent(parser, "/en/model/nostreamtest/", "NoStreamTest")

        val details = parser.getDetails(seeded)

        assertEquals(ContentState.RESTRICTED, details.state)
        assertEquals("Private", details.chapters.orEmpty().single().title)
        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(details.chapters.orEmpty().single()) }
        }
        assertTrue(error.shortMessage.orEmpty().contains("stream URL is missing"))
        assertEquals(detailUrl("nostreamtest"), error.url)
    }

    @Test
    fun `invalid detail payloads throw contextual parse errors`() {
        val malformed = newContext(
            fixtures = mapOf(detailUrl("badjson") to "xlovecam/detail_malformed.html"),
        )
        val malformedParser = XloveCam(malformed)
        val malformedError = assertThrows<ParseException> {
            runBlocking {
                malformedParser.getDetails(
                    seedContent(malformedParser, "/en/model/badjson/", "BadJson"),
                )
            }
        }
        assertEquals(detailUrl("badjson"), malformedError.url)
        assertTrue(malformedError.cause is JSONException)

        val missingAppData = newContext(
            fixtures = mapOf(detailUrl("noappdata") to "xlovecam/detail_missing_app_data.html"),
        )
        val noAppParser = XloveCam(missingAppData)
        val noAppError = assertThrows<ParseException> {
            runBlocking {
                noAppParser.getDetails(
                    seedContent(noAppParser, "/en/model/noappdata/", "NoAppData"),
                )
            }
        }
        assertEquals(detailUrl("noappdata"), noAppError.url)
        assertTrue(noAppError.shortMessage.orEmpty().contains("app-data"))

        val missingPerformer = newContext(
            fixtures = mapOf(detailUrl("noperformer") to "xlovecam/detail_missing_performer.html"),
        )
        val noPerformerParser = XloveCam(missingPerformer)
        val noPerformerError = assertThrows<ParseException> {
            runBlocking {
                noPerformerParser.getDetails(
                    seedContent(noPerformerParser, "/en/model/noperformer/", "NoPerformer"),
                )
            }
        }
        assertEquals(detailUrl("noperformer"), noPerformerError.url)
        assertTrue(noPerformerError.shortMessage.orEmpty().contains("performer"))
    }

    @Test
    fun `invalid chapter url is rejected and absolute chapter url is accepted`(): Unit = runBlocking {
        val invalidContext = newContext(
            fixtures = mapOf(detailUrl("auroratest") to "xlovecam/detail_public.html"),
        )
        val invalidParser = XloveCam(invalidContext)
        val invalidError = assertThrows<ParseException> {
            runBlocking {
                invalidParser.getPages(chapter(invalidParser, "not-a-model-path"))
            }
        }
        assertEquals("not-a-model-path", invalidError.url)
        assertTrue(invalidContext.requests.isEmpty())

        val absoluteContext = newContext(
            fixtures = mapOf(detailUrl("auroratest") to "xlovecam/detail_public.html"),
        )
        val absoluteParser = XloveCam(absoluteContext)
        val page = absoluteParser.getPages(
            chapter(absoluteParser, "https://www.xlovecam.com/en/model/auroratest/?from=list"),
        ).single()
        assertEquals(absoluteParser.generateUid("model/1001/live/stream"), page.id)
        assertEquals(listOf(detailUrl("auroratest")), absoluteContext.requests)
    }
}
