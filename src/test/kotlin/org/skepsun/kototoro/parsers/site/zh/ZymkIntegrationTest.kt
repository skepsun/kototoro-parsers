package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid

// 知音漫客在线验证（默认跳过）：ZYMK_INTEGRATION_TEST=1。
// 覆盖列表翻页与去重、三种排序、分类标签、搜索命中/空结果、越界保护、详情目录正序和公开章节首尾图片可访问性。
@EnabledIfEnvironmentVariable(named = "ZYMK_INTEGRATION_TEST", matches = "1")
class ZymkIntegrationTest {

    private val parser = Zymk(ContentLoaderContextMock)

    @Test
    fun exploreListDetailsAndPages() = runBlocking {
        val first = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        check(first.isNotEmpty()) { "人气列表为空" }
        val firstItem = first.first()
        check(firstItem.title.isNotBlank()) { "列表标题为空: ${firstItem.url}" }
        check(firstItem.url.startsWith("/")) { "列表相对地址异常: ${firstItem.url}" }
        check(firstItem.publicUrl.startsWith("https://m.zymk.cn/")) {
            "详情地址异常: ${firstItem.publicUrl}"
        }
        check(firstItem.coverUrl?.startsWith("https://chapter-cover.yyhao.com/file/cover/") == true) {
            "列表封面异常: ${firstItem.coverUrl}"
        }

        val second = parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        check(second.isNotEmpty()) { "第 2 页为空" }
        check(second.map { it.url }.intersect(first.map { it.url }.toSet()).isEmpty()) {
            "第 2 页与第 1 页重复"
        }

        val rating = parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        check(rating.isNotEmpty()) { "评分排序为空" }
        val updated = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        check(updated.isNotEmpty()) { "更新排序为空" }

        val tag = parser.getFilterOptions().availableTags.first { it.key == "5" }
        val tagList = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag)))
        check(tagList.isNotEmpty()) { "热血分类为空" }
        check(tagList.all { it.publicUrl.startsWith("https://m.zymk.cn/") }) {
            "热血分类作品地址异常"
        }

        val search = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "凤逆天下"))
        check(search.any { it.url == "/101/" && it.id == parser.generateUid("/101/") }) {
            "搜索“凤逆天下”未命中 101: ${search.map { it.url }}"
        }
        for (query in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            check(parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = query)).isEmpty()) {
                "垃圾查询 $query 应返回空列表"
            }
        }

        // 上面已用同 order/filter 请求过第 1 页并缓存 total_page，越界页码应直接返回空。
        check(parser.getListPage(999, SortOrder.POPULARITY, ContentListFilter.EMPTY).isEmpty()) {
            "越界页码应返回空列表"
        }

        var detailed: Content? = null
        var chapters = emptyList<ContentChapter>()
        val detailFailures = mutableListOf<String>()
        for (candidate in first.take(5)) {
            val result = try {
                parser.getDetails(candidate)
            } catch (e: ParseException) {
                detailFailures += "${candidate.url}: ${e.message}"
                continue
            } catch (e: HttpStatusException) {
                if (e.statusCode != 404) {
                    throw e
                }
                detailFailures += "${candidate.url}: HTTP 404"
                continue
            }
            val list = result.chapters.orEmpty()
            if (list.isEmpty()) {
                detailFailures += "${candidate.url}: 目录为空"
                continue
            }
            detailed = result
            chapters = list
            break
        }
        val resolved = checkNotNull(detailed) { "前几个候选作品均无可用详情: $detailFailures" }
        check(resolved.title.isNotBlank()) { "详情标题为空: ${resolved.url}" }
        check(resolved.authors.isNotEmpty()) { "作者为空: ${resolved.url}" }
        check(resolved.coverUrl?.startsWith("https://") == true) { "详情封面为空: ${resolved.url}" }
        check(chapters.first().number == 1f) { "目录不是从 1 开始: ${chapters.map { it.number }}" }
        check(chapters.map { it.number } == (1..chapters.size).map { it.toFloat() }) {
            "目录序号不连续: ${chapters.map { it.number }}"
        }
        check(chapters.all { it.url.startsWith("/") && it.url.endsWith(".html") }) {
            "章节地址异常: ${chapters.map { it.url }}"
        }

        val candidates = (
            chapters.take(3) +
                chapters[chapters.size / 2] +
                chapters.last()
            ).distinctBy { it.url }
        var pages = emptyList<ContentPage>()
        val pageFailures = mutableListOf<String>()
        for (chapter in candidates) {
            val result = try {
                parser.getPages(chapter)
            } catch (e: ParseException) {
                pageFailures += "${chapter.url}: ${e.message}"
                continue
            } catch (e: HttpStatusException) {
                if (e.statusCode != 404) {
                    throw e
                }
                pageFailures += "${chapter.url}: HTTP 404"
                continue
            }
            if (result.isNotEmpty()) {
                pages = result
                break
            }
            pageFailures += "${chapter.url}: 图片列表为空"
        }
        check(pages.isNotEmpty()) {
            "候选章节均未解析到图片: ${candidates.map { it.url }}; $pageFailures"
        }

        val imageUrls = listOf(
            parser.getPageUrl(pages.first()),
            parser.getPageUrl(pages.last()),
        ).distinct()
        for (url in imageUrls) {
            check(url.startsWith("https://mhpic.")) { "图片地址异常: $url" }
            val response = ContentLoaderContextMock.httpClient.newCall(
                Request.Builder().url(url).get().build(),
            ).await()
            response.use {
                check(it.isSuccessful) { "图片不可访问 $url: HTTP ${it.code}" }
                val type = it.header("Content-Type").orEmpty()
                check(type.startsWith("image/")) { "图片类型异常 $url: $type" }
            }
        }
    }
}
