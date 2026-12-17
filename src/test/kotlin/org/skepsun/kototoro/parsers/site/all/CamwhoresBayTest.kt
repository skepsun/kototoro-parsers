package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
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
import java.util.EnumSet

class CamwhoresBayTest {

    private val base = "https://www.camwhoresbay.com"
    private val feedUrl = "$base/search/korean/"
    private val modelsUrl = "$base/models/"
    private val detailPath = "/videos/1162446/korean-webcam-solo/"
    private val detailUrl = "$base$detailPath"

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        codes: Map<String, Int> = emptyMap(),
        transformBody: (okhttp3.Request, String) -> String = { _, body -> body },
    ): Pair<CamwhoresBay, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            feedUrl to "camwhoresbay/list_korean.html",
            modelsUrl to "camwhoresbay/models.html",
            "$base/search/korean/?sort_by=post_date" to "camwhoresbay/list_korean.html",
            "$base/search/korean/?mode=async&function=get_block&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=&from_videos=02&from_albums=02" to "camwhoresbay/list_page2.html",
            "$base/search/korean/?mode=async&function=get_block&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=post_date&from_videos=02&from_albums=02" to "camwhoresbay/list_page2.html",
            "$base/search/asian/" to "camwhoresbay/search_real.html",
            "$base/search/asian/?category_ids=67" to "camwhoresbay/search_asian_cat67.html",
            "$base/search/zzqxjvkwp/" to "camwhoresbay/search_empty_zzqxjvkwp.html",
            "$base/search/zzqxjvkwp/?mode=async&function=get_block" +
                "&block_id=list_videos_videos_list_search_result" +
                "&q=zzqxjvkwp&category_ids=&sort_by=&from_videos=02&from_albums=02" to
                "camwhoresbay/search_empty_zzqxjvkwp.html",
            "$base/search/qwertyuiop987654/" to "camwhoresbay/search_empty_qwertyuiop987654.html",
            "$base/categories/asian/" to "camwhoresbay/list_category.html",
            "$base/categories/asian/?sort_by=post_date" to "camwhoresbay/list_category.html",
            "$base/categories/asian/?sort_by=video_viewed" to "camwhoresbay/list_category.html",
            "$base/categories/asian/?sort_by=rating" to "camwhoresbay/list_category.html",
            "$base/categories/asian/?mode=async&function=get_block&block_id=list_videos_common_videos_list" +
                "&sort_by=post_date&from=02" to "camwhoresbay/category_page2_async.html",
            "$base/categories/asian/?mode=async&function=get_block&block_id=list_videos_common_videos_list" +
                "&sort_by=video_viewed&from=02" to "camwhoresbay/category_page2_async.html",
            "$base/tags/asian/" to "camwhoresbay/list_tag.html",
            "$base/models/exotic/" to "camwhoresbay/list_model.html",
            "$base/models/exotic/?mode=async&function=get_block&block_id=list_videos_common_videos_list" +
                "&sort_by=post_date&from=02" to "camwhoresbay/category_page2_async.html",
            detailUrl to "camwhoresbay/detail_1162446.html",
            "$base/videos/1162446/korean-webcam-solo" to "camwhoresbay/detail_1162446.html",
            "$base/videos/1261653/03144/" to "camwhoresbay/detail_private.html",
            "$base/videos/999999/missing/" to "camwhoresbay/detail_missing_flashvars.html",
            "$base/search/korean/?mode=async&function=get_block&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=&from_videos=03&from_albums=03" to "camwhoresbay/list_out_of_range.html",
        )
        fixtures.putAll(extra)
        val context = OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = codes,
            transformBody = transformBody,
        )
        return CamwhoresBay(context) to context
    }

    private fun tag(parser: CamwhoresBay, key: String, title: String = key) =
        ContentTag(title, key, parser.source)

    private fun userAgentKey(parser: CamwhoresBay): ConfigKey.UserAgent {
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        return keys.filterIsInstance<ConfigKey.UserAgent>().single()
    }

    @Test
    fun `metadata capabilities and configuration match site`() {
        val (parser, _) = parser()
        assertEquals("CamwhoresBay", ContentParserSource.CAMWHORESBAY.title)
        assertEquals("CAMWHORESBAY", parser.source.name)
        assertEquals("", parser.source.locale)
        assertEquals(ContentType.HENTAI_VIDEO, parser.source.contentType)
        assertEquals(ContentParserSource.CAMWHORESBAY, parser.source)
        assertEquals(listOf("www.camwhoresbay.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals(SortOrder.RELEVANCE, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.RELEVANCE,
                SortOrder.NEWEST,
                SortOrder.POPULARITY,
                SortOrder.RATING,
            ),
            parser.availableSortOrders,
        )
        assertEquals(35, parser.pageSize)

        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertTrue(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isOriginalLocaleSupported)
        assertFalse(caps.isAuthorSearchSupported)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        val uaKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, uaKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://www.camwhoresbay.com/", headers["Referer"])
        assertNotNull(headers["Accept"])
        assertNotNull(headers["Accept-Language"])
    }

    @Test
    fun `list urls follow site routes and sort parameters`() {
        val (parser, _) = parser()
        assertEquals(feedUrl, parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY))
        assertEquals(
            "$base/search/korean/?sort_by=post_date",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/search/korean/?sort_by=video_viewed",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/search/korean/?sort_by=rating",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/search/korean/?mode=async&function=get_block" +
                "&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=&from_videos=02&from_albums=02",
            parser.buildListUrl(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/search/korean/?mode=async&function=get_block" +
                "&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=post_date&from_videos=02&from_albums=02",
            parser.buildListUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            "$base/search/asian/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "asian")),
        )
        assertEquals(
            "$base/search/teen-sex/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "teen sex")),
        )
        assertEquals(
            "$base/search/asian/?sort_by=rating",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter(query = "asian")),
        )

        val feedTag = tag(parser, "feed:japanese")
        assertEquals(
            "$base/search/japanese/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(feedTag))),
        )
        val categoryTag = tag(parser, "category:asian")
        assertEquals(
            "$base/categories/asian/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(categoryTag))),
        )
        assertEquals(
            "$base/categories/asian/?sort_by=post_date",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(categoryTag))),
        )
        assertEquals(
            "$base/categories/asian/?sort_by=video_viewed",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(categoryTag))),
        )
        assertEquals(
            "$base/categories/asian/?mode=async&function=get_block" +
                "&block_id=list_videos_common_videos_list&sort_by=post_date&from=02",
            parser.buildListUrl(2, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(categoryTag))),
        )
        assertEquals(
            "$base/categories/asian/?mode=async&function=get_block" +
                "&block_id=list_videos_common_videos_list&sort_by=video_viewed&from=02",
            parser.buildListUrl(2, SortOrder.POPULARITY, ContentListFilter(tags = setOf(categoryTag))),
        )
        val modelTag = tag(parser, "model:exotic")
        assertEquals(
            "$base/models/exotic/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(modelTag))),
        )
        val tagTag = tag(parser, "tag:asian")
        assertEquals(
            "$base/tags/asian/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(tagTag))),
        )
    }

    @Test
    fun `list urls use configured domain and ua`() {
        val (parser, context) = parser(
            extra = mapOf(
                "https://mirror.example/search/asian/" to "camwhoresbay/search_real.html",
            ),
        )
        val uaKey = userAgentKey(parser)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")
        (parser.config as SourceConfigMock).set(uaKey, "Custom-UA/1.0")
        assertEquals(
            "https://mirror.example/search/asian/",
            parser.buildListUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "asian")),
        )
        assertEquals(
            "https://mirror.example/categories/asian/",
            parser.buildListUrl(
                1,
                SortOrder.RELEVANCE,
                ContentListFilter(tags = setOf(tag(parser, "category:asian"))),
            ),
        )
        val headers = parser.getRequestHeaders()
        assertEquals("Custom-UA/1.0", headers["User-Agent"])
        assertEquals("https://mirror.example/", headers["Referer"])
        assertTrue(headers.values("Referer").all { !it.contains("camwhoresbay.com") })
        val item = runBlocking {
            parser.getListPage(
                1,
                SortOrder.RELEVANCE,
                ContentListFilter(query = "asian"),
            )
        }
        assertTrue(item.isNotEmpty())
        assertEquals(listOf("https://mirror.example/search/asian/"), context.requests)
    }

    @Test
    fun `list parses cards deduplicates and keeps site relative ids`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(4, items.size)
        assertEquals(1, context.requests.size)
        assertEquals(feedUrl, context.requests.single())
        assertEquals(4, items.map { it.id }.toSet().size)

        val first = items.first()
        assertEquals("Korean Webcam Solo", first.title)
        assertEquals(detailPath, first.url)
        assertEquals(detailUrl, first.publicUrl)
        assertEquals(with(parser) { generateUid(detailPath) }, first.id)
        assertEquals(
            "https://cwb.cdntrex.com/contents/videos_screenshots/1162000/1162446/300x168/1.jpg",
            first.coverUrl,
        )
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(parser.source, first.source)
        assertEquals("时长: 8:05", first.description)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertTrue(items.all { it.url.startsWith("/videos/") })
        assertTrue(items.all { it.id == with(parser) { generateUid(it.url) } })
    }

    @Test
    fun `sort feed page and pagination requests use site async parameters`() = runBlocking {
        val (parser, context) = parser()
        val newest = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(4, newest.size)
        assertEquals("$base/search/korean/?sort_by=post_date", context.requests.last())

        val page2 = parser.getListPage(
            2,
            SortOrder.RELEVANCE,
            ContentListFilter.EMPTY,
        )
        assertEquals(4, page2.size)
        assertTrue(page2.first().id != newest.first().id)
        assertEquals(
            "$base/search/korean/?mode=async&function=get_block" +
                "&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=&from_videos=02&from_albums=02",
            context.requests.last(),
        )
    }

    @Test
    fun `category tag and model pages parse common list blocks`() = runBlocking {
        val (parser, context) = parser()
        val categoryTag = tag(parser, "category:asian")
        val categoryItems = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(tags = setOf(categoryTag)),
        )
        assertEquals(4, categoryItems.size)
        assertEquals("$base/categories/asian/", context.requests.last())
        assertEquals("Ami_Katana - December 16", categoryItems.first().title)

        val categoryPage2 = parser.getListPage(
            2,
            SortOrder.RELEVANCE,
            ContentListFilter(tags = setOf(categoryTag)),
        )
        assertEquals(4, categoryPage2.size)
        assertEquals(
            "$base/categories/asian/?mode=async&function=get_block" +
                "&block_id=list_videos_common_videos_list&sort_by=post_date&from=02",
            context.requests.last(),
        )

        val tagItems = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(tags = setOf(tag(parser, "tag:asian"))),
        )
        assertEquals(4, tagItems.size)
        assertEquals("$base/tags/asian/", context.requests.last())

        val modelItems = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(tags = setOf(tag(parser, "model:exotic"))),
        )
        assertEquals(4, modelItems.size)
        assertEquals("$base/models/exotic/", context.requests.last())
    }

    @Test
    fun `real search returns cards and garbage queries return empty`() = runBlocking {
        val (parser, context) = parser()
        val hits = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(query = "asian"),
        )
        assertEquals(4, hits.size)
        assertEquals("$base/search/asian/", context.requests.last())
        assertTrue(hits.any { it.title.contains("Asian Girlfriend") })
        assertTrue(hits.none { it.title == "Recommended Decoy" })

        val firstEmpty = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(query = "zzqxjvkwp"),
        )
        val secondEmpty = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(query = "qwertyuiop987654"),
        )
        assertTrue(firstEmpty.isEmpty())
        assertTrue(secondEmpty.isEmpty())
        assertEquals(
            listOf(
                "$base/search/asian/",
                "$base/search/zzqxjvkwp/",
                "$base/search/qwertyuiop987654/",
            ),
            context.requests,
        )
    }

    @Test
    fun `keyword search with category filter uses category id`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.any { it.key == "category:ai" })
        assertEquals(2, context.requests.size)
        assertEquals(listOf(feedUrl, modelsUrl), context.requests)

        val filter = ContentListFilter(
            query = "asian",
            tags = setOf(tag(parser, "category:ai", "Ai")),
        )
        assertEquals(
            "$base/search/asian/?category_ids=67",
            parser.buildListUrl(1, SortOrder.RELEVANCE, filter),
        )
        val hits = parser.getListPage(1, SortOrder.RELEVANCE, filter)
        assertEquals(4, hits.size)
        assertEquals("$base/search/asian/?category_ids=67", context.requests.last())
        // 已缓存的分类 ID 再次使用时不额外请求目录页。
        val requestsBefore = context.requests.size
        parser.getListPage(1, SortOrder.RELEVANCE, filter)
        assertEquals(requestsBefore + 1, context.requests.size)
    }

    @Test
    fun `keyword search with category resolves catalog lazily`() = runBlocking {
        val (parser, context) = parser()
        val filter = ContentListFilter(
            query = "asian",
            tags = setOf(tag(parser, "category:ai", "Ai")),
        )
        val hits = parser.getListPage(1, SortOrder.RELEVANCE, filter)
        assertEquals(4, hits.size)
        assertEquals(
            listOf(feedUrl, "$base/search/asian/?category_ids=67"),
            context.requests,
        )
    }

    @Test
    fun `invalid filter combinations fail with parse exception`() {
        val (parser, context) = parser()
        val invalidFilters = listOf(
            ContentListFilter(tags = setOf(tag(parser, "category:asian"), tag(parser, "category:blonde"))),
            ContentListFilter(tagsExclude = setOf(tag(parser, "category:asian"))),
            ContentListFilter(tags = setOf(tag(parser, "bogus"))),
            ContentListFilter(tags = setOf(tag(parser, "category:"))),
            ContentListFilter(tags = setOf(tag(parser, "category:../asian"))),
            ContentListFilter(tags = setOf(tag(parser, "category:Asian"))),
            ContentListFilter(tags = setOf(tag(parser, "genre:anal"))),
            ContentListFilter(tags = setOf(tag(parser, "feed:unknown"))),
            ContentListFilter(tags = setOf(tag(parser, "category:Missing"))),
        )
        for (filter in invalidFilters) {
            assertThrows(ParseException::class.java) {
                parser.buildListUrl(1, SortOrder.RELEVANCE, filter)
            }
        }
        val queryWithUnsupportedFilter = listOf(
            ContentListFilter(query = "asian", tags = setOf(tag(parser, "model:exotic"))),
            ContentListFilter(query = "asian", tags = setOf(tag(parser, "feed:korean"))),
            ContentListFilter(query = "asian", tags = setOf(tag(parser, "tag:asian"))),
        )
        for (filter in queryWithUnsupportedFilter) {
            assertThrows(ParseException::class.java) {
                parser.buildListUrl(1, SortOrder.RELEVANCE, filter)
            }
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.RELEVANCE,
                ContentListFilter(query = "asian", tags = setOf(tag(parser, "category:ai"))),
            )
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `filter options expose feeds categories and models and are cached`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        assertEquals(66, options.availableTags.size)
        assertTrue(options.availableTags.size <= 120)
        assertEquals(3, options.tagGroups.size)
        assertEquals(
            setOf("feed:korean", "feed:japanese", "feed:chinese"),
            options.tagGroups[0].tags.map { it.key }.toSet(),
        )
        assertEquals("Korean", options.tagGroups[0].tags.first { it.key == "feed:korean" }.title)
        assertTrue(options.tagGroups[1].tags.any { it.key == "category:ai" && it.title == "Ai" })
        assertTrue(options.tagGroups[1].tags.any { it.key == "category:asian" && it.title == "Asian" })
        assertTrue(options.tagGroups[2].tags.any { it.key == "model:eevie-moon" && it.title == "eevie_moon" })
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(listOf(feedUrl, modelsUrl), context.requests)

        val second = parser.getFilterOptions()
        assertEquals(options.availableTags.size, second.availableTags.size)
        assertEquals(2, context.requests.size)
    }

    @Test
    fun `filter options request failures are not swallowed`() {
        val (missingParser, _) = parser(
            codes = mapOf(feedUrl to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { missingParser.getFilterOptions() }
        }
        val (serverErrorParser, _) = parser(
            codes = mapOf(feedUrl to 500),
        )
        assertThrows(HttpStatusException::class.java) {
            runBlocking { serverErrorParser.getFilterOptions() }
        }
    }

    @Test
    fun `out of range pages return empty using pagination metadata`() = runBlocking {
        val (parser, context) = parser()
        assertTrue(parser.getListPage(0, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        assertTrue(context.requests.isEmpty())

        // 首页分页标记末页为 16：请求第 99 页直接返回空，不发出请求。
        assertEquals(4, parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY).size)
        val requestsAfterFirst = context.requests.size
        assertTrue(parser.getListPage(99, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        assertEquals(requestsAfterFirst, context.requests.size)

        // 响应自身分页元数据声明末页为 2，即使保留卡片也返回空。
        val (outOfRangeParser, outOfRangeContext) = parser()
        val result = outOfRangeParser.getListPage(3, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertTrue(result.isEmpty())
        assertEquals(1, outOfRangeContext.requests.size)
        assertEquals(
            "$base/search/korean/?mode=async&function=get_block" +
                "&block_id=list_videos_videos_list_search_result" +
                "&q=korean&category_ids=&sort_by=&from_videos=03&from_albums=03",
            outOfRangeContext.requests.single(),
        )
    }

    @Test
    fun `single page without pagination ends paging after first page`() = runBlocking {
        val (parser, context) = parser(
            extra = mapOf(
                "$base/categories/single/" to "camwhoresbay/list_single_page.html",
            ),
        )
        val filter = ContentListFilter(tags = setOf(tag(parser, "category:single")))
        val first = parser.getListPage(1, SortOrder.RELEVANCE, filter)
        assertEquals(4, first.size)
        assertEquals(listOf("$base/categories/single/"), context.requests)

        val second = parser.getListPage(2, SortOrder.RELEVANCE, filter)
        assertTrue(second.isEmpty())
        assertEquals(1, context.requests.size)
    }

    @Test
    fun `page beyond first with empty content and no pagination returns empty`() = runBlocking {
        val (parser, context) = parser()
        val result = parser.getListPage(
            2,
            SortOrder.RELEVANCE,
            ContentListFilter(query = "zzqxjvkwp"),
        )
        assertTrue(result.isEmpty())
        assertEquals(1, context.requests.size)
    }

    @Test
    fun `pagination and list errors are propagated`() {
        val (parser, _) = parser(
            codes = mapOf(feedUrl to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        }
        val (authError, _) = parser(
            codes = mapOf(feedUrl to 401),
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { authError.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        }
    }

    @Test
    fun `detail parses metadata tags authors chapter and rating`() = runBlocking {
        val (parser, context) = parser()
        val item = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(item)
        assertEquals(detailUrl, context.requests.last())
        assertEquals(item.id, details.id)
        assertEquals(detailPath, details.url)
        assertEquals(detailUrl, details.publicUrl)
        assertEquals("Korean Webcam Solo", details.title)
        assertEquals(
            "https://cwb.cdntrex.com/contents/videos_screenshots/1162000/1162446/preview.jpg",
            details.coverUrl,
        )
        assertNotNull(details.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(parser.source, details.source)
        assertEquals(setOf("Exotic"), details.authors)
        assertTrue(details.description.orEmpty().contains("spicy Korean cam girl"))

        val tags = details.tags.associateBy { it.key }
        assertTrue(tags.containsKey("category:asian"))
        assertTrue(tags.containsKey("category:amateur"))
        assertTrue(tags.containsKey("model:exotic"))
        assertTrue(tags.containsKey("tag:korean"))
        assertTrue(tags.containsKey("tag:live-cams"))
        assertEquals("Asian", tags.getValue("category:asian").title)
        assertEquals("Exotic", tags.getValue("model:exotic").title)
        assertEquals("live cams", tags.getValue("tag:live-cams").title)
        assertTrue(details.tags.none { it.key.contains("category:Asian") })

        assertEquals(1, details.chapters?.size)
        val chapter = details.chapters?.single()
        assertNotNull(chapter)
        assertEquals("Watch", chapter?.title)
        assertEquals(1f, chapter?.number)
        assertEquals(0, chapter?.volume)
        assertEquals(detailPath, chapter?.url)
        assertEquals(with(parser) { generateUid("$detailPath|video") }, chapter?.id)
        assertEquals(parser.source, chapter?.source)
        assertTrue((chapter?.uploadDate ?: 0L) > 0L)
    }

    @Test
    fun `detail rating parses percent and scale values`() = runBlocking {
        val (parser, _) = parser(
            transformBody = { _, body ->
                body
                    .replace("0% (0 votes)", "77% (10 votes)")
                    .replace(
                        """data-rating="0.0000" data-votes="1"""",
                        """data-rating="0.7700" data-votes="10"""",
                    )
            },
        )
        val item = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(item)
        assertEquals(0.77f, details.rating)
    }

    @Test
    fun `detail works with configured mirror domain and keeps ids stable`() = runBlocking {
        val (parser, _) = parser()
        val defaultItem = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY).first()
        val (mirrorParser, mirrorContext) = parser(
            extra = mapOf(
                "https://mirror.example/videos/1162446/korean-webcam-solo/" to
                    "camwhoresbay/detail_1162446.html",
            ),
        )
        (mirrorParser.config as SourceConfigMock).set(mirrorParser.configKeyDomain, "mirror.example")
        val mirrorItem = defaultItem.copy(
            publicUrl = "https://mirror.example$detailPath",
        )
        val details = mirrorParser.getDetails(mirrorItem)
        assertEquals("https://mirror.example$detailPath", mirrorContext.requests.last())
        assertEquals(defaultItem.id, details.id)
        assertEquals(detailPath, details.url)
        assertEquals("https://mirror.example$detailPath", details.publicUrl)
        assertEquals(
            "https://cwb.cdntrex.com/contents/videos_screenshots/1162000/1162446/preview.jpg",
            details.coverUrl,
        )
    }

    @Test
    fun `detail pages parse 480p before 360p and refresh on every call`() = runBlocking {
        val (parser, context) = parser()
        val chapter = ContentChapter(
            id = 1L,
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
        assertEquals(1, context.requests.count { it == detailUrl })
        assertEquals(2, pages.size)
        assertEquals(
            "$base/get_file/12/redacted-hash/1162000/1162446/1162446_480p.mp4/",
            pages[0].url,
        )
        assertEquals(
            "$base/get_file/12/redacted-hash/1162000/1162446/1162446.mp4/",
            pages[1].url,
        )
        assertTrue(pages[0].url != pages[1].url)
        assertEquals(2, pages.map { it.id }.toSet().size)
        assertTrue(pages.all { it.id != 0L })
        assertEquals(parser.source, pages[0].source)
        assertEquals(
            "https://cwb.cdntrex.com/contents/videos_screenshots/1162000/1162446/preview.jpg",
            pages[0].preview,
        )
        assertTrue(pages.all { it.preview == pages[0].preview })
        val headers = pages[0].headers
        assertNotNull(headers)
        assertEquals(UserAgents.CHROME_DESKTOP, headers?.get("User-Agent"))
        assertEquals("$base/", headers?.get("Referer"))

        parser.getPages(chapter)
        assertEquals(2, context.requests.count { it == detailUrl })
        val mirrored = parser(
            extra = mapOf(
                "https://mirror.example$detailPath" to "camwhoresbay/detail_1162446.html",
            ),
        ).first
        (mirrored.config as SourceConfigMock).set(mirrored.configKeyDomain, "mirror.example")
        val mirrorPages = mirrored.getPages(chapter)
        assertEquals(pages.map { it.id }, mirrorPages.map { it.id })
        assertEquals(pages.map { it.url }, mirrorPages.map { it.url })
        assertEquals("https://mirror.example/", mirrorPages[0].headers?.get("Referer"))
    }

    @Test
    fun `private video and broken detail pages fail with contextual exceptions`() = runBlocking {
        val (parser, _) = parser()
        val privateChapter = ContentChapter(
            id = 1L,
            title = "Watch",
            number = 1f,
            volume = 0,
            url = "/videos/1261653/03144/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )
        assertThrows(AuthRequiredException::class.java) {
            runBlocking { parser.getPages(privateChapter) }
        }
        val missingChapter = privateChapter.copy(url = "/videos/999999/missing/")
        val parseError = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(missingChapter) }
        }
        assertTrue(parseError.message.orEmpty().contains("flashvars"))
    }

    @Test
    fun `detail http errors are propagated`() {
        val (parser, _) = parser(
            codes = mapOf(detailUrl to 404),
        )
        val chapter = ContentChapter(
            id = 1L,
            title = "Watch",
            number = 1f,
            volume = 0,
            url = detailPath,
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getPages(chapter) }
        }
        val item = org.skepsun.kototoro.parsers.model.Content(
            id = 1L,
            title = "Missing",
            altTitles = emptySet(),
            url = detailPath,
            publicUrl = detailUrl,
            rating = RATING_UNKNOWN,
            contentRating = ContentRating.ADULT,
            coverUrl = null,
            largeCoverUrl = null,
            tags = emptySet(),
            state = null,
            authors = emptySet(),
            description = null,
            chapters = null,
            source = parser.source,
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getDetails(item) }
        }
    }

    @Test
    fun `flashvars parser is iterative and handles nested or escaped values`() = runBlocking {
        val custom = """
            <!DOCTYPE html><html><head><meta charset="utf-8"></head><body>
            <h1>Escaped {video}</h1>
            <span class="voters">0% (0 votes)</span>
            <div class="info">
              <div class="item"><span>Duration: <em class="badge">1min 02sec</em></span></div>
              <div class="item">Categories: <a href="/categories/asian/">Asian</a></div>
              <div class="item">Models: <a href="/models/exotic/">Exotic</a></div>
            </div>
            <script>
            // prefix comment
            var flashvars = {
              video_id: '42',
              video_title: 'Escaped \' title',
              nested: { a: '}', b: [1, 2, { c: ']' }] },
              video_url: 'https://www.camwhoresbay.com/get_file/12/redacted/42/42.mp4/',
              video_url_text: '360p',
              video_alt_url: '//cdn.example.invalid/42/42_720p.mp4/',
              video_alt_url_text: '720p',
              preview_url: '//cwb.cdntrex.com/contents/videos_screenshots/42/preview.jpg'
            };
            </script></body></html>
        """.trimIndent()
        val customUrl = "$base/videos/42/escaped-title/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(customUrl to "camwhoresbay/detail_1162446.html"),
            transformBody = { _, _ -> custom },
        )
        val parser = CamwhoresBay(context)
        val chapter = ContentChapter(
            id = 1L,
            title = "Watch",
            number = 1f,
            volume = 0,
            url = "/videos/42/escaped-title/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )
        val pages = parser.getPages(chapter)
        assertEquals(2, pages.size)
        assertEquals("https://cdn.example.invalid/42/42_720p.mp4/", pages[0].url)
        assertEquals("$base/get_file/12/redacted/42/42.mp4/", pages[1].url)
        assertNotEquals(pages[0].id, pages[1].id)
    }
}
