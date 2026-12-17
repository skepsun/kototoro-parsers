package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * EroASMR 在线验证（默认跳过）：`EROASMR_INTEGRATION_TEST=1`。
 *
 * 本环境直连偶发 TLS/连接超时，需要通过环境变量代理（`http_proxy`/`https_proxy`）运行。
 * 日志只输出媒体文件名，不输出完整地址。
 */
@EnabledIfEnvironmentVariable(named = "EROASMR_INTEGRATION_TEST", matches = "1")
class EroAsmrIntegrationTest {

    private val parser = EroAsmr(ContentLoaderContextMock)

    private suspend fun pause() = delay(600)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: NotFoundException) {
        throw e
    } catch (e: Exception) {
        throw AssertionError("[EROASMR] $label 失败: ${e.javaClass.simpleName}: ${e.message?.substringBefore('?')}")
    }

    @Test
    fun `list sort pages and categories work`() = runBlocking {
        val newest = attempt("最新列表") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(10, newest.size)
        assertTrue(newest.all { it.title.isNotBlank() && it.url.startsWith("/video/") })
        assertTrue(newest.all { it.coverUrl.orEmpty().startsWith("https://") })
        assertTrue(newest.all { it.contentRating == ContentRating.ADULT })
        pause()

        val page2 = attempt("第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(page2.isNotEmpty() && page2.first().id != newest.first().id)
        pause()

        for (order in parser.availableSortOrders) {
            val sorted = attempt("排序 $order") {
                parser.getListPage(1, order, ContentListFilter.EMPTY)
            }
            assertTrue(sorted.isNotEmpty(), "[EROASMR] 排序 $order 为空")
            if (order != SortOrder.NEWEST) {
                pause()
            }
        }
        pause()

        val outOfRange = attempt("越界页") {
            parser.getListPage(2_000_000, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(outOfRange.isEmpty())
        pause()

        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.isNotEmpty(), "[EROASMR] 分类为空")
        assertTrue(options.availableTags.size <= 120, "[EROASMR] 分类数量: ${options.availableTags.size}")
        assertTrue(options.availableTags.all { it.key.startsWith("cat:") && it.title.isNotBlank() })
        val category = options.availableTags.first()
        val byCategory = attempt("分类 ${category.key}") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(byCategory.isNotEmpty(), "[EROASMR] 分类 ${category.key} 无结果")
        pause()

        val categorySorted = attempt("分类排序") {
            parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categorySorted.isNotEmpty())
        pause()

        val categoryOutOfRange = attempt("分类越界页") {
            parser.getListPage(9_999_999, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categoryOutOfRange.isEmpty())
        pause()

        val missing = ContentTag("x", "cat:zzqxjvkwp-not-a-category", parser.source)
        try {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(missing)))
            throw AssertionError("[EROASMR] 不存在的分类应抛 NotFoundException 而不是回退首页推荐")
        } catch (_: NotFoundException) {
            // 预期
        }
        println("[EROASMR] list=${newest.size} categories=${options.availableTags.size} first=${category.key}")
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("真实关键字") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "blonde"))
        }
        assertTrue(hits.isNotEmpty(), "[EROASMR] 搜索 blonde 无结果")
        assertTrue(hits.all { it.url.startsWith("/video/") && it.title.isNotBlank() })
        pause()

        val page2 = attempt("搜索结果第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = "blonde"))
        }
        assertTrue(page2.isNotEmpty() && page2.first().id != hits.first().id)
        pause()

        val category = parser.getFilterOptions().availableTags.firstOrNull { it.key == "cat:sex-roleplays" }
            ?: parser.getFilterOptions().availableTags.first()
        val filtered = attempt("搜索+分类") {
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "blonde", tags = setOf(category)),
            )
        }
        assertTrue(filtered.isNotEmpty(), "[EROASMR] 搜索+分类无结果")
        assertTrue(filtered.all { it.url.startsWith("/video/") })
        pause()

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $garbage") {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage))
            }
            assertTrue(result.isEmpty(), "[EROASMR] 垃圾词 $garbage 返回了 ${result.size} 条")
            pause()
        }

        val outOfRange = attempt("搜索越界页") {
            parser.getListPage(999_999, SortOrder.NEWEST, ContentListFilter(query = "blonde"))
        }
        assertTrue(outOfRange.isEmpty())
        println("[EROASMR] search blonde=${hits.size} filtered=${filtered.size} garbage=0")
    }

    @Test
    fun `detail tags cover and mp4 range work`() = runBlocking {
        val item = attempt("列表") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }.first()
        val details = attempt("详情") { parser.getDetails(item) }
        assertTrue(details.title.isNotBlank())
        assertFalse(details.title.contains("eroasmr.com", ignoreCase = true), "[EROASMR] 标题未清理站点后缀")
        assertTrue(details.coverUrl.orEmpty().startsWith("https://"))
        assertTrue(details.tags.isNotEmpty(), "[EROASMR] 详情标签为空")
        assertTrue(details.tags.all { it.key.startsWith("tag:") && it.key.length > "tag:".length })
        val chapter = details.chapters?.singleOrNull() ?: throw AssertionError("[EROASMR] 章节应当只有一个")
        pause()

        val clicked = details.tags.first()
        val byTag = attempt("详情标签 ${clicked.key} 路由") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
        }
        assertTrue(byTag.isNotEmpty())
        pause()

        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertEquals(1, pages.size, "[EROASMR] 应只有一个 MP4")
        val page = pages.single()
        assertTrue(
            page.url.startsWith("https://") && page.url.substringBefore('?').endsWith(".mp4"),
            "[EROASMR] 非 MP4 地址",
        )
        assertEquals(details.coverUrl, page.preview)
        val pageName = page.url.substringBefore('?').substringAfterLast('/')
        val coverName = details.coverUrl.orEmpty().substringBefore('?').substringAfterLast('/')
        pause()

        val coverRequest = Request.Builder().get().url(details.coverUrl.orEmpty())
            .apply { page.headers.orEmpty().forEach { (k, v) -> header(k, v) } }
            .build()
        ContentLoaderContextMock.httpClient.newCall(coverRequest).execute().use { response ->
            assertEquals(200, response.code, "[EROASMR] 封面 $coverName HTTP ${response.code}")
            assertTrue(
                response.header("Content-Type").orEmpty().startsWith("image/"),
                "[EROASMR] 封面 $coverName 响应类型: ${response.header("Content-Type")}",
            )
        }
        pause()

        val request = Request.Builder().get().url(page.url)
            .header("Range", "bytes=0-2047")
            .apply { page.headers.orEmpty().forEach { (k, v) -> header(k, v) } }
            .build()
        ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
            assertEquals(206, response.code, "[EROASMR] $pageName 不是 206")
            assertTrue(
                response.header("Content-Type").orEmpty().startsWith("video/mp4"),
                "[EROASMR] $pageName 响应类型: ${response.header("Content-Type")}",
            )
            assertEquals(2048, response.body.bytes().size)
        }
        println(
            "[EROASMR] detail=${details.title.take(30)} tags=${details.tags.size} " +
                "pages=${pages.size} media=$pageName",
        )
    }
}
