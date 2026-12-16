package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * 包子漫画在线验证（默认跳过）：BAOZIMH_INTEGRATION_TEST=1。
 * 默认域为 2026-12 可用的 webmota 镜像，覆盖列表 → 详情 → 章节 → 首尾图片。
 */
@EnabledIfEnvironmentVariable(named = "BAOZIMH_INTEGRATION_TEST", matches = "1")
class BaozimhIntegrationTest {

    private val parser = Baozimh(ContentLoaderContextMock)

    @Test
    fun listDetailsAndImagesReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "包子漫画镜像列表为空")

        val details = parser.getDetails(list.first())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "章节为空: ${details.url}")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "章节图片为空: ${chapters.first().url}")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            ContentLoaderContextMock.httpClient.newCall(
                Request.Builder().url(url).get().build(),
            ).await().use { resp ->
                assertTrue(resp.isSuccessful, "图片不可访问: HTTP ${resp.code} ($url)")
                val type = resp.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "响应类型非图片: $type ($url)")
            }
        }
    }
}
