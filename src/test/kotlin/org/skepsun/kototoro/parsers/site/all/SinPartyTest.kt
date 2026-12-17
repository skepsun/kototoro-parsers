package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.json.JSONException
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.util.EnumSet
import java.util.Locale

/**
 * SinParty 离线回归覆盖。
 *
 * 夹具是按原生列表/房间/filters 接口结构裁剪并脱敏的合成数据；
 * 线上冒烟见 [SinPartyIntegrationTest]，本类不会发出真实网络请求。
 */
class SinPartyTest {

    private companion object {
        const val LIST_PAGE1 =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/sin?so=has_straight&per_page=60&page=1"
        const val LIST_PAGE2 =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/sin?so=has_straight&per_page=60&page=2"
        const val LIST_SEARCH =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/sin?so=has_straight&per_page=60&page=1&sq=aurora"
        const val SEARCH_EMPTY =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/sin?so=has_straight&per_page=60&page=1&sq=zzqxjvbnmk"
        const val ROOM_PUBLIC =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/user_public_1"
        const val ROOM_OFFLINE =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/user_offline"
        const val ROOM_PRIVATE =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/user_private"
        const val ROOM_INVALID =
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/user_invalid"
        const val FILTERS =
            "https://api.sinparty.com/v2/web/live-cams/list/filters?so=has_straight"

        val FIXTURES = mapOf(
            LIST_PAGE1 to "sinparty/list_page1.json",
            LIST_PAGE2 to "sinparty/list_page2_empty.json",
            LIST_SEARCH to "sinparty/list_search.json",
            SEARCH_EMPTY to "sinparty/search_empty.json",
            ROOM_PUBLIC to "sinparty/room_public.json",
            ROOM_OFFLINE to "sinparty/room_offline.json",
            ROOM_PRIVATE to "sinparty/room_private.json",
            ROOM_INVALID to "sinparty/room_invalid_playback.json",
            FILTERS to "sinparty/filters.json",
        )

        val RESPONSE_TYPES = FIXTURES.keys.associateWith { "application/json; charset=utf-8" }
    }

    private fun newContext(): OfflineContentLoaderContext = OfflineContentLoaderContext(
        fixtures = FIXTURES,
        responseTypes = RESPONSE_TYPES,
    )

    private fun chapter(parser: SinParty, url: String): ContentChapter = ContentChapter(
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

    private fun seedContent(parser: SinParty, slug: String, userHash: String, title: String): Content = Content(
        id = parser.generateUid(userHash),
        title = title,
        altTitles = emptySet(),
        url = "/$slug?user_hash=$userHash",
        publicUrl = "https://www.sinparty.com/$slug",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = "https://img.sinparty.test/fallback.webp",
        tags = setOf(ContentTag("Latina", "category:latina", parser.source)),
        state = null,
        authors = emptySet(),
        largeCoverUrl = "https://img.sinparty.test/fallback.webp",
        description = "List topic",
        source = parser.source,
    )

    @Test
    fun `list keeps only public live rooms and maps fields`() = runBlocking {
        val context = newContext()
        val parser = SinParty(context)

        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)

        assertEquals(listOf("Aurora Test", "Beacon Test"), list.map { it.title })
        assertEquals(listOf(LIST_PAGE1), context.requests)
        val first = list.first()
        assertEquals(parser.source, first.source)
        assertEquals(parser.generateUid("user_public_1"), first.id)
        assertEquals("/aurora-test?user_hash=user_public_1", first.url)
        assertEquals("https://www.sinparty.com/aurora-test", first.publicUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals("https://img.sinparty.test/models/10001/model_test_1-w360.webp", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals("Synthetic topic for public room.", first.description)
        assertEquals(setOf("category:latina", "category:anal"), first.tags.map { it.key }.toSet())
        assertEquals("Latina", first.tags.first { it.key == "category:latina" }.title)
        assertTrue(first.tags.all { it.source == parser.source })
        assertNull(first.state)
        assertTrue(first.authors.isEmpty())
        assertEquals(listOf("category:latina"), list[1].tags.map { it.key })
        assertTrue(list.none { it.publicUrl.endsWith("/private-test") || it.publicUrl.endsWith("/offline-test") })
    }

    @Test
    fun `search with filters builds native api query and garbage search is empty`(): Unit = runBlocking {
        val context = newContext()
        val parser = SinParty(context)
        val filter = ContentListFilter(
            query = " aurora ",
            tags = linkedSetOf(
                ContentTag("Female", "gender:f", parser.source),
                ContentTag("Latina", "category:latina", parser.source),
                ContentTag("Anal", "tag:anal", parser.source),
                ContentTag("Gay", "orientation:has_gay", parser.source),
                ContentTag("20–29", "age:20-29", parser.source),
            ),
            locale = Locale.ENGLISH,
        )

        assertEquals(
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/sin" +
                "?so=has_gay&per_page=60&page=2&sq=aurora" +
                "&age[]=20-29&category[]=latina&gender[]=f&language[]=en&tag[]=anal",
            parser.buildListUrl(2, SortOrder.POPULARITY, filter),
        )
        assertEquals(
            "https://api.sinparty.com/v2/web/live-cams/web-rtc/sin" +
                "?so=has_straight&per_page=60&page=1" +
                "&gender[]=f&gender[]=m&tag[]=big-ass&tag[]=dance",
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(
                    tags = setOf(
                        ContentTag("Dance", "tag:dance", parser.source),
                        ContentTag("Big Ass", "tag:big-ass", parser.source),
                        ContentTag("Male", "gender:m", parser.source),
                        ContentTag("Female", "gender:f", parser.source),
                    ),
                ),
            ),
        )

        val searchContext = newContext()
        val searchParser = SinParty(searchContext)
        val hit = searchParser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "aurora"))
        assertEquals(listOf("Aurora Test"), hit.map { it.title })
        assertEquals(LIST_SEARCH, searchContext.requests.single())

        val emptyContext = newContext()
        val emptyParser = SinParty(emptyContext)
        val empty = emptyParser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "zzqxjvbnmk"))
        assertTrue(empty.isEmpty())
        assertEquals(SEARCH_EMPTY, emptyContext.requests.single())

        val badTag = assertThrows<ParseException> {
            parser.buildListUrl(
                1,
                SortOrder.POPULARITY,
                ContentListFilter(tags = setOf(ContentTag("Country", "country:CO", parser.source))),
            )
        }
        assertTrue(badTag.shortMessage.orEmpty().contains("unsupported tag key"))
        assertThrows<IllegalArgumentException> {
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
    }

    @Test
    fun `out of range page returns empty list without repeating last page`() = runBlocking {
        val context = newContext()
        val parser = SinParty(context)

        val list = parser.getList(60, SortOrder.POPULARITY, ContentListFilter.EMPTY)

        assertTrue(list.isEmpty())
        assertEquals(LIST_PAGE2, context.requests.single())
        assertEquals(
            LIST_PAGE2,
            parser.buildListUrl(2, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
    }

    @Test
    fun `details fetch room metadata and pages return playable hls url`() = runBlocking {
        val context = newContext()
        val parser = SinParty(context)
        val item = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)

        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertEquals(item.publicUrl, details.publicUrl)
        assertEquals(item.title, details.title)
        assertEquals("Synthetic room bio for public stream.", details.description)
        assertEquals("https://img.sinparty.test/rooms/user_public_1.webp", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(item.tags, details.tags)
        assertEquals(item.source, details.source)
        assertEquals(ContentRating.ADULT, details.contentRating)
        val chapter = details.chapters.orEmpty().single()
        assertEquals(item.url, chapter.url)
        assertEquals("Live", chapter.title)
        assertEquals(1f, chapter.number, 0f)
        assertEquals(0, chapter.volume)
        assertEquals(parser.source, chapter.source)
        assertEquals(parser.generateUid("user_public_1/live"), chapter.id)

        val page = parser.getPages(chapter).single()

        assertEquals("https://cdn.sinparty.test/hls/user_public_1/master.m3u8", page.url)
        assertEquals(parser.generateUid(page.url), page.id)
        assertEquals(parser.source, page.source)
        assertEquals(
            mapOf(
                "User-Agent" to UserAgents.CHROME_DESKTOP,
                "Referer" to "https://www.sinparty.com/",
            ),
            page.headers,
        )
        assertEquals(listOf(LIST_PAGE1, ROOM_PUBLIC, ROOM_PUBLIC), context.requests)
    }

    @Test
    fun `details for offline room keeps metadata and returns offline chapter`() = runBlocking {
        val context = newContext()
        val parser = SinParty(context)
        val content = seedContent(parser, "offline-test", "user_offline", "Offline Test")

        val details = parser.getDetails(content)

        assertEquals("Offline room.", details.description)
        assertEquals("https://img.sinparty.test/fallback.webp", details.coverUrl)
        assertEquals(content.tags, details.tags)
        assertEquals("Offline", details.chapters.orEmpty().single().title)
        assertEquals(listOf(ROOM_OFFLINE), context.requests)
    }

    @Test
    fun `details for private room returns private chapter and playback is rejected`() {
        val context = newContext()
        val parser = SinParty(context)
        val content = seedContent(parser, "private-test", "user_private", "Private Test")
        val details = runBlocking { parser.getDetails(content) }
        val chapter = details.chapters.orEmpty().single()

        assertEquals("Private", chapter.title)
        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter) }
        }
        assertTrue(error.shortMessage.orEmpty().contains("not public"))
        assertEquals(ROOM_PRIVATE, error.url)
        assertEquals(listOf(ROOM_PRIVATE, ROOM_PRIVATE), context.requests)
    }

    @Test
    fun `json parse errors become parse exceptions while http errors propagate`() {
        val malformedContext = OfflineContentLoaderContext(
            fixtures = mapOf(LIST_PAGE1 to "sinparty/list_page1.json"),
            responseTypes = mapOf(LIST_PAGE1 to "application/json; charset=utf-8"),
            transformBody = { _, _ -> "{not-json" },
        )
        val parseError = assertThrows<ParseException> {
            runBlocking { SinParty(malformedContext).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(LIST_PAGE1, parseError.url)
        assertTrue(parseError.cause is JSONException)

        val notFoundContext = OfflineContentLoaderContext(
            fixtures = mapOf(LIST_PAGE1 to "sinparty/list_page1.json"),
            responseCodes = mapOf(LIST_PAGE1 to 404),
        )
        val notFound = assertThrows<NotFoundException> {
            runBlocking { SinParty(notFoundContext).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
        assertEquals(LIST_PAGE1, notFound.url)

        val authRequiredContext = OfflineContentLoaderContext(
            fixtures = mapOf(LIST_PAGE1 to "sinparty/list_page1.json"),
            responseCodes = mapOf(LIST_PAGE1 to 401),
        )
        assertThrows<AuthRequiredException> {
            runBlocking { SinParty(authRequiredContext).getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        }
    }

    @Test
    fun `offline and private rooms are rejected during playback`() {
        val context = newContext()
        val parser = SinParty(context)

        val offlineError = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter(parser, "/offline-test?user_hash=user_offline")) }
        }
        assertTrue(offlineError.shortMessage.orEmpty().contains("SinParty"))
        assertTrue(offlineError.shortMessage.orEmpty().contains("offline", ignoreCase = true))
        assertEquals(ROOM_OFFLINE, offlineError.url)

        val privateError = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter(parser, "/private-test?user_hash=user_private")) }
        }
        assertTrue(privateError.shortMessage.orEmpty().contains("not public"))
        assertTrue(privateError.shortMessage.orEmpty().contains("private"))
        assertEquals(ROOM_PRIVATE, privateError.url)

        assertEquals(listOf(ROOM_OFFLINE, ROOM_PRIVATE), context.requests)
    }

    @Test
    fun `missing user hash and invalid playback url throw contextual errors`() {
        val context = newContext()
        val parser = SinParty(context)

        val chapterError = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter(parser, "/offline-test")) }
        }
        assertTrue(chapterError.shortMessage.orEmpty().contains("user_hash"))
        assertEquals("/offline-test", chapterError.url)

        val content = Content(
            id = 1L,
            title = "No Hash",
            altTitles = emptySet(),
            url = "/no-hash",
            publicUrl = "https://www.sinparty.com/no-hash",
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            source = parser.source,
        )
        val detailsError = assertThrows<ParseException> {
            runBlocking { parser.getDetails(content) }
        }
        assertTrue(detailsError.shortMessage.orEmpty().contains("user_hash"))
        assertEquals(content.publicUrl, detailsError.url)

        val invalidError = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter(parser, "/invalid?user_hash=user_invalid")) }
        }
        assertTrue(invalidError.shortMessage.orEmpty().contains("playback_url"))
        assertEquals(ROOM_INVALID, invalidError.url)
        assertEquals(listOf(ROOM_INVALID), context.requests)
    }

    @Test
    fun `filter options expose real groups and capabilities match site`() = runBlocking {
        val context = newContext()
        val parser = SinParty(context)

        assertEquals("www.sinparty.com", parser.domain)
        assertEquals(listOf("www.sinparty.com", "sinparty.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        assertTrue(parser.getRequestHeaders()["Accept"].orEmpty().startsWith("application/json"))
        assertEquals(setOf(SortOrder.POPULARITY), parser.availableSortOrders)
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)

        val options = parser.getFilterOptions()

        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertEquals(setOf(Locale.ENGLISH, Locale.GERMAN), options.availableLocales)
        val tagsByKey = options.availableTags.associateBy { it.key }
        assertEquals(options.availableTags.size, tagsByKey.size)
        assertEquals("Straight", tagsByKey.getValue("orientation:has_straight").title)
        assertTrue(options.effectiveTagGroups.first { it.title == "Orientation" }.isExclusive)
        assertFalse(options.effectiveTagGroups.first { it.title == "Gender" }.isExclusive)
        assertEquals("Female", tagsByKey.getValue("gender:f").title)
        assertEquals("Trans Woman", tagsByKey.getValue("gender:tm2f").title)
        assertEquals("Latina", tagsByKey.getValue("category:latina").title)
        assertEquals("Anal", tagsByKey.getValue("category:anal").title)
        assertEquals("BBC", tagsByKey.getValue("category:bbc").title)
        assertEquals("Big Ass", tagsByKey.getValue("tag:big-ass").title)
        assertEquals("18–19", tagsByKey.getValue("age:18-19").title)
        assertEquals("Moderate Hair", tagsByKey.getValue("bodyhair:moderatehair").title)
        assertEquals("Shaved / Trimmed", tagsByKey.getValue("bodyhair:shavedtrimmed").title)
        assertEquals("BBW", tagsByKey.getValue("build:bbw").title)
        assertEquals("Big Boy", tagsByKey.getValue("build:bigboy").title)
        assertEquals("DD/E Cup", tagsByKey.getValue("cupsize:dd/e").title)
        assertEquals("K Cup+", tagsByKey.getValue("cupsize:k_cup_plus").title)
        assertEquals("Party Chat", tagsByKey.getValue("feature:partychat").title)
        assertEquals("VoIP", tagsByKey.getValue("feature:voip").title)
        assertTrue(options.effectiveTagGroups.none { it.title == "Language" })
        assertTrue(options.availableTags.none { it.key.startsWith("language:") })
        assertEquals(3, options.effectiveTagGroups.first { it.title == "Categories" }.tags.size)

        val cached = parser.getFilterOptions()
        assertSame(options, cached)
        assertEquals(listOf(FILTERS), context.requests)
        assertEquals(FILTERS, parser.filterOptionsUrl())
    }
}
