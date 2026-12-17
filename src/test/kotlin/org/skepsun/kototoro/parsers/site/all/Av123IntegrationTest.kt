package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import java.time.LocalDate

/**
 * 123AV 在线验证（默认跳过）：`AV123_INTEGRATION_TEST=1`。
 *
 * 请求通过 `ContentLoaderContextMock` 的环境代理执行；遇到 Cloudflare/403/验证码时直接失败，不做任何绕过。
 * 日志与异常信息中不输出播放地址的 token/查询参数。
 */
@EnabledIfEnvironmentVariable(named = "AV123_INTEGRATION_TEST", matches = "1")
class Av123IntegrationTest {

    private val parser = Av123(ContentLoaderContextMock)

    private suspend fun pause() {
        delay(600)
    }

    private fun redact(text: String?): String {
        return text.orEmpty()
            .replace(Regex("""([?&](?:id|token|poster|keyword)=)[^&\s]+""", RegexOption.IGNORE_CASE), "$1REDACTED")
            .replace(Regex("""/e/[A-Za-z0-9_-]+"""), "/e/REDACTED")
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
            // 不保留原始异常作为 cause，避免异常链中的 URL 或 token 泄露。
            throw AssertionError(
                "[AV123] $label 失败（可能被 Cloudflare 拦截、触发限流或网络不可用）: " +
                    "${e.javaClass.simpleName}: ${redact(e.message)}",
            )
        }
    }

    @Test
    fun `browse lists sorts and filters return items`() = runBlocking {
        val newest = attempt("浏览默认最新列表") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(newest.isNotEmpty(), "[AV123] 默认最新列表为空")
        assertTrue(newest.size <= parser.pageSize, "[AV123] 首页数量超过页大小: ${newest.size}")
        val first = newest.first()
        assertTrue(first.title.isNotBlank(), "[AV123] 列表标题为空")
        assertTrue(first.url.startsWith("/en/v/"), "[AV123] 列表相对地址异常: ${first.url}")
        assertTrue(
            first.publicUrl.startsWith("https://123av.com/en/v/"),
            "[AV123] 列表公开地址异常: ${first.publicUrl}",
        )
        assertNotNull(first.coverUrl, "[AV123] 列表封面为空")
        assertTrue(first.coverUrl!!.startsWith("https://"), "[AV123] 列表封面不是 HTTPS 地址")
        assertTrue(first.description?.contains("时长") == true, "[AV123] 列表时长未解析: ${first.description}")
        assertEquals(RATING_UNKNOWN, first.rating, "[AV123] 列表评分应为未知")
        assertEquals(ContentRating.ADULT, first.contentRating, "[AV123] 列表分级应为 ADULT")
        val last = newest.last()
        assertNotNull(last.coverUrl, "[AV123] 列表末条封面为空")
        for ((label, coverUrl) in listOf("首条封面" to first.coverUrl, "末条封面" to last.coverUrl)) {
            val coverRequest = Request.Builder()
                .get()
                .url(coverUrl!!)
                .apply {
                    val parserHeaders = parser.getRequestHeaders()
                    for (name in parserHeaders.names()) {
                        parserHeaders[name]?.let { header(name, it) }
                    }
                }
                .build()
            val coverResponse = attempt("检查$label") {
                ContentLoaderContextMock.httpClient.newCall(coverRequest).execute()
            }
            coverResponse.use { resp ->
                assertEquals(200, resp.code, "[AV123] $label HTTP ${resp.code}")
                val contentType = resp.header("Content-Type").orEmpty()
                assertTrue(contentType.startsWith("image/"), "[AV123] $label 响应类型异常: $contentType")
            }
        }
        pause()

        val hot = attempt("按热度排序") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        }
        assertTrue(hot.isNotEmpty(), "[AV123] 热度排序列表为空")
        assertTrue(hot.size <= parser.pageSize, "[AV123] 热度排序数量异常: ${hot.size}")
        pause()

        val options = attempt("读取分类筛选项") {
            parser.getFilterOptions()
        }
        assertTrue(options.availableTags.isNotEmpty(), "[AV123] 分类筛选项为空")
        assertTrue(
            options.availableTags.all { it.key.startsWith("genre:") },
            "[AV123] availableTags 含非分类标签",
        )
        assertTrue(options.tagGroups.isNotEmpty(), "[AV123] 分组筛选为空")
        val genre = options.availableTags.firstOrNull { it.key == "genre:creampie" }
            ?: options.availableTags.first()
        pause()

        val byGenre = attempt("按分类筛选") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(genre)))
        }
        assertTrue(byGenre.isNotEmpty(), "[AV123] 分类筛选 ${genre.key} 无结果")
        pause()

        val year = LocalDate.now().year
        val byYear = attempt("按年份筛选") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(year = year))
        }
        assertTrue(byYear.isNotEmpty(), "[AV123] 年份筛选 $year 无结果")
        println(
            "[AV123] browse newest=${newest.size} hot=${hot.size} genres=${options.availableTags.size} " +
                "genre_hits=${byGenre.size} year=$year hits=${byYear.size} first=${first.title}",
        )
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("搜索真实关键字 FC2") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "FC2"))
        }
        assertTrue(hits.isNotEmpty(), "[AV123] 搜索 FC2 无结果")
        assertTrue(hits.size <= parser.pageSize, "[AV123] 搜索结果数量异常: ${hits.size}")
        assertTrue(
            hits.any { it.title.contains("FC2", ignoreCase = true) || it.url.contains("fc2", ignoreCase = true) },
            "[AV123] 搜索 FC2 的结果未包含关键字",
        )
        pause()

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("搜索垃圾关键字 $garbage") {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage))
            }
            assertTrue(
                result.isEmpty(),
                "[AV123] 垃圾关键字 $garbage 返回了 ${result.size} 条结果/推荐",
            )
            pause()
        }
        println("[AV123] search keyword=FC2 hits=${hits.size} garbage=0")
    }

    @Test
    fun `detail pages and stream master playlist work`() = runBlocking {
        val items = attempt("读取列表定位详情") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        val item = items.firstOrNull() ?: throw AssertionError("[AV123] 列表为空，无法验证详情")
        val details = attempt("解析详情") {
            parser.getDetails(item)
        }
        assertTrue(details.title.isNotBlank(), "[AV123] 详情标题为空")
        assertNotNull(details.coverUrl, "[AV123] 详情封面为空")
        assertTrue(details.coverUrl!!.isNotBlank(), "[AV123] 详情封面地址为空")
        assertTrue(details.tags.isNotEmpty(), "[AV123] 详情标签为空")
        val chapter = details.chapters?.firstOrNull()
            ?: throw AssertionError("[AV123] 详情章节为空")
        assertTrue(
            chapter.url.startsWith("/en/v/") || chapter.url.startsWith("/v/"),
            "[AV123] 章节相对地址异常: ${chapter.url}",
        )
        pause()

        val pages = attempt("解析播放页") {
            parser.getPages(chapter)
        }
        assertTrue(pages.isNotEmpty(), "[AV123] 播放页为空")
        val page = pages.first()
        assertTrue(page.url.startsWith("https://"), "[AV123] 播放地址不是 HTTPS")
        val streamName = streamName(page.url)
        assertTrue(
            page.url.contains(".m3u8") || page.url.contains(".mp4"),
            "[AV123] 播放地址不是视频流: $streamName",
        )
        val headers = page.headers
        assertNotNull(headers, "[AV123] 播放页缺少防盗链 headers")
        headers!!
        assertTrue(headers["User-Agent"]?.isNotBlank() == true, "[AV123] 播放页缺少 User-Agent")
        assertTrue(headers["Referer"]?.isNotBlank() == true, "[AV123] 播放页缺少 Referer")
        assertTrue(headers["Origin"]?.isNotBlank() == true, "[AV123] 播放页缺少 Origin")

        val request = Request.Builder()
            .get()
            .url(page.url)
            .apply {
                val parserHeaders = parser.getRequestHeaders()
                for (name in parserHeaders.names()) {
                    parserHeaders[name]?.let { header(name, it) }
                }
                for ((name, value) in headers) {
                    header(name, value)
                }
            }
            .build()
        val response = attempt("拉取播放列表") {
            ContentLoaderContextMock.httpClient.newCall(request).execute()
        }
        response.use { resp ->
            assertEquals(
                200,
                resp.code,
                "[AV123] 播放列表 HTTP ${resp.code}（可能需要 Referer/Origin 或链接已过期）",
            )
            val body = resp.body?.string().orEmpty()
            assertTrue(body.contains("#EXTM3U"), "[AV123] 播放列表不是 HLS master: $streamName")
        }
        println(
            "[AV123] detail title=${details.title} tags=${details.tags.size} " +
                "stream=$streamName headers=${headers.keys}",
        )
    }

    @Test
    fun `anonymous state uses browser auth provider`() = runBlocking {
        assertTrue(
            parser.authUrl.startsWith("https://123av.com/"),
            "[AV123] 浏览器登录地址异常: ${parser.authUrl}",
        )
        val authorized = attempt("检查登录状态") {
            parser.isAuthorized()
        }
        assertFalse(
            authorized,
            "[AV123] 匿名环境不应被判定为已登录（Cookie 可能来自测试环境，请清理后重试）",
        )
        val authError = try {
            parser.getUsername()
            null
        } catch (e: AuthRequiredException) {
            e
        }
        assertNotNull(authError, "[AV123] 未登录时 getUsername 应抛 AuthRequiredException")
        println("[AV123] auth anonymous=false authUrl=${parser.authUrl}")
    }
}
