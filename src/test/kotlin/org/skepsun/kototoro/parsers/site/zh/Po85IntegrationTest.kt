package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 85PO 在线验证（默认跳过）：`PO85_INTEGRATION_TEST=1`。
 *
 * 区分「关键词没生效」和「搜索翻页重复第 1 页」两种情况。
 * 关键词取自存档核对时确认过的查询（`/search/トイレ/` 有真实结果页）。
 */
@EnabledIfEnvironmentVariable(named = "PO85_INTEGRATION_TEST", matches = "1")
class Po85IntegrationTest {

    private val parser = Po85(ContentLoaderContextMock)

    private suspend fun page(page: Int, query: String?): List<Content> {
        val items = parser.getListPage(page, SortOrder.NEWEST, ContentListFilter(query = query))
        delay(1_000)
        return items
    }

    @Test
    fun `page size matches what the site returns`() = runBlocking {
        val firstPage = page(1, "台湾")
        assertEquals(
            firstPage.size,
            parser.pageSize,
            "[PO85] pageSize 必须等于站点每页条数，否则 offset→page 换算会跳页（实际返回 ${firstPage.size} 条）",
        )
    }

    @Test
    fun `search results depend on the keyword`() = runBlocking {
        val browse = page(1, null)
        check(browse.isNotEmpty()) { "[PO85] 浏览列表为空" }

        val toilet = page(1, "トイレ")
        check(toilet.isNotEmpty()) { "[PO85] 搜索 トイレ 无结果" }

        val chijo = page(1, "痴女")
        check(chijo.isNotEmpty()) { "[PO85] 搜索 痴女 无结果" }

        println("[PO85] browse=${browse.size} トイレ=${toilet.size} 痴女=${chijo.size}")
        println("[PO85] トイレ 前三：${toilet.take(3).map { it.title }}")
        println("[PO85] 痴女 前三：${chijo.take(3).map { it.title }}")

        check(toilet.mapTo(HashSet()) { it.url } != browse.mapTo(HashSet()) { it.url }) {
            "[PO85] 搜索结果就是浏览列表（关键词被忽略）：${toilet.take(3).map { it.title }}"
        }
        check(toilet.mapTo(HashSet()) { it.url } != chijo.mapTo(HashSet()) { it.url }) {
            "[PO85] 两个关键词返回同一批：${toilet.take(3).map { it.title }}"
        }
        check(toilet.any { it.title.contains("トイレ") }) {
            "[PO85] トイレ 结果里没有一条标题含关键词：${toilet.take(5).map { it.title }}"
        }
    }

    @Test
    fun `search pagination returns a different page`() = runBlocking {
        val first = page(1, "トイレ")
        check(first.isNotEmpty()) { "[PO85] 搜索 トイレ 第 1 页为空" }

        val second = page(2, "トイレ")
        check(second.isNotEmpty()) { "[PO85] 搜索 トイレ 第 2 页为空（/search/<q>/2/ 不被站点识别？）" }

        val overlap = first.mapTo(HashSet()) { it.url }.intersect(second.mapTo(HashSet()) { it.url })
        println("[PO85] page1=${first.size} page2=${second.size} overlap=${overlap.size}")
        println("[PO85] page2 前三：${second.take(3).map { it.title }}")

        check(overlap.size < minOf(first.size, second.size) / 2) {
            "[PO85] 搜索第 2 页与第 1 页几乎相同（翻页参数不生效）：${second.take(3).map { it.title }}"
        }
    }
}
