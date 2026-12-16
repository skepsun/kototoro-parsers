package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

/**
 * Cosplay联盟在线验证（默认跳过）：PANDADIU_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "PANDADIU_INTEGRATION_TEST", matches = "1")
class PandadiuIntegrationTest {

    private val parser = Pandadiu(ContentLoaderContextMock)

    @Test
    fun listSearchDetailsAndImagesReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "Cosplay联盟列表为空")

        val searchHits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "cos"))
        assertTrue(searchHits.isNotEmpty(), "Cosplay联盟真实搜索 cos 无结果")
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            assertTrue(
                parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = query)).isEmpty(),
                "垃圾查询应返回 0 条: $query",
            )
        }

        val details = parser.getDetails(list.first())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty())

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "图集图片为空")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", UserAgents.CHROME_DESKTOP)
                .header("Referer", "https://${parser.domain}/")
                .get()
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { resp ->
                assertTrue(resp.isSuccessful, "图片不可访问: HTTP ${resp.code} ($url)")
                val type = resp.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "响应类型非图片: $type ($url)")
            }
        }
    }
}
