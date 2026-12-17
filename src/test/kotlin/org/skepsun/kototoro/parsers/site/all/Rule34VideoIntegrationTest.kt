package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * Rule34Video 在线验证（默认跳过）：`RULE34VIDEO_INTEGRATION_TEST=1`。
 *
 * 请求通过 `ContentLoaderContextMock` 的网络配置与环境变量代理执行；遇到 Cloudflare/403 时直接失败并给出原因，
 * 不做任何绕过。日志与异常信息中不输出 `v-acctoken` 等播放参数。
 */
@EnabledIfEnvironmentVariable(named = "RULE34VIDEO_INTEGRATION_TEST", matches = "1")
class Rule34VideoIntegrationTest {

    private val parser = Rule34Video(ContentLoaderContextMock)

    private suspend fun pause() {
        delay(800)
    }

    private fun redact(text: String?): String {
        return text.orEmpty()
            .replace(Regex("""(v-acctoken=)[^&\s]+"""), "$1REDACTED")
            .replace(Regex("""(https?://[^\s?]+)\?[^\s]+"""), "$1?REDACTED")
    }

    private fun streamName(url: String): String =
        url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 不保留原始异常作为 cause，避免异常链中的 URL 泄露 v-acctoken 等播放参数。
            throw AssertionError(
                "[RULE34VIDEO] $label 失败（可能被 Cloudflare 拦截、触发限流或网络不可用）: " +
                    "${e.javaClass.simpleName}: ${redact(e.message)}",
            )
        }
    }

    @Test
    fun `browse list and sort orders return cards`() = runBlocking {
        val newest = attempt("浏览最新列表") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(newest.isNotEmpty(), "[RULE34VIDEO] 最新列表为空")
        assertTrue(newest.size <= 30, "[RULE34VIDEO] 最新列表数量异常: ${newest.size}")
        val first = newest.first()
        assertTrue(first.title.isNotBlank(), "[RULE34VIDEO] 列表标题为空")
        assertTrue(first.url.startsWith("/video/"), "[RULE34VIDEO] 列表相对地址异常: ${first.url}")
        assertTrue(
            first.publicUrl.startsWith("https://rule34video.com/video/"),
            "[RULE34VIDEO] 列表公开地址异常: ${first.publicUrl}",
        )
        assertNotNull(first.coverUrl, "[RULE34VIDEO] 列表封面为空")
        assertTrue(
            first.description?.contains("时长") == true,
            "[RULE34VIDEO] 列表时长未解析: ${first.description}",
        )
        assertTrue(
            first.rating == RATING_UNKNOWN || first.rating in 0f..1f,
            "[RULE34VIDEO] 列表评分越界: ${first.rating}",
        )
        pause()

        val rating = attempt("按评分排序") {
            parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        }
        assertTrue(rating.isNotEmpty(), "[RULE34VIDEO] Top rated 列表为空")
        pause()

        val popularity = attempt("按热度排序") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        }
        assertTrue(popularity.isNotEmpty(), "[RULE34VIDEO] Most viewed 列表为空")

        assertTrue(
            newest.map { it.url }.toSet() != rating.map { it.url }.toSet(),
            "[RULE34VIDEO] 最新与评分排序返回相同列表（排序参数可能未生效）",
        )
        assertTrue(
            newest.map { it.url }.toSet() != popularity.map { it.url }.toSet(),
            "[RULE34VIDEO] 最新与热度排序返回相同列表（排序参数可能未生效）",
        )
        println(
            "[RULE34VIDEO] browse newest=${newest.size} rating=${rating.size} " +
                "popularity=${popularity.size} first=${first.title}",
        )
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("搜索 catfight") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "catfight"))
        }
        assertTrue(hits.isNotEmpty(), "[RULE34VIDEO] 搜索 catfight 无结果")
        assertTrue(hits.size <= 30, "[RULE34VIDEO] 搜索结果数量异常: ${hits.size}")
        assertTrue(
            hits.any { it.title.contains("catfight", ignoreCase = true) },
            "[RULE34VIDEO] 搜索 catfight 的结果中没有标题命中关键词: ${hits.take(5).map { it.title }}",
        )
        pause()

        val garbageA = attempt("搜索 zzqxjvkwp") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp"))
        }
        assertTrue(garbageA.isEmpty(), "[RULE34VIDEO] 垃圾关键词 zzqxjvkwp 返回了 ${garbageA.size} 条")
        pause()

        val garbageB = attempt("搜索 qwertyuiop987654") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654"))
        }
        assertTrue(garbageB.isEmpty(), "[RULE34VIDEO] 垃圾关键词 qwertyuiop987654 返回了 ${garbageB.size} 条")

        println("[RULE34VIDEO] search catfight=${hits.size} titles=${hits.take(3).map { it.title }}")
    }

    @Test
    fun `detail and mp4 streams are accessible with referer`() = runBlocking {
        val list = attempt("获取列表") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(list.isNotEmpty(), "[RULE34VIDEO] 列表为空，无法验证详情")
        pause()

        val details = attempt("解析详情") {
            parser.getDetails(list.first())
        }
        assertTrue(details.title.isNotBlank(), "[RULE34VIDEO] 详情标题为空")
        assertNotNull(details.coverUrl, "[RULE34VIDEO] 详情封面为空")
        assertTrue(
            details.coverUrl.orEmpty().startsWith("https://"),
            "[RULE34VIDEO] 详情封面地址异常",
        )
        assertTrue(
            details.description?.contains("时长") == true,
            "[RULE34VIDEO] 详情时长未解析: ${details.description}",
        )
        assertTrue(
            details.rating == RATING_UNKNOWN || details.rating in 0f..1f,
            "[RULE34VIDEO] 详情评分越界: ${details.rating}",
        )
        assertTrue(details.tags.isNotEmpty(), "[RULE34VIDEO] 详情标签为空")
        val chapters = details.chapters
        assertNotNull(chapters, "[RULE34VIDEO] 详情章节为空")
        val chapter = requireNotNull(chapters).single()
        assertEquals("Watch", chapter.title)
        assertTrue(chapter.uploadDate > 0L, "[RULE34VIDEO] 章节上传时间为空")
        pause()

        val pages = attempt("解析播放页") {
            parser.getPages(chapter)
        }
        assertTrue(pages.isNotEmpty(), "[RULE34VIDEO] getPages 未返回视频流")
        val qualities = pages.map { page ->
            Regex("""_(\d{3,4})(?:p)?\.mp4""")
                .find(page.url.substringBefore('?'))
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        }
        assertTrue(
            qualities.none { it == null },
            "[RULE34VIDEO] 无法从 ${pages.size} 条播放地址中全部提取清晰度",
        )
        val numericQualities = qualities.filterNotNull()
        assertEquals(
            numericQualities.sortedDescending(),
            numericQualities,
            "[RULE34VIDEO] 清晰度未按数值降序: $numericQualities",
        )
        for (page in pages) {
            assertEquals(
                mapOf("Referer" to details.publicUrl),
                page.headers,
                "[RULE34VIDEO] 播放页缺少详情页 Referer",
            )
        }

        val coverUrl = requireNotNull(details.coverUrl)
        val coverRequest = Request.Builder()
            .url(coverUrl)
            .header("Range", "bytes=0-1023")
            .header("Referer", details.publicUrl)
        val parserHeaders = parser.getRequestHeaders()
        for (name in parserHeaders.names()) {
            parserHeaders[name]?.let { coverRequest.header(name, it) }
        }
        val coverResponse = try {
            ContentLoaderContextMock.httpClient.newCall(coverRequest.build()).execute()
        } catch (e: Exception) {
            throw AssertionError(
                "[RULE34VIDEO] 封面请求失败: ${e.javaClass.simpleName}: ${redact(e.message)}",
                e,
            )
        }
        coverResponse.use { response ->
            assertTrue(
                response.code == 200 || response.code == 206,
                "[RULE34VIDEO] 封面 HTTP ${response.code}",
            )
            val type = response.header("Content-Type").orEmpty().lowercase()
            assertTrue(
                type.startsWith("image/") || type.contains("octet-stream"),
                "[RULE34VIDEO] 封面 Content-Type 异常: $type",
            )
        }

        pause()
        val selected = pages.first()
        val streamRequest = Request.Builder()
            .url(selected.url)
            .header("Range", "bytes=0-2047")
        for (name in parserHeaders.names()) {
            parserHeaders[name]?.let { streamRequest.header(name, it) }
        }
        selected.headers?.forEach { (name, value) -> streamRequest.header(name, value) }
        val streamResponse = try {
            ContentLoaderContextMock.httpClient.newCall(streamRequest.build()).execute()
        } catch (e: Exception) {
            throw AssertionError(
                "[RULE34VIDEO] 播放流请求失败: ${e.javaClass.simpleName}: ${redact(e.message)}",
                e,
            )
        }
        streamResponse.use { response ->
            assertTrue(
                response.code == 200 || response.code == 206,
                "[RULE34VIDEO] 播放流 HTTP ${response.code}（token 可能过期或被 Cloudflare 拦截）",
            )
            val type = response.header("Content-Type").orEmpty().lowercase()
            assertTrue(
                type.contains("video/") || type.contains("mp4") || type.contains("octet-stream"),
                "[RULE34VIDEO] 播放流 Content-Type 异常: $type",
            )
            println(
                "[RULE34VIDEO] detail=${details.title} tags=${details.tags.size} pages=${pages.size} " +
                    "qualities=$numericQualities stream=${streamName(selected.url)} " +
                    "HTTP=${response.code} type=$type",
            )
        }
    }

    @Test
    fun `filter options are parsed from live pages`() = runBlocking {
        val options = attempt("解析筛选项") { parser.getFilterOptions() }
        val groupTitles = options.tagGroups.map { it.title }
        assertTrue("Type" in groupTitles, "[RULE34VIDEO] 筛选项缺少 Type 分组: $groupTitles")
        assertTrue("Categories" in groupTitles, "[RULE34VIDEO] 筛选项缺少 Categories 分组: $groupTitles")
        assertTrue("Tags" in groupTitles, "[RULE34VIDEO] 筛选项缺少 Tags 分组: $groupTitles")
        assertTrue(
            options.availableTags.any { it.key.startsWith("flag1:") },
            "[RULE34VIDEO] 筛选项缺少 Type 值",
        )
        assertTrue(
            options.availableTags.any { it.key.startsWith("category:") },
            "[RULE34VIDEO] 筛选项缺少分类",
        )
        assertTrue(
            options.availableTags.any { it.key.startsWith("tag:") },
            "[RULE34VIDEO] 筛选项缺少标签",
        )
        println(
            "[RULE34VIDEO] filters groups=$groupTitles total=${options.availableTags.size} " +
                "sample=${options.availableTags.take(3).map { it.key }}",
        )
    }
}
