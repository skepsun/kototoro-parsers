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
 * AcFun 在线验证（默认跳过）：ACFUN_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "ACFUN_INTEGRATION_TEST", matches = "1")
class AcFunIntegrationTest {

    private val parser = AcFunParser(ContentLoaderContextMock)

    @Test
    fun bangumiAndVideoSearchStreamReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "AcFun 番剧列表为空")

        val garbage = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzxqwkjhg998877"))
        assertTrue(garbage.isEmpty(), "垃圾关键字应返回空列表")

        val details = parser.getDetails(list.first())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "剧集列表为空")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty())
        val streamUrl = parser.getPageUrl(pages.first())
        assertTrue(streamUrl.startsWith("http"), "播放流无效: $streamUrl")

        ContentLoaderContextMock.httpClient.newCall(
            Request.Builder().url(streamUrl).get().build(),
        ).await().use { resp ->
            assertTrue(resp.isSuccessful, "视频流不可访问: HTTP ${resp.code}")
        }
    }
}
