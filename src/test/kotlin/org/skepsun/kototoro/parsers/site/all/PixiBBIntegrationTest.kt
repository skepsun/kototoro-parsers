package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

/**
 * PixiBB 在线验证（默认跳过）：PIXIBB_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "PIXIBB_INTEGRATION_TEST", matches = "1")
class PixiBBIntegrationTest {

    private val parser = PixiBB(ContentLoaderContextMock)

    @Test
    fun listPaginationFieldsAndSortOrdersAreAvailable() = runBlocking {
        assertEquals(20, parser.pageSize)
        assertEquals(ContentParserSource.PIXIBB, parser.source)
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)

        val firstPage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(firstPage.isNotEmpty(), "PixiBB 第一页列表为空")
        assertTrue(firstPage.size <= 20, "列表页超过 pageSize")

        for (item in firstPage) {
            assertTrue(item.title.isNotBlank(), "内容标题为空: ${item.id}")
            assertTrue(item.publicUrl.orEmpty().startsWith("https://${parser.domain}/"), "publicUrl 域名异常: ${item.publicUrl}")
            assertTrue(item.coverUrl.orEmpty().startsWith("http"), "封面 URL 异常: ${item.coverUrl}")
            assertEquals(ContentParserSource.PIXIBB, item.source)
            assertEquals(ContentRating.ADULT, item.contentRating)
            assertEquals(ContentState.FINISHED, item.state)
            assertEquals(RATING_UNKNOWN, item.rating)
            assertTrue(item.tags.isNotEmpty(), "列表项缺少标签: ${item.url}")
            assertTrue(item.tags.all { it.source == ContentParserSource.PIXIBB })
        }

        val secondPage = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(secondPage.isNotEmpty(), "PixiBB 第二页列表为空")
        assertTrue(
            firstPage.map { it.id }.none { it in secondPage.map { item -> item.id } },
            "第一页与第二页存在重复内容",
        )

        for (sortOrder in parser.availableSortOrders) {
            val result = parser.getListPage(1, sortOrder, ContentListFilter.EMPTY)
            assertTrue(result.isNotEmpty(), "排序 $sortOrder 返回空列表")
            assertTrue(result.size <= 20, "排序 $sortOrder 超过 pageSize")
        }
    }

    @Test
    fun searchHitGarbageQueriesAndRelevanceOrdering() = runBlocking {
        val hits = parser.getListPage(
            1,
            SortOrder.RELEVANCE,
            ContentListFilter(query = "Pattie"),
        )
        assertTrue(hits.isNotEmpty(), "搜索 Pattie 应返回结果")
        assertTrue(hits.any { it.title.contains("Pattie", ignoreCase = true) }, "搜索结果未命中 Pattie")

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(
                1,
                parser.defaultSortOrder,
                ContentListFilter(query = garbage),
            )
            assertTrue(empty.isEmpty(), "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}")
        }
    }

    @Test
    fun filterOptionsExposeThreeGroupedTaxonomies() = runBlocking {
        val options = parser.getFilterOptions()
        assertEquals(listOf("分类", "标签", "模特"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.all { it.tags.isNotEmpty() }, "筛选分组不应为空")
        assertTrue(options.tagGroups.all { !it.isExclusive }, "筛选分组应为多选")
        assertTrue(options.tagGroups[0].tags.all { it.key.startsWith("category:") })
        assertTrue(options.tagGroups[1].tags.all { it.key.startsWith("tag:") })
        assertTrue(options.tagGroups[2].tags.all { it.key.startsWith("model:") })
        assertTrue(options.availableTags.isNotEmpty())
        assertTrue(options.availableTags.all { it.source == ContentParserSource.PIXIBB })
        assertTrue(options.availableTags.all { it.title.isNotBlank() })
        assertTrue(options.availableTags.any { it.key == "category:10" }, "缺少 Cosplay 分类")
        assertTrue(options.availableTags.any { it.key == "model:2129" }, "缺少 Unknown Model 模特")
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun filtersIncludeExcludeAndYearsWorkAgainstLiveApi() = runBlocking {
        val options = parser.getFilterOptions()
        val category = options.tagGroups[0].tags.firstOrNull { it.key == "category:10" }
            ?: options.tagGroups[0].tags.first()
        val tag = options.tagGroups[1].tags.firstOrNull { it.key == "tag:1279" }
            ?: options.tagGroups[1].tags.first()
        val model = options.tagGroups[2].tags.firstOrNull { it.key == "model:982" }
            ?: options.tagGroups[2].tags.first()

        val categoryTagFilter = ContentListFilter(tags = setOf(category, tag))
        val categoryTagResult = parser.getListPage(1, SortOrder.NEWEST, categoryTagFilter)
        assertTrue(categoryTagResult.isNotEmpty(), "分类+标签筛选为空")
        assertTrue(
            categoryTagResult.any { item ->
                val keys = item.tags.map { it.key }.toSet()
                category.key in keys && tag.key in keys
            },
            "分类+标签筛选结果未包含所选标签",
        )

        val modelResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(model)),
        )
        assertTrue(modelResult.isNotEmpty(), "模特筛选为空")
        assertTrue(
            modelResult.any { item -> item.tags.any { it.key == model.key } },
            "模特筛选结果未包含所选模特",
        )

        val excludeResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tagsExclude = setOf(tag)),
        )
        assertTrue(excludeResult.isNotEmpty(), "排除标签筛选为空")
        assertTrue(
            excludeResult.none { item -> item.tags.any { it.key == tag.key } },
            "排除标签筛选仍返回了包含被排除标签的内容",
        )

        val year = 2026
        val yearResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(year = year),
        )
        assertTrue(yearResult.isNotEmpty(), "$year 年份筛选为空")
        val yearRangeResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(yearFrom = 2025, yearTo = 2026),
        )
        assertTrue(yearRangeResult.isNotEmpty(), "年份范围筛选为空")
    }

    @Test
    fun detailsChaptersTagsRoutingAndImagesAreReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "列表为空，无法验证详情")
        val seed = list.firstOrNull { !it.title.contains("video", ignoreCase = true) } ?: list.first()

        val details = parser.getDetails(seed)
        assertTrue(details.title.isNotBlank(), "详情标题为空")
        assertTrue(details.publicUrl.orEmpty().startsWith("https://${parser.domain}/"), "详情 publicUrl 域名异常")
        assertTrue(details.coverUrl.orEmpty().startsWith("http"), "详情封面 URL 异常")
        assertEquals(ContentParserSource.PIXIBB, details.source)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(ContentState.FINISHED, details.state)
        assertEquals(RATING_UNKNOWN, details.rating)
        assertTrue(details.tags.isNotEmpty(), "详情标签为空")
        assertTrue(details.tags.all { it.source == ContentParserSource.PIXIBB })

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size, "图集应只有一个章节")
        val chapter = chapters.single()
        assertEquals(details.id, chapter.id)
        assertEquals(seed.url, chapter.url)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(ContentParserSource.PIXIBB, chapter.source)

        val pages = parser.getPages(chapter)
        assertTrue(pages.isNotEmpty(), "图集页面为空")
        assertEquals(pages.size, pages.map { it.id }.toSet().size, "页面 ID 存在重复")
        assertEquals(pages.size, pages.map { it.url }.toSet().size, "页面 URL 存在重复")
        for (page in pages) {
            assertTrue(page.url.startsWith("http"), "页面 URL 非绝对地址: ${page.url}")
            assertEquals(page.url, page.preview)
            assertEquals(page.url, parser.getPageUrl(page))
            assertEquals(ContentParserSource.PIXIBB, page.source)
            assertEquals("https://${parser.domain}/", page.headers.orEmpty()["Referer"])
        }

        val routed = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = details.tags),
        )
        assertTrue(routed.isNotEmpty(), "详情标签回传列表筛选为空")
        assertTrue(routed.any { it.id == details.id }, "详情标签回传列表筛选未命中原图集")

        for (page in listOf(pages.first(), pages.last())) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", UserAgents.CHROME_DESKTOP)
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

    @Test
    fun outOfBoundsPageReturnsEmpty() = runBlocking {
        val empty = parser.getListPage(99999, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(empty.isEmpty(), "越界页应返回空列表")
    }
}
