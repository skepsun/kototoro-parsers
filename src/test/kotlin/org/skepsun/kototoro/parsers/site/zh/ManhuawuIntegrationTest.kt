package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * 漫画屋在线验证（默认跳过）：MANHUAWU_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "MANHUAWU_INTEGRATION_TEST", matches = "1")
class ManhuawuIntegrationTest {

    private val parser = Manhuawu(ContentLoaderContextMock)

    @Test
    fun listSortsFiltersSearchDetailsAndChapterImagesReachable() = runBlocking {
        assertTrue(parser.availableSortOrders.isNotEmpty(), "漫画屋排序不能为空")
        for (order in parser.availableSortOrders) {
            val list = parser.getListPage(1, order, ContentListFilter.EMPTY)
            assertTrue(list.isNotEmpty(), "漫画屋排序列表为空: $order")
            assertTrue(
                list.all { it.publicUrl.startsWith("https://www.mhua5.com/index.php/comic/") },
                "漫画屋列表 publicUrl 异常: $order -> ${list.first().publicUrl}",
            )
            assertTrue(
                parser.getListPage(2, order, ContentListFilter.EMPTY).isEmpty(),
                "漫画屋固定排序列表不应返回第 2 页: $order",
            )
        }

        val options = parser.getFilterOptions()
        assertTrue(options.availableTags.isNotEmpty(), "漫画屋标签筛选不能为空")
        assertEquals(2, options.tagGroups.size, "漫画屋筛选分组数量异常")
        for (tag in options.availableTags) {
            val filtered = parser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(tags = setOf(tag)),
            )
            assertTrue(filtered.isNotEmpty(), "漫画屋标签筛选为空: ${tag.key} (${tag.title})")
            assertTrue(
                filtered.all { it.publicUrl.startsWith("https://www.mhua5.com/index.php/comic/") },
                "漫画屋筛选 publicUrl 异常: ${tag.key}",
            )
        }

        val titleHits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "斗破苍穹"))
        assertTrue(titleHits.isNotEmpty(), "漫画屋真实标题搜索无命中")
        val douPageOne = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "斗"))
        assertTrue(douPageOne.isNotEmpty(), "漫画屋单字搜索第 1 页为空")
        val douPageTwo = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter(query = "斗"))
        assertTrue(douPageTwo.isNotEmpty(), "漫画屋单字搜索第 2 页为空")
        val pageOneIds = douPageOne.mapTo(HashSet()) { it.id }
        assertTrue(
            douPageTwo.none { it.id in pageOneIds },
            "漫画屋搜索结果第 2 页与第 1 页重复",
        )
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = junk))
            assertTrue(empty.isEmpty(), "漫画屋垃圾关键字应返回空列表: $junk")
        }
        val authorHits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(author = "知音漫客 任翔"))
        assertTrue(authorHits.isNotEmpty(), "漫画屋作者搜索无命中")

        val seed = titleHits.firstOrNull { it.title == "斗破苍穹" } ?: titleHits.first()
        val details = parser.getDetails(seed)
        assertTrue(details.title.isNotBlank(), "漫画屋详情标题为空")
        assertTrue(details.tags.isEmpty(), "漫画屋详情不应暴露不可路由的 tag 标签")
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "漫画屋详情章节列表为空")
        val chapterUrls = chapters.map { it.url }
        assertEquals(chapterUrls.size, chapterUrls.distinct().size, "漫画屋章节 URL 应唯一")
        assertTrue(
            chapters.first().number <= chapters.last().number,
            "漫画屋章节顺序应保持站点正序: first=${chapters.first().number}, last=${chapters.last().number}",
        )

        val firstChapter = chapters.first()
        val pages = parser.getPages(firstChapter)
        assertTrue(pages.isNotEmpty(), "漫画屋第一章阅读页无图片")
        assertTrue(pages.all { it.url.startsWith("https://") }, "漫画屋图片地址应为绝对地址")
        for (page in listOf(pages.first(), pages.last())) {
            val request = Request.Builder()
                .url(page.url)
                .get()
                .apply {
                    page.headers.orEmpty().forEach { (name, value) ->
                        header(name, value)
                    }
                }
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
                assertEquals(200, response.code, "漫画屋图片不可访问 (${page.url})")
                val contentType = response.body?.contentType()
                assertTrue(
                    contentType?.type == "image",
                    "漫画屋图片响应类型异常: $contentType (${page.url})",
                )
            }
        }
    }
}
