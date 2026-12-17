package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import java.io.IOException

/**
 * Fyptt 在线验证（默认跳过）：`FYPTT_INTEGRATION_TEST=1`。
 *
 * 站点与媒体 CDN 直连不可用，需要通过环境变量代理（`http_proxy`/`https_proxy`）运行。
 * 媒体直链含短时 token，日志与断言消息只输出 host/path，不输出完整地址。
 * 若遇到 Cloudflare 403 或验证码，立即失败停止，不做任何绕过。
 */
@EnabledIfEnvironmentVariable(named = "FYPTT_INTEGRATION_TEST", matches = "1")
class FypttIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = Fyptt(context)

    private suspend fun pause() = delay(600)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T {
        var lastError: IOException? = null
        for (attemptIndex in 0 until 3) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotFoundException) {
                throw e
            } catch (e: AssertionError) {
                throw e
            } catch (e: HttpStatusException) {
                if (e.statusCode == 403) {
                    throw AssertionError("[FYPTT] $label 被 Cloudflare/403 阻断，停止在线验证")
                }
                throw AssertionError("[FYPTT] $label HTTP 状态 ${e.statusCode}")
            } catch (e: IOException) {
                lastError = e
                if (attemptIndex < 2) {
                    delay(1500L * (attemptIndex + 1))
                }
            } catch (e: Exception) {
                throw AssertionError("[FYPTT] $label 失败: ${e.javaClass.simpleName}")
            }
        }
        throw AssertionError("[FYPTT] $label 重试后仍失败: ${lastError?.javaClass?.simpleName}")
    }

    private fun assertListUrl(item: Content, label: String) {
        assertTrue(Regex("^/\\d+/[^/]+/$").matches(item.url), "[FYPTT] $label 列表项 url 异常: ${item.url}")
        assertTrue(item.title.isNotBlank(), "[FYPTT] $label 列表项标题为空")
        assertTrue(item.coverUrl.orEmpty().startsWith("https://"), "[FYPTT] $label 封面不是 https")
    }

    @Test
    fun `list pagination sort orders and filter options work`() = runBlocking {
        val firstPage = attempt("首页") { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertTrue(firstPage.isNotEmpty(), "[FYPTT] 首页为空")
        firstPage.take(5).forEach { assertListUrl(it, "首页") }
        pause()

        val secondPage = attempt("第二页") { parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        assertTrue(secondPage.isNotEmpty(), "[FYPTT] 第二页为空")
        assertFalse(firstPage.first().id == secondPage.first().id, "[FYPTT] 前两页首条相同")
        pause()

        for (order in parser.availableSortOrders) {
            val sorted = attempt("排序 $order") { parser.getListPage(1, order, ContentListFilter.EMPTY) }
            assertTrue(sorted.isNotEmpty(), "[FYPTT] 排序 $order 为空")
            sorted.take(2).forEach { assertListUrl(it, "排序 $order") }
            pause()
        }

        val outOfRange = attempt("首页越界页") {
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(outOfRange.isEmpty(), "[FYPTT] 首页越界页应返回空列表")
        pause()

        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 10..120, "[FYPTT] 分类数量: ${options.availableTags.size}")
        assertTrue(options.availableTags.all { Regex("^cat:[a-z0-9-]+$").matches(it.key) })
        val nudes = options.availableTags.firstOrNull { it.key == "cat:tiktok-nudes" }
        val ass = options.availableTags.firstOrNull { it.key == "cat:tiktok-ass" }
        assertNotNull(nudes, "[FYPTT] 缺少 cat:tiktok-nudes")
        assertNotNull(ass, "[FYPTT] 缺少 cat:tiktok-ass")
        assertEquals("Nudes", nudes?.title, "[FYPTT] cat:tiktok-nudes 标题")
        assertEquals("Ass", ass?.title, "[FYPTT] cat:tiktok-ass 标题")
        assertTrue(options.availableContentRating.contains(org.skepsun.kototoro.parsers.model.ContentRating.ADULT))
        val group = options.tagGroups.singleOrNull()
        assertNotNull(group, "[FYPTT] 应当只有一个分类组")
        assertTrue(group?.isExclusive == true, "[FYPTT] 分类组应为互斥")
        println(
            "[FYPTT] list=${firstPage.size} sortOrders=${parser.availableSortOrders.size} " +
                "categories=${options.availableTags.size}",
        )
    }

    @Test
    fun `category pages and server side search work`() = runBlocking {
        val options = attempt("筛选项") { parser.getFilterOptions() }
        val category = options.availableTags.firstOrNull { it.key == "cat:tiktok-nudes" }
            ?: throw AssertionError("[FYPTT] 缺少 cat:tiktok-nudes")
        pause()

        val categoryFirst = attempt("分类第一页") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categoryFirst.isNotEmpty(), "[FYPTT] 分类第一页为空")
        categoryFirst.take(3).forEach { assertListUrl(it, "分类") }
        pause()

        val categorySecond = attempt("分类第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categorySecond.isNotEmpty(), "[FYPTT] 分类第二页为空")
        assertFalse(categoryFirst.first().id == categorySecond.first().id, "[FYPTT] 分类前两页首条相同")
        pause()

        val categoryOutOfRange = attempt("分类越界页") {
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categoryOutOfRange.isEmpty(), "[FYPTT] 分类越界页应返回空列表")
        pause()

        val missingCategory = ContentTag(
            title = "Missing",
            key = "cat:zzqxjvkwp-not-a-category",
            source = parser.source,
        )
        try {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(missingCategory)))
            throw AssertionError("[FYPTT] 不存在的分类应抛 ParseException")
        } catch (_: ParseException) {
            // 预期
        } catch (e: HttpStatusException) {
            if (e.statusCode == 403) {
                throw AssertionError("[FYPTT] 不存在的分类遇到 Cloudflare/403，停止在线验证")
            }
            throw AssertionError("[FYPTT] 不存在的分类 HTTP 状态 ${e.statusCode}")
        }
        pause()

        val search = attempt("搜索 girl") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "girl"))
        }
        assertTrue(search.isNotEmpty(), "[FYPTT] 搜索 girl 无结果")
        search.take(3).forEach { assertListUrl(it, "搜索") }
        pause()

        val searchSecond = attempt("搜索第二页") {
            parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter(query = "girl"))
        }
        assertTrue(searchSecond.isNotEmpty(), "[FYPTT] 搜索 girl 第二页为空")
        pause()

        val searchNewest = attempt("搜索默认最新排序") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "girl"))
        }
        assertTrue(searchNewest.isNotEmpty(), "[FYPTT] 搜索 girl 默认排序无结果")
        pause()

        val searchCombined = attempt("搜索加分类") {
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "girl", tags = setOf(category)),
            )
        }
        assertTrue(searchCombined.isNotEmpty(), "[FYPTT] 搜索加分类无结果")
        pause()

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = attempt("垃圾词 $garbage") {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage))
            }
            assertTrue(empty.isEmpty(), "[FYPTT] 垃圾词 $garbage 返回了 ${empty.size} 条")
            pause()
        }

        val searchOutOfRange = attempt("搜索越界页") {
            parser.getListPage(9999, SortOrder.RELEVANCE, ContentListFilter(query = "girl"))
        }
        assertTrue(searchOutOfRange.isEmpty(), "[FYPTT] 搜索越界页应返回空列表")
        pause()

        println(
            "[FYPTT] category=${categoryFirst.size} search=${search.size} " +
                "combined=${searchCombined.size} garbage=0",
        )
    }

    @Test
    fun `detail chapters tag route and media range work`() = runBlocking {
        val latest = attempt("首页") { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        val item = latest.firstOrNull() ?: throw AssertionError("[FYPTT] 首页为空")
        val details = attempt("详情") { parser.getDetails(item) }
        assertTrue(details.title.isNotBlank(), "[FYPTT] 详情标题为空")
        assertTrue(details.publicUrl.startsWith("https://fyptt.to/"), "[FYPTT] 详情 publicUrl 异常")
        assertTrue(details.coverUrl.orEmpty().startsWith("https://"), "[FYPTT] 详情封面不是 https")
        assertTrue(!details.description.isNullOrBlank(), "[FYPTT] 详情简介为空")
        assertTrue(details.tags.isNotEmpty(), "[FYPTT] 详情标签为空")
        assertTrue(details.tags.all { it.key.startsWith("cat:") }, "[FYPTT] 详情标签 key 异常")
        assertEquals(item.id, details.id, "[FYPTT] 详情 id 与列表不一致")
        assertEquals(RATING_UNKNOWN, details.rating)
        val chapter = details.chapters?.singleOrNull()
            ?: throw AssertionError("[FYPTT] 详情章节应只有一个")
        assertTrue(chapter.uploadDate > 0L, "[FYPTT] 章节发布时间缺失")
        pause()

        val clicked = details.tags.first()
        val byTag = attempt("详情标签 ${clicked.key}") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
        }
        assertTrue(byTag.isNotEmpty(), "[FYPTT] 详情标签路由无结果")
        pause()

        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertEquals(1, pages.size, "[FYPTT] 播放页应返回单个媒体源")
        val page = pages.single()
        val mediaUrl = page.url.toHttpUrlOrNull()
        if (mediaUrl == null) {
            throw AssertionError("[FYPTT] 媒体地址不是合法 http(s) 地址")
        }
        assertEquals("https", mediaUrl.scheme, "[FYPTT] 媒体协议")
        assertTrue(mediaUrl.host.isNotBlank(), "[FYPTT] 媒体 host 为空")
        val path = mediaUrl.encodedPath.lowercase()
        assertTrue(
            path.endsWith(".mp4") || path.endsWith(".m3u8"),
            "[FYPTT] 媒体路径不是 mp4/m3u8: ${mediaUrl.host}$path",
        )
        assertTrue(!page.headers?.get("User-Agent").isNullOrBlank(), "[FYPTT] 媒体缺少 User-Agent")
        assertTrue(!page.headers?.get("Referer").isNullOrBlank(), "[FYPTT] 媒体缺少 Referer")
        assertEquals("https://fyptt.to/", page.headers?.get("Referer"), "[FYPTT] 媒体 Referer")
        pause()

        val mediaLabel = "${mediaUrl.host}$path"
        assertTrue(path.endsWith(".mp4"), "[FYPTT] 站点当前应返回 MP4 源: $mediaLabel")
        val request = Request.Builder()
            .get()
            .url(page.url)
            .header("Range", "bytes=0-2047")
            .apply { page.headers.orEmpty().forEach { (name, value) -> header(name, value) } }
            .build()
        attempt("媒体 Range 测试 ($mediaLabel)") {
            context.httpClient.newCall(request).execute().use { response ->
                if (response.code == 403) {
                    throw AssertionError("[FYPTT] 媒体请求被 Cloudflare/403 阻断，停止在线验证")
                }
                assertEquals(206, response.code, "[FYPTT] 媒体 Range 状态码")
                val contentType = response.header("Content-Type").orEmpty()
                assertTrue(
                    contentType.startsWith("video/mp4"),
                    "[FYPTT] 媒体响应类型: $contentType",
                )
                val body = response.body.bytes()
                assertEquals(2048, body.size, "[FYPTT] 媒体 Range 响应长度")
                val prefix = String(body.copyOfRange(0, minOf(body.size, 16)), Charsets.ISO_8859_1)
                assertTrue(prefix.contains("ftyp"), "[FYPTT] 媒体响应不像 MP4")
            }
        }
        pause()

        try {
            parser.getDetails(
                Content(
                    id = 1L,
                    title = "Missing",
                    altTitles = emptySet(),
                    url = "/99999999/fyptt-integration-missing/",
                    publicUrl = "https://fyptt.to/99999999/fyptt-integration-missing/",
                    rating = RATING_UNKNOWN,
                    contentRating = org.skepsun.kototoro.parsers.model.ContentRating.ADULT,
                    coverUrl = null,
                    tags = emptySet(),
                    state = null,
                    authors = emptySet(),
                    largeCoverUrl = null,
                    description = null,
                    chapters = null,
                    source = parser.source,
                ),
            )
            throw AssertionError("[FYPTT] 不存在的详情应抛 NotFoundException")
        } catch (_: NotFoundException) {
            // 预期
        } catch (e: HttpStatusException) {
            if (e.statusCode == 403) {
                throw AssertionError("[FYPTT] 不存在详情遇到 Cloudflare/403，停止在线验证")
            }
            throw AssertionError("[FYPTT] 不存在详情 HTTP 状态 ${e.statusCode}")
        }

        println(
            "[FYPTT] detail tags=${details.tags.size} tagList=${byTag.size} media=$mediaLabel rangeBytes=2048",
        )
    }
}
