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
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

/**
 * 秀人网在线验证（默认跳过）：XIUREN_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "XIUREN_INTEGRATION_TEST", matches = "1")
class XiurenIntegrationTest {

    private val parser = Xiuren(ContentLoaderContextMock)

    @Test
    fun listDetailsAndImagesReachable() = runBlocking {
        val list = parser.getListPage(1, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "秀人网列表为空")

        val details = parser.getDetails(list.first())
        assertTrue(details.title.isNotBlank(), "详情标题为空")
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size, "图集应只有一个章节")

        val pages = parser.getPages(chapters.single())
        assertTrue(pages.isNotEmpty(), "图集图片为空")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", UserAgents.CHROME_DESKTOP)
                .header("Referer", "https://${parser.domain}/")
                .get()
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
                assertTrue(response.isSuccessful, "图片不可访问: HTTP ${response.code} ($url)")
                val type = response.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "响应类型非图片: $type ($url)")
            }
        }
    }

    @Test
    fun searchHitAndGarbageQueries() = runBlocking {
        val hits = parser.getListPage(
            1,
            parser.defaultSortOrder,
            ContentListFilter(query = "安然"),
        )
        assertTrue(hits.isNotEmpty(), "搜索 安然 应返回结果")

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(
                1,
                parser.defaultSortOrder,
                ContentListFilter(query = garbage),
            )
            assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}")
        }
    }

    @Test
    fun outOfBoundsPageReturnsEmpty() = runBlocking {
        val empty = parser.getListPage(99999, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(empty.isEmpty(), "越界页应返回空列表")
    }
}
