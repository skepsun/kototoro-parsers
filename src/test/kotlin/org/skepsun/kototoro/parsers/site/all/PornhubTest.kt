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
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

class PornhubTest {

    private val base = "https://www.pornhub.com"
    private val detailPath = "/view_video.php?viewkey=aaaaa11111"

    private fun parser(
        fixtures: Map<String, String>,
        codes: Map<String, Int> = emptyMap(),
    ): Pair<Pornhub, OfflineContentLoaderContext> {
        val context = OfflineContentLoaderContext(fixtures = fixtures, responseCodes = codes)
        return Pornhub(context) to context
    }

    private fun filter(query: String? = null, vararg tags: ContentTag) =
        ContentListFilter(query = query, tags = tags.toSet())

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser(emptyMap())
        assertEquals(SortOrder.RELEVANCE, parser.defaultSortOrder)
        assertEquals(
            setOf(SortOrder.RELEVANCE, SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RATING),
            parser.availableSortOrders,
        )
        assertEquals(listOf("www.pornhub.com", "cn.pornhub.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent })
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertFalse(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isAuthorSearchSupported)
    }

    @Test
    fun `buildListUrl covers browse sort search category and paging`() {
        val (parser, _) = parser(emptyMap())
        val cat = ContentTag("Mature", "/video?c=28", parser.source)
        val slugCat = ContentTag("18-25", "/categories/teen", parser.source)
        val kw = ContentTag("amateur", "q:amateur", parser.source)
        fun url(page: Int = 1, order: SortOrder = SortOrder.RELEVANCE, f: ContentListFilter = ContentListFilter.EMPTY) =
            parser.buildListUrl(page, order, f)
        assertEquals("$base/video", url())
        assertEquals("$base/video?page=2", url(page = 2))
        assertEquals("$base/video?o=mr", url(order = SortOrder.NEWEST))
        assertEquals("$base/video?o=mv&page=3", url(3, SortOrder.POPULARITY))
        assertEquals("$base/video?o=tr", url(order = SortOrder.RATING))
        assertEquals("$base/video?c=28&o=mr&page=2", url(2, SortOrder.NEWEST, filter(null, cat)))
        assertEquals("$base/categories/teen?page=2", url(2, f = filter(null, slugCat)))
        assertEquals("$base/video/search?search=cat+fight", url(f = filter("cat fight")))
        assertEquals("$base/video/search?search=asian&o=mv&page=2", url(2, SortOrder.POPULARITY, filter("asian")))
        assertEquals("$base/video/search?search=amateur", url(f = filter(null, kw)))
    }

    @Test
    fun `invalid or multiple tag keys throw ParseException`() {
        val (parser, _) = parser(emptyMap())
        val bad = ContentTag("x", "/evil?c=1", parser.source)
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.RELEVANCE, filter(null, bad))
        }
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.RELEVANCE, filter(null, ContentTag("q", "q:  ", parser.source)))
        }
        val a = ContentTag("a", "/video?c=1", parser.source)
        val b = ContentTag("b", "/video?c=2", parser.source)
        assertThrows(ParseException::class.java) {
            parser.buildListUrl(1, SortOrder.RELEVANCE, filter(null, a, b))
        }
    }

    @Test
    fun `browse list parses only container cards and dedupes`() = runBlocking {
        val (parser, ctx) = parser(mapOf("$base/video" to "pornhub/list_browse.html"))
        val items = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        assertEquals(listOf("$base/video"), ctx.requests)
        assertEquals(listOf("Sample Video One", "Sample Video Two", "Sample Video Three"), items.map { it.title })
        val first = items.first()
        assertEquals(detailPath, first.url)
        assertEquals("$base$detailPath", first.publicUrl)
        assertEquals(parser.generateUid("aaaaa11111"), first.id)
        assertEquals("https://ei.phncdn.com/videos/sample/aaaaa11111.jpg", first.coverUrl)
        assertEquals("时长: 27:42 · 播放: 374K", first.description)
        assertEquals(setOf("Alice"), first.authors)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(parser.source, first.source)
    }

    @Test
    fun `category list uses container and ignores recommendations`() = runBlocking {
        val (parser, _) = parser(mapOf("$base/video?c=28&o=mr" to "pornhub/list_category.html"))
        val tag = ContentTag("Mature", "/video?c=28", parser.source)
        val items = parser.getListPage(1, SortOrder.NEWEST, filter(null, tag))
        assertEquals(listOf("Mature Sample"), items.map { it.title })
    }

    @Test
    fun `search is restricted to videoSearchResult`() = runBlocking {
        val (parser, _) = parser(mapOf("$base/video/search?search=asian" to "pornhub/search_asian.html"))
        val items = parser.getListPage(1, SortOrder.RELEVANCE, filter("asian"))
        assertEquals(3, items.size)
        assertTrue(items.none { it.title.contains("Recommended") })
    }

    @Test
    fun `junk queries return empty list despite recommendation cards on 404 page`() = runBlocking {
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val url = "$base/video/search?search=$query"
            val (parser, _) = parser(
                mapOf(url to "pornhub/search_empty_zzqxjvkwp.html"),
                mapOf(url to 404),
            )
            assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, filter(query)).isEmpty(), query)
        }
    }

    @Test
    fun `search with empty 200 container or missing container returns empty`() = runBlocking {
        val (p1, _) = parser(mapOf("$base/video/search?search=none" to "pornhub/search_empty_container.html"))
        assertTrue(p1.getListPage(1, SortOrder.RELEVANCE, filter("none")).isEmpty())
        val (p2, _) = parser(mapOf("$base/video/search?search=none" to "pornhub/search_empty_zzqxjvkwp.html"))
        assertTrue(p2.getListPage(1, SortOrder.RELEVANCE, filter("none")).isEmpty())
    }

    @Test
    fun `out of range page is empty while first page 404 throws NotFound`() {
        val url2 = "$base/video?page=99999"
        val (parser, _) = parser(mapOf(url2 to "pornhub/search_empty_zzqxjvkwp.html"), mapOf(url2 to 404))
        runBlocking {
            assertTrue(parser.getListPage(99999, SortOrder.RELEVANCE, ContentListFilter.EMPTY).isEmpty())
        }
        val (p2, _) = parser(
            mapOf("$base/video" to "pornhub/search_empty_zzqxjvkwp.html"),
            mapOf("$base/video" to 404),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking { p2.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        }
    }

    @Test
    fun `browse page without container is a ParseException`() {
        val (parser, _) = parser(mapOf("$base/video" to "pornhub/list_no_container.html"))
        assertThrows(ParseException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        }
    }

    @Test
    fun `details parse metadata tags and single chapter`() = runBlocking {
        val (parser, _) = parser(mapOf("$base$detailPath" to "pornhub/detail_aaaaa11111.html"))
        val listItem = org.skepsun.kototoro.parsers.model.Content(
            id = parser.generateUid("aaaaa11111"), title = "t", altTitles = emptySet(), url = detailPath,
            publicUrl = "", rating = -1f, contentRating = ContentRating.ADULT, coverUrl = null, tags = emptySet(),
            state = null, authors = emptySet(), source = parser.source,
        )
        val d = parser.getDetails(listItem)
        assertEquals("Sample Video One", d.title)
        assertEquals("https://ei.phncdn.com/videos/sample/aaaaa11111.jpg", d.coverUrl)
        assertEquals("时长: 27:42 · 播放: 374K", d.description)
        assertEquals(setOf("Alice", "Bob_Star"), d.authors)
        assertEquals(
            listOf("/video?c=4", "/categories/teen", "q:amateur", "q:無碼"),
            d.tags.map { it.key },
        )
        val ch = requireNotNull(d.chapters).single()
        assertEquals(detailPath, ch.url)
        assertTrue(ch.uploadDate > 0)
        assertEquals(ContentType.HENTAI_VIDEO, parser.source.contentType)
    }

    @Test
    fun `pages return HLS masters sorted by quality with Referer and UA headers`() = runBlocking {
        val (parser, _) = parser(mapOf("$base$detailPath" to "pornhub/detail_aaaaa11111.html"))
        val pages = parser.getPages(chapter(parser))
        assertEquals(3, pages.size)
        assertEquals(
            listOf("1080P", "720P", "240P"),
            pages.map { Regex("/(\\d+P)_").find(it.url)?.groupValues?.get(1) },
        )
        assertTrue(pages.all { it.url.contains("master.m3u8") && it.url.startsWith("https://") })
        assertTrue(pages.none { it.url.contains("get_media") })
        for (page in pages) {
            val headers = requireNotNull(page.headers)
            assertEquals("$base$detailPath", headers["Referer"])
            assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
            assertNotNull(page.preview)
        }
        assertEquals(pages.size, pages.map { it.id }.toSet().size)
    }

    @Test
    fun `pages fail clearly without hls or flashvars`() {
        val (p1, _) = parser(mapOf("$base$detailPath" to "pornhub/detail_no_hls.html"))
        assertThrows(ParseException::class.java) { runBlocking { p1.getPages(chapter(p1)) } }
        val (p2, _) = parser(mapOf("$base$detailPath" to "pornhub/detail_no_flashvars.html"))
        assertThrows(ParseException::class.java) { runBlocking { p2.getPages(chapter(p2)) } }
    }

    @Test
    fun `extractFlashvars handles braces and quotes inside strings and huge input`() {
        val (parser, _) = parser(emptyMap())
        val json = parser.extractFlashvars("""x var flashvars_1 = {"a":"}{\"}","b":{"c":[1,{"d":2}]}}; tail }""")
        assertEquals("}{\"}", json?.getString("a"))
        assertEquals(2, json?.getJSONObject("b")?.getJSONArray("c")?.getJSONObject(1)?.getInt("d"))
        assertEquals(null, parser.extractFlashvars("no player here"))
        // 巨大字符串值不能爆栈
        val big = "a".repeat(2_000_000)
        assertEquals(big.length, parser.extractFlashvars("var flashvars_9 = {\"k\":\"$big\"};")?.getString("k")?.length)
    }

    @Test
    fun `filter options are capped deduplicated and cached`() = runBlocking {
        val (parser, ctx) = parser(mapOf("$base/categories" to "pornhub/categories.html"))
        val options = parser.getFilterOptions()
        // 重复的 /categories/teen 去重；非 /video?c= 与 /categories/ 的特殊入口（/described-video）被忽略
        assertEquals(
            listOf("/video?c=28" to "Mature", "/categories/teen" to "18-25", "/categories/hentai" to "Hentai"),
            options.availableTags.map { it.key to it.title },
        )
        assertTrue(options.availableTags.size <= 120)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        parser.getFilterOptions()
        assertEquals(1, ctx.requests.size)
    }

    private fun chapter(parser: Pornhub) = ContentChapter(
        id = 1L, title = "Watch", number = 1f, volume = 0, url = detailPath, scanlator = null,
        uploadDate = 0L, branch = null, source = parser.source,
    )
}
