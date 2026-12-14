package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.DirectListPageProvider
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

class WnacgDirectListPageTest {

    @Test
    fun `direct requests preserve the chosen route and continue at page N plus one`() = runTest {
        val domain = "https://www.wnacg.com"
        val requests = listOf(
            "$domain/albums-index-page-37.html",
            "$domain/albums-index-page-38.html",
            "$domain/albums-index-page-37-cate-5.html",
            "$domain/search/?q=fixture&syn=yes&s=create_time_DESC&p=37",
            "$domain/albums-favorite_ranking-page-37-type-week.html",
        )
        val context = OfflineContentLoaderContext(
            fixtures = requests.associateWith { "wnacg/direct-list-page.html" },
        )
        val direct = context.newParserInstance(ContentParserSource.WNACG) as DirectListPageProvider
        val order = SortOrder.UPDATED
        val empty = ContentListFilter.EMPTY
        val results = listOf(
            direct.getListPage(37, order, empty),
            direct.getListPage(38, order, empty),
            direct.getListPage(37, order, empty.copy(tags = setOf(ContentTag("Fixture", "cate-5", ContentParserSource.WNACG)))),
            direct.getListPage(37, order, empty.copy(query = "fixture")),
            direct.getListPage(37, SortOrder.POPULARITY_WEEK, empty),
        )
        assertEquals(requests, context.requests)
        assertEquals(List(requests.size) { "Synthetic catalog item" }, results.map { it.single().title })
    }
}
