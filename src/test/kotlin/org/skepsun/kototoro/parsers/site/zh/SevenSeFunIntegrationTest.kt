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
 * 七色番动漫在线验证（默认跳过）：SEVENSEFUN_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "SEVENSEFUN_INTEGRATION_TEST", matches = "1")
class SevenSeFunIntegrationTest {

    private val parser = SevenSeFun(ContentLoaderContextMock)

    @Test
    fun listSearchDetailsAndStreamReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "七色番列表为空")

        val garbage = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzxqwkjhg998877"))
        assertTrue(garbage.isEmpty(), "垃圾关键字应返回空列表")

        var streamUrl: String? = null
        for (item in list.take(5)) {
            val details = parser.getDetails(item)
            val chapters = details.chapters.orEmpty()
            if (chapters.isEmpty()) continue
            val pages = runCatching { parser.getPages(chapters.first()) }.getOrNull() ?: continue
            val candidate = runCatching { parser.getPageUrl(pages.first()) }.getOrNull() ?: continue
            if (candidate.startsWith("http")) {
                streamUrl = candidate
                break
            }
        }
        val verifiedUrl = requireNotNull(streamUrl) { "七色番前 5 部番剧均未解析出可用播放流" }

        ContentLoaderContextMock.httpClient.newCall(
            Request.Builder().url(verifiedUrl).header("Range", "bytes=0-1").get().build(),
        ).await().use { resp ->
            assertTrue(resp.isSuccessful, "视频流不可访问: HTTP ${resp.code} ($verifiedUrl)")
        }
    }
}
