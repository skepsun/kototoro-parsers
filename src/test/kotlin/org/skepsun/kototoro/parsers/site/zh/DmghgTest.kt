package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents

class DmghgTest {

    private val host = "www.dmghg1.com"

    @Test
    fun `exposes sort orders and filter options`() = runBlocking {
        val parser = Dmghg(OfflineContentLoaderContext())
        assertEquals(
            setOf(SortOrder.UPDATED, SortOrder.POPULARITY, SortOrder.RATING),
            parser.availableSortOrders,
        )
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertTrue(parser.filterCapabilities.isYearSupported)

        val options = parser.getFilterOptions()
        assertEquals(listOf("分类", "剧情"), options.tagGroups.map { it.title })
        assertTrue(options.availableTags.any { it.key == "cat:1" && it.title == "TV动画" })
        assertTrue(options.availableTags.any { it.key == "class:热血" && it.title == "热血" })
    }

    @Test
    fun `builds browse, filter, sort, and search urls`() {
        val parser = Dmghg(OfflineContentLoaderContext())

        assertEquals(
            "https://$host/index.php/vod/show/id/1.html",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://$host/index.php/vod/show/by/hits/class/%E7%83%AD%E8%A1%80/id/2/page/2/year/2024.html",
            parser.buildListUrl(
                page = 2,
                order = SortOrder.POPULARITY,
                filter = ContentListFilter(
                    tags = setOf(
                        ContentTag("剧场版", "cat:2", ContentParserSource.DMGHG),
                        ContentTag("热血", "class:热血", ContentParserSource.DMGHG),
                    ),
                    year = 2024,
                ),
            ),
        )
        assertEquals(
            "https://$host/index.php/vod/search.html?wd=%E5%89%91%E6%9D%A5",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = "剑来")),
        )
        assertEquals(
            "https://$host/index.php/vod/search/page/2/wd/%E5%89%91%E6%9D%A5.html",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(query = "剑来")),
        )
    }

    @Test
    fun `parses list page and returns empty on out of bounds page`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/index.php/vod/show/id/1.html" to "dmghg/show_page1.html",
                "https://$host/index.php/vod/show/id/1/page/9999.html" to "dmghg/show_oob.html",
            ),
        )
        val parser = Dmghg(context)

        val items = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("蜀山奇仙录第二季", "剑来"), items.map { it.title })
        assertEquals("/index.php/vod/detail/id/73675.html", items.first().url)
        assertEquals(0.8f, items.first().rating)
        assertEquals(
            "https://tupian.ffeiimg.com/upload/vod/20240930-1/943db08a53e7927302fd6ab2ceffff96.jpg",
            items.first().coverUrl,
        )

        val oob = parser.getListPage(9999, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(oob.isEmpty())
    }

    @Test
    fun `search returns hits and filters fallback recommendations on garbage queries`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/index.php/vod/search.html?wd=%E5%89%91%E6%9D%A5" to "dmghg/search_hit.html",
                "https://$host/index.php/vod/search/page/2/wd/%E5%89%91%E6%9D%A5.html" to "dmghg/search_hit.html",
                "https://$host/index.php/vod/search.html?wd=zzxqwkjhg998877" to "dmghg/search_empty.html",
                "https://$host/index.php/vod/search.html?wd=nonexistentxyz12345" to "dmghg/search_empty.html",
            ),
        )
        val parser = Dmghg(context)

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "剑来"))
        assertEquals(listOf("剑来"), hits.map { it.title })

        val searchPage2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(query = "剑来"))
        assertTrue(searchPage2.isEmpty())

        val empty1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzxqwkjhg998877"))
        val empty2 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "nonexistentxyz12345"))
        assertTrue(empty1.isEmpty())
        assertTrue(empty2.isEmpty())
    }

    @Test
    fun `details filters empty channels and extracts clean chinese description`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/index.php/vod/show/id/1.html" to "dmghg/show_page1.html",
                "https://$host/index.php/vod/detail/id/65112.html" to "dmghg/detail.html",
            ),
        )
        val parser = Dmghg(context)
        val item = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)[1]

        val details = parser.getDetails(item)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(setOf("梁奇"), details.authors)
        assertEquals(
            "大千世界，无奇不有。骊珠洞天中本该有大气运的贫寒少年陈平安。",
            details.description,
        )
        assertTrue(details.tags.any { it.title == "玄幻" })

        val chapters = requireNotNull(details.chapters)
        assertEquals(3, chapters.size)
        assertEquals(listOf("副线", "副线", "切片4K"), chapters.map { it.branch })
        assertFalse(chapters.any { it.branch == "空线" })
    }

    @Test
    fun `pages extracts normal and chinese encoded m3u8 urls`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://$host/index.php/vod/show/id/1.html" to "dmghg/show_page1.html",
                "https://$host/index.php/vod/detail/id/65112.html" to "dmghg/detail.html",
                "https://$host/index.php/vod/play/id/65112/sid/2/nid/1.html" to "dmghg/play_normal.html",
                "https://$host/index.php/vod/play/id/65112/sid/4/nid/1.html" to "dmghg/play_chinese.html",
            ),
        )
        val parser = Dmghg(context)
        val item = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)[1]
        val chapters = requireNotNull(parser.getDetails(item).chapters)

        val normalPage = parser.getPages(chapters.first()).single()
        assertEquals("https://svip.high24-playback.com/20240815/3290_9284d03e/index.m3u8", normalPage.url)
        assertEquals(UserAgents.CHROME_DESKTOP, normalPage.headers?.get("User-Agent"))

        val chinesePage = parser.getPages(chapters.last()).single()
        assertEquals(
            "https://cdn.example.com/%E7%95%AA%E5%89%A7/%E5%89%91%E6%9D%A5%20%E7%AC%AC01%E9%9B%86/index.m3u8?token=abc&v=1",
            chinesePage.url,
        )
    }

    @Test
    fun `encodes non-bmp code points and throws ParseException on invalid play html`() {
        val parser = Dmghg(OfflineContentLoaderContext())

        assertEquals(
            "https://cdn.example.com/%E7%95%AA%E5%89%A7/%F0%9F%8E%AC/index.m3u8?token=1",
            parser.encodeStreamUrl("https://cdn.example.com/番剧/🎬/index.m3u8?token=1"),
        )

        assertThrows(ParseException::class.java) {
            parser.parsePlayUrlFromHtml("<html><body>no player</body></html>", "https://$host/play.html")
        }

        val nonDirectHtml = """<script>var player_aaaa={"encrypt":0,"url":"https://example.com/embed/123"};</script>"""
        assertThrows(ParseException::class.java) {
            parser.parsePlayUrlFromHtml(nonDirectHtml, "https://$host/play.html")
        }
    }
}
