package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType

/**
 * SinParty 线上冒烟（默认关闭）。
 *
 * ```
 * env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY \
 *   SINPARTY_INTEGRATION_TEST=1 ./gradlew test --tests "*SinPartyIntegrationTest"
 * ```
 * 只验证真实列表、搜索、筛选选项、详情与 HLS/封面可访问，不锁定易变的在线人数和条目数。
 */
@EnabledIfEnvironmentVariable(named = "SINPARTY_INTEGRATION_TEST", matches = "1")
class SinPartyIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = SinParty(context)

    @Test
    fun `list returns public live rooms`() = runBlocking {
        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        println("list: ${list.size} items, first=${list.firstOrNull()?.title}")
        assertTrue(list.isNotEmpty(), "SinParty 当前没有公开在线房间")
        assertTrue(list.all { it.source == parser.source })
        assertTrue(list.all { it.publicUrl.startsWith("https://www.sinparty.com/") })
        assertTrue(list.all { it.url.startsWith("/") && it.url.contains("user_hash=") })
        assertTrue(list.any { !it.coverUrl.isNullOrBlank() }, "公开列表应至少有条目带封面")
    }

    @Test
    fun `search works and garbage query returns empty`() = runBlocking {
        val browse = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        val first = browse.first()
        val slug = first.url.substringAfter('/').substringBefore('?')
        val prefix = slug.take(4)
        val found = parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = prefix))
        println("search prefix $prefix: ${found.size} items")
        assertTrue(found.isNotEmpty(), "前缀 $prefix 应能搜到在线房间")
        assertTrue(found.all { it.publicUrl.startsWith("https://www.sinparty.com/") })

        val garbage = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "zqxjvbnmkqwerty"),
        )
        assertTrue(garbage.isEmpty(), "垃圾查询必须返回空列表: ${garbage.map { it.title }}")
    }

    @Test
    fun `filter options expose site filter groups`() = runBlocking {
        val options = parser.getFilterOptions()
        println("filters: ${options.effectiveTagGroups.size} groups, ${options.availableTags.size} tags")
        assertTrue(options.availableTags.isNotEmpty())
        assertTrue(
            options.effectiveTagGroups.any { group -> group.tags.any { it.key.startsWith("category:") } },
            "筛选应包含站点分类",
        )
        assertTrue(options.availableContentTypes.contains(ContentType.HENTAI_VIDEO))
        assertTrue(options.availableLocales.isNotEmpty())
    }

    @Test
    fun `details pages and cover are reachable`() = runBlocking {
        val browse = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(browse.isNotEmpty(), "SinParty 当前没有公开在线房间")
        for (item in listOf(browse.first(), browse.last())) {
            val details = parser.getDetails(item)
            val chapter = details.chapters?.singleOrNull()
                ?: error("Expected exactly one chapter for ${item.publicUrl}")
            assertEquals("Live", chapter.title)
            assertTrue(
                !details.description.isNullOrBlank() || details.tags.isNotEmpty(),
                "详情应包含简介或标签: ${details.publicUrl}",
            )
            val page = parser.getPages(chapter).single()
            val hlsRequest = Request.Builder()
                .url(page.url)
                .apply {
                    page.headers?.forEach { (name, value) -> header(name, value) }
                }
                .tag(ContentSource::class.java, parser.source)
                .build()
            val body = context.httpClient.newCall(hlsRequest).execute().use { response ->
                val text = response.body?.string().orEmpty()
                println("pages: ${details.title} -> ${page.url} (${response.code})")
                assertEquals(200, response.code, "播放地址不可用: ${page.url}")
                text
            }
            assertTrue(
                body.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U"),
                "播放响应不是 HLS 清单: ${page.url}",
            )

            val coverUrl = details.coverUrl ?: error("Expected cover for ${details.publicUrl}")
            val coverRequest = Request.Builder()
                .url(coverUrl)
                .tag(ContentSource::class.java, parser.source)
                .build()
            context.httpClient.newCall(coverRequest).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                println("cover: $coverUrl (${response.code}, $contentType)")
                assertTrue(response.code in 200..399, "封面不可用: $coverUrl -> ${response.code}")
                assertTrue(contentType.startsWith("image/"), "封面响应类型异常: $contentType")
            }
        }
    }
}
