package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * Xanimu 在线验证（默认跳过）：`XANIMU_INTEGRATION_TEST=1`。
 *
 * 区分「关键词没生效」和「搜索翻页重复第 1 页」两种情况，见 CosxplayIntegrationTest 的说明。
 * 关键词取自存档核对时确认过的查询（`meru the succubus` → 6 条、`Lili tekken` → 56 条）。
 */
@EnabledIfEnvironmentVariable(named = "XANIMU_INTEGRATION_TEST", matches = "1")
class XanimuIntegrationTest {

    private val parser = Xanimu(ContentLoaderContextMock)

    private suspend fun page(page: Int, query: String?): List<Content> {
        val items = parser.getListPage(page, SortOrder.UPDATED, ContentListFilter(query = query))
        delay(1_000)
        return items
    }

    @Test
    fun `search results depend on the keyword`() = runBlocking {
        val browse = page(1, null)
        check(browse.isNotEmpty()) { "[XANIMU] 浏览列表为空（可能被 Cloudflare 拦截）" }

        val meru = page(1, "meru the succubus")
        check(meru.isNotEmpty()) { "[XANIMU] 搜索 meru the succubus 无结果" }

        val lili = page(1, "Lili tekken")
        check(lili.isNotEmpty()) { "[XANIMU] 搜索 Lili tekken 无结果" }

        println("[XANIMU] browse=${browse.size} meru=${meru.size} lili=${lili.size}")
        println("[XANIMU] meru 前三：${meru.take(3).map { it.title }}")
        println("[XANIMU] lili 前三：${lili.take(3).map { it.title }}")

        check(meru.mapTo(HashSet()) { it.url } != browse.mapTo(HashSet()) { it.url }) {
            "[XANIMU] 搜索结果就是浏览列表（关键词被忽略）：${meru.take(3).map { it.title }}"
        }
        check(meru.mapTo(HashSet()) { it.url } != lili.mapTo(HashSet()) { it.url }) {
            "[XANIMU] 两个关键词返回同一批：${meru.take(3).map { it.title }}"
        }
        check(meru.any { it.title.contains("meru", ignoreCase = true) }) {
            "[XANIMU] meru 结果里没有一条标题含关键词：${meru.take(5).map { it.title }}"
        }
    }

    @Test
    fun `search pagination returns a different page`() = runBlocking {
        val first = page(1, "Lili tekken")
        check(first.isNotEmpty()) { "[XANIMU] 搜索 Lili tekken 第 1 页为空" }

        val second = page(2, "Lili tekken")
        check(second.isNotEmpty()) { "[XANIMU] 搜索 Lili tekken 第 2 页为空（翻页 URL 不被站点识别？）" }

        val overlap = first.mapTo(HashSet()) { it.url }.intersect(second.mapTo(HashSet()) { it.url })
        println("[XANIMU] page1=${first.size} page2=${second.size} overlap=${overlap.size}")
        println("[XANIMU] page2 前三：${second.take(3).map { it.title }}")

        check(overlap.size < minOf(first.size, second.size) / 2) {
            "[XANIMU] 搜索第 2 页与第 1 页几乎相同（翻页参数不生效）：${second.take(3).map { it.title }}"
        }
    }
}
