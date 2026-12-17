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
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import java.io.IOException

/**
 * KoreanBJ 在线验证（默认跳过）：`KOREANBJ_INTEGRATION_TEST=1`。
 *
 * 站点要求 CHROME_DESKTOP UA，直连可能不稳定，可通过环境变量代理运行。
 * 媒体地址可能带参数或重定向，日志与断言消息只输出 host/path，不输出完整地址。
 * 若遇到 Cloudflare/403 或验证码，立即失败停止，不做任何绕过。
 */
@EnabledIfEnvironmentVariable(named = "KOREANBJ_INTEGRATION_TEST", matches = "1")
class KoreanBjIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = KoreanBj(context)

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
                    throw AssertionError("[KOREANBJ] $label 被 Cloudflare/403 阻断，停止在线验证")
                }
                throw AssertionError("[KOREANBJ] $label HTTP 状态 ${e.statusCode}")
            } catch (e: ParseException) {
                val where = e.url.toHttpUrlOrNull()?.let { "${it.host}${it.encodedPath}" } ?: "unknown"
                throw AssertionError("[KOREANBJ] $label 解析失败: ${e.shortMessage} ($where)")
            } catch (e: IOException) {
                lastError = e
                if (attemptIndex < 2) {
                    delay(1500L * (attemptIndex + 1))
                }
            } catch (e: Exception) {
                throw AssertionError("[KOREANBJ] $label 失败: ${e.javaClass.simpleName}")
            }
        }
        throw AssertionError("[KOREANBJ] $label 重试后仍失败: ${lastError?.javaClass?.simpleName}")
    }

    private fun assertListUrl(item: Content, label: String) {
        assertTrue(
            Regex("^/video/[^/]+/$").matches(item.url),
            "[KOREANBJ] $label 列表项 url 异常: ${item.url}",
        )
        assertTrue(item.title.isNotBlank(), "[KOREANBJ] $label 列表项标题为空")
        assertTrue(item.coverUrl.orEmpty().startsWith("https://"), "[KOREANBJ] $label 封面不是 https")
        assertEquals(parser.source, item.source, "[KOREANBJ] $label 来源不一致")
    }

    private fun missingTag(key: String) = ContentTag(
        title = "Missing",
        key = key,
        source = parser.source,
    )

    private suspend fun expectParseException(label: String, block: suspend () -> Unit) {
        val error = attempt(label) {
            try {
                block()
                null
            } catch (e: ParseException) {
                e
            }
        }
        assertNotNull(error, "[KOREANBJ] $label 应抛 ParseException")
    }

    @Test
    fun `list pagination sort orders and filter options work`() = runBlocking {
        val firstPage = attempt("首页") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(firstPage.isNotEmpty(), "[KOREANBJ] 首页为空")
        firstPage.take(5).forEach { assertListUrl(it, "首页") }
        pause()

        val secondPage = attempt("第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(secondPage.isNotEmpty(), "[KOREANBJ] 第二页为空")
        assertFalse(firstPage.first().id == secondPage.first().id, "[KOREANBJ] 前两页首条相同")
        pause()

        for (order in parser.availableSortOrders) {
            val sorted = attempt("排序 $order") {
                parser.getListPage(1, order, ContentListFilter.EMPTY)
            }
            assertTrue(sorted.isNotEmpty(), "[KOREANBJ] 排序 $order 为空")
            sorted.take(2).forEach { assertListUrl(it, "排序 $order") }
            pause()
        }

        val outOfRange = attempt("首页越界页") {
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertTrue(outOfRange.isEmpty(), "[KOREANBJ] 首页越界页应返回空列表")
        pause()

        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 10..120, "[KOREANBJ] 分类数量: ${options.availableTags.size}")
        assertTrue(
            options.availableTags.all { Regex("^(?:cat|tag):[A-Za-z0-9%._~-]+$").matches(it.key) },
            "[KOREANBJ] 筛选项 key 格式异常",
        )
        val koreanBj = options.availableTags.firstOrNull { it.key == "cat:korean-bj" }
        assertNotNull(koreanBj, "[KOREANBJ] 缺少 cat:korean-bj")
        assertTrue(options.tagGroups.size == 2, "[KOREANBJ] 应有两个筛选组")
        assertTrue(options.tagGroups.all { it.isExclusive }, "[KOREANBJ] 筛选组应为互斥")
        assertTrue(options.tagGroups.all { it.tags.isNotEmpty() }, "[KOREANBJ] 筛选组不应为空")
        val groupKeys = options.tagGroups.flatMap { group -> group.tags.map { it.key } }
        assertEquals(groupKeys.size, options.availableTags.size, "[KOREANBJ] 分组与可用标签数量不一致")
        assertEquals(groupKeys.toSet().size, groupKeys.size, "[KOREANBJ] 筛选项 key 重复")
        assertTrue(options.availableContentRating.contains(ContentRating.ADULT), "[KOREANBJ] 缺少 ADULT 分级")
        assertTrue(
            options.availableContentTypes.contains(ContentType.HENTAI_VIDEO),
            "[KOREANBJ] 缺少 HENTAI_VIDEO 类型",
        )
        assertTrue(options.availableStates.isEmpty(), "[KOREANBJ] 状态筛选应为空")
        assertTrue(options.availableDemographics.isEmpty(), "[KOREANBJ] 受众筛选应为空")
        assertTrue(options.availableLocales.isEmpty(), "[KOREANBJ] 语言筛选应为空")
        println(
            "[KOREANBJ] list=${firstPage.size} sortOrders=${parser.availableSortOrders.size} " +
                "tags=${options.availableTags.size} groups=${options.tagGroups.map { it.tags.size }}",
        )
    }

    @Test
    fun `category tag pages and server side search work`() = runBlocking {
        val options = attempt("筛选项") { parser.getFilterOptions() }
        val category = options.availableTags.firstOrNull { it.key == "cat:korean-bj" }
            ?: throw AssertionError("[KOREANBJ] 缺少 cat:korean-bj")
        val tag = options.availableTags.firstOrNull { it.key == "tag:sooplive" }
            ?: options.tagGroups.lastOrNull()?.tags?.firstOrNull()
            ?: throw AssertionError("[KOREANBJ] 缺少可用标签")
        pause()

        val categoryFirst = attempt("分类第一页") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categoryFirst.isNotEmpty(), "[KOREANBJ] 分类第一页为空")
        categoryFirst.take(3).forEach { assertListUrl(it, "分类") }
        pause()

        val categorySecond = attempt("分类第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categorySecond.isNotEmpty(), "[KOREANBJ] 分类第二页为空")
        assertFalse(categoryFirst.first().id == categorySecond.first().id, "[KOREANBJ] 分类前两页首条相同")
        pause()

        val categoryOutOfRange = attempt("分类越界页") {
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        }
        assertTrue(categoryOutOfRange.isEmpty(), "[KOREANBJ] 分类越界页应返回空列表")
        pause()

        expectParseException("不存在的分类") {
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(missingTag("cat:zzqxjvkwp-not-a-category"))),
            )
        }
        pause()

        val tagFirst = attempt("标签第一页") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        }
        assertTrue(tagFirst.isNotEmpty(), "[KOREANBJ] 标签第一页为空")
        tagFirst.take(3).forEach { assertListUrl(it, "标签") }
        pause()

        val tagSecond = attempt("标签第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        }
        assertTrue(tagSecond.isNotEmpty(), "[KOREANBJ] 标签第二页为空")
        assertFalse(tagFirst.first().id == tagSecond.first().id, "[KOREANBJ] 标签前两页首条相同")
        pause()

        val tagOutOfRange = attempt("标签越界页") {
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        }
        assertTrue(tagOutOfRange.isEmpty(), "[KOREANBJ] 标签越界页应返回空列表")
        pause()

        expectParseException("不存在的标签") {
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(tags = setOf(missingTag("tag:zzqxjvkwp-not-a-tag"))),
            )
        }
        pause()

        val searchKeyword = "섹시"
        val search = attempt("搜索 $searchKeyword") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = searchKeyword))
        }
        assertTrue(search.isNotEmpty(), "[KOREANBJ] 搜索 $searchKeyword 无结果")
        search.take(3).forEach { assertListUrl(it, "搜索") }
        pause()

        val searchSecond = attempt("搜索第二页") {
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = searchKeyword))
        }
        assertTrue(searchSecond.isNotEmpty(), "[KOREANBJ] 搜索 $searchKeyword 第二页为空")
        pause()

        val searchPopularity = attempt("搜索加排序") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = searchKeyword))
        }
        assertTrue(searchPopularity.isNotEmpty(), "[KOREANBJ] 搜索加排序无结果")
        pause()

        val searchCombined = attempt("搜索加分类") {
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = searchKeyword, tags = setOf(category)),
            )
        }
        assertTrue(searchCombined.isNotEmpty(), "[KOREANBJ] 搜索加分类无结果")
        pause()

        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val emptyFirst = attempt("垃圾词 $garbage 第一页") {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage))
            }
            assertTrue(emptyFirst.isEmpty(), "[KOREANBJ] 垃圾词 $garbage 第一页返回了 ${emptyFirst.size} 条")
            pause()
            val emptySecond = attempt("垃圾词 $garbage 第二页") {
                parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = garbage))
            }
            assertTrue(emptySecond.isEmpty(), "[KOREANBJ] 垃圾词 $garbage 第二页返回了 ${emptySecond.size} 条")
            pause()
        }

        val searchOutOfRange = attempt("搜索越界页") {
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(query = searchKeyword))
        }
        assertTrue(searchOutOfRange.isEmpty(), "[KOREANBJ] 搜索越界页应返回空列表")
        pause()

        println(
            "[KOREANBJ] category=${categoryFirst.size} tag(${tag.key})=${tagFirst.size} " +
                "search=${search.size} searchPage2=${searchSecond.size} " +
                "searchPopular=${searchPopularity.size} combined=${searchCombined.size} garbage=0",
        )
    }

    @Test
    fun `detail chapters tag route and media range work`() = runBlocking {
        val latest = attempt("首页") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        val item = latest.firstOrNull() ?: throw AssertionError("[KOREANBJ] 首页为空")
        val details = attempt("详情") { parser.getDetails(item) }
        assertTrue(details.title.isNotBlank(), "[KOREANBJ] 详情标题为空")
        assertTrue(details.publicUrl.startsWith("https://"), "[KOREANBJ] 详情 publicUrl 异常")
        assertTrue(details.coverUrl.orEmpty().startsWith("https://"), "[KOREANBJ] 详情封面不是 https")
        assertTrue(details.description.orEmpty().isNotBlank(), "[KOREANBJ] 详情简介为空")
        assertTrue(details.tags.isNotEmpty(), "[KOREANBJ] 详情标签为空")
        assertTrue(
            details.tags.all { it.key.startsWith("cat:") },
            "[KOREANBJ] 详情标签 key 异常",
        )
        assertEquals(item.id, details.id, "[KOREANBJ] 详情 id 与列表不一致")
        assertEquals(RATING_UNKNOWN, details.rating, "[KOREANBJ] 详情评分应未知")
        assertEquals(ContentRating.ADULT, details.contentRating, "[KOREANBJ] 详情分级")
        val chapter = details.chapters?.singleOrNull()
            ?: throw AssertionError("[KOREANBJ] 详情章节应只有一个")
        assertTrue(chapter.uploadDate > 0L, "[KOREANBJ] 章节发布时间缺失")
        pause()

        val clicked = details.tags.first()
        val byTag = attempt("详情标签 ${clicked.key}") {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
        }
        assertTrue(byTag.isNotEmpty(), "[KOREANBJ] 详情标签路由无结果")
        byTag.take(2).forEach { assertListUrl(it, "详情标签") }
        pause()

        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertEquals(1, pages.size, "[KOREANBJ] 播放页应返回单个媒体源")
        val page = pages.single()
        val mediaUrl = page.url.toHttpUrlOrNull()
            ?: throw AssertionError("[KOREANBJ] 媒体地址不是合法 http(s) 地址")
        assertEquals("https", mediaUrl.scheme, "[KOREANBJ] 媒体协议")
        assertTrue(mediaUrl.host.isNotBlank(), "[KOREANBJ] 媒体 host 为空")
        val path = mediaUrl.encodedPath.lowercase()
        assertTrue(
            path.endsWith(".mp4"),
            "[KOREANBJ] 媒体路径不是 mp4: ${mediaUrl.host}$path",
        )
        assertTrue(!page.headers?.get("User-Agent").isNullOrBlank(), "[KOREANBJ] 媒体缺少 User-Agent")
        assertEquals(
            details.publicUrl,
            page.headers?.get("Referer"),
            "[KOREANBJ] 媒体 Referer 应为详情页",
        )
        pause()

        val mediaLabel = "${mediaUrl.host}$path"
        val request = Request.Builder()
            .get()
            .url(page.url)
            .header("Range", "bytes=0-2047")
            .apply { page.headers.orEmpty().forEach { (name, value) -> header(name, value) } }
            .build()
        attempt("媒体 Range 测试 ($mediaLabel)") {
            context.httpClient.newCall(request).execute().use { response ->
                if (response.code == 403) {
                    throw AssertionError("[KOREANBJ] 媒体请求被 Cloudflare/403 阻断，停止在线验证")
                }
                assertEquals(206, response.code, "[KOREANBJ] 媒体 Range 状态码")
                val contentType = response.header("Content-Type").orEmpty()
                assertTrue(
                    contentType.startsWith("video/mp4"),
                    "[KOREANBJ] 媒体响应类型: $contentType",
                )
                val body = response.body.bytes()
                assertEquals(2048, body.size, "[KOREANBJ] 媒体 Range 响应长度")
                val prefix = String(body.copyOfRange(0, minOf(body.size, 16)), Charsets.ISO_8859_1)
                assertTrue(prefix.contains("ftyp"), "[KOREANBJ] 媒体响应不像 MP4")
            }
        }
        pause()

        val missingDetail = attempt("不存在详情") {
            try {
                parser.getDetails(
                    Content(
                        id = 1L,
                        title = "Missing",
                        altTitles = emptySet(),
                        url = "/video/zzqxjvkwp-not-a-video/",
                        publicUrl = "https://ww1.koreanbj.club/video/zzqxjvkwp-not-a-video/",
                        rating = RATING_UNKNOWN,
                        contentRating = ContentRating.ADULT,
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
                null
            } catch (e: NotFoundException) {
                e
            }
        }
        assertNotNull(missingDetail, "[KOREANBJ] 不存在详情应抛 NotFoundException")

        println(
            "[KOREANBJ] detail tags=${details.tags.size} tagList=${byTag.size} " +
                "media=$mediaLabel rangeBytes=2048",
        )
    }
}
