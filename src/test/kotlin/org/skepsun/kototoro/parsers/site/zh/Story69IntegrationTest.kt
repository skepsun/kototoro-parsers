package org.skepsun.kototoro.parsers.site.zh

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
import org.skepsun.kototoro.parsers.model.SortOrder
import java.nio.charset.StandardCharsets
import java.util.Base64

/**
 * 69story 在线验证（默认跳过）：STORY69_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "STORY69_INTEGRATION_TEST", matches = "1")
class Story69IntegrationTest {

    private val parser = Story69(ContentLoaderContextMock)

    private fun assertUsableChapterHtml(html: String) {
        assertTrue(html.startsWith("<!DOCTYPE html>"), "正文不是完整 HTML 文档")
        assertTrue(html.contains("<body>"))
        assertTrue(html.contains("</body>"))
        assertFalse(html.contains("<script", ignoreCase = true))
        assertFalse(html.contains("onerror", ignoreCase = true))
        assertFalse(html.contains("onclick", ignoreCase = true))
        assertFalse(html.contains("javascript:", ignoreCase = true))
        assertFalse(html.contains("69story.com", ignoreCase = true))
        val bodyText = html.substringAfter("<body>").substringBefore("</body>")
            .replace(Regex("<[^>]+>"), "")
            .trim()
        assertTrue(bodyText.isNotEmpty(), "正文为空")
    }

    @Test
    fun listDetailsTagsAndChapterContent() = runBlocking {
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "69story 首页列表为空")
        assertTrue(list.all { it.url.startsWith("/article/") }, "列表包含非文章路径")
        assertTrue(list.all { it.url.endsWith(".html") }, "文章路径缺少 .html 后缀")
        assertTrue(list.all { it.publicUrl.startsWith("https://${parser.domain}/") })
        assertTrue(
            list.all {
                !it.title.contains("/") &&
                    !it.title.contains("成人小說") &&
                    !it.title.contains("成人小说")
            },
            "列表标题未清洗分类后缀",
        )
        assertTrue(list.all { it.contentRating == ContentRating.ADULT })
        assertTrue(list.any { it.tags.isNotEmpty() }, "列表未解析分类标签")
        val first = list.first()
        assertTrue(first.title.isNotBlank())

        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(page2.isNotEmpty(), "69story 第 2 页列表为空")
        assertTrue(page2.all { it.url.startsWith("/article/") })

        val sorted = parser.getListPage(1, SortOrder.ALPHABETICAL, ContentListFilter.EMPTY)
        assertTrue(sorted.isNotEmpty(), "按标题排序列表为空")
        assertTrue(sorted.all { it.url.startsWith("/article/") })

        val options = parser.getFilterOptions()
        val wife = options.availableTags.firstOrNull { it.key == "category:wife" }
        assertNotNull(wife, "筛选选项缺少 category:wife")
        val categoryList = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(wife ?: return@runBlocking)),
        )
        assertTrue(categoryList.isNotEmpty(), "人妻熟女分类列表为空")
        assertTrue(categoryList.all { it.url.startsWith("/article/") })

        val details = parser.getDetails(first)
        assertTrue(details.title.isNotBlank())
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertTrue(details.tags.orEmpty().isNotEmpty(), "详情页未解析标签")
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size, "69story 单篇文章应只有一个章节")
        val chapter = chapters.single()
        assertTrue(chapter.title.orEmpty().isNotBlank())
        assertTrue(chapter.url.startsWith("/article/") && chapter.url.endsWith(".html"))

        val topicTag = details.tags.orEmpty().firstOrNull { it.key.startsWith("topic:") }
        if (topicTag != null) {
            val topicList = parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(topicTag)),
            )
            assertTrue(topicList.isNotEmpty(), "主题 ${topicTag.title} 列表为空")
            assertTrue(topicList.all { it.url.startsWith("/article/") })
        }

        val content = parser.getChapterContent(chapter)
        assertNotNull(content)
        val html = content?.html.orEmpty()
        assertUsableChapterHtml(html)
        val images = content?.images.orEmpty()
        val imageSamples = listOfNotNull(images.firstOrNull(), images.lastOrNull())
            .distinctBy { it.url }
        for (image in imageSamples) {
            val builder = Request.Builder().url(image.url).get()
            for ((name, value) in image.headers) {
                builder.header(name, value)
            }
            ContentLoaderContextMock.httpClient.newCall(builder.build()).execute().use { response ->
                assertEquals(200, response.code, "图片无法访问: ${image.url}")
                val type = response.body.contentType()?.type.orEmpty()
                assertTrue(type.startsWith("image/"), "图片响应类型异常: $type (${image.url})")
            }
        }

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        val prefix = "data:text/html;charset=utf-8;base64,"
        assertTrue(page.url.startsWith(prefix))
        val decoded = String(
            Base64.getDecoder().decode(page.url.removePrefix(prefix)),
            StandardCharsets.UTF_8,
        )
        assertEquals(html, decoded)
        assertEquals(page.url, parser.getPageUrl(page))

        val outOfRange = parser.getListPage(999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(outOfRange.isEmpty(), "越界页码应返回空列表")
    }
}
