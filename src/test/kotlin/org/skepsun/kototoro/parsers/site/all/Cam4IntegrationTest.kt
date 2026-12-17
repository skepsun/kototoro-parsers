package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentType
import java.util.Locale

/**
 * CAM4 线上冒烟（默认关闭）。
 *
 * ```
 * CAM4_INTEGRATION_TEST=1 http_proxy=http://127.0.0.1:7890 https_proxy=http://127.0.0.1:7890 \
 *   ./gradlew test --tests "*Cam4IntegrationTest"
 * ```
 * 只验证真实列表、搜索、筛选选项、详情与 HLS/封面可访问，不锁定在线人数、房间数或易变标题。
 */
@EnabledIfEnvironmentVariable(named = "CAM4_INTEGRATION_TEST", matches = "1")
class Cam4IntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = Cam4(context)

    @Test
    fun `list returns public live rooms`() = runBlocking {
        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        println("list: ${list.size} items, first=${list.firstOrNull()?.title}")
        assertTrue(list.isNotEmpty(), "CAM4 当前没有公开在线房间")
        assertTrue(list.all { it.source == parser.source })
        assertTrue(list.all { it.publicUrl.startsWith("https://www.cam4.com/u/") })
        assertTrue(list.all { it.url.startsWith("/u/") })
        assertTrue(list.any { !it.coverUrl.isNullOrBlank() }, "公开列表应至少有条目带封面")
        assertTrue(list.any { it.tags.isNotEmpty() }, "公开列表应至少有条目带标签")
    }

    @Test
    fun `search works and garbage query returns empty`() = runBlocking {
        val browse = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(browse.isNotEmpty(), "CAM4 当前没有公开在线房间")
        var searchedPrefix: String? = null
        var found: List<Content> = emptyList()
        for (item in browse.take(12)) {
            val prefix = item.title.filter { it.isLetterOrDigit() }.take(4)
            if (prefix.length < 3) continue
            val result = parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = prefix))
            println("search prefix $prefix: ${result.size} items")
            if (result.isNotEmpty()) {
                searchedPrefix = prefix
                found = result
                break
            }
        }
        assertTrue(found.isNotEmpty(), "应能使用在线房间名前缀搜索到结果，最后前缀=$searchedPrefix")
        assertTrue(found.all { it.source == parser.source })
        assertTrue(found.all { it.publicUrl.startsWith("https://www.cam4.com/u/") })
        assertTrue(found.none { it.url.contains("private") })

        val garbage = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "zqxjvbnmkqwerty"),
        )
        assertTrue(garbage.isEmpty(), "垃圾查询必须返回空列表: ${garbage.map { it.title }}")

        val tooShort = parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "ab"))
        assertTrue(tooShort.isEmpty(), "少于 3 个字符的查询应返回空列表")
    }

    @Test
    fun `filter options expose site filter groups`() = runBlocking {
        val options = parser.getFilterOptions()
        println("filters: ${options.tagGroups.size} groups, ${options.availableTags.size} tags")
        assertTrue(options.availableTags.isNotEmpty())
        assertTrue(options.tagGroups.any { it.title == "Gender" && it.isExclusive })
        assertTrue(options.tagGroups.any { group -> group.tags.any { it.key.startsWith("filter:") } })
        assertTrue(options.tagGroups.any { group -> group.tags.any { it.key.startsWith("tag:") } })
        assertTrue(options.availableContentTypes.contains(ContentType.HENTAI_VIDEO))
        assertTrue(options.availableLocales.contains(Locale.ENGLISH))
    }

    @Test
    fun `details pages hls and cover are reachable`() = runBlocking {
        val browse = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(browse.isNotEmpty(), "CAM4 当前没有公开在线房间")
        var verifiedTitle: String? = null
        var lastFailure: String? = null
        for (item in browse.take(15)) {
            val coverUrl = item.coverUrl
            if (coverUrl.isNullOrBlank()) continue
            val details = try {
                parser.getDetails(item)
            } catch (e: ParseException) {
                lastFailure = "${item.title}: details ${e.shortMessage}"
                println("skip room ${item.title}: ${e.shortMessage}")
                continue
            }
            val chapter = details.chapters?.singleOrNull()
                ?: error("Expected exactly one chapter for ${item.publicUrl}")
            assertEquals("Live", chapter.title)
            val pages = try {
                parser.getPages(chapter)
            } catch (e: ParseException) {
                lastFailure = "${item.title}: pages ${e.shortMessage}"
                println("skip room ${item.title}: ${e.shortMessage}")
                continue
            }
            val page = pages.single()
            val hlsRequest = Request.Builder()
                .url(page.url)
                .apply {
                    page.headers?.forEach { (name, value) -> header(name, value) }
                }
                .tag(ContentSource::class.java, parser.source)
                .build()
            val hlsBody = context.httpClient.newCall(hlsRequest).execute().use { response ->
                println("pages: ${details.title} -> ${page.url} (${response.code})")
                if (response.code != 200) {
                    lastFailure = "${item.title}: HLS HTTP ${response.code}"
                    null
                } else {
                    response.body?.string().orEmpty()
                }
            } ?: continue
            assertTrue(
                hlsBody.removePrefix("\uFEFF").trimStart().startsWith("#EXTM3U"),
                "播放响应不是 HLS 清单: ${page.url}",
            )

            val coverRequest = Request.Builder()
                .url(coverUrl)
                .apply {
                    page.headers?.forEach { (name, value) -> header(name, value) }
                }
                .tag(ContentSource::class.java, parser.source)
                .build()
            context.httpClient.newCall(coverRequest).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                println("cover: $coverUrl (${response.code}, $contentType)")
                assertTrue(response.code in 200..399, "封面不可用: $coverUrl -> ${response.code}")
                assertTrue(contentType.startsWith("image/"), "封面响应类型异常: $contentType")
            }
            verifiedTitle = details.title
            break
        }
        assertTrue(
            verifiedTitle != null,
            "未找到可播放的公开 HLS 房间（已检查前 15 条）: $lastFailure",
        )
    }
}
