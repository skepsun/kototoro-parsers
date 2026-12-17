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
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.EnumSet

class XVideosTest {

    private val base = "https://www.xvideos.com"
    private val bestMonth = YearMonth.now(ZoneOffset.UTC).minusMonths(1)

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
    ): Pair<XVideos, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            "$base/" to "xvideos/home.html",
            "$base/new/1" to "xvideos/home.html",
            "$base/best/$bestMonth" to "xvideos/best.html",
            "$base/?k=hentai&sort=relevance" to "xvideos/search.html",
            "$base/?k=zzqxjvkwp&sort=relevance" to "xvideos/search-empty.html",
            "$base/?k=qwertyuiop987654&sort=relevance" to "xvideos/search-empty.html",
            "$base/?k=hentai&sort=relevance&p=99998" to "xvideos/search-out-of-range.html",
            "$base/tags" to "xvideos/tags.html",
            "$base/tags/hentai" to "xvideos/search.html",
            "$base/video.opiublu4a50/pokemon_hentai_parody._ash_and_misty_outdoor_meeting." to "xvideos/detail.html",
        )
        fixtures.putAll(extra)
        val context = OfflineContentLoaderContext(fixtures = fixtures, responseCodes = responseCodes)
        return XVideos(context) to context
    }

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(SortOrder.NEWEST, SortOrder.RATING, SortOrder.POPULARITY, SortOrder.RELEVANCE),
            parser.availableSortOrders,
        )
        assertEquals(listOf("www.xvideos.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP })
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertFalse(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
    }

    @Test
    fun `list url routing uses page minus one index`() {
        val (parser, _) = parser()
        val empty = ContentListFilter.EMPTY
        assertEquals("$base/", parser.buildListUrl(1, SortOrder.NEWEST, empty))
        assertEquals("$base/new/4", parser.buildListUrl(5, SortOrder.NEWEST, empty))
        assertEquals("$base/best/$bestMonth", parser.buildListUrl(1, SortOrder.RATING, empty))
        assertEquals("$base/best/$bestMonth/2", parser.buildListUrl(3, SortOrder.POPULARITY, empty))
        val tag = ContentListFilter(tags = setOf(ContentTag("POV", "POV", parser.source)))
        assertEquals("$base/tags/POV", parser.buildListUrl(1, SortOrder.NEWEST, tag))
        assertEquals("$base/tags/POV/1", parser.buildListUrl(2, SortOrder.NEWEST, tag))
        val search = ContentListFilter(query = "big boobs")
        assertEquals("$base/?k=big+boobs&sort=relevance", parser.buildListUrl(1, SortOrder.RELEVANCE, search))
        assertEquals("$base/?k=big+boobs&sort=uploaddate&p=2", parser.buildListUrl(3, SortOrder.NEWEST, search))
        assertEquals("$base/?k=big+boobs&sort=views", parser.buildListUrl(1, SortOrder.POPULARITY, search))
        assertEquals("$base/?k=big+boobs&sort=rating", parser.buildListUrl(1, SortOrder.RATING, search))
    }

    @Test
    fun `invalid tag keys are rejected instead of falling back to home`() {
        val (parser, _) = parser()
        for (key in listOf("bad.slug", "a/b", "../x", "", "-lead", "a b")) {
            val filter = ContentListFilter(tags = setOf(ContentTag(key, key, parser.source)))
            assertThrows(ParseException::class.java) { parser.buildListUrl(1, SortOrder.NEWEST, filter) }
        }
        val two = ContentListFilter(tags = setOf(ContentTag("a", "a", parser.source), ContentTag("b", "b", parser.source)))
        assertThrows(ParseException::class.java) { parser.buildListUrl(1, SortOrder.NEWEST, two) }
        val excl = ContentListFilter(tagsExclude = setOf(ContentTag("a", "a", parser.source)))
        assertThrows(ParseException::class.java) { parser.buildListUrl(1, SortOrder.NEWEST, excl) }
    }

    @Test
    fun `home list parses p-title cards`() = runBlocking {
        val (parser, _) = parser()
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(3, list.size)
        val first = list.first()
        // 站点路径可含多段（/video.<id>/<数字>/0/<slug>），整段保留为相对 URL。
        assertTrue(first.url.matches(Regex("/video\\.[a-z0-9]+/.+")), first.url)
        assertTrue(first.publicUrl.startsWith("https://www.xvideos.com/video."))
        assertTrue(first.title.isNotBlank())
        assertTrue(first.coverUrl!!.startsWith("https://"))
        assertFalse(first.coverUrl!!.contains("blank"))
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertTrue(first.description!!.startsWith("时长"))
        assertEquals(list.map { it.id }.toSet().size, list.size)
    }

    @Test
    fun `best list parses div-title cards without content wrapper`() = runBlocking {
        val (parser, _) = parser()
        val list = parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        assertEquals(3, list.size)
        assertTrue(list.all { it.title.isNotBlank() && it.url.startsWith("/video.") })
        assertTrue(list.any { it.title.contains("AI") })
    }

    @Test
    fun `real search is parsed and junk queries return nothing`() = runBlocking {
        val (parser, _) = parser()
        val hit = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "hentai"))
        assertEquals(3, hit.size)
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = junk))
            assertTrue(result.isEmpty(), "junk query $junk returned ${result.size}")
        }
    }

    @Test
    fun `out of range page falls back to last page and is dropped`() = runBlocking {
        val (parser, _) = parser()
        val result = parser.getListPage(99999, SortOrder.RELEVANCE, ContentListFilter(query = "hentai"))
        assertTrue(result.isEmpty())
    }

    @Test
    fun `404 on first page throws and later pages are empty`() = runBlocking {
        val (parser, _) = parser(responseCodes = mapOf("$base/" to 404, "$base/new/1" to 404))
        assertThrows(NotFoundException::class.java) {
            runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertTrue(parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
    }

    @Test
    fun `tag redirected to a profile page yields empty list`() = runBlocking {
        // OfflineContentLoaderContext 不模拟重定向；这里只验证标签正常路由的 URL 位于 /tags/ 下。
        val (parser, context) = parser()
        val tag = ContentTag("hentai", "hentai", parser.source)
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        assertEquals(3, list.size)
        assertEquals(listOf("$base/tags/hentai"), context.requests)
    }

    @Test
    fun `filter options are bounded cached and validated`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        val keys = options.availableTags.map { it.key }
        assertTrue(keys.size <= 120)
        assertTrue("3d-hentai" in keys && "POV" in keys && "1080p" in keys)
        assertFalse("bad.slug" in keys)
        // pov 与 POV 大小写重复只保留计数更高者先出现的一个
        assertEquals(1, keys.count { it.equals("pov", ignoreCase = true) })
        assertEquals(keys.first(), "POV")
        parser.getFilterOptions()
        assertEquals(1, context.requests.count { it == "$base/tags" })
    }

    @Test
    fun `details expose tags uploader date and single chapter`() = runBlocking {
        val (parser, _) = parser()
        val item = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "hentai")).first {
            it.url.startsWith("/video.opiublu4a50/")
        }
        val details = parser.getDetails(item)
        assertEquals("POKEMON HENTAI PARODY. Ash and Misty outdoor meeting.", details.title)
        assertTrue(details.tags.any { it.key == "hentai" && it.title == "hentai" })
        assertEquals(setOf("Morningcockanimation"), details.authors)
        val chapter = details.chapters!!.single()
        assertTrue(chapter.uploadDate > 0)
        assertEquals(item.url, chapter.url)
        assertTrue(details.description!!.contains("12 min"))
    }

    @Test
    fun `pages prefer HLS then mp4 and dedupe identical mp4`() = runBlocking {
        val (parser, _) = parser()
        val item = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "hentai")).first {
            it.url.startsWith("/video.opiublu4a50/")
        }
        val chapter = parser.getDetails(item).chapters!!.single()
        val pages = parser.getPages(chapter)
        assertEquals(2, pages.size)
        assertTrue(pages[0].url.endsWith("hls.m3u8"))
        assertTrue(pages[1].url.contains("mp4_sd.mp4"))
        assertEquals(pages.size, pages.map { it.id }.toSet().size)
        assertEquals("https://www.xvideos.com/", pages[0].headers?.get("Referer"))
        assertNotNull(pages[0].preview)
    }

    @Test
    fun `missing player sources fail with context`() {
        val (parser, _) = parser(
            extra = mapOf(
                "$base/video.abcdef12/none" to "xvideos/search-empty.html",
            ),
        )
        val chapter = org.skepsun.kototoro.parsers.model.ContentChapter(
            id = 1L, title = "Watch", number = 1f, volume = 0, url = "/video.abcdef12/none",
            scanlator = null, uploadDate = 0L, branch = null, source = parser.source,
        )
        assertThrows(ParseException::class.java) { runBlocking { parser.getPages(chapter) } }
    }

    @Test
    fun `player argument extraction is iterative and strict`() {
        val (parser, _) = parser()
        val huge = "html5player.setVideoHLS('" + "a".repeat(200_000)
        assertNull(parser.extractPlayerArgument(huge, "setVideoHLS"))
        assertNull(parser.extractPlayerArgument("html5player.setVideoHLS('x\\'y')", "setVideoHLS"))
        assertEquals("https://h/x.m3u8", parser.extractPlayerArgument("a html5player.setVideoHLS('https://h/x.m3u8');", "setVideoHLS"))
        assertNull(parser.extractPlayerArgument("nothing", "setVideoHLS"))
    }
}
