package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.ContentParser
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * DM5 系站点在线验证（默认跳过）：
 * - DONGMANWU_INTEGRATION_TEST=1
 * - JISUMANGA_INTEGRATION_TEST=1
 * - MANGABZ_INTEGRATION_TEST=1
 */
class Dm5FamilyIntegrationTest {

    @Test
    @EnabledIfEnvironmentVariable(named = "DONGMANWU_INTEGRATION_TEST", matches = "1")
    fun dm5OnlineCheck() = runBlocking {
        verifySite(Dm5Parser(ContentLoaderContextMock), "海贼王")
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "JISUMANGA_INTEGRATION_TEST", matches = "1")
    fun jisuMangaOnlineCheck() = runBlocking {
        verifySite(JisuMangaParser(ContentLoaderContextMock), "海贼王")
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MANGABZ_INTEGRATION_TEST", matches = "1")
    fun mangabzOnlineCheck() = runBlocking {
        verifySite(MangabzParser(ContentLoaderContextMock), "鬼滅")
    }

    private suspend fun verifySite(parser: Dm5FamilyParser, query: String) {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        assertTrue(list.isNotEmpty(), "${parser.source.name} 列表为空")

        val garbage = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "zzxqwkjhg998877"))
        assertTrue(garbage.isEmpty(), "${parser.source.name} 垃圾搜索应为空")

        val hit = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = query))
        assertTrue(hit.isNotEmpty(), "${parser.source.name} 真实搜索为空")

        val details = findReadableManga(parser, list)
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "${parser.source.name} 章节为空")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "${parser.source.name} 页面为空")

        val firstImg = parser.getPageUrl(pages.first())
        val lastImg = parser.getPageUrl(pages.last())
        verifyImage(parser, firstImg, pages.first().headers?.get("Referer"))
        verifyImage(parser, lastImg, pages.last().headers?.get("Referer"))
    }

    private suspend fun findReadableManga(
        parser: ContentParser,
        candidates: List<org.skepsun.kototoro.parsers.model.Content>,
    ): org.skepsun.kototoro.parsers.model.Content {
        for (item in candidates.take(15)) {
            val details = runCatching { parser.getDetails(item) }.getOrNull() ?: continue
            if (!details.chapters.isNullOrEmpty()) return details
        }
        error("${parser.source.name} 前 15 部作品均无可读章节")
    }

    private suspend fun verifyImage(parser: Dm5FamilyParser, url: String, referer: String?) {
        val client = ContentLoaderContextMock.httpClient.newBuilder().addInterceptor(parser).build()
        client.newCall(
            Request.Builder().url(url).header("Referer", referer ?: "https://${parser.domain}/").build(),
        ).await().use { resp ->
            assertTrue(resp.isSuccessful, "图片不可访问: HTTP ${resp.code}")
            val type = resp.header("Content-Type").orEmpty()
            assertTrue(type.startsWith("image/"), "响应类型非图片: $type")
        }
    }
}
