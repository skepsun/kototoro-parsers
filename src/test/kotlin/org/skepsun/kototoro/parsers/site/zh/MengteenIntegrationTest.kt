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
 * Mengteen（635k）在线验证（默认跳过）：MENGTEEN_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "MENGTEEN_INTEGRATION_TEST", matches = "1")
class MengteenIntegrationTest {

    private val parser = Mengteen(ContentLoaderContextMock)

    @Test
    fun listDetailsAndImagesReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "Mengteen 列表为空")

        val details = parser.getDetails(list.first())
        assertTrue(details.title.isNotBlank())
        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)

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
            SortOrder.UPDATED,
            ContentListFilter(query = "丝袜"),
        )
        assertTrue(hits.isNotEmpty(), "搜索 丝袜 应返回结果")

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
    fun outOfBoundsPageReturnsEmpty() = runBlocking {
        // 站点越界页可能返回 404 或空页，不应写死易受内容增长影响的页码。
        assertTrue(
            parser.getListPage(9999, SortOrder.UPDATED, ContentListFilter()).isEmpty(),
            "越界页应返回空列表",
        )
    }
}
