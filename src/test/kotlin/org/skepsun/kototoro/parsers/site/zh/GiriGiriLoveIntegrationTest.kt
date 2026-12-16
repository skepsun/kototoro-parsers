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
 * giriGiriLove 在线验证（默认跳过）：GIRIGIRILOVE_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "GIRIGIRILOVE_INTEGRATION_TEST", matches = "1")
class GiriGiriLoveIntegrationTest {

    private val parser = GiriGiriLove(ContentLoaderContextMock)

    @Test
    fun listSearchDetailsAndStreamReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "giriGiriLove 列表为空")

        val garbage1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzxqwkjhg998877"))
        assertTrue(garbage1.isEmpty(), "垃圾关键字1应返回空列表")

        val garbage2 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "qqxxzzmm112233"))
        assertTrue(garbage2.isEmpty(), "垃圾关键字2应返回空列表")

        var streamUrl: String? = null
        for (item in list.take(5)) {
            val details = parser.getDetails(item)
            val chapters = details.chapters.orEmpty()
            if (chapters.isEmpty()) continue
            val pages = runCatching { parser.getPages(chapters.first()) }.getOrNull() ?: continue
            val candidate = pages.firstOrNull()?.url
            if (!candidate.isNullOrBlank() && candidate.startsWith("http")) {
                streamUrl = candidate
                break
            }
        }
        val verifiedUrl = requireNotNull(streamUrl) { "giriGiriLove 前 5 部番剧均未解析出可用播放流" }

        ContentLoaderContextMock.httpClient.newCall(
            Request.Builder().url(verifiedUrl).header("Range", "bytes=0-1").get().build(),
        ).await().use { resp ->
            assertTrue(resp.isSuccessful, "视频流不可访问: HTTP ${resp.code} ($verifiedUrl)")
        }
    }
}
