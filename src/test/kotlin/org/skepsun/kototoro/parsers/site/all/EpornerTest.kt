package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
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
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.util.generateUid
import java.util.EnumSet

class EpornerTest {

    private val base = "https://www.eporner.com"
    private val searchBase = "$base/api/v2/video/search/?query="
    private val searchSuffix = "&thumbsize=big&format=json"
    private val videoId = "tpcKqJZzSUz"

    private fun searchUrl(query: String, page: Int = 1, order: String = "latest") =
        "$searchBase$query&per_page=20&page=$page&order=$order$searchSuffix"

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        codes: Map<String, Int> = emptyMap(),
    ): Pair<Eporner, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            searchUrl("all") to "eporner/search_latest.json",
            searchUrl("all", order = "top-weekly") to "eporner/search_latest.json",
            searchUrl("all", page = 999999) to "eporner/search_empty.json",
            searchUrl("zzqxjvkwp") to "eporner/search_empty.json",
            searchUrl("qwertyuiop987654") to "eporner/search_empty.json",
            searchUrl("teen+sex") to "eporner/search_latest.json",
            "$base/cats/" to "eporner/categories.html",
            "$base/cat/anal/" to "eporner/cat_list.html",
            "$base/cat/anal/SORT-top-rated/2/" to "eporner/cat_list.html",
            "$base/cat/anal/9999/" to "eporner/cat_missing_redirect.html",
            "$base/tag/vs/" to "eporner/cat_list.html",
            "$base/api/v2/video/id/?id=$videoId&thumbsize=big&format=json" to "eporner/video_id.json",
            "$base/api/v2/video/id/?id=missing&thumbsize=big&format=json" to "eporner/video_id_missing.json",
            "$base/video-$videoId/" to "eporner/detail.html",
            "$base/xhr/video/$videoId?hash=s15833nz1daqhuroso16214f7&device=generic" +
                "&domain=www.eporner.com&fallback=false" to "eporner/xhr_video.json",
            "$base/video-missing/" to "eporner/detail.html",
        )
        fixtures.putAll(extra)
        val json = "application/json"
        val types = fixtures.keys.filter { it.contains("/api/v2/") || it.contains("/xhr/") }.associateWith { json }
        val context = OfflineContentLoaderContext(fixtures = fixtures, responseCodes = codes, responseTypes = types)
        return Eporner(context) to context
    }

    private fun tag(parser: Eporner, key: String) = ContentTag(key, key, parser.source)

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.NEWEST,
                SortOrder.POPULARITY,
                SortOrder.POPULARITY_WEEK,
                SortOrder.POPULARITY_MONTH,
                SortOrder.RATING,
            ),
            parser.availableSortOrders,
        )
        assertEquals(listOf("www.eporner.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP })
        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertFalse(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
    }

    @Test
    fun `list parses api videos with domain independent ids`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(3, items.size)
        val first = items.first()
        assertEquals("Casual Teen Sex (842)", first.title)
        assertEquals("/video-X5N3KqTVuVb/", first.url)
        assertEquals("$base/video-X5N3KqTVuVb/", first.publicUrl)
        assertEquals(with(parser) { generateUid("X5N3KqTVuVb") }, first.id)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals("时长: 21:42", first.description)
        assertTrue(first.coverUrl.orEmpty().startsWith("https://"))
        assertEquals(listOf(searchUrl("all")), context.requests)
    }

    @Test
    fun `sort order maps to api order parameter`() = runBlocking {
        val (parser, context) = parser()
        parser.getListPage(1, SortOrder.POPULARITY_WEEK, ContentListFilter.EMPTY)
        assertEquals(listOf(searchUrl("all", order = "top-weekly")), context.requests)
    }

    @Test
    fun `search encodes keyword and garbage keywords return empty`() = runBlocking {
        val (parser, _) = parser()
        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "teen sex"))
        assertEquals(3, hits.size)
        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage)).isEmpty())
        }
    }

    @Test
    fun `out of range pages return empty`() = runBlocking {
        val (parser, _) = parser(
            extra = mapOf("$base/cat/anal/9999/" to "eporner/cat_missing_redirect.html"),
            codes = mapOf("$base/cat/anal/9999/" to 404),
        )
        assertTrue(parser.getListPage(999999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        val cat = tag(parser, "cat:anal")
        assertTrue(parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(tags = setOf(cat))).isEmpty())
        // 首页 404 不能当成空列表吞掉。
        val (broken, _) = parser(codes = mapOf("$base/cat/anal/" to 404))
        assertThrows(NotFoundException::class.java) {
            runBlocking { broken.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(cat))) }
        }
    }

    @Test
    fun `filter options list categories once and cache by domain`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.size in 1..120)
        assertTrue(options.availableTags.all { it.key.startsWith("cat:") })
        assertTrue(options.availableTags.none { it.key == "cat:all" || it.key == "cat:nav-only" })
        assertEquals("Japanese", options.availableTags.first().title)
        assertEquals("cat:japanese", options.availableTags.first().key)
        assertEquals(options.availableTags, options.tagGroups.single().tags)
        parser.getFilterOptions()
        assertEquals(1, context.requests.count { it == "$base/cats/" })
    }

    @Test
    fun `category and tag lists parse html cards and route sort`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag(parser, "cat:anal"))))
        assertEquals(3, items.size)
        assertEquals("/video-8nyIMNBZ1pr/", items.first().url)
        assertEquals(0.96f, items.first().rating, 0.001f)
        assertEquals("时长: 38:20", items.first().description)
        parser.getListPage(2, SortOrder.RATING, ContentListFilter(tags = setOf(tag(parser, "cat:anal"))))
        parser.getListPage(1, SortOrder.RATING, ContentListFilter(tags = setOf(tag(parser, "tag:vs"))))
        assertEquals(
            listOf("$base/cat/anal/", "$base/cat/anal/SORT-top-rated/2/", "$base/tag/vs/"),
            context.requests,
        )
    }

    @Test
    fun `invalid tag keys throw parse exception without fallback`() {
        val (parser, context) = parser()
        for (key in listOf("bogus", "cat:", "cat:../x", "cat:a b", "tag:a/b", "genre:anal")) {
            assertThrows(ParseException::class.java, {
                runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag(parser, key)))) }
            }, key)
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, "cat:anal"), tag(parser, "cat:teens"))),
                )
            }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tagsExclude = setOf(tag(parser, "cat:anal"))),
                )
            }
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `details merge api metadata with html tags and performers`() = runBlocking {
        val (parser, _) = parser()
        val stub = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(url = "/video-$videoId/")
        val details = parser.getDetails(stub)
        assertEquals("Penny Vs Adriana ATOGM", details.title)
        assertEquals(setOf("Adriana Chechik", "Penny Pax"), details.authors)
        assertTrue(details.tags.any { it.key == "cat:anal" && it.title == "Anal" })
        assertTrue(details.tags.any { it.key == "tag:atogm" })
        assertTrue(details.tags.none { it.key == "cat:all" })
        assertEquals(0.986f, details.rating, 0.001f)
        val chapter = details.chapters!!.single()
        assertEquals("/video-$videoId/", chapter.url)
        assertTrue(chapter.uploadDate > 0L)
        // 详情页标签点击可路由回列表。
        val clicked = details.tags.first { it.key == "cat:anal" }
        parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
    }

    @Test
    fun `unknown video id throws not found`() {
        val (parser, _) = parser()
        val stub = runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first() }
            .copy(url = "/video-missing/")
        assertThrows(NotFoundException::class.java) { runBlocking { parser.getDetails(stub) } }
    }

    @Test
    fun `hash transform matches player algorithm`() {
        val (parser, _) = parser()
        assertEquals("s15833nz1daqhuroso16214f7", parser.transformHash("6507492f5666b892405978489792f6a3"))
    }

    @Test
    fun `pages resolve mp4 qualities sorted high to low with referer headers`() = runBlocking {
        val (parser, context) = parser()
        val stub = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(url = "/video-$videoId/")
        val chapter = parser.getDetails(stub).chapters!!.single()
        val pages = parser.getPages(chapter)
        assertEquals(5, pages.size)
        assertTrue(pages.first().url.endsWith("-1080p.mp4"))
        assertTrue(pages.last().url.endsWith("-240p.mp4"))
        assertTrue(pages.all { it.url.startsWith("https://") })
        assertEquals(5, pages.map { it.id }.toSet().size)
        val headers = assertNotNull(pages.first().headers).let { pages.first().headers!! }
        assertEquals("$base/", headers["Referer"])
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertTrue(pages.first().preview.orEmpty().startsWith("https://"))
        // 每次 getPages 都重新请求详情页与 xhr，不缓存短时令牌。
        parser.getPages(chapter)
        assertEquals(2, context.requests.count { it.contains("/xhr/video/") })
    }

    @Test
    fun `missing hash fails with context instead of empty pages`() {
        val (parser, _) = parser(extra = mapOf("$base/video-$videoId/" to "eporner/cat_list.html"))
        val chapter = ContentChapter(
            id = 1L, title = null, number = 1f, volume = 0, url = "/video-$videoId/",
            scanlator = null, uploadDate = 0L, branch = null, source = parser.source,
        )
        val error = assertThrows(ParseException::class.java) { runBlocking { parser.getPages(chapter) } }
        assertTrue(error.message.orEmpty().contains("Eporner"))
    }

    @Test
    fun `source is registered as adult video`() {
        val (parser, _) = parser()
        assertEquals(ContentType.HENTAI_VIDEO, parser.source.contentType)
    }
}
