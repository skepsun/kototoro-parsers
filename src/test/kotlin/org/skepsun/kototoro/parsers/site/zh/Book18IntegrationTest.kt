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
 * 色文网在线验证（默认跳过）：BOOK18_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "BOOK18_INTEGRATION_TEST", matches = "1")
class Book18IntegrationTest {

    private val parser = Book18(ContentLoaderContextMock)

    @Test
    fun listDetailsAndChapterContent() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "色文网列表为空")
        val first = list.first()
        assertTrue(first.title.isNotBlank())
        assertTrue(
            first.url.startsWith("/chapters/") || first.url.startsWith("/article/"),
            "首项不是预期内容路径: ${first.url}",
        )
        assertTrue(first.publicUrl.startsWith("https://${parser.domain}/"))

        val details = parser.getDetails(first)
        assertTrue(details.title.isNotBlank())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "详情页章节为空")
        val chapter = chapters.first()
        assertTrue(chapter.title.orEmpty().isNotBlank())

        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.startsWith("<!DOCTYPE html>"), "正文不是完整 HTML 文档")
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("class=\"d-none\""))
        assertTrue(html.contains("<body>"))
        assertTrue(html.contains("</body>"))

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
            ContentListFilter(query = "儿子"),
        )
        assertTrue(hits.isNotEmpty(), "搜索 儿子 应返回结果")
        assertTrue(hits.all { it.url.startsWith("/chapters/") || it.url.startsWith("/article/") })

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(
                1,
                SortOrder.UPDATED,
                ContentListFilter(query = garbage),
            )
            assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}")
        }
    }

    @Test
    fun categoryFilterOpensArticleContent() = runBlocking {
        val tags = parser.getFilterOptions().availableTags
        assertTrue(tags.isNotEmpty(), "分类列表为空")
        val category = tags.first()
        assertEquals("category:15", category.key)

        val list = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(category)),
        )
        assertTrue(list.isNotEmpty(), "分类 ${category.title} 列表为空")
        assertTrue(list.all { it.url.startsWith("/article/") || it.url.startsWith("/chapters/") })

        val details = parser.getDetails(list.first())
        val chapter = details.chapters.orEmpty().firstOrNull()
        assertNotNull(chapter)
        assertTrue(details.title.isNotBlank())
        val content = parser.getChapterContent(chapter ?: return@runBlocking)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertTrue(html.startsWith("<!DOCTYPE html>"))
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("class=\"d-none\""))
    }
}
