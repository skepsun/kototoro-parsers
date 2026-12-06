package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 轻之文库在线验证（默认跳过）：LINOVEL_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "LINOVEL_INTEGRATION_TEST", matches = "1")
class LinovelIntegrationTest {

    private val parser = LinovelParser(ContentLoaderContextMock)

    @Test
    fun listSearchDetailsAndChapterReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter())
        assertTrue(list.isNotEmpty(), "轻之文库列表为空")

        val details = parser.getDetails(list.first())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "章节列表为空")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty())
        assertTrue(pages.first().url.startsWith("data:text/html"))

        val garbage = runCatching {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "zzxqwkjhg998877"))
        }.getOrDefault(emptyList())
        assertTrue(garbage.isEmpty(), "垃圾关键字应返回空列表")
    }
}
