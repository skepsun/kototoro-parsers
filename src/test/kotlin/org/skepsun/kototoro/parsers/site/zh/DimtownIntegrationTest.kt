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
 * 次元小镇在线验证（默认跳过）：DIMTOWN_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "DIMTOWN_INTEGRATION_TEST", matches = "1")
class DimtownIntegrationTest {

    private val parser = DimtownParser(ContentLoaderContextMock)

    @Test
    fun listDetailsAndImagesReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "次元小镇列表为空")

        val details = parser.getDetails(list.first())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty())

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "图集图片为空")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", UserAgents.CHROME_DESKTOP)
                .get()
            if (url.contains("townimg.com") || url.contains(parser.domain)) {
                reqBuilder.header("Referer", "https://${parser.domain}/")
            }
            ContentLoaderContextMock.httpClient.newCall(reqBuilder.build()).await().use { resp ->
                assertTrue(resp.isSuccessful, "图片不可访问: HTTP ${resp.code} ($url)")
                val type = resp.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "响应类型非图片: $type ($url)")
            }
        }
    }
}
