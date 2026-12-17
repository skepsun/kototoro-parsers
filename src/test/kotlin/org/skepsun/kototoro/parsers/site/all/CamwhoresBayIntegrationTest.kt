package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents

/**
 * CamwhoresBay 在线验证（默认跳过）：`CAMWHORESBAY_INTEGRATION_TEST=1`。
 *
 * 请求通过 `ContentLoaderContextMock` 的网络配置与环境变量代理执行。
 * 播放直链包含文件哈希，日志与异常消息只用文件名或脱敏后的地址，不输出完整直链。
 */
@EnabledIfEnvironmentVariable(named = "CAMWHORESBAY_INTEGRATION_TEST", matches = "1")
class CamwhoresBayIntegrationTest {

    private val parser = CamwhoresBay(ContentLoaderContextMock)

    private suspend fun pause() = delay(600)

    private fun redact(text: String?): String {
        return text.orEmpty()
            .replace(Regex("""(get_file/\d+/)[^/\s]+"""), "$1REDACTED")
            .replace(Regex("""(license_code['":\s]+)[^,\s}]+"""), "$1REDACTED")
    }

    private fun streamName(url: String): String =
        url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: NotFoundException) {
        throw e
    } catch (e: Exception) {
        // 不保留原始异常作为 cause，避免异常链泄露播放地址中的哈希。
        throw AssertionError(
            "[CAMWHORESBAY] $label 失败: ${e.javaClass.simpleName}: ${redact(e.message)}",
        )
    }

    @Test
    fun `list sort pages filters and out of range paging work`() = runBlocking {
        val relevance = attempt("默认列表") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        }
        assertTrue(relevance.isNotEmpty(), "[CAMWHORESBAY] 默认列表为空")
        assertTrue(relevance.size <= 80, "[CAMWHORESBAY] 默认列表数量异常: ${relevance.size}")
        val first = relevance.first()
        assertTrue(first.title.isNotBlank(), "[CAMWHORESBAY] 列表标题为空")
        assertTrue(first.url.startsWith("/videos/"), "[CAMWHORESBAY] 列表相对地址异常: ${first.url}")
        assertTrue(
            first.publicUrl.startsWith("https://www.camwhoresbay.com/videos/"),
            "[CAMWHORESBAY] 列表公开地址异常",
        )
        assertNotNull(first.coverUrl, "[CAMWHORESBAY] 列表封面为空")
        assertTrue(
            first.coverUrl.orEmpty().startsWith("https://"),
            "[CAMWHORESBAY] 列表封面地址异常",
        )
        assertTrue(
            first.description?.contains("时长") == true,
            "[CAMWHORESBAY] 列表时长未解析: ${first.description}",
        )
        pause()

        val page2 = attempt("第二页") {
            parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        }
        assertTrue(page2.isNotEmpty(), "[CAMWHORESBAY] 第二页为空")
        assertTrue(
            page2.first().id !in relevance.map { it.id }.toSet(),
            "[CAMWHORESBAY] 第二页与第一页重复",
        )
        pause()

        val sortedResults = linkedMapOf<SortOrder, Set<Long>>()
        for (order in listOf(SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RATING)) {
            val sorted = attempt("排序 $order") {
                parser.getListPage(1, order, ContentListFilter.EMPTY)
            }
            assertTrue(sorted.isNotEmpty(), "[CAMWHORESBAY] 排序 $order 为空")
            sortedResults[order] = sorted.map { it.id }.toSet()
            pause()
        }
        assertTrue(
            sortedResults.values.any { it != relevance.map { item -> item.id }.toSet() },
            "[CAMWHORESBAY] 所有排序返回相同列表（排序参数可能未生效）",
        )

        // 首页分页元数据已缓存，越界页直接返回空，不触发站点 403。
        assertTrue(
            attempt("越界页") {
                parser.getListPage(9_999_999, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
            }.isEmpty(),
        )

        val options = attempt("筛选项") {
            parser.getFilterOptions()
        }
        assertTrue(
            options.availableTags.size in 20..120,
            "[CAMWHORESBAY] 筛选项数量: ${options.availableTags.size}",
        )
        assertTrue(
            options.availableTags.any { it.key == "category:asian" },
            "[CAMWHORESBAY] 缺少 Asian 分类",
        )
        val category = options.availableTags.first { it.key == "category:asian" }
        val byCategory = attempt("分类 ${category.key}") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(byCategory.isNotEmpty(), "[CAMWHORESBAY] 分类 ${category.key} 无结果")
        assertTrue(
            byCategory.all { it.url.startsWith("/videos/") },
            "[CAMWHORESBAY] 分类列表地址异常",
        )
        pause()
        assertTrue(
            attempt("分类越界页") {
                parser.getListPage(
                    9_999_999,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(category)),
                )
            }.isEmpty(),
        )
        println(
            "[CAMWHORESBAY] list=${relevance.size} page2=${page2.size} " +
                "categories=${options.availableTags.size} categoryAsian=${byCategory.size}",
        )
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("搜索 asian") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "asian"))
        }
        assertTrue(hits.isNotEmpty(), "[CAMWHORESBAY] 搜索 asian 无结果")
        assertTrue(hits.size <= 80, "[CAMWHORESBAY] 搜索结果数量异常: ${hits.size}")
        assertTrue(
            hits.any { it.title.contains("asian", ignoreCase = true) },
            "[CAMWHORESBAY] 搜索 asian 结果没有标题命中: ${hits.take(5).map { it.title }}",
        )
        pause()

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $garbage") {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = garbage))
            }
            assertTrue(
                result.isEmpty(),
                "[CAMWHORESBAY] 垃圾词 $garbage 返回了 ${result.size} 条",
            )
            pause()
        }

        val options = attempt("筛选项") { parser.getFilterOptions() }
        val category = options.availableTags.first { it.key == "category:asian" }
        val filtered = attempt("搜索 korean + 分类") {
            parser.getListPage(
                1,
                SortOrder.RELEVANCE,
                ContentListFilter(query = "korean", tags = setOf(category)),
            )
        }
        assertTrue(filtered.isNotEmpty(), "[CAMWHORESBAY] 搜索 korean + Asian 分类无结果")
        println(
            "[CAMWHORESBAY] search asian=${hits.size} filtered=${filtered.size} garbage=0",
        )
    }

    @Test
    fun `detail tags route back to list and mp4 supports range requests`() = runBlocking {
        val item = attempt("列表") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        }.first()
        pause()
        val details = attempt("详情") { parser.getDetails(item) }
        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertTrue(details.title.isNotBlank(), "[CAMWHORESBAY] 详情标题为空")
        assertNotNull(details.coverUrl, "[CAMWHORESBAY] 详情封面为空")
        assertTrue(
            details.coverUrl.orEmpty().startsWith("https://"),
            "[CAMWHORESBAY] 详情封面地址异常",
        )
        assertTrue(
            details.rating == RATING_UNKNOWN || details.rating in 0f..1f,
            "[CAMWHORESBAY] 详情评分越界: ${details.rating}",
        )
        assertTrue(details.tags.isNotEmpty(), "[CAMWHORESBAY] 详情标签为空")
        assertTrue(
            details.tags.any { it.key.startsWith("category:") },
            "[CAMWHORESBAY] 详情缺少分类标签",
        )
        val chapter = details.chapters?.singleOrNull()
            ?: throw AssertionError("[CAMWHORESBAY] 章节应当只有一个")
        assertEquals("Watch", chapter.title)
        assertTrue(chapter.uploadDate > 0L, "[CAMWHORESBAY] 章节上传时间为空")
        pause()

        val clicked = details.tags.first { it.key.startsWith("category:") }
        val byTag = attempt("详情标签 ${clicked.key} 路由") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
        }
        assertTrue(byTag.isNotEmpty(), "[CAMWHORESBAY] 详情标签 ${clicked.key} 路由无结果")
        pause()

        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertTrue(pages.isNotEmpty(), "[CAMWHORESBAY] getPages 未返回视频流")
        assertTrue(
            pages.all { it.url.startsWith("https://www.camwhoresbay.com/get_file/") },
            "[CAMWHORESBAY] 播放地址不在站点域",
        )
        assertTrue(
            pages.all { it.url.substringBefore('?').trimEnd('/').endsWith(".mp4") },
            "[CAMWHORESBAY] 播放地址不是 MP4",
        )
        for (page in pages) {
            assertNotNull(page.preview, "[CAMWHORESBAY] 播放页缺少预览图")
            assertEquals(
                UserAgents.CHROME_DESKTOP,
                page.headers?.get("User-Agent"),
                "[CAMWHORESBAY] 播放页缺少桌面 UA",
            )
            assertEquals(
                "https://www.camwhoresbay.com/",
                page.headers?.get("Referer"),
                "[CAMWHORESBAY] 播放页缺少站点 Referer",
            )
        }

        val parserHeaders = parser.getRequestHeaders()
        for (page in listOf(pages.first(), pages.last())) {
            val request = Request.Builder()
                .get()
                .url(page.url)
                .header("Range", "bytes=0-2047")
                .apply {
                    for (name in parserHeaders.names()) {
                        parserHeaders[name]?.let { header(name, it) }
                    }
                    page.headers.orEmpty().forEach { (name, value) -> header(name, value) }
                }
                .build()
            val name = streamName(page.url)
            try {
                ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
                    assertEquals(206, response.code, "[CAMWHORESBAY] $name 不是 206")
                    assertTrue(
                        response.header("Content-Type").orEmpty().lowercase().startsWith("video/mp4"),
                        "[CAMWHORESBAY] $name 响应类型: ${response.header("Content-Type")}",
                    )
                    assertEquals(2048, response.body.bytes().size)
                }
            } catch (e: AssertionError) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw AssertionError(
                    "[CAMWHORESBAY] 播放流 $name 请求失败: " +
                        "${e.javaClass.simpleName}: ${redact(e.message)}",
                )
            }
            pause()
        }
        println(
            "[CAMWHORESBAY] detail=${details.title.take(30)} tags=${details.tags.size} " +
                "qualities=${pages.size} streams=${pages.map { streamName(it.url) }}",
        )
    }
}
