package org.skepsun.kototoro.parsers.site.en

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 搜索分页沿用站点搜索结果页自身的翻页链接：`/page/N/?s=<q>`。
 * 旧的 `?s=<q>&page=N` 会被 WordPress 忽略，第 2 页起拿回同一批条目。
 */
class CosxplayTest {

    private val parser = Cosxplay(ContentLoaderContextMock)

    @Test
    fun `search first page uses site search parameter`() {
        assertEquals(
            "https://cosxplay.com/?s=asuka",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter(query = "asuka")),
        )
    }

    @Test
    fun `search pagination uses page path instead of page query`() {
        assertEquals(
            "https://cosxplay.com/page/2/?s=asuka",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter(query = "asuka")),
        )
        assertEquals(
            "https://cosxplay.com/page/3/?s=Lili+tekken",
            parser.buildListUrl(3, SortOrder.UPDATED, ContentListFilter(query = "Lili tekken")),
        )
    }

    @Test
    fun `browse keeps plain listing paths`() {
        assertEquals(
            "https://cosxplay.com/?filter=latest",
            parser.buildListUrl(1, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://cosxplay.com/page/2/?filter=latest",
            parser.buildListUrl(2, SortOrder.UPDATED, ContentListFilter.EMPTY),
        )
    }

    /**
     * 站点排序条只有 Popular / Newest / Most viewed / Longest 四项，
     * 每一项都对应真实的 `?filter=` 参数（`/?filter=longest` 在存档里也有 246 条快照）。
     * SortOrder 没有 “Longest”，因此不暴露它，更不能拿 ALPHABETICAL 顶替。
     */
    @Test
    fun `sort orders map to real site filters`() {
        assertEquals(
            "https://cosxplay.com/?filter=popular",
            parser.buildListUrl(1, SortOrder.POPULARITY, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://cosxplay.com/?filter=most-viewed",
            parser.buildListUrl(1, SortOrder.RATING, ContentListFilter.EMPTY),
        )
        assertEquals(
            setOf(SortOrder.POPULARITY, SortOrder.UPDATED, SortOrder.RATING),
            parser.availableSortOrders,
        )
    }

    @Test
    fun `unsupported sort order falls back to site default without a fake filter`() {
        assertEquals(
            "https://cosxplay.com/",
            parser.buildListUrl(1, SortOrder.ALPHABETICAL, ContentListFilter.EMPTY),
        )
        assertEquals(
            "https://cosxplay.com/",
            parser.buildListUrl(1, SortOrder.ADDED, ContentListFilter.EMPTY),
        )
    }

    private fun fixture(name: String): org.jsoup.nodes.Document = org.jsoup.Jsoup.parse(
        requireNotNull(javaClass.getResourceAsStream("/fixtures/cosxplay/$name")) { "missing fixture $name" }
            .bufferedReader().use { it.readText() },
        "https://cosxplay.com/?s=wodedd",
    )

    /**
     * 0 命中页（用户另存，已裁剪）里依然铺满带 data-post-id 的 `.video-block` 推荐位，
     * 结构上与正常搜索页无差别；必须靠 body 的 search-no-results / 标题的 `(0 Videos)` 才认得出。
     */
    @Test
    fun `empty search results are not replaced by the recommendation grid`() {
        val doc = fixture("search_no_results.html")

        // 前提：页面里确实有卡片，不能靠「没有卡片」碰巧返回空
        assertEquals(2, doc.select(".video-block[data-post-id]").size)
        assertEquals(emptyList<String>(), parser.parseList(doc, ContentListFilter(query = "wodedd")).map { it.title })
    }

    @Test
    fun `no-hit guard only applies to keyword searches`() {
        val doc = fixture("search_no_results.html")

        // 浏览流没有关键词，不应被命中数/body 类名拦下
        assertEquals(listOf("占位推荐一", "占位推荐二"), parser.parseList(doc, ContentListFilter.EMPTY).map { it.title })
    }
}
