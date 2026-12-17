package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "PORNPICS_INTEGRATION_TEST", matches = "1")
internal class PornPicsIntegrationTest {

    private val parser = PornPics(ContentLoaderContextMock)

    @Test
    fun `live list filters search details pages and images are accessible`() = runBlocking {
        val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "PornPics 默认列表为空")
        for (order in parser.availableSortOrders) {
            val sorted = parser.getListPage(1, order, ContentListFilter.EMPTY)
            assertTrue(sorted.isNotEmpty(), "PornPics 排序列表为空: $order")
        }

        val outOfRange = parser.getListPage(50_001, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(outOfRange.isEmpty(), "PornPics 越界页应返回空列表")

        val filterOptions = parser.getFilterOptions()
        assertTrue(filterOptions.availableTags.isNotEmpty(), "PornPics 筛选项为空")
        assertTrue(
            filterOptions.availableTags.size in 1..150,
            "PornPics 筛选项应保持轻量，实际数量: ${filterOptions.availableTags.size}",
        )
        val categories = filterOptions.tagGroups.firstOrNull { it.title == "Categories" }?.tags.orEmpty()
        val tags = filterOptions.tagGroups.firstOrNull { it.title == "Tags" }?.tags.orEmpty()
        assertTrue(categories.isNotEmpty(), "PornPics 分类筛选项为空")
        assertTrue(categories.size <= 96, "PornPics 分类筛选项过多: ${categories.size}")
        assertTrue(tags.isNotEmpty(), "PornPics 标签筛选项为空")
        assertTrue(tags.size <= 24, "PornPics 标签筛选项过多: ${tags.size}")
        assertEquals(setOf(ContentRating.ADULT), filterOptions.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), filterOptions.availableContentTypes)

        val categoryPage1 = parser.getListPage(
            1,
            SortOrder.POPULARITY,
            ContentListFilter(tags = setOf(categories.first())),
        )
        assertTrue(categoryPage1.isNotEmpty(), "PornPics 分类首屏为空: ${categories.first().key}")
        val categoryPage2 = parser.getListPage(
            2,
            SortOrder.POPULARITY,
            ContentListFilter(tags = setOf(categories.first())),
        )
        assertTrue(categoryPage2.isNotEmpty(), "PornPics 分类第二页为空: ${categories.first().key}")

        val search = parser.getListPage(
            1,
            SortOrder.POPULARITY,
            ContentListFilter(query = "asian"),
        )
        assertTrue(search.isNotEmpty(), "PornPics 搜索无结果: asian")
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val garbage = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = query))
            assertTrue(garbage.isEmpty(), "垃圾查询应返回 0 条: $query")
        }

        val details = parser.getDetails(list.first())
        assertTrue(details.title.isNotBlank(), "PornPics 详情标题为空")
        assertTrue(details.tags.isNotEmpty(), "PornPics 详情标签为空")
        assertNotNull(details.coverUrl, "PornPics 详情封面为空")
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size, "PornPics 详情应返回单章图集")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "PornPics 阅读页为空")
        assertTrue(pages.all { it.url.contains("/1280/") }, "PornPics 阅读页应使用 1280 高清图")
        val detailUrl = details.publicUrl
        val userAgent = pages.first().headers?.get("User-Agent") ?: UserAgents.CHROME_DESKTOP
        assertTrue(pages.all { it.headers?.get("Referer") == detailUrl }, "PornPics 阅读页缺少 Referer")
        assertFalse(pages.first().preview.isNullOrBlank(), "PornPics 阅读页缺少预览图")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Referer", detailUrl)
                .header("Range", "bytes=0-1023")
                .get()
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
                assertTrue(
                    response.code == 200 || response.code == 206,
                    "PornPics 图片不可访问: HTTP ${response.code} ($url)",
                )
                val type = response.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "PornPics 响应类型非图片: $type ($url)")
            }
        }
    }
}
