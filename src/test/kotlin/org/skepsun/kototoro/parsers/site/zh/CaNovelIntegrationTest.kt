package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.generateUid

/**
 * CA情色小说在线验证（默认跳过）：CANOVEL_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "CANOVEL_INTEGRATION_TEST", matches = "1")
class CaNovelIntegrationTest {

    private val parser = CaNovel(ContentLoaderContextMock)

    private fun seed(path: String, title: String = "占位作品"): Content = Content(
        id = parser.generateUid(path),
        title = title,
        altTitles = emptySet(),
        url = path,
        publicUrl = path,
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = parser.source,
    )

    private fun assertUsableChapterHtml(html: String) {
        assertTrue(html.startsWith("<!DOCTYPE html>"), "正文不是完整 HTML 文档")
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("adsbyjuicy", ignoreCase = true))
        assertTrue(html.contains("<body>"))
        assertTrue(html.contains("</body>"))
        val bodyText = html.substringAfter("<body>").substringBefore("</body>")
            .replace(Regex("<[^>]+>"), "")
            .trim()
        assertTrue(bodyText.isNotEmpty(), "正文为空")
    }

    @Test
    fun listDetailsAndChapterContent() = runBlocking {
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "CA情色小说列表为空")
        assertTrue(list.all { it.url.startsWith("/article/") }, "列表包含非文章路径")
        assertTrue(list.all { it.publicUrl.startsWith("https://${parser.domain}/") })
        val first = list.first()
        assertTrue(first.title.isNotBlank())
        assertTrue(first.contentRating == ContentRating.ADULT)

        val sorted = parser.getListPage(1, SortOrder.ALPHABETICAL, ContentListFilter.EMPTY)
        assertTrue(sorted.isNotEmpty(), "按标题排序列表为空")
        assertTrue(sorted.all { it.url.startsWith("/article/") })

        val details = parser.getDetails(first)
        assertTrue(details.title.isNotBlank())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "详情页章节为空")
        val chapter = chapters.first()
        assertTrue(chapter.title.orEmpty().isNotBlank())
        assertTrue(chapter.url.startsWith("/article/"), "章节地址异常: ${chapter.url}")

        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        assertUsableChapterHtml(content?.html.orEmpty())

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
            SortOrder.NEWEST,
            ContentListFilter(query = "老婆"),
        )
        assertTrue(hits.isNotEmpty(), "搜索 老婆 应返回结果")
        assertTrue(hits.all { it.url.startsWith("/article/") })

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = garbage),
            )
            assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}")
        }
    }

    @Test
    fun filtersWorkAndLongArticleLoadsMultipleChapters() = runBlocking {
        val options = parser.getFilterOptions()
        val category = options.availableTags.firstOrNull { it.key == "category:人妻熟女" }
        assertNotNull(category)
        val categoryList = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(category ?: return@runBlocking)),
        )
        assertTrue(categoryList.isNotEmpty(), "分类 人妻熟女 列表为空")
        assertTrue(categoryList.all { it.url.startsWith("/article/") })

        val tag = options.availableTags.firstOrNull { it.key == "tag:3p" }
        assertNotNull(tag)
        val tagList = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tag ?: return@runBlocking)),
        )
        assertTrue(tagList.isNotEmpty(), "标签 3P 列表为空")
        assertTrue(tagList.all { it.url.startsWith("/article/") })

        val details = parser.getDetails(seed("/article/2807", "長篇占位"))
        assertTrue(details.title.isNotBlank())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "多页文章章节为空")
        if (chapters.size >= 2) {
            assertTrue(chapters[1].url.endsWith("/2"), "第二页章节地址异常: ${chapters[1].url}")
            val secondContent = parser.getChapterContent(chapters[1])
            assertNotNull(secondContent)
            assertUsableChapterHtml(secondContent?.html.orEmpty())
        }
    }
}
