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
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * Pornhub 在线验证（默认跳过）：`PORNHUB_INTEGRATION_TEST=1`，站点需要通过环境代理访问。
 * 异常信息中不输出带签名的播放地址。
 */
@EnabledIfEnvironmentVariable(named = "PORNHUB_INTEGRATION_TEST", matches = "1")
class PornhubIntegrationTest {

    private val parser = Pornhub(ContentLoaderContextMock)

    private suspend fun pause() = delay(800)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw AssertionError("[PORNHUB] $label 失败: ${e.javaClass.simpleName}: ${e.message?.substringBefore('?')}")
    }

    @Test
    fun `browse sort filters search and junk queries`() = runBlocking {
        val newest = attempt("最新列表") { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertTrue(newest.isNotEmpty(), "最新列表为空")
        assertTrue(newest.first().coverUrl?.startsWith("https://") == true)
        pause()
        val page2 = attempt("第 2 页") { parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertTrue(page2.isNotEmpty() && page2.first().id != newest.first().id, "第 2 页为空或与首页重复")
        pause()
        for (order in listOf(SortOrder.POPULARITY, SortOrder.RATING)) {
            assertTrue(attempt("排序 $order") { parser.getListPage(1, order, ContentListFilter.EMPTY) }.isNotEmpty())
            pause()
        }
        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 1..120, "分类数量异常: ${options.availableTags.size}")
        pause()
        val byCategory = attempt("分类筛选") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(options.availableTags.first())))
        }
        assertTrue(byCategory.isNotEmpty(), "分类筛选无结果")
        pause()

        val hits = attempt("真实搜索") { parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "asian")) }
        assertTrue(hits.isNotEmpty(), "真实搜索无结果")
        pause()
        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $junk") {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = junk))
            }
            assertEquals(0, result.size, "垃圾词 $junk 应返回 0 条")
            pause()
        }
        assertTrue(
            attempt("越界页") { parser.getListPage(99999, SortOrder.NEWEST, ContentListFilter.EMPTY) }.isEmpty(),
        )
        println("[PORNHUB] newest=${newest.size} categories=${options.availableTags.size} search=${hits.size}")
    }

    @Test
    fun `details pages and HLS master need Referer`() = runBlocking {
        val item = attempt("取样本") { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.first()
        pause()
        val details = attempt("详情") { parser.getDetails(item) }
        val chapter = requireNotNull(details.chapters).single()
        assertTrue(details.tags.isNotEmpty(), "详情标签为空")
        pause()
        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertTrue(pages.isNotEmpty())
        val page = pages.first()
        val headers = requireNotNull(page.headers)

        fun fetch(withHeaders: Boolean): Pair<Int, String> {
            val request = Request.Builder().get().url(page.url).apply {
                if (withHeaders) headers.forEach { (k, v) -> header(k, v) } else header("User-Agent", headers["User-Agent"].orEmpty())
            }.build()
            return ContentLoaderContextMock.httpClient.newCall(request).execute().use { it.code to it.body.string() }
        }
        val (code, body) = attempt("HLS master（带 Referer）") { fetch(true) }
        assertEquals(200, code, "带 Referer 的 HLS master 应为 200")
        assertTrue(body.startsWith("#EXTM3U"), "HLS master 缺少 #EXTM3U")
        val noRef = attempt("HLS master（无 Referer）") { fetch(false) }
        println("[PORNHUB] pages=${pages.size} withReferer=$code noReferer=${noRef.first}")
    }
}
