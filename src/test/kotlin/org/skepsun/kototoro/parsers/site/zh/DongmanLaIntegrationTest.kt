package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * 动漫啦在线验证（默认跳过）：DONGMANLA_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "DONGMANLA_INTEGRATION_TEST", matches = "1")
class DongmanLaIntegrationTest {

    private val parser = DongmanLa(ContentLoaderContextMock)

    @Test
    fun listFiltersSearchDetailsAndChapterImagesReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter.EMPTY)
        assertTrue(list.isNotEmpty(), "动漫啦列表为空")
        assertTrue(list.size <= 21, "动漫啦每页最多 21 条，实际 ${list.size}")
        assertTrue(list.all { it.publicUrl.startsWith("https://www.dongman.la/manhua/detail/") })

        val finished = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(states = setOf(ContentState.FINISHED)),
        )
        assertTrue(finished.isNotEmpty(), "动漫啦完结筛选为空")

        val japan = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(
                tags = setOf(ContentTag("日本", "region:japan", ContentParserSource.DONGMANLA)),
            ),
        )
        assertTrue(japan.isNotEmpty(), "动漫啦地区筛选为空")

        val hits = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "火影"))
        assertTrue(hits.isNotEmpty(), "动漫啦真实标题搜索无命中")

        val garbage1 = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "zzqxjvkwp"))
        assertTrue(garbage1.isEmpty(), "ASCII 垃圾关键字应返回空列表")

        val garbage2 = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "不存在的漫画xyz123"),
        )
        assertTrue(garbage2.isEmpty(), "中文垃圾关键字返回的推荐结果应被过滤为空列表")

        var chapterForTest: org.skepsun.kototoro.parsers.model.ContentChapter? = null
        for (item in list.take(5)) {
            val details = parser.getDetails(item)
            val candidate = details.chapters.orEmpty().firstOrNull()
            if (candidate != null) {
                chapterForTest = candidate
                break
            }
        }
        val chapter = requireNotNull(chapterForTest) { "动漫啦前 5 部作品均无章节" }

        val pages = try {
            parser.getPages(chapter)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw AssertionError("动漫啦阅读页解析失败: ${e.message}", e)
        }
        assertTrue(pages.isNotEmpty(), "动漫啦章节无图片")
        assertTrue(pages.all { it.url.startsWith("https://") }, "图片地址应为绝对地址")

        for (page in listOf(pages.first(), pages.last())) {
            val request = Request.Builder()
                .url(page.url)
                .get()
                .header("Referer", page.headers?.get("Referer") ?: "https://www.dongman.la/")
                .apply {
                    page.headers?.get("User-Agent")?.let { header("User-Agent", it) }
                }
                .build()
            ContentLoaderContextMock.httpClient.newCall(request).await().use { response ->
                assertTrue(
                    response.isSuccessful,
                    "动漫啦图片不可访问: HTTP ${response.code} (${page.url})",
                )
                val contentType = response.body?.contentType()
                assertTrue(
                    contentType?.type == "image",
                    "动漫啦图片响应类型异常: $contentType (${page.url})",
                )
            }
        }
    }
}
