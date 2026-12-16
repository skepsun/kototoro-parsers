package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

class JibiTest {

    private val host = "www.jibi.cc"

    @Test
    fun `default list uses api pagination and only exposes updated sort`() = runBlocking {
        val context = OfflineContentLoaderContext(fixtures = mapOf(
            "https://$host/index.php/ajax/data?mid=1&page=1" to "mxprocms/api_page1.json",
            "https://$host/index.php/ajax/data?mid=1&page=2" to "mxprocms/api_page2.json",
            "https://$host/index.php/ajax/data?mid=1&page=4" to "mxprocms/api_empty.json",
        ))
        val parser = Jibi(context)

        assertEquals(setOf(SortOrder.UPDATED), parser.availableSortOrders)
        assertEquals(10, parser.pageSize)

        val first = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("作品一", "作品二"), first.map { it.title })
        assertEquals(
            listOf("/index.php/vod/detail/id/101.html", "/index.php/vod/detail/id/102.html"),
            first.map { it.url },
        )
        assertEquals(
            listOf("https://img.example/101.jpg", "https://img.example/102.jpg"),
            first.map { it.coverUrl },
        )
        assertEquals("https://$host/index.php/vod/detail/id/102.html", first.last().publicUrl)

        val second = parser.getList(first.size, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("作品三", "作品四"), second.map { it.title })
        assertTrue(first.map { it.url }.toSet().intersect(second.map { it.url }.toSet()).isEmpty())
        assertTrue(parser.getListPage(4, SortOrder.UPDATED, ContentListFilter.EMPTY).isEmpty())
        assertEquals(
            listOf(
                "https://$host/index.php/ajax/data?mid=1&page=1",
                "https://$host/index.php/ajax/data?mid=1&page=2",
                "https://$host/index.php/ajax/data?mid=1&page=4",
            ),
            context.requests,
        )
    }

    @Test
    fun `category page is read once and paginated locally with clean titles`() = runBlocking {
        val context = OfflineContentLoaderContext(fixtures = mapOf(
            "https://$host/index.php/vod/type/id/1.html" to "mxprocms/category.html",
        ))
        val parser = Jibi(context)
        val filter = ContentListFilter(tags = setOf(ContentTag("日韩动漫", "type:1", parser.source)))

        val first = parser.getList(0, SortOrder.UPDATED, filter)
        assertEquals((1..10).map { "分类作品%02d".format(it) }, first.map { it.title })
        assertEquals("https://img.example/301.jpg", first.first().coverUrl)

        val second = parser.getList(first.size, SortOrder.UPDATED, filter)
        assertEquals(listOf("分类作品11", "分类作品12"), second.map { it.title })
        assertEquals(
            listOf("https://$host/index.php/vod/type/id/1.html"),
            context.requests,
        )
    }

    @Test
    fun `search uses the native html pages and empty results stay empty`() = runBlocking {
        val page1 = "https://$host/index.php/vod/search.html?wd=%E4%BD%9C%E5%93%81%E4%B8%80"
        val context = OfflineContentLoaderContext(fixtures = mapOf(
            page1 to "mxprocms/search.html",
            "$page1&page=2" to "mxprocms/search_page2.html",
            "https://$host/index.php/vod/search.html?wd=missing" to "mxprocms/search_empty.html",
        ))
        val parser = Jibi(context)

        val first = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "作品一"))
        assertEquals(listOf("作品一", "作品二"), first.map { it.title })

        val second = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(query = "作品一"))
        assertEquals(listOf("作品三"), second.map { it.title })

        val missing = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "missing"))
        assertTrue(missing.isEmpty())
        assertEquals(listOf(page1, "$page1&page=2", "https://$host/index.php/vod/search.html?wd=missing"),
            context.requests)
    }

    @Test
    fun `detail chapters span all channel lists and playback keeps the stream query`() = runBlocking {
        val context = OfflineContentLoaderContext(fixtures = mapOf(
            "https://$host/index.php/ajax/data?mid=1&page=1" to "mxprocms/api_page1.json",
            "https://$host/index.php/vod/detail/id/101.html" to "mxprocms/detail.html",
            "https://$host/index.php/vod/play/id/101/sid/1/nid/1.html" to "mxprocms/play.html",
        ))
        val parser = Jibi(context)
        val item = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)
        assertEquals("https://img.example/detail-101.jpg", details.largeCoverUrl)
        assertEquals("作品一简介", details.description)

        val chapters = requireNotNull(details.chapters)
        assertEquals(
            listOf(
                "/index.php/vod/play/id/101/sid/1/nid/1.html",
                "/index.php/vod/play/id/101/sid/1/nid/2.html",
                "/index.php/vod/play/id/101/sid/2/nid/1.html",
                "/index.php/vod/play/id/101/sid/2/nid/2.html",
            ),
            chapters.map { it.url },
        )
        assertEquals(listOf("线路一", "线路一", "线路二", "线路二"), chapters.map { it.branch })
        assertEquals(listOf(1f, 2f, 1f, 2f), chapters.map { it.number })

        val pages = parser.getPages(chapters.first())
        assertEquals(
            "https://media.example/stream/index.m3u8?token=abc&s=1",
            pages.single().url,
        )
    }
}
