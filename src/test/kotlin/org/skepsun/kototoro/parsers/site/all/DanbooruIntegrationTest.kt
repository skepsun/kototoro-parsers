package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "DANBOORU_INTEGRATION_TEST", matches = "1")
internal class DanbooruIntegrationTest {

    private val parser = Danbooru(ContentLoaderContextMock)

    @Test
    fun `live list search details pages and original image are accessible`() = runBlocking {
        val list = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
        )
        assertTrue(list.isNotEmpty(), "Danbooru 列表为空")

        val filterOptions = parser.getFilterOptions()
        assertTrue(filterOptions.availableTags.isNotEmpty(), "Danbooru 热门标签为空")

        val searchTag = list.asSequence()
            .flatMap { it.tags.asSequence() }
            .map { it.key }
            .firstOrNull()
        assertTrue(!searchTag.isNullOrBlank(), "Danbooru 列表条目缺少可用于搜索的标签")
        val hit = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(
                query = searchTag,
                contentRating = setOf(ContentRating.SAFE),
            ),
        )
        assertTrue(hit.isNotEmpty(), "Danbooru 搜索无结果: $searchTag")

        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val garbage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = query))
            assertTrue(garbage.isEmpty(), "垃圾查询应返回 0 条: $query")
        }

        val details = parser.getDetails(list.first())
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "Danbooru 详情缺少章节")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "Danbooru 阅读页为空")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", UserAgents.KOTOTORO)
                .header("Referer", "https://${parser.domain}/")
                .header("Range", "bytes=0-1023")
                .get()
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
                assertTrue(
                    response.code == 200 || response.code == 206,
                    "图片不可访问: HTTP ${response.code} ($url)",
                )
                val type = response.header("Content-Type").orEmpty()
                assertTrue(type.startsWith("image/"), "响应类型非图片: $type ($url)")
            }
        }
    }
}
