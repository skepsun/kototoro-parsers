package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * 大人漫画（drmh3）在线验证（默认跳过）：DRMH3_INTEGRATION_TEST=1。
 * 覆盖更新流/分类分页、分类+状态+排序筛选、搜索与垃圾词、详情目录、首尾图片可访问性。
 */
@EnabledIfEnvironmentVariable(named = "DRMH3_INTEGRATION_TEST", matches = "1")
class Drmh3IntegrationTest {

    private val parser = Drmh3(ContentLoaderContextMock)

    @Test
    fun listPaginationFiltersAndOutOfRangeWork() = runBlocking {
        val first = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        check(first.isNotEmpty()) { "默认列表为空" }
        check(first.size == LIST_PAGE_SIZE) { "默认第一页应有 $LIST_PAGE_SIZE 条，实际 ${first.size}" }
        check(first.map { it.url }.toSet().size == first.size) { "第一页存在重复作品" }
        check(first.all { !it.coverUrl.isNullOrBlank() }) { "第一页存在无封面作品" }

        val second = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter.EMPTY)
        check(second.isNotEmpty()) { "分类第 2 页为空" }
        check(second.size <= LIST_PAGE_SIZE) { "第 2 页条数异常: ${second.size}" }
        check(second.map { it.url }.toSet().intersect(first.map { it.url }.toSet()).isEmpty()) {
            "第 2 页与第 1 页内容重叠"
        }

        val beyond = parser.getListPage(9999, SortOrder.UPDATED, ContentListFilter.EMPTY)
        check(beyond.isEmpty()) { "越界页应返回空列表，实际 ${beyond.size} 条" }

        val categoryTag = ContentTag("韩漫", "韩漫", parser.source)
        val filtered = parser.getListPage(
            1,
            SortOrder.POPULARITY,
            ContentListFilter(
                tags = setOf(categoryTag),
                states = setOf(ContentState.FINISHED),
            ),
        )
        check(filtered.isNotEmpty()) { "韩漫 + 已完结 + 按阅读（hits）筛选为空" }
        check(filtered.size <= LIST_PAGE_SIZE) { "筛选结果条数异常: ${filtered.size}" }
        println(
            "[DRMH3] list ok: first=${first.size}, second=${second.size}, " +
                "filtered=${filtered.size}, sample=${first.first().title}",
        )
    }

    @Test
    fun searchHitsAndGarbageQueriesWork() = runBlocking {
        val filter = ContentListFilter(query = "秘密")
        val first = parser.getListPage(1, SortOrder.UPDATED, filter)
        check(first.isNotEmpty()) { "搜索「秘密」没有结果" }
        check(first.size <= LIST_PAGE_SIZE) { "搜索第一页条数异常: ${first.size}" }

        val second = parser.getListPage(2, SortOrder.UPDATED, filter)
        check(second.isNotEmpty()) { "搜索「秘密」第 2 页为空" }
        check(second.map { it.url }.toSet().intersect(first.map { it.url }.toSet()).isEmpty()) {
            "搜索第 2 页与第 1 页内容重叠"
        }

        listOf("qzxwvutrr", "不存在的漫画xyz987").forEach { garbage ->
            val result = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = garbage))
            check(result.isEmpty()) { "垃圾关键词「$garbage」应返回空列表，实际 ${result.size} 条" }
        }
        println(
            "[DRMH3] search ok: first=${first.size}, second=${second.size}, sample=${first.first().title}",
        )
    }

    @Test
    fun detailsChaptersAndFirstLastImageAccessible() = runBlocking {
        val found = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "秘密"))
        check(found.isNotEmpty()) { "搜索「秘密」没有可用于详情验证的结果" }
        val target = found.first()
        check(target.title.isNotBlank()) { "搜索结果标题为空: ${target.url}" }
        checkNotNull(target.coverUrl) { "搜索结果封面为空: ${target.url}" }

        val details = parser.getDetails(target)
        check(details.title.isNotBlank()) { "详情标题为空: ${target.url}" }
        check(!details.title.contains('《') && !details.title.contains('》')) {
            "详情标题仍带书名号: ${details.title}"
        }
        checkNotNull(details.coverUrl) { "详情封面为空: ${target.url}" }
        val chapters = details.chapters.orEmpty()
        check(chapters.isNotEmpty()) { "章节列表为空: ${target.url}" }
        val numbers = chapters.map { it.number }
        check(numbers.zipWithNext().all { (a, b) -> a <= b }) {
            "章节序号不是升序: ${numbers.take(10)}"
        }
        val known = numbers.filter { it > 0f }
        check(known.isNotEmpty() && known.first() == 1f) {
            "章节序号未从 1 开始: ${numbers.take(10)}"
        }

        val pages = parser.getPages(chapters.first())
        check(pages.isNotEmpty()) { "阅读页没有图片: ${chapters.first().url}" }
        check(pages.all { it.url.isNotBlank() }) { "阅读页存在空图片地址" }
        check(pages.map { it.id }.toSet().size == pages.size) { "阅读页图片 ID 不唯一" }
        listOf(pages.first(), pages.last()).forEach { page ->
            val pageUrl = parser.getPageUrl(page)
            val response = ContentLoaderContextMock.httpClient.newCall(
                Request.Builder().url(pageUrl).head().build(),
            ).await()
            response.use {
                check(it.isSuccessful) { "图片不可访问 $pageUrl: HTTP ${it.code}" }
                val type = it.header("Content-Type").orEmpty()
                check(type.startsWith("image/")) { "图片响应类型异常 $pageUrl: $type" }
            }
        }
        println(
            "[DRMH3] details ok: ${details.title}, chapters=${chapters.size}, pages=${pages.size}, " +
                "first=${pages.first().url}, last=${pages.last().url}",
        )
    }

    private companion object {
        private const val LIST_PAGE_SIZE = 24
    }
}
