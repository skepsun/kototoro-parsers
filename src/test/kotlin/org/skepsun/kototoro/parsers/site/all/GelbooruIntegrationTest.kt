package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "GELBOORU_INTEGRATION_TEST", matches = "1")
internal class GelbooruIntegrationTest {

    private val parser = Gelbooru(ContentLoaderContextMock)

    @Test
    fun `live list search details pages and original image are accessible`() = runBlocking {
        val list = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(contentRating = setOf(ContentRating.SAFE)),
        )
        assertTrue(list.isNotEmpty(), "Gelbooru 列表为空")
        assertTrue(
            list.all { it.contentRating == ContentRating.SAFE },
            "Gelbooru SAFE 筛选返回了非 SAFE 内容",
        )

        val filterOptions = parser.getFilterOptions()
        assertTrue(filterOptions.availableTags.isNotEmpty(), "Gelbooru 热门标签为空")
        assertEquals(
            setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT),
            filterOptions.availableContentRating,
        )
        assertEquals(setOf(ContentType.IMAGE_SET), filterOptions.availableContentTypes)

        val searchTag = list.asSequence()
            .flatMap { it.tags.asSequence() }
            .map { it.key }
            .firstOrNull { it.isNotBlank() && !it.contains(':') }
        assertTrue(!searchTag.isNullOrBlank(), "Gelbooru 列表条目缺少可用于搜索的标签")
        val hit = parser.getListPage(
            1,
            SortOrder.RATING,
            ContentListFilter(
                query = searchTag,
                contentRating = setOf(ContentRating.SAFE),
            ),
        )
        assertTrue(hit.isNotEmpty(), "Gelbooru 评分排序搜索无结果: $searchTag")
        assertTrue(
            hit.all { it.contentRating == ContentRating.SAFE },
            "Gelbooru 评分排序搜索返回了非 SAFE 内容",
        )

        val combo = parser.getListPage(
            1,
            SortOrder.RATING_ASC,
            ContentListFilter(
                query = "1girl solo",
                tagsExclude = setOf(ContentTag("video", "video", parser.source)),
                contentRating = setOf(ContentRating.SAFE),
            ),
        )
        assertTrue(combo.isNotEmpty(), "Gelbooru 多标签、排除、评分与排序组合无结果")
        assertTrue(
            combo.all { it.contentRating == ContentRating.SAFE },
            "Gelbooru 组合筛选返回了非 SAFE 内容",
        )

        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val garbage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = query))
            assertTrue(garbage.isEmpty(), "垃圾查询应返回 0 条: $query")
        }

        val outOfRange = parser.getListPage(1_000_000, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(outOfRange.isEmpty(), "越界页应返回空列表")

        val details = parser.getDetails(list.first())
        assertTrue(details.tags.isNotEmpty(), "Gelbooru 详情缺少标签")
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.isNotEmpty(), "Gelbooru 详情缺少章节")

        val pages = parser.getPages(chapters.first())
        assertTrue(pages.isNotEmpty(), "Gelbooru 阅读页为空")

        val imageClient = ContentLoaderContextMock.httpClient.newBuilder()
            .addInterceptor(parser)
            .build()
        for (page in listOf(pages.first(), pages.last())) {
            assertEquals("https://gelbooru.com/", page.headers?.get("Referer"))
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", UserAgents.CHROME_DESKTOP)
                .header("Range", "bytes=0-1023")
                .get()
                .build()
            imageClient.newCall(request).await().use { response ->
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
