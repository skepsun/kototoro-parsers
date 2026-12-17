package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.*
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.util.EnumSet

/**
 * Stripchat 离线回归覆盖。
 *
 * 夹具依据公开列表、分组搜索、标签静态配置和公开个人页 SSR 状态结构裁剪并脱敏；
 * 线上冒烟见 [StripchatIntegrationTest]，本测试不会访问真实网络。
 */
class StripchatTest {

    private companion object {
        const val BASE = "https://stripchat.com"
        const val LIST_PAGE1 =
            "$BASE/api/front/models?primaryTag=girls&limit=60&offset=0&sortBy=stripRanking"
        const val LIST_PAGE2 =
            "$BASE/api/front/models?primaryTag=girls&limit=60&offset=60&sortBy=stripRanking"
        const val LIST_POPULARITY_ASC =
            "$BASE/api/front/models?primaryTag=girls&limit=60&offset=0&sortBy=lessViewers"
        const val LIST_RATING =
            "$BASE/api/front/models?primaryTag=girls&limit=60&offset=0&sortBy=viewersRating"
        const val LIST_MEN =
            "$BASE/api/front/models?primaryTag=men&limit=60&offset=0&sortBy=stripRanking"
        const val LIST_COUPLES =
            "$BASE/api/front/models?primaryTag=couples&limit=60&offset=0&sortBy=stripRanking"
        const val LIST_TRANS =
            "$BASE/api/front/models?primaryTag=trans&limit=60&offset=0&sortBy=stripRanking"
        const val LIST_TAG_CHINESE =
            "$BASE/api/front/models?primaryTag=girls&limit=60&offset=0&sortBy=stripRanking" +
                "&filterGroupTags=%5B%5B%22tagLanguageChinese%22%5D%5D"
        const val LIST_TAGS_TWO =
            "$BASE/api/front/models?primaryTag=girls&limit=60&offset=0&sortBy=stripRanking" +
                "&filterGroupTags=%5B%5B%22doBlowjob%22%5D%2C%5B%22tagLanguageChinese%22%5D%5D"
        const val LIST_MEN_TAG =
            "$BASE/api/front/models?primaryTag=men&limit=60&offset=0&sortBy=stripRanking" +
                "&filterGroupTags=%5B%5B%22tagLanguageChinese%22%5D%5D"
        const val LIST_COUPLES_TAG =
            "$BASE/api/front/models?primaryTag=couples&limit=60&offset=0&sortBy=stripRanking" +
                "&filterGroupTags=%5B%5B%22tagLanguageChinese%22%5D%5D"
        const val LIST_TRANS_TAG =
            "$BASE/api/front/models?primaryTag=trans&limit=60&offset=0&sortBy=stripRanking" +
                "&filterGroupTags=%5B%5B%22tagLanguageChinese%22%5D%5D"
        const val SEARCH_LUNA =
            "$BASE/api/front/v5/models/search/group/all?query=luna&limit=60&offset=0&primaryTag=girls"
        const val SEARCH_GARBAGE_1 =
            "$BASE/api/front/v5/models/search/group/all?query=zzqxjvbnmk&limit=60&offset=0&primaryTag=girls"
        const val SEARCH_GARBAGE_2 =
            "$BASE/api/front/v5/models/search/group/all?query=qwertyuiop987654&limit=60&offset=0&primaryTag=girls"
        const val SEARCH_PAGE2 =
            "$BASE/api/front/v5/models/search/group/all?query=big&limit=60&offset=60&primaryTag=girls"
        const val SEARCH_MEN_TAG =
            "$BASE/api/front/v5/models/search/group/all?query=big&limit=60&offset=0&primaryTag=men" +
                "&filterGroupTags=%5B%5B%22tagLanguageChinese%22%5D%5D"
        const val TAGS_STATIC = "$BASE/api/front/tags/config/static"
        const val PROFILE_LUNA = "$BASE/LunaSweet"
        const val PROFILE_TOPIC_FIND = "$BASE/TopicFind"
        const val PROFILE_GROUP = "$BASE/GroupShowGirl"
        const val PROFILE_OFFLINE = "$BASE/OfflineBabe"
        const val PROFILE_NO_TEMPLATE = "$BASE/NoTemplateModel"
        const val PROFILE_BROKEN = "$BASE/BrokenProfile"
        const val PROFILE_INVALID_JSON = "$BASE/InvalidJsonProfile"
        const val PROFILE_MISSING_BASE = "$BASE/MissingBaseProfile"
        const val PROFILE_MALE = "$BASE/MaleModel"
        const val PROFILE_COUPLE = "$BASE/CoupleModel"
        const val PROFILE_TRANS = "$BASE/TransModel"
        const val PROFILE_PRIVATE = "$BASE/PrivateBabe"

        val FIXTURES = mapOf(
            LIST_PAGE1 to "stripchat/models_public_list.json",
            LIST_PAGE2 to "stripchat/models_page2.json",
            LIST_POPULARITY_ASC to "stripchat/models_public_list.json",
            LIST_RATING to "stripchat/models_public_list.json",
            LIST_MEN to "stripchat/models_public_list.json",
            LIST_COUPLES to "stripchat/models_public_list.json",
            LIST_TRANS to "stripchat/models_public_list.json",
            LIST_TAG_CHINESE to "stripchat/models_public_list.json",
            LIST_TAGS_TWO to "stripchat/models_public_list.json",
            LIST_MEN_TAG to "stripchat/models_public_list.json",
            LIST_COUPLES_TAG to "stripchat/models_public_list.json",
            LIST_TRANS_TAG to "stripchat/models_public_list.json",
            SEARCH_LUNA to "stripchat/search_models.json",
            SEARCH_GARBAGE_1 to "stripchat/search_empty.json",
            SEARCH_GARBAGE_2 to "stripchat/search_empty.json",
            SEARCH_PAGE2 to "stripchat/search_models.json",
            SEARCH_MEN_TAG to "stripchat/search_models.json",
            TAGS_STATIC to "stripchat/tags_static.json",
            PROFILE_LUNA to "stripchat/model_profile.html",
            PROFILE_TOPIC_FIND to "stripchat/search_profile.html",
            PROFILE_GROUP to "stripchat/group_profile.html",
            PROFILE_OFFLINE to "stripchat/offline_profile.html",
            PROFILE_NO_TEMPLATE to "stripchat/no_template_profile.html",
            PROFILE_BROKEN to "stripchat/broken_profile.html",
            PROFILE_INVALID_JSON to "stripchat/invalid_json_profile.html",
            PROFILE_MISSING_BASE to "stripchat/missing_base_profile.html",
            PROFILE_MALE to "stripchat/male_profile.html",
            PROFILE_COUPLE to "stripchat/couple_profile.html",
            PROFILE_TRANS to "stripchat/trans_profile.html",
            PROFILE_PRIVATE to "stripchat/private_profile.html",
        )

        fun responseTypes(fixtures: Map<String, String>): Map<String, String> =
            fixtures.mapValues { (_, path) ->
                if (path.endsWith(".html")) "text/html; charset=utf-8" else "application/json; charset=utf-8"
            }
    }

    private fun newContext(
        fixtures: Map<String, String> = FIXTURES,
        transformBody: (Request, String) -> String = { _, body -> body },
    ): OfflineContentLoaderContext = OfflineContentLoaderContext(
        fixtures = fixtures,
        responseTypes = responseTypes(fixtures),
        transformBody = transformBody,
    )

    private fun chapter(parser: Stripchat, url: String): ContentChapter = ContentChapter(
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

    private fun seedContent(parser: Stripchat, slug: String, title: String = slug): Content = Content(
        id = parser.generateUid(slug),
        title = title,
        altTitles = emptySet(),
        url = "/$slug",
        publicUrl = "$BASE/$slug",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = "https://img.stripchat.test/fallback.jpg",
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        largeCoverUrl = "https://img.stripchat.test/fallback-large.jpg",
        description = "Seed description",
        source = parser.source,
    )

    private fun profileOnly(profileUrl: String, fixture: String): Map<String, String> =
        mapOf(profileUrl to fixture)

    @Test
    fun `config exposes domain presets user agent capabilities and sort orders`() {
        val parser = Stripchat(newContext())

        assertEquals("stripchat.com", parser.domain)
        assertEquals(
            listOf("stripchat.com", "www.stripchat.com", "xhamsterlive.com", "www.xhamsterlive.com"),
            parser.configKeyDomain.presetValues.toList(),
        )
        assertEquals(ContentParserSource.STRIPCHAT, parser.source)
        assertEquals(SortOrder.POPULARITY, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(SortOrder.POPULARITY, SortOrder.POPULARITY_ASC, SortOrder.RATING),
            parser.availableSortOrders,
        )
        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://stripchat.com/", headers["Referer"])
        assertEquals("application/json, text/plain, */*", headers["Accept"])
        assertEquals("en-US,en;q=0.9", headers["Accept-Language"])

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.contains(parser.configKeyDomain))
        assertTrue(
            keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP },
            "自定义 UA key 必须注册",
        )

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
    }

    @Test
    fun `list keeps only public live online rooms and builds cards`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)

        assertEquals(listOf("LunaSweet", "MiaRose", "QueryHlsBabe"), list.map { it.title })
        assertEquals(listOf(LIST_PAGE1), context.requests)
        assertTrue(context.requests.none { it.contains("/cam") })
        val luna = list.first()
        assertEquals(parser.generateUid("LunaSweet"), luna.id)
        assertEquals("/LunaSweet", luna.url)
        assertEquals("https://stripchat.com/LunaSweet", luna.publicUrl)
        assertEquals("https://img.stripchat.test/1001-small.jpg", luna.coverUrl)
        assertEquals("https://img.stripchat.test/1001-big.jpg", luna.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, luna.rating, 0f)
        assertEquals(ContentRating.ADULT, luna.contentRating)
        assertEquals(ContentState.ONGOING, luna.state)
        assertEquals(parser.source, luna.source)
        assertTrue(luna.tags.isEmpty())
        assertTrue(luna.authors.isEmpty())
        assertNull(luna.description)
        assertEquals("https://img.stripchat.test/1002-small.jpg", list[1].coverUrl)
    }

    @Test
    fun `list request carries required headers`() = runBlocking {
        val captured = mutableListOf<Request>()
        val context = newContext(transformBody = { request, body ->
            captured += request
            body
        })
        val parser = Stripchat(context)

        parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)

        val request = captured.single()
        assertEquals(LIST_PAGE1, request.url.toString())
        assertEquals(UserAgents.CHROME_DESKTOP, request.header("User-Agent"))
        assertEquals("https://stripchat.com/", request.header("Referer"))
        assertEquals("application/json, text/plain, */*", request.header("Accept"))
    }

    @Test
    fun `list pagination and sort orders map to site sortBy`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        val page2 = parser.getList(60, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(listOf("PageTwoBabe"), page2.map { it.title })

        val lower = parser.getList(0, SortOrder.POPULARITY_ASC, ContentListFilter.EMPTY)
        val rated = parser.getList(0, SortOrder.RATING, ContentListFilter.EMPTY)
        val popular = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertEquals(3, lower.size)
        assertEquals(3, rated.size)
        assertEquals(3, popular.size)
        assertEquals(listOf(LIST_PAGE2, LIST_POPULARITY_ASC, LIST_RATING, LIST_PAGE1), context.requests)
    }

    @Test
    fun `primary category and tag filters build filterGroupTags and ignore exclusion`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val men = ContentTag("Men", "primaryTag:men", parser.source)
        val chinese = ContentTag("Chinese", "tagLanguageChinese", parser.source)
        val blowjob = ContentTag("Blowjob", "doBlowjob", parser.source)

        parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(men)))
        parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(chinese)))
        parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(chinese, blowjob)))
        parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(men, chinese)))
        val excluded = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(tagsExclude = setOf(ContentTag("Big", "bodyTypeBig", parser.source))),
        )

        assertEquals(3, excluded.size)
        assertEquals(
            listOf(LIST_MEN, LIST_TAG_CHINESE, LIST_TAGS_TWO, LIST_MEN_TAG, LIST_PAGE1),
            context.requests,
        )
    }

    @Test
    fun `unknown primary category or tag key fails before request`() {
        val context = newContext()
        val parser = Stripchat(context)

        val primaryError = assertThrows<ParseException> {
            runBlocking {
                parser.getList(
                    0,
                    parser.defaultSortOrder,
                    ContentListFilter(tags = setOf(ContentTag("Bad", "primaryTag:invalid", parser.source))),
                )
            }
        }
        assertTrue(primaryError.shortMessage.orEmpty().contains("分类标签"))
        val tagError = assertThrows<ParseException> {
            runBlocking {
                parser.getList(
                    0,
                    parser.defaultSortOrder,
                    ContentListFilter(tags = setOf(ContentTag("Bad", "bad tag!", parser.source))),
                )
            }
        }
        assertTrue(tagError.shortMessage.orEmpty().contains("标签"))
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `multiple primary category tags fail before request`() {
        val context = newContext()
        val parser = Stripchat(context)

        val error = assertThrows<ParseException> {
            runBlocking {
                parser.getList(
                    0,
                    parser.defaultSortOrder,
                    ContentListFilter(
                        tags = setOf(
                            ContentTag("Girls", "primaryTag:girls", parser.source),
                            ContentTag("Men", "primaryTag:men", parser.source),
                        ),
                    ),
                )
            }
        }

        assertTrue(error.shortMessage.orEmpty().contains("只能选择一个"))
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `unsupported state type rating and demographic filters return empty without request`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        assertTrue(
            parser.getList(
                0,
                parser.defaultSortOrder,
                ContentListFilter(states = setOf(ContentState.FINISHED)),
            ).isEmpty(),
        )
        assertTrue(
            parser.getList(
                0,
                parser.defaultSortOrder,
                ContentListFilter(types = setOf(ContentType.VIDEO)),
            ).isEmpty(),
        )
        assertTrue(
            parser.getList(
                0,
                parser.defaultSortOrder,
                ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
            ).isEmpty(),
        )
        assertTrue(
            parser.getList(
                0,
                parser.defaultSortOrder,
                ContentListFilter(demographics = setOf(Demographic.SHOUNEN)),
            ).isEmpty(),
        )
        val supported = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(
                states = setOf(ContentState.ONGOING),
                types = setOf(ContentType.HENTAI_VIDEO),
                contentRating = setOf(ContentRating.ADULT),
            ),
        )
        assertEquals(3, supported.size)
        assertEquals(listOf(LIST_PAGE1), context.requests)
    }

    @Test
    fun `list page less than one is empty and out of range offsets are rejected`() = runBlocking {
        val emptyContext = newContext()
        val emptyParser = Stripchat(emptyContext)
        assertTrue(emptyParser.getListPage(0, emptyParser.defaultSortOrder, ContentListFilter.EMPTY).isEmpty())
        assertTrue(emptyParser.getListPage(-1, emptyParser.defaultSortOrder, ContentListFilter.EMPTY).isEmpty())
        assertTrue(emptyContext.requests.isEmpty())

        val page2Context = newContext(FIXTURES + (LIST_PAGE2 to "stripchat/models_out_of_range.json"))
        val page2Parser = Stripchat(page2Context)
        assertTrue(page2Parser.getList(60, page2Parser.defaultSortOrder, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(LIST_PAGE2), page2Context.requests)

        val zeroContext = newContext(FIXTURES + (LIST_PAGE1 to "stripchat/models_zero_count.json"))
        val zeroParser = Stripchat(zeroContext)
        assertTrue(zeroParser.getList(0, zeroParser.defaultSortOrder, ContentListFilter.EMPTY).isEmpty())
        assertEquals(listOf(LIST_PAGE1), zeroContext.requests)
    }

    @Test
    fun `list falls back to totalCount when filteredCount is missing`() = runBlocking {
        val context = newContext(FIXTURES + (LIST_PAGE1 to "stripchat/models_fallback_total.json"))
        val parser = Stripchat(context)

        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)

        assertEquals(listOf("MiaRose"), list.map { it.title })
        assertEquals(listOf(LIST_PAGE1), context.requests)
    }

    @Test
    fun `malformed list responses raise parse exceptions with context`() {
        val cases = listOf(
            "stripchat/models_missing_models.json" to "models",
            "stripchat/models_missing_count.json" to "filteredCount/totalCount",
            "stripchat/models_missing_required.json" to "status",
            "stripchat/models_missing_hls.json" to "hlsPlaylist",
            "stripchat/models_invalid_hls.json" to "HLS",
        )
        for ((fixture, expected) in cases) {
            val context = newContext(FIXTURES + (LIST_PAGE1 to fixture))
            val parser = Stripchat(context)
            val error = assertThrows<ParseException> {
                runBlocking { parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY) }
            }
            assertTrue(
                error.shortMessage.orEmpty().contains(expected),
                "$fixture -> ${error.shortMessage}",
            )
            assertEquals(LIST_PAGE1, error.url)
            assertEquals(listOf(LIST_PAGE1), context.requests)
        }

        val invalidContext = newContext(FIXTURES + (LIST_PAGE1 to "stripchat/models_invalid_json.json"))
        val invalidParser = Stripchat(invalidContext)
        val invalidError = assertThrows<ParseException> {
            runBlocking { invalidParser.getList(0, invalidParser.defaultSortOrder, ContentListFilter.EMPTY) }
        }
        assertTrue(invalidError.shortMessage.orEmpty().contains("JSON"))
        assertEquals(LIST_PAGE1, invalidError.url)
        assertTrue(invalidError.cause is JSONException)
    }

    @Test
    fun `search uses group api filters public rooms and deduplicates in group order`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        val results = parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "luna"))

        assertEquals(listOf("LunaSweet", "TopicFind", "ActivityFind"), results.map { it.title })
        assertEquals(listOf(SEARCH_LUNA), context.requests)
        assertTrue(context.requests.none { it.contains("sortBy") })
        val luna = results.first()
        assertEquals(parser.generateUid("LunaSweet"), luna.id)
        assertEquals("/LunaSweet", luna.url)
        assertEquals("https://stripchat.com/LunaSweet", luna.publicUrl)
        assertEquals("Luna search topic", luna.description)
        assertEquals("https://img.stripchat.test/2001-small.jpg", luna.coverUrl)
        assertEquals("https://img.stripchat.test/2001-big.jpg", luna.largeCoverUrl)
        assertEquals(ContentState.ONGOING, luna.state)
        assertEquals(ContentRating.ADULT, luna.contentRating)
        assertEquals(parser.source, luna.source)
        val activity = results.last()
        assertEquals("https://img.stripchat.test/2006-avatar.jpg", activity.coverUrl)
        assertEquals("https://img.stripchat.test/2006-big.jpg", activity.largeCoverUrl)
    }

    @Test
    fun `search supports category and tag filters but never sends sortBy`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val filter = ContentListFilter(
            query = "big",
            tags = setOf(
                ContentTag("Men", "primaryTag:men", parser.source),
                ContentTag("Chinese", "tagLanguageChinese", parser.source),
            ),
        )

        val results = parser.getList(0, SortOrder.RATING, filter)

        assertEquals(3, results.size)
        assertEquals(listOf(SEARCH_MEN_TAG), context.requests)
        assertFalse(context.requests.single().contains("sortBy"))
        assertEquals(SEARCH_MEN_TAG, parser.buildSearchUrl(1, filter))
    }

    @Test
    fun `search garbage queries return empty lists`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        val first = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "zzqxjvbnmk"),
        )
        val second = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "qwertyuiop987654"),
        )

        assertTrue(first.isEmpty())
        assertTrue(second.isEmpty())
        assertEquals(listOf(SEARCH_GARBAGE_1, SEARCH_GARBAGE_2), context.requests)
    }

    @Test
    fun `search out of range offsets are rejected from totalCount`() = runBlocking {
        val context = newContext(FIXTURES + (SEARCH_PAGE2 to "stripchat/search_out_of_range.json"))
        val parser = Stripchat(context)

        val results = parser.getList(60, parser.defaultSortOrder, ContentListFilter(query = "big"))

        assertTrue(results.isEmpty())
        assertEquals(listOf(SEARCH_PAGE2), context.requests)
    }

    @Test
    fun `malformed search responses raise parse exceptions`() {
        val cases = listOf(
            "stripchat/search_missing_groups.json" to "groups",
            "stripchat/search_group_missing_models.json" to "models",
            "stripchat/search_missing_count.json" to "totalCount",
            "stripchat/search_missing_required.json" to "isOnline",
        )
        for ((fixture, expected) in cases) {
            val context = newContext(FIXTURES + (SEARCH_LUNA to fixture))
            val parser = Stripchat(context)
            val error = assertThrows<ParseException> {
                runBlocking {
                    parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "luna"))
                }
            }
            assertTrue(
                error.shortMessage.orEmpty().contains(expected),
                "$fixture -> ${error.shortMessage}",
            )
            assertEquals(SEARCH_LUNA, error.url)
            assertEquals(listOf(SEARCH_LUNA), context.requests)
        }
    }

    @Test
    fun `filter options expose real groups titles capabilities and cache result`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        val options = parser.getFilterOptions()
        val cached = parser.getFilterOptions()

        assertSame(options, cached)
        assertEquals(listOf(TAGS_STATIC), context.requests)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentState.ONGOING), options.availableStates)
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        val categoryGroup = options.tagGroups.first()
        assertEquals("Category", categoryGroup.title)
        assertTrue(categoryGroup.isExclusive)
        assertEquals(
            listOf("primaryTag:girls", "primaryTag:couples", "primaryTag:men", "primaryTag:trans"),
            categoryGroup.tags.map { it.key },
        )
        assertEquals(
            listOf("Girls", "Couples", "Men", "Trans"),
            categoryGroup.tags.map { it.title },
        )
        assertEquals(
            listOf("Age", "Hair Color", "Body Type", "Languages", "Ethnicity", "Activities", "Interactive Toys"),
            options.tagGroups.drop(1).map { it.title },
        )
        assertTrue(options.tagGroups.drop(1).all { !it.isExclusive })
        val tagsByKey = options.availableTags.associateBy { it.key }
        assertNotNull(tagsByKey["primaryTag:girls"])
        assertEquals("Chinese", tagsByKey["tagLanguageChinese"]?.title)
        assertEquals("Young 22+", tagsByKey["ageYoung"]?.title)
        assertEquals("Big Tits", tagsByKey["specificsBigTits"]?.title)
        assertEquals("Athletic", tagsByKey["bodyTypeAthletic"]?.title)
        assertEquals("Brunette", tagsByKey["hairColorBlack"]?.title)
        assertEquals("Black", tagsByKey["hairColorBrown"]?.title)
        assertEquals("Anal Toys", tagsByKey["doAnalToys"]?.title)
        assertTrue(options.availableTags.all { it.source == parser.source })
        assertEquals(1, options.availableTags.count { it.key == "doAnalToys" })
        val deviceGroup = options.tagGroups.first { it.title == "Interactive Toys" }
        assertTrue(deviceGroup.tags.any { it.key == "doAnalToys" })
        assertTrue(options.tagGroups.first { it.title == "Activities" }.tags.any { it.key == "doAnalToys" })
    }

    @Test
    fun `filter options missing tagCategories raises parse exception`() {
        val context = newContext(FIXTURES + (TAGS_STATIC to "stripchat/tags_missing_categories.json"))
        val parser = Stripchat(context)
        val error = assertThrows<ParseException> {
            runBlocking { parser.getFilterOptions() }
        }
        assertTrue(error.shortMessage.orEmpty().contains("tagCategories"))
        assertEquals(TAGS_STATIC, error.url)
        assertEquals(listOf(TAGS_STATIC), context.requests)
    }

    @Test
    fun `details merges profile metadata tags and pages use cached hls`() = runBlocking {
        val captured = mutableListOf<Request>()
        val context = newContext(transformBody = { request, body ->
            captured += request
            body
        })
        val parser = Stripchat(context)
        val luna = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(luna)

        assertEquals(luna.id, details.id)
        assertEquals(luna.url, details.url)
        assertEquals("https://stripchat.com/LunaSweet", details.publicUrl)
        assertEquals(luna.source, details.source)
        assertEquals("LunaSweet", details.title)
        assertEquals("Luna's live show", details.description)
        assertEquals("https://img.stripchat.test/1001-small.jpg", details.coverUrl)
        assertEquals("https://img.stripchat.test/1001-big.jpg", details.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, details.rating, 0f)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentState.ONGOING, details.state)
        assertTrue(details.authors.isEmpty())
        val tags = details.tags.associateBy { it.key }
        assertEquals(
            setOf(
                "primaryTag:girls",
                "tagLanguageChinese",
                "ageYoung",
                "specificsBigTits",
                "doBlowjob",
                "doAnalToys",
            ),
            tags.keys,
        )
        assertEquals("Girls", tags["primaryTag:girls"]?.title)
        assertEquals("Chinese", tags["tagLanguageChinese"]?.title)
        assertEquals("Big Tits", tags["specificsBigTits"]?.title)
        assertTrue(tags.values.all { it.source == parser.source })
        val chapter = details.chapters.orEmpty().single()
        assertEquals(parser.generateUid("LunaSweet/live"), chapter.id)
        assertEquals("Live", chapter.title)
        assertEquals(1f, chapter.number, 0f)
        assertEquals(0, chapter.volume)
        assertEquals(luna.url, chapter.url)
        assertEquals(parser.source, chapter.source)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)

        val page = parser.getPages(chapter).single()

        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/1001/master/1001_auto.m3u8?pkey=B0p93vi8Uj6AYyZb",
            page.url,
        )
        assertEquals(parser.generateUid(page.url), page.id)
        assertEquals("https://img.stripchat.test/1001-small.jpg", page.preview)
        assertEquals(
            mapOf(
                "User-Agent" to UserAgents.CHROME_DESKTOP,
                "Referer" to "https://stripchat.com/",
            ),
            page.headers,
        )
        assertEquals(parser.source, page.source)
        assertEquals(listOf(LIST_PAGE1, PROFILE_LUNA), context.requests)
        assertEquals(2, captured.size)
        val profileRequest = captured[1]
        assertEquals(PROFILE_LUNA, profileRequest.url.toString())
        assertEquals(UserAgents.CHROME_DESKTOP, profileRequest.header("User-Agent"))
        assertTrue(profileRequest.header("Accept").orEmpty().startsWith("text/html"))
        assertEquals("https://stripchat.com/", profileRequest.header("Referer"))
        assertEquals("document", profileRequest.header("Sec-Fetch-Dest"))

        val cachedPage = parser.getPages(chapter).single()
        assertEquals(page.url, cachedPage.url)
        assertEquals(listOf(LIST_PAGE1, PROFILE_LUNA), context.requests)
    }

    @Test
    fun `details tags route male couple and trans rooms and drop invalid tag ids`() = runBlocking {
        val cases = listOf(
            Triple("MaleModel", "men", "Men"),
            Triple("CoupleModel", "couples", "Couples"),
            Triple("TransModel", "trans", "Trans"),
        )
        for ((username, primaryTag, primaryTitle) in cases) {
            val context = newContext()
            val parser = Stripchat(context)

            val details = parser.getDetails(seedContent(parser, username))

            val expectedKeys = setOf("primaryTag:$primaryTag", "tagLanguageChinese")
            assertEquals(expectedKeys, details.tags.map { it.key }.toSet(), "$username 详情标签")
            val primary = details.tags.single { it.key == "primaryTag:$primaryTag" }
            assertEquals(primaryTitle, primary.title)
            assertTrue(details.tags.all { it.source == parser.source })

            val primaryList = parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(primary)))
            assertTrue(primaryList.isNotEmpty(), "$username 点击主分类标签应返回列表")
            val combinedList = parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = details.tags))
            assertTrue(combinedList.isNotEmpty(), "$username 同时点击详情标签应返回列表")
            assertEquals(
                listOf(
                    when (primaryTag) {
                        "men" -> PROFILE_MALE
                        "couples" -> PROFILE_COUPLE
                        else -> PROFILE_TRANS
                    },
                    when (primaryTag) {
                        "men" -> LIST_MEN
                        "couples" -> LIST_COUPLES
                        else -> LIST_TRANS
                    },
                    when (primaryTag) {
                        "men" -> LIST_MEN_TAG
                        "couples" -> LIST_COUPLES_TAG
                        else -> LIST_TRANS_TAG
                    },
                ),
                context.requests,
            )
        }
    }

    @Test
    fun `cache expires after ttl and refreshes stale hls from profile`() = runBlocking {
        val context = newContext(FIXTURES + (LIST_PAGE1 to "stripchat/models_cache_seed.json"))
        val parser = Stripchat(context)
        var now = 10_000L
        parser.cacheClock = { now }
        val luna = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
            .first { it.title == "LunaSweet" }
        val chapter = chapter(parser, luna.url)

        val initial = parser.getPages(chapter).single()

        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/1001/master/1001_240p.m3u8?token=stale&pkey=B0p93vi8Uj6AYyZb",
            initial.url,
        )
        now += 59_999L
        assertEquals(initial.url, parser.getPages(chapter).single().url)
        assertEquals(listOf(LIST_PAGE1), context.requests)

        now += 2L
        val refreshed = parser.getPages(chapter).single()

        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/1001/master/1001_auto.m3u8?pkey=B0p93vi8Uj6AYyZb",
            refreshed.url,
        )
        assertEquals(listOf(LIST_PAGE1, PROFILE_LUNA), context.requests)
    }

    @Test
    fun `expired cache revalidates room state and rejects offline private or group show`() = runBlocking {
        val cases = listOf(
            Triple("OfflineBabe", PROFILE_OFFLINE, "stripchat/offline_profile.html"),
            Triple("PrivateBabe", PROFILE_PRIVATE, "stripchat/private_profile.html"),
            Triple("GroupShowGirl", PROFILE_GROUP, "stripchat/group_profile.html"),
        )
        for ((username, profileUrl, fixture) in cases) {
            val fixtures = FIXTURES + mapOf(
                LIST_PAGE1 to "stripchat/models_cache_seed.json",
                profileUrl to fixture,
            )
            val context = newContext(fixtures)
            val parser = Stripchat(context)
            var now = 10_000L
            parser.cacheClock = { now }
            parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
            val chapter = chapter(parser, "/$username")
            parser.getPages(chapter)

            now += 60_000L
            val error = assertThrows<ParseException> {
                parser.getPages(chapter)
            }

            assertTrue(error.shortMessage.orEmpty().contains("不可公开播放"), "$username: ${error.shortMessage}")
            assertEquals(listOf(LIST_PAGE1, profileUrl), context.requests)
        }
    }

    @Test
    fun `details from seed content uses profile template fallback without list cache`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val seed = seedContent(parser, "LunaSweet", "Old Title")

        val details = parser.getDetails(seed)

        assertEquals(seed.id, details.id)
        assertEquals(seed.url, details.url)
        assertEquals("LunaSweet", details.title)
        assertEquals("Luna's live show", details.description)
        assertEquals(ContentState.ONGOING, details.state)
        val chapter = details.chapters.orEmpty().single()
        assertEquals("Live", chapter.title)
        assertEquals(parser.generateUid("LunaSweet/live"), chapter.id)
        val page = parser.getPages(chapter).single()
        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/1001/master/1001_auto.m3u8?pkey=B0p93vi8Uj6AYyZb",
            page.url,
        )
        assertEquals(listOf(PROFILE_LUNA), context.requests)
    }

    @Test
    fun `details for offline profile marks finished and rejects playback`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val details = parser.getDetails(seedContent(parser, "OfflineBabe"))

        assertEquals(ContentState.FINISHED, details.state)
        assertEquals("Offline bio", details.description)
        assertEquals("https://img.stripchat.test/1005-small.jpg", details.coverUrl)
        assertEquals(setOf("primaryTag:girls", "tagLanguageChinese"), details.tags.map { it.key }.toSet())
        val chapter = details.chapters.orEmpty().single()
        assertEquals("Offline", chapter.title)
        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter) }
        }
        assertTrue(error.shortMessage.orEmpty().contains("不可公开播放"))
        assertEquals(PROFILE_OFFLINE, error.url)
        assertEquals(listOf(PROFILE_OFFLINE), context.requests)
    }

    @Test
    fun `details for group show profile marks restricted and rejects playback`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val details = parser.getDetails(seedContent(parser, "GroupShowGirl"))

        assertEquals(ContentState.RESTRICTED, details.state)
        assertEquals("Group show time", details.description)
        assertEquals(setOf("primaryTag:girls", "ageYoung"), details.tags.map { it.key }.toSet())
        assertEquals("Young 22+", details.tags.single { it.key == "ageYoung" }.title)
        val chapter = details.chapters.orEmpty().single()
        assertEquals("Restricted", chapter.title)
        val error = assertThrows<ParseException> {
            runBlocking { parser.getPages(chapter) }
        }
        assertTrue(error.shortMessage.orEmpty().contains("不可公开播放"))
        assertEquals(PROFILE_GROUP, error.url)
        assertEquals(listOf(PROFILE_GROUP), context.requests)
    }

    @Test
    fun `malformed profiles raise parse exceptions`() {
        val cases = listOf(
            PROFILE_BROKEN to "stripchat/broken_profile.html",
            PROFILE_INVALID_JSON to "stripchat/invalid_json_profile.html",
            PROFILE_MISSING_BASE to "stripchat/missing_base_profile.html",
        )
        for ((profileUrl, fixture) in cases) {
            val fixtures = profileOnly(profileUrl, fixture)
            val context = newContext(fixtures)
            val parser = Stripchat(context)
            val seed = seedContent(parser, profileUrl.substringAfterLast('/'))
            val error = assertThrows<ParseException> {
                runBlocking { parser.getDetails(seed) }
            }
            assertEquals(profileUrl, error.url)
            assertEquals(listOf(profileUrl), context.requests)
        }
    }

    @Test
    fun `pages fall back to profile ssr template and cache result`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val chapter = chapter(parser, "/LunaSweet")

        val page = parser.getPages(chapter).single()

        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/1001/master/1001_auto.m3u8?pkey=B0p93vi8Uj6AYyZb",
            page.url,
        )
        assertEquals(parser.generateUid(page.url), page.id)
        assertEquals("https://img.stripchat.test/1001-small.jpg", page.preview)
        assertEquals(parser.source, page.source)
        assertEquals(
            mapOf(
                "User-Agent" to UserAgents.CHROME_DESKTOP,
                "Referer" to "https://stripchat.com/",
            ),
            page.headers,
        )
        assertEquals(listOf(PROFILE_LUNA), context.requests)

        val cached = parser.getPages(chapter).single()
        assertEquals(page.url, cached.url)
        assertEquals(listOf(PROFILE_LUNA), context.requests)
    }

    @Test
    fun `search discovered model without hls resolves playback through profile template`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "luna"))

        val page = parser.getPages(chapter(parser, "/TopicFind")).single()

        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/2005/master/2005_auto.m3u8?pkey=B0p93vi8Uj6AYyZb",
            page.url,
        )
        assertEquals("https://img.stripchat.test/2005-small.jpg", page.preview)
        assertEquals(listOf(SEARCH_LUNA, PROFILE_TOPIC_FIND), context.requests)
    }

    @Test
    fun `list hls playlist with query is preserved on playback page`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)
        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        val queryBabe = list.first { it.title == "QueryHlsBabe" }

        val page = parser.getPages(chapter(parser, queryBabe.url)).single()

        assertEquals(
            "https://edge-hls.doppiocdn.media/hls/1011/master/1011_240p.m3u8?token=abc123&pkey=B0p93vi8Uj6AYyZb",
            page.url,
        )
        assertEquals(listOf(LIST_PAGE1), context.requests)
    }

    @Test
    fun `pages for profile without template rejects playback`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        val error = assertThrows<ParseException> {
            parser.getPages(chapter(parser, "/NoTemplateModel"))
        }

        assertTrue(error.shortMessage.orEmpty().contains("hlsPlaylist"))
        assertEquals(PROFILE_NO_TEMPLATE, error.url)
        assertEquals(listOf(PROFILE_NO_TEMPLATE), context.requests)
    }

    @Test
    fun `pages rejects invalid chapter urls and extracts usernames from url variants`() = runBlocking {
        val context = newContext()
        val parser = Stripchat(context)

        assertEquals("LunaSweet", parser.extractUsername("/LunaSweet"))
        assertEquals("LunaSweet", parser.extractUsername("LunaSweet"))
        assertEquals("LunaSweet", parser.extractUsername("$BASE/LunaSweet?foo=1#frag"))
        assertEquals("LunaSweet", parser.extractUsername("https://xhamsterlive.com/LunaSweet"))
        assertEquals("LunaSweet", parser.extractUsername("//stripchat.com/LunaSweet"))
        assertNull(parser.extractUsername(""))
        assertNull(parser.extractUsername("$BASE/"))
        assertNull(parser.extractUsername("/bad user!"))

        for (url in listOf("", "$BASE/", "/bad user!", "/")) {
            val error = assertThrows<ParseException> {
                parser.getPages(chapter(parser, url))
            }
            assertTrue(error.shortMessage.orEmpty().contains("主播用户名"))
        }
        assertTrue(context.requests.isEmpty())
    }
}
