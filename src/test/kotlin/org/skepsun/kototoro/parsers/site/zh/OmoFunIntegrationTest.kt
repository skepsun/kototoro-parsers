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
import org.skepsun.kototoro.parsers.util.await

/**
 * OmoFun 在线集成测试（默认跳过）：OMOFUN_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "OMOFUN_INTEGRATION_TEST", matches = "1")
class OmoFunIntegrationTest {

    private val parser = OmoFun(ContentLoaderContextMock)

    @Test
    fun listSearchDetailsAndStreamReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "OmoFun 列表为空")

        val oob = parser.getListPage(999, SortOrder.UPDATED, ContentListFilter())
        assertTrue(oob.isEmpty(), "OmoFun 越界页码应返回空列表")

        val garbage1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzzznonexistent12345"))
        assertEquals(0, garbage1.size, "垃圾关键字 1 应返回 0 条")

        val garbage2 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "qwertyasdfg98765"))
        assertEquals(0, garbage2.size, "垃圾关键字 2 应返回 0 条")

        val searchHits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "芙莉莲"))
        assertTrue(searchHits.isNotEmpty(), "真实关键字搜索应命中结果")

        var reachableUrl: String? = null
        outer@ for (item in list.take(5)) {
            val details = parser.getDetails(item)
            val chapters = details.chapters.orEmpty()
            if (chapters.isEmpty()) continue
            val pages = runCatching { parser.getPages(chapters.first()) }.getOrNull() ?: continue
            for (page in pages) {
                val ok = runCatching {
                    ContentLoaderContextMock.httpClient.newCall(
                        Request.Builder().url(page.url).header("Range", "bytes=0-1").get().build(),
                    ).await().use { resp -> resp.isSuccessful }
                }.getOrDefault(false)
                if (ok) {
                    reachableUrl = page.url
                    break@outer
                }
            }
        }
        assertTrue(reachableUrl != null, "OmoFun 前 5 部番剧均未找到 HTTP 200/206 可达播放流")
    }
}
