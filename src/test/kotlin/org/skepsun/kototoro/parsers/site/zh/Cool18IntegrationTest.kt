package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 禁忌书屋在线验证（默认跳过）：COOL18_INTEGRATION_TEST=1。
 * 站点匿名即可公开阅读，因此测试不需要账号或 Cookie。
 */
@EnabledIfEnvironmentVariable(named = "COOL18_INTEGRATION_TEST", matches = "1")
class Cool18IntegrationTest {

    private val parser = Cool18(ContentLoaderContextMock)

    @Test
    fun listDetailsAndChapterContent() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "禁忌书屋列表为空")
        assertTrue(list.none { it.title.contains("征文") && it.title.contains("书屋有奖") })
        val first = list.first()
        assertTrue(first.title.isNotBlank())
        assertTrue(first.url.startsWith("/bbs4/index.php?app=forum&act=threadview&tid="))
        assertTrue(first.publicUrl.startsWith("https://${parser.domain}/"))
        assertTrue(first.authors.isNotEmpty())

        val details = parser.getDetails(first)
        assertTrue(details.title.isNotBlank())
        assertTrue(details.authors.isNotEmpty())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "详情页章节为空")
        val chapter = chapters.first()
        assertTrue(chapter.title.orEmpty().isNotBlank())

        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.startsWith("<!DOCTYPE html>"), "正文不是完整 HTML 文档")
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("view_ad_incontent"))
        assertFalse(html.contains("ai-detection-feedback"))
        assertTrue(html.contains("<body>"))
        assertTrue(html.contains("</body>"))
        assertTrue(content?.images.orEmpty().all { it.url.startsWith("http") })

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertTrue(page.url.startsWith("data:text/html;charset=utf-8;base64,"))
        assertEquals(page.url, parser.getPageUrl(page))
    }

    @Test
    fun searchHitAndGarbageQueries() = runBlocking {
        val hits = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "红楼梦"),
        )
        assertTrue(hits.isNotEmpty(), "搜索 红楼梦 应返回结果")
        assertTrue(hits.all { it.url.startsWith("/bbs4/index.php?app=forum&act=threadview&tid=") })

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = garbage),
            )
            assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}")
        }

        val outOfBounds = parser.getListPage(
            999,
            SortOrder.UPDATED,
            ContentListFilter(query = "红楼梦"),
        )
        assertTrue(outOfBounds.isEmpty(), "越界搜索页应返回空列表")
    }

    @Test
    fun categoryAndOriginalFilters() = runBlocking {
        val tags = parser.getFilterOptions().availableTags
        assertTrue(tags.size >= 13)
        val typeTag = tags.first { it.key.startsWith("type:") }
        val typeList = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(typeTag)),
        )
        assertTrue(typeList.isNotEmpty(), "分类 ${typeTag.title} 列表为空")
        assertTrue(typeList.all { item -> item.tags.any { it.key == typeTag.key } })

        val originalTag = tags.first { it.key == "column:original" }
        val originalList = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(originalTag)),
        )
        assertTrue(originalList.isNotEmpty(), "原创栏目列表为空")
        assertTrue(originalList.all { item -> item.tags.any { it.key == originalTag.key } })
    }
}
