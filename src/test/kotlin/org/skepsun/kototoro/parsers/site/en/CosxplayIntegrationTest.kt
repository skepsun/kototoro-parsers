package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * Cosxplay 在线验证（默认跳过）：`COSXPLAY_INTEGRATION_TEST=1`。
 *
 * 用来定死「搜索总是同一批」这个反馈到底是哪一种：
 * 1. 关键词根本没生效（搜索结果 = 浏览列表，或两个不同关键词返回同一批）；
 * 2. 关键词生效但翻页重复第 1 页（搜索结果第 2 页与第 1 页相同）。
 * 两个用例分别对应两种情况，失败信息里带前几条标题，便于判断。
 */
@EnabledIfEnvironmentVariable(named = "COSXPLAY_INTEGRATION_TEST", matches = "1")
class CosxplayIntegrationTest {

    private val parser = Cosxplay(ContentLoaderContextMock)

    private suspend fun page(page: Int, query: String?): List<Content> {
        val items = parser.getListPage(page, SortOrder.UPDATED, ContentListFilter(query = query))
        delay(1_000)
        return items
    }

    @Test
    fun `search results depend on the keyword`() = runBlocking {
        val browse = page(1, null)
        check(browse.isNotEmpty()) { "[COSXPLAY] 浏览列表为空（可能被 Cloudflare 拦截）" }

        val asuka = page(1, "asuka")
        check(asuka.isNotEmpty()) { "[COSXPLAY] 搜索 asuka 无结果" }

        val naruto = page(1, "naruto")
        check(naruto.isNotEmpty()) { "[COSXPLAY] 搜索 naruto 无结果" }

        val asukaUrls = asuka.mapTo(LinkedHashSet()) { it.url }
        val narutoUrls = naruto.mapTo(LinkedHashSet()) { it.url }
        println("[COSXPLAY] browse=${browse.size} asuka=${asuka.size} naruto=${naruto.size}")
        println("[COSXPLAY] asuka 前三：${asuka.take(3).map { it.title }}")
        println("[COSXPLAY] naruto 前三：${naruto.take(3).map { it.title }}")

        check(asukaUrls != browse.mapTo(HashSet()) { it.url }) {
            "[COSXPLAY] 搜索 asuka 返回的就是浏览列表（关键词被忽略）：${asuka.take(3).map { it.title }}"
        }
        check(asukaUrls != narutoUrls) {
            "[COSXPLAY] asuka 与 naruto 返回同一批：${asuka.take(3).map { it.title }}"
        }
        check(asuka.any { it.title.contains("asuka", ignoreCase = true) }) {
            "[COSXPLAY] asuka 结果里没有一条标题含关键词：${asuka.take(5).map { it.title }}"
        }
    }

    @Test
    fun `search pagination returns a different page`() = runBlocking {
        val first = page(1, "asuka")
        check(first.isNotEmpty()) { "[COSXPLAY] 搜索 asuka 第 1 页为空" }

        val second = page(2, "asuka")
        check(second.isNotEmpty()) { "[COSXPLAY] 搜索 asuka 第 2 页为空（翻页 URL 不被站点识别？）" }

        val overlap = first.mapTo(HashSet()) { it.url }.intersect(second.mapTo(HashSet()) { it.url })
        println("[COSXPLAY] page1=${first.size} page2=${second.size} overlap=${overlap.size}")
        println("[COSXPLAY] page2 前三：${second.take(3).map { it.title }}")

        check(overlap.size < minOf(first.size, second.size) / 2) {
            "[COSXPLAY] 搜索第 2 页与第 1 页几乎相同（翻页参数不生效）：${second.take(3).map { it.title }}"
        }
    }
}
