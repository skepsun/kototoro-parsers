package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.generateUid

// 快看漫画在线验证（默认跳过）：KUAIKAN_INTEGRATION_TEST=1。
// 覆盖列表翻页去重、排序、题材、搜索兜底过滤、详情锁定标记与免费章节图片可访问性。
@EnabledIfEnvironmentVariable(named = "KUAIKAN_INTEGRATION_TEST", matches = "1")
class KuaikanManhuaIntegrationTest {

    private val parser = KuaikanManhua(ContentLoaderContextMock)

    @Test
    fun exploreListSearchDetailsAndPages() = runBlocking {
        val first = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        check(first.isNotEmpty()) { "人气列表为空" }
        check(first.all { it.coverUrl != null && it.url.startsWith("/web/topic/") }) {
            "列表条目缺少封面或详情路径"
        }

        val second = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        check(second.isNotEmpty()) { "第 2 页为空" }
        check(second.map { it.id }.intersect(first.map { it.id }.toSet()).isEmpty()) {
            "第 2 页与第 1 页重复"
        }

        val updated = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        check(updated.isNotEmpty()) { "更新时间排序为空" }

        val tag = parser.getFilterOptions().availableTags.first { it.key == "20" }
        val tagged = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag)))
        check(tagged.isNotEmpty()) { "题材筛选（恋爱）为空" }

        val search = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "错撩"))
        check(search.isNotEmpty()) { "搜索“错撩”为空" }
        val seed = search.firstOrNull {
            it.id == parser.generateUid("/web/topic/21881/") || it.title == "错撩"
        } ?: error("搜索“错撩”未命中目标作品: ${search.map { it.title }}")
        check(
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "zzqxjvkwp")).isEmpty(),
        ) { "垃圾查询 zzqxjvkwp 不应返回结果" }
        check(
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "qwertyuiop987654")).isEmpty(),
        ) { "垃圾查询 qwertyuiop987654 不应返回结果" }

        val details = parser.getDetails(seed)
        val chapters = details.chapters.orEmpty()
        check(chapters.isNotEmpty()) { "详情章节为空: ${details.url}" }
        check(chapters.any { it.title?.startsWith("🔒 ") == true }) {
            "详情目录没有锁定章标记: ${chapters.map { it.title }}"
        }
        check(chapters.any { !it.title.orEmpty().startsWith("🔒 ") }) {
            "详情目录没有免费章: ${chapters.map { it.title }}"
        }

        val freeChapters = chapters.filterNot { it.title.orEmpty().startsWith("🔒 ") }
        var pages = emptyList<ContentPage>()
        for (chapter in freeChapters.take(3)) {
            val result = runCatching { parser.getPages(chapter) }
            val value = result.getOrNull()
            if (!value.isNullOrEmpty()) {
                pages = value
                break
            }
            val error = result.exceptionOrNull()
            if (error is AuthRequiredException) {
                continue
            }
            throw error ?: IllegalStateException("免费章节没有图片: ${chapter.url}")
        }
        check(pages.isNotEmpty()) { "免费章节没有可读图片: ${freeChapters.map { it.url }}" }

        val samples = listOf(pages.first(), pages.last()).distinctBy { it.url }
        for (page in samples) {
            val url = parser.getPageUrl(page)
            val request = Request.Builder().url(url).get().apply {
                page.headers?.forEach { (name, value) -> header(name, value) }
            }.build()
            withContext(Dispatchers.IO) {
                ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
                    check(response.isSuccessful) { "图片不可访问 $url: HTTP ${response.code}" }
                    val type = response.header("Content-Type").orEmpty()
                    check(type.startsWith("image/")) { "图片类型异常 $url: $type" }
                }
            }
        }
    }
}
