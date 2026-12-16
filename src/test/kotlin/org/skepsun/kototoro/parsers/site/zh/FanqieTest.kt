package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

class FanqieTest {

    private val host = "www.fqdm.cc"

    @Test
    fun `default list uses api pagination and only exposes updated sort`() = runBlocking {
        val context = OfflineContentLoaderContext(fixtures = mapOf(
            "https://$host/index.php/ajax/data?mid=1&page=1" to "mxprocms/api_page1.json",
            "https://$host/index.php/ajax/data?mid=1&page=2" to "mxprocms/api_page2.json",
        ))
        val parser = Fanqie(context)

        assertEquals(setOf(SortOrder.UPDATED), parser.availableSortOrders)

        val first = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY)
        val second = parser.getList(first.size, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertEquals(listOf("作品一", "作品二"), first.map { it.title })
        assertEquals(listOf("作品三", "作品四"), second.map { it.title })
        assertTrue(first.map { it.url }.toSet().intersect(second.map { it.url }.toSet()).isEmpty())
        assertEquals(
            listOf(
                "https://$host/index.php/ajax/data?mid=1&page=1",
                "https://$host/index.php/ajax/data?mid=1&page=2",
            ),
            context.requests,
        )
    }

    @Test
    fun `search keeps punctuation and uses page query pagination`() {
        val parser = Fanqie(OfflineContentLoaderContext())
        val filter = ContentListFilter(query = "作品：一 第二季")
        val base = "https://$host/index.php/vod/search.html?wd=%E4%BD%9C%E5%93%81%EF%BC%9A%E4%B8%80"

        assertEquals(base, parser.buildListUrl(1, SortOrder.UPDATED, filter))
        assertEquals("$base&page=2", parser.buildListUrl(2, SortOrder.UPDATED, filter))
    }

    @Test
    fun `current grouped episode markup yields chapters and playback headers`() = runBlocking {
        val context = OfflineContentLoaderContext(fixtures = mapOf(
            "https://$host/index.php/ajax/data?mid=1&page=1" to "mxprocms/api_page1.json",
            "https://$host/index.php/vod/detail/id/101.html" to "mxprocms/detail.html",
            "https://$host/index.php/vod/play/id/101/sid/1/nid/1.html" to "mxprocms/play.html",
        ))
        val parser = Fanqie(context)
        val item = parser.getList(0, SortOrder.UPDATED, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)
        val chapters = requireNotNull(details.chapters)
        assertEquals(4, chapters.size)
        assertEquals(listOf("线路一", "线路一", "线路二", "线路二"), chapters.map { it.branch })
        assertEquals(
            "/index.php/vod/play/id/101/sid/1/nid/1.html",
            chapters.first().url,
        )

        val page = parser.getPages(chapters.first()).single()
        assertEquals("https://media.example/stream/index.m3u8?token=abc&s=1", page.url)
        assertEquals(
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/58.0.3029.110 Safari/537.3",
            page.headers?.get("User-Agent"),
        )
    }
}
