package org.skepsun.kototoro.parsers.site.zh

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 85PO（KVS）搜索走路径式 `/search/<关键词>/`，关键词在路径段里，空格必须编码成 %20 而不是 `+`。
 *
 * 翻页不在路径里：站点翻页链接是 `.../#search` + `data-action="ajax"`，页码落在 KVS 块的
 * `data-parameters`（`from_videos+from_albums:N`）中，所以第 2 页起要用站点自己的参数拼 AJAX URL。
 */
class Po85Test {

    private val parser = Po85(ContentLoaderContextMock)

    private fun fixture(): Document = Jsoup.parse(
        requireNotNull(javaClass.getResourceAsStream("/fixtures/po85/search.html")) { "missing fixture" }
            .bufferedReader().use { it.readText() },
        "https://www.85po.com/search/%E5%8F%B0%E6%B9%BE/",
    )

    @Test
    fun `search encodes keyword as path segment`() {
        assertEquals(
            "https://www.85po.com/search/%E3%83%88%E3%82%A4%E3%83%AC/",
            parser.buildUrl(1, SortOrder.UPDATED, ContentListFilter(query = "トイレ")),
        )
    }

    @Test
    fun `search pagination uses the ajax block discovered from the results page`() {
        parser.rememberSearchPagination(fixture(), "台湾")

        assertEquals(
            "https://www.85po.com/search/%E5%8F%B0%E6%B9%BE/" +
                "?mode=async&function=get_block&block_id=list_videos_videos_list_search_result" +
                "&q=%E5%8F%B0%E6%B9%BE&category_ids=&sort_by=&from_videos=2&from_albums=2",
            parser.buildUrl(2, SortOrder.UPDATED, ContentListFilter(query = "台湾")),
        )
        assertEquals(
            "https://www.85po.com/search/%E5%8F%B0%E6%B9%BE/" +
                "?mode=async&function=get_block&block_id=list_videos_videos_list_search_result" +
                "&q=%E5%8F%B0%E6%B9%BE&category_ids=&sort_by=&from_videos=3&from_albums=3",
            parser.buildUrl(3, SortOrder.UPDATED, ContentListFilter(query = "台湾")),
        )
    }

    @Test
    fun `search pagination falls back to the site parameter convention before any page is seen`() {
        val fresh = Po85(ContentLoaderContextMock)
        assertEquals(
            "https://www.85po.com/search/%E3%83%88%E3%82%A4%E3%83%AC/" +
                "?mode=async&function=get_block&block_id=list_videos_videos_list_search_result" +
                "&q=%E3%83%88%E3%82%A4%E3%83%AC&from_videos=2&from_albums=2",
            fresh.buildUrl(2, SortOrder.UPDATED, ContentListFilter(query = "トイレ")),
        )
    }

    @Test
    fun `pagination discovered for one keyword is not reused for another`() {
        parser.rememberSearchPagination(fixture(), "台湾")
        val url = parser.buildUrl(2, SortOrder.UPDATED, ContentListFilter(query = "痴女"))
        assertTrue(url.contains("q=%E7%97%B4%E5%A5%B3"), url)
        assertFalse(url.contains("%E5%8F%B0%E6%B9%BE"), url)
    }

    @Test
    fun `spaces are percent encoded inside the path`() {
        assertEquals(
            "https://www.85po.com/search/wa%20ku/",
            parser.buildUrl(1, SortOrder.UPDATED, ContentListFilter(query = "wa ku")),
        )
    }

    @Test
    fun `browse keeps plain listing paths`() {
        assertEquals(
            "https://www.85po.com/latest-updates/",
            parser.buildUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://www.85po.com/most-popular/",
            parser.buildUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
    }

    @Test
    fun `search results ignore header dropdown cards`() {
        val items = parser.parseItems(fixture())

        assertEquals(listOf("占位标题一", "占位标题二", "占位标题三"), items.map { it.title })
        assertEquals(
            listOf("/v/11171.html", "/v/11272.html", "/v/11711.html"),
            items.map { it.url },
        )
        assertFalse(items.any { it.url.contains("37996") || it.url.contains("37971") })
        assertEquals("https://www.85po.com/contents/videos_screenshots/11000/11171/336x189/1.jpg", items[0].coverUrl)
    }

    @Test
    fun `page size matches the real number of items per search page`() {
        // 站点搜索页实测每页 24 条；pageSize 不一致会让 Paginator 的 offset→page 换算跳页
        assertEquals(24, parser.pageSize)
        assertEquals(3, parser.parseItems(fixture()).size)
    }
}
