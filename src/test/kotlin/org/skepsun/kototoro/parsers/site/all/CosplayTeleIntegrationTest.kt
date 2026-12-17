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
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * CosplayTele 线上冒烟（默认关闭）。
 *
 * ```
 * COSPLAYTELE_INTEGRATION_TEST=1 ./gradlew test --tests "*CosplayTeleIntegrationTest" --no-daemon
 * ```
 *
 * 不锁定标题原文、具体条数或容易变化的帖子顺序；只验证公开列表/排序、服务端搜索、
 * 筛选选项、详情图集与图片 CDN 当前可用。
 */
@EnabledIfEnvironmentVariable(named = "COSPLAYTELE_INTEGRATION_TEST", matches = "1")
class CosplayTeleIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = CosplayTele(context)

    @Test
    fun `list supports all declared sort orders and pagination`() = runBlocking {
        val first = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        println("COSPLAYTELE newest page 1: ${first.size} items, first=${first.firstOrNull()?.title}")
        assertTrue(first.isNotEmpty(), "主列表应返回公开图集")
        assertTrue(first.size <= parser.pageSize, "单页条数不应超过 pageSize")
        assertTrue(first.all { it.source == parser.source })
        assertTrue(first.all { it.title.isNotBlank() && it.url.startsWith("/") })
        assertTrue(first.all { it.publicUrl.startsWith("https://cosplaytele.com/") })
        assertTrue(first.all { it.contentRating == ContentRating.ADULT })
        assertTrue(first.any { it.coverUrl != null }, "公开列表应带封面")

        val second = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        println("COSPLAYTELE newest page 2: ${second.size} items, first=${second.firstOrNull()?.title}")
        assertTrue(second.isNotEmpty(), "第二页应可继续分页")
        assertTrue(first.map { it.id }.intersect(second.map { it.id }.toSet()).isEmpty(), "相邻页不应重复")
        assertTrue(first.map { it.url }.intersect(second.map { it.url }.toSet()).isEmpty(), "相邻页 URL 不应重复")

        for (order in parser.availableSortOrders) {
            val items = parser.getListPage(1, order, ContentListFilter.EMPTY)
            println("COSPLAYTELE order=$order -> ${items.size} items, first=${items.firstOrNull()?.title}")
            assertTrue(items.isNotEmpty(), "排序 $order 应返回结果")
            assertTrue(items.size <= parser.pageSize, "排序 $order 单页不应超过 pageSize")
            assertTrue(items.all { it.source == parser.source })
        }
    }

    @Test
    fun `server search hits real galleries and garbage queries return empty`() = runBlocking {
        val hits = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "shenhe"))
        println("COSPLAYTELE search 'shenhe': ${hits.size} items, first=${hits.firstOrNull()?.title}")
        assertTrue(hits.isNotEmpty(), "真实关键字应命中图集")
        assertTrue(hits.size <= parser.pageSize)
        assertTrue(hits.all { it.title.isNotBlank() && it.url.isNotBlank() })

        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = junk))
            println("COSPLAYTELE search '$junk': ${empty.size} items")
            assertTrue(empty.isEmpty(), "垃圾查询 '$junk' 必须返回空列表")
        }
    }

    @Test
    fun `filter options taxonomy filters details and gallery pages work`() = runBlocking {
        val options = parser.getFilterOptions()
        println(
            "COSPLAYTELE filter options: groups=${options.tagGroups.map { it.title to it.tags.size }}, " +
                "total=${options.availableTags.size}",
        )
        assertTrue(options.tagGroups.size == 2, "应有分类与标签两个分组")
        assertEquals(listOf("分类", "标签"), options.tagGroups.map { it.title })
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableTags.isNotEmpty(), "分类与标签应非空")
        assertTrue(options.availableTags.all { it.key.matches(Regex("^(category|tag):\\d+$")) })
        assertTrue(options.availableTags.all { it.title.isNotBlank() && it.source == parser.source })

        val category = options.availableTags.firstOrNull { it.key == "category:194" }
            ?: options.tagGroups.first { it.title == "分类" }.tags.first()
        val tag = options.availableTags.firstOrNull { it.key == "tag:25" }
            ?: options.tagGroups.first { it.title == "标签" }.tags.first()
        println("COSPLAYTELE filter sample: category=${category.key}/${category.title}, tag=${tag.key}/${tag.title}")

        val filtered = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category, tag)))
        println("COSPLAYTELE filter category+tag: ${filtered.size} items")
        assertTrue(filtered.isNotEmpty(), "分类+标签筛选应有结果")
        for (item in filtered) {
            assertTrue(item.tags.any { it.key == category.key }, "筛选结果应包含所选分类 ${item.url}")
            assertTrue(item.tags.any { it.key == tag.key }, "筛选结果应包含所选标签 ${item.url}")
        }

        val excluded = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tagsExclude = setOf(tag)),
        )
        println("COSPLAYTELE filter exclude ${tag.key}: ${excluded.size} items")
        assertTrue(excluded.isNotEmpty(), "排除标签后应仍有结果")
        assertTrue(
            excluded.none { item -> item.tags.any { it.key == tag.key } },
            "排除标签的结果不应包含 ${tag.key}",
        )

        val seed = filtered.first()
        val details = parser.getDetails(seed)
        println("COSPLAYTELE details: ${details.title}, tags=${details.tags.size}, authors=${details.authors}")
        assertTrue(details.title.isNotBlank())
        assertEquals(seed.id, details.id)
        assertEquals(seed.url, details.url)
        assertTrue(details.tags.isNotEmpty(), "详情应带分类/标签")
        assertEquals(ContentRating.ADULT, details.contentRating)
        val chapter = details.chapters.orEmpty().single()
        assertEquals("Gallery", chapter.title)
        assertEquals(seed.url, chapter.url)

        val pages = parser.getPages(chapter)
        println("COSPLAYTELE gallery: ${pages.size} pages")
        assertTrue(pages.isNotEmpty(), "图集应提取到图片")
        assertTrue(pages.all { it.url.startsWith("http") })
        assertEquals(pages.size, pages.map { it.id }.toSet().size, "页面 ID 应唯一")
        assertEquals(pages.size, pages.map { it.url }.toSet().size, "图片 URL 应唯一")

        for (page in listOf(pages.first(), pages.last())) {
            val requestBuilder = Request.Builder()
                .url(page.url)
                .header("Range", "bytes=0-1024")
                .tag(ContentSource::class.java, parser.source)
            val headers = parser.getRequestHeaders()
            for (name in headers.names()) {
                requestBuilder.header(name, headers[name].orEmpty())
            }
            context.httpClient.newCall(requestBuilder.build()).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                println("COSPLAYTELE image ${page.url}: ${response.code} $contentType")
                assertTrue(response.isSuccessful, "图片不可访问: ${page.url} -> ${response.code}")
                assertTrue(contentType.startsWith("image/"), "图片响应类型错误: ${page.url} -> $contentType")
            }
        }

        val routeTags = listOfNotNull(
            details.tags.firstOrNull { it.key.startsWith("category:") },
            details.tags.firstOrNull { it.key.startsWith("tag:") },
        ).toSet()
        val routeFilter = ContentListFilter(tags = routeTags)
        val routed = parser.getListPage(1, SortOrder.NEWEST, routeFilter)
        println("COSPLAYTELE detail tags routed: ${routeFilter.tags.map { it.key }} -> ${routed.size} items")
        assertTrue(routed.isNotEmpty(), "详情标签应可回传筛选")
        for (item in routed) {
            assertTrue(
                routeTags.all { tagItem -> item.tags.any { it.key == tagItem.key } },
                "详情标签筛选结果应包含所选分类与标签 ${item.url}",
            )
        }
    }
}
