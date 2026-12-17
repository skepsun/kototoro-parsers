package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import java.io.IOException

/**
 * SOOP 短视频在线验证（默认跳过）：`SOOP_SHORTVIDEO_INTEGRATION_TEST=1`。
 *
 * 站点与 CDN 直连可用，运行时应去掉代理变量；站点偶发 TLS/读取超时，所以请求带有限重试。
 * m3u8 地址含短期签名，日志只输出文件名。
 */
@EnabledIfEnvironmentVariable(named = "SOOP_SHORTVIDEO_INTEGRATION_TEST", matches = "1")
class SoopShortVideoIntegrationTest {

    private val parser = SoopShortVideo(ContentLoaderContextMock)

    private suspend fun pause() = delay(500)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T {
        var last: Exception? = null
        repeat(4) { round ->
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: NotFoundException) {
                throw e
            } catch (e: IOException) {
                last = e
                delay(1500L * (round + 1))
            }
        }
        throw AssertionError(
            "[SOOP_SHORTVIDEO] $label 失败: ${last?.javaClass?.simpleName}: ${last?.message?.substringBefore('?')}",
        )
    }

    @Test
    fun `list sorts tags and out of range pages work`() = runBlocking {
        val popular = attempt("热门列表") { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertTrue(popular.isNotEmpty(), "[SOOP_SHORTVIDEO] 默认列表为空")
        assertTrue(popular.all { it.title.isNotBlank() && it.url.startsWith("/player/") })
        assertTrue(popular.all { it.coverUrl.orEmpty().startsWith("https://") })
        pause()
        for (order in parser.availableSortOrders) {
            if (order == SortOrder.POPULARITY) {
                continue
            }
            val sorted = attempt("排序 $order") { parser.getListPage(1, order, ContentListFilter.EMPTY) }
            assertTrue(sorted.isNotEmpty(), "[SOOP_SHORTVIDEO] 排序 $order 为空")
            assertTrue(sorted.all { it.url.startsWith("/player/") })
            pause()
        }
        val page2 = attempt("第二页") { parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertTrue(page2.none { next -> popular.any { it.id == next.id } }, "[SOOP_SHORTVIDEO] 第二页与第一页重复")
        pause()
        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 1..120)
        var tagCount = 0
        for (key in listOf("섹시댄스", "비키니")) {
            val tag = options.availableTags.first { it.key == key }
            val byTag = attempt("话题 ${tag.key}") {
                parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag)))
            }
            assertTrue(byTag.isNotEmpty(), "[SOOP_SHORTVIDEO] 话题 ${tag.key} 无结果")
            tagCount += byTag.size
            pause()
        }
        assertTrue(
            attempt("越界页") { parser.getListPage(MAX_PAGE, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty(),
            "[SOOP_SHORTVIDEO] 越界页不为空",
        )
        println("[SOOP_SHORTVIDEO] list=${popular.size} page2=${page2.size} tags=$tagCount")
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("真实关键字") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "섹시댄스"))
        }
        assertTrue(hits.isNotEmpty(), "[SOOP_SHORTVIDEO] 搜索 섹시댄스 无结果")
        assertTrue(hits.all { it.url.startsWith("/player/") })
        pause()
        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $garbage") {
                parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = garbage))
            }
            assertTrue(result.isEmpty(), "[SOOP_SHORTVIDEO] 垃圾词 $garbage 返回了 ${result.size} 条")
            pause()
        }
        println("[SOOP_SHORTVIDEO] search 섹시댄스=${hits.size} garbage=0")
    }

    @Test
    fun `details expose single chapter clickable tags and m3u8 returns playlist`() = runBlocking {
        val candidates = LinkedHashMap<String, Content>()
        attempt("候选列表") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)
        }.forEach { candidates.putIfAbsent(it.url, it) }
        pause()
        val bikini = ContentTag("比基尼", "비키니", parser.source)
        attempt("候选话题 비키니") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bikini)))
        }.forEach { candidates.putIfAbsent(it.url, it) }
        pause()
        assertTrue(candidates.isNotEmpty(), "[SOOP_SHORTVIDEO] 没有可用候选")
        var checked = 0
        var tagRouted = false
        for (item in candidates.values.take(MAX_DETAILS)) {
            val details = try {
                attempt("详情 ${item.url}") { parser.getDetails(item) }
            } catch (_: ParseException) {
                // 列表条目在详情接口里可能已转为订阅/受限，属于预期的过滤，不是解析错误。
                continue
            } catch (_: NotFoundException) {
                continue
            }
            pause()
            val chapters = details.chapters.orEmpty()
            assertEquals(1, chapters.size, "[SOOP_SHORTVIDEO] ${item.url} 应为单个分片")
            assertTrue(details.tags.all { it.key in FEED_KEYS }, "[SOOP_SHORTVIDEO] ${item.url} 暴露了非 feed 标签")
            val chapter = chapters.single()
            val pages = attempt("播放页 ${chapter.url}") { parser.getPages(chapter) }
            assertEquals(1, pages.size, "[SOOP_SHORTVIDEO] ${item.url} 播放页数量异常")
            val page = pages.single()
            val name = page.url.substringBefore('?').substringAfterLast('/')
            assertTrue(page.url.substringBefore('?').endsWith(".m3u8"), "[SOOP_SHORTVIDEO] $name 不是 m3u8")
            val expectedReferer = "https://${parser.domain}/player/${item.url.substringAfterLast('/')}"
            assertEquals(expectedReferer, page.headers.orEmpty()["Referer"], "[SOOP_SHORTVIDEO] Referer 错误")
            val request = Request.Builder().get().url(page.url)
                .apply { page.headers.orEmpty().forEach { (k, v) -> header(k, v) } }
                .build()
            val body = attempt("m3u8 $name") {
                ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
                    assertEquals(200, response.code, "[SOOP_SHORTVIDEO] $name 不是 200")
                    val contentType = response.header("Content-Type").orEmpty()
                    assertTrue(
                        contentType.contains("mpegurl", ignoreCase = true),
                        "[SOOP_SHORTVIDEO] $name 类型 $contentType",
                    )
                    response.body.string()
                }
            }
            assertTrue(body.trimStart().startsWith("#EXTM3U"), "[SOOP_SHORTVIDEO] $name 不是 #EXTM3U")
            pause()
            val clicked = details.tags.firstOrNull { it.key != "란제리" }
            if (clicked != null && !tagRouted) {
                tagRouted = true
                val routed = attempt("详情标签 ${clicked.key} 路由") {
                    parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(clicked)))
                }
                assertTrue(routed.isNotEmpty(), "[SOOP_SHORTVIDEO] 详情标签 ${clicked.key} 路由为空")
                println("[SOOP_SHORTVIDEO] tag ${clicked.key} -> ${routed.size}")
                pause()
            }
            checked++
            println("[SOOP_SHORTVIDEO] detail ${item.url} parts=${chapters.size}")
            if (checked >= MIN_CHECKED) {
                break
            }
        }
        assertTrue(checked > 0, "[SOOP_SHORTVIDEO] 没有任何条目通过详情校验")
        println("[SOOP_SHORTVIDEO] checked=$checked")
    }

    private companion object {
        // 在线标签 feed 只验证当前有命中结果的「섹시댄스 / 비키니」；란제리 feed 在实测中可能为空。
        val FEED_KEYS = setOf("섹시댄스", "비키니", "란제리")
        const val MAX_PAGE = 1000
        const val MAX_DETAILS = 8
        const val MIN_CHECKED = 2
    }
}
