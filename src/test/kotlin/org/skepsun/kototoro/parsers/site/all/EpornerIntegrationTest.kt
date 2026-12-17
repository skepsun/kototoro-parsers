package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * Eporner 在线验证（默认跳过）：`EPORNER_INTEGRATION_TEST=1`。
 *
 * 站点与媒体 CDN 直连会超时，需要通过环境变量代理（`http_proxy`/`https_proxy`）运行。
 * MP4 直链含时间戳/IP 令牌，日志只输出文件名，不输出完整地址。
 */
@EnabledIfEnvironmentVariable(named = "EPORNER_INTEGRATION_TEST", matches = "1")
class EpornerIntegrationTest {

    private val parser = Eporner(ContentLoaderContextMock)

    private suspend fun pause() = delay(600)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: NotFoundException) {
        throw e
    } catch (e: Exception) {
        throw AssertionError("[EPORNER] $label 失败: ${e.javaClass.simpleName}: ${e.message?.substringBefore('?')}")
    }

    @Test
    fun `list sort pages and category filter work`() = runBlocking {
        val newest = attempt("最新列表") { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertEquals(20, newest.size)
        assertTrue(newest.all { it.title.isNotBlank() && it.url.startsWith("/video-") })
        assertTrue(newest.first().coverUrl.orEmpty().startsWith("https://"))
        pause()
        val page2 = attempt("第二页") { parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertTrue(page2.isNotEmpty() && page2.first().id != newest.first().id)
        pause()
        for (order in parser.availableSortOrders) {
            val sorted = attempt("排序 $order") { parser.getListPage(1, order, ContentListFilter.EMPTY) }
            assertTrue(sorted.isNotEmpty(), "[EPORNER] 排序 $order 为空")
            pause()
        }
        assertTrue(
            attempt("越界页") { parser.getListPage(2_000_000, SortOrder.NEWEST, ContentListFilter.EMPTY) }.isEmpty(),
        )
        pause()

        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 20..120, "[EPORNER] 筛选项数量: ${options.availableTags.size}")
        val category = options.availableTags.first()
        val byCategory = attempt("分类 ${category.key}") {
            parser.getListPage(1, SortOrder.POPULARITY_WEEK, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(byCategory.isNotEmpty(), "[EPORNER] 分类 ${category.key} 无结果")
        pause()
        val categoryOutOfRange = attempt("分类越界页") {
            parser.getListPage(9_999_999, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categoryOutOfRange.isEmpty())
        pause()
        val missing = ContentTag("x", "cat:zzqxjvkwp-not-a-category", parser.source)
        try {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(missing)))
            throw AssertionError("[EPORNER] 不存在的分类应抛 NotFoundException 而不是回退首页推荐")
        } catch (_: NotFoundException) {
            // 预期
        }
        println("[EPORNER] list=${newest.size} categories=${options.availableTags.size} first=${category.key}")
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("真实关键字") {
            parser.getListPage(1, SortOrder.POPULARITY_WEEK, ContentListFilter(query = "massage"))
        }
        assertTrue(hits.isNotEmpty(), "[EPORNER] 搜索 massage 无结果")
        pause()
        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $garbage") {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage))
            }
            assertTrue(result.isEmpty(), "[EPORNER] 垃圾词 $garbage 返回了 ${result.size} 条")
            pause()
        }
        println("[EPORNER] search massage=${hits.size} garbage=0")
    }

    @Test
    fun `detail tags route back to list and mp4 supports range requests`() = runBlocking {
        val item = attempt("列表") {
            parser.getListPage(1, SortOrder.POPULARITY_WEEK, ContentListFilter.EMPTY)
        }.first()
        val details = attempt("详情") { parser.getDetails(item) }
        assertTrue(details.title.isNotBlank())
        assertTrue(details.tags.isNotEmpty(), "[EPORNER] 详情标签为空")
        val chapter = details.chapters?.singleOrNull() ?: throw AssertionError("[EPORNER] 章节应当只有一个")
        pause()
        val clicked = details.tags.first { it.key.startsWith("cat:") }
        val byTag = attempt("详情标签 ${clicked.key} 路由") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
        }
        assertTrue(byTag.isNotEmpty())
        pause()

        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertTrue(pages.isNotEmpty(), "[EPORNER] 无 MP4")
        for (page in listOf(pages.first(), pages.last())) {
            val request = Request.Builder().get().url(page.url)
                .header("Range", "bytes=0-2047")
                .apply { page.headers.orEmpty().forEach { (k, v) -> header(k, v) } }
                .build()
            val name = page.url.substringBefore('?').substringAfterLast('/')
            ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
                assertEquals(206, response.code, "[EPORNER] $name 不是 206")
                assertTrue(
                    response.header("Content-Type").orEmpty().startsWith("video/mp4"),
                    "[EPORNER] $name 响应类型: ${response.header("Content-Type")}",
                )
                assertEquals(2048, response.body.bytes().size)
            }
            pause()
        }
        println("[EPORNER] detail=${details.title.take(30)} tags=${details.tags.size} qualities=${pages.size}")
    }
}
