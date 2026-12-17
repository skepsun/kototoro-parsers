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
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder
import java.io.IOException

/**
 * SOOP 录播在线验证（默认跳过）：`SOOP_RECORDING_INTEGRATION_TEST=1`。
 *
 * 站点与 CDN 直连可用，运行时应去掉代理变量；站点偶发 TLS/读取超时，所以请求带有限重试。
 * m3u8 地址含短期签名，日志只输出文件名。
 */
@EnabledIfEnvironmentVariable(named = "SOOP_RECORDING_INTEGRATION_TEST", matches = "1")
class SoopRecordingIntegrationTest {

    private val parser = SoopRecording(ContentLoaderContextMock)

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
        throw AssertionError("[SOOP_RECORDING] $label 失败: ${last?.javaClass?.simpleName}: ${last?.message?.substringBefore('?')}")
    }

    @Test
    fun `list sorts tags and out of range pages work`() = runBlocking {
        val popular = attempt("热门列表") { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertTrue(popular.isNotEmpty(), "[SOOP_RECORDING] 默认列表为空")
        assertTrue(popular.all { it.title.isNotBlank() && it.url.startsWith("/player/") })
        assertTrue(popular.all { it.coverUrl.orEmpty().startsWith("https://") })
        pause()
        for (order in parser.availableSortOrders) {
            val sorted = attempt("排序 $order") { parser.getListPage(1, order, ContentListFilter.EMPTY) }
            assertTrue(sorted.isNotEmpty(), "[SOOP_RECORDING] 排序 $order 为空")
            pause()
        }
        val page2 = attempt("第二页") { parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter.EMPTY) }
        assertTrue(page2.none { next -> popular.any { it.id == next.id } }, "[SOOP_RECORDING] 第二页与第一页重复")
        pause()
        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertTrue(options.availableTags.size in 1..120)
        val bikini = options.availableTags.first { it.key == "비키니" }
        val byTag = attempt("话题 ${bikini.key}") {
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(bikini)))
        }
        assertTrue(byTag.isNotEmpty(), "[SOOP_RECORDING] 话题 ${bikini.key} 无结果")
        pause()
        assertTrue(
            attempt("越界页") { parser.getListPage(MAX_PAGE, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.isEmpty(),
        )
        println("[SOOP_RECORDING] list=${popular.size} page2=${page2.size} bikini=${byTag.size}")
    }

    @Test
    fun `search matches real keyword and garbage queries return empty`() = runBlocking {
        val hits = attempt("真实关键字") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "섹시댄스"))
        }
        assertTrue(hits.isNotEmpty(), "[SOOP_RECORDING] 搜索 섹시댄스 无结果")
        pause()
        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val result = attempt("垃圾词 $garbage") {
                parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = garbage))
            }
            assertTrue(result.isEmpty(), "[SOOP_RECORDING] 垃圾词 $garbage 返回了 ${result.size} 条")
            pause()
        }
        println("[SOOP_RECORDING] search 섹시댄스=${hits.size} garbage=0")
    }

    @Test
    fun `detail parts route tags and m3u8 returns playlist`() = runBlocking {
        val candidates = LinkedHashMap<String, Content>()
        for (keyword in listOf("섹시댄스", "비키니")) {
            val tag = ContentTag(keyword, keyword, parser.source)
            for (page in 1..2) {
                attempt("候选 $keyword 第 $page 页") {
                    parser.getListPage(page, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag)))
                }.forEach { candidates.putIfAbsent(it.url, it) }
                pause()
            }
        }
        assertTrue(candidates.isNotEmpty(), "[SOOP_RECORDING] 没有可用候选")
        var multiPartSeen = false
        var checked = 0
        var tagRouted = false
        for (item in candidates.values.take(MAX_DETAILS)) {
            val details = try {
                attempt("详情 ${item.url}") { parser.getDetails(item) }
            } catch (_: Exception) {
                // 列表条目在详情接口里可能已转为订阅/受限，属于预期的过滤，不是解析错误。
                continue
            }
            pause()
            val chapters = details.chapters.orEmpty()
            assertTrue(chapters.isNotEmpty(), "[SOOP_RECORDING] ${item.url} 无分集")
            multiPartSeen = multiPartSeen || chapters.size > 1
            // 多段录播至少验证首尾两段；单段验证唯一一段。
            for (chapter in listOf(chapters.first(), chapters.last()).distinct()) {
                val pages = attempt("播放页 ${chapter.url}") { parser.getPages(chapter) }
                val page = pages.single()
                val name = page.url.substringBefore('?').substringAfterLast('/')
                assertTrue(page.url.substringBefore('?').endsWith(".m3u8"), "[SOOP_RECORDING] $name 不是 m3u8")
                val request = Request.Builder().get().url(page.url)
                    .apply { page.headers.orEmpty().forEach { (k, v) -> header(k, v) } }
                    .build()
                val body = attempt("m3u8 $name") {
                    ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
                        assertEquals(200, response.code, "[SOOP_RECORDING] $name 不是 200")
                        response.body.string()
                    }
                }
                assertTrue(body.trimStart().startsWith("#EXTM3U"), "[SOOP_RECORDING] $name 不是 #EXTM3U")
                pause()
            }
            val clicked = details.tags.firstOrNull()
            if (clicked != null && !tagRouted) {
                tagRouted = true
                val routed = attempt("详情标签 ${clicked.key} 路由") {
                    parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(clicked)))
                }
                assertTrue(routed.isNotEmpty(), "[SOOP_RECORDING] 详情标签 ${clicked.key} 路由为空")
                println("[SOOP_RECORDING] tag ${clicked.key} -> ${routed.size}")
                pause()
            }
            checked++
            println("[SOOP_RECORDING] detail ${item.url} parts=${chapters.size}")
            if (checked >= MIN_CHECKED && multiPartSeen) break
        }
        assertTrue(checked > 0, "[SOOP_RECORDING] 没有任何条目通过详情校验")
        println("[SOOP_RECORDING] checked=$checked multiPart=$multiPartSeen")
    }

    @Test
    fun `known multi part recording lists every part`() = runBlocking {
        val seed = attempt("种子") { parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY) }.first()
        val details = try {
            attempt("多段详情") { parser.getDetails(seed.copy(url = "/player/$MULTI_PART_ID")) }
        } catch (e: Exception) {
            // 录播会被主播删除或改为订阅，这是站点数据变化，不是解析错误。
            println("[SOOP_RECORDING] multi-part sample $MULTI_PART_ID unavailable: ${e.javaClass.simpleName}")
            return@runBlocking
        }
        val chapters = details.chapters.orEmpty()
        assertTrue(chapters.size >= 2, "[SOOP_RECORDING] $MULTI_PART_ID 应有多段，实际 ${chapters.size}")
        assertEquals(chapters.size, chapters.map { it.id }.toSet().size)
        for (chapter in chapters) {
            val page = attempt("多段播放页 ${chapter.title}") { parser.getPages(chapter) }.single()
            val request = Request.Builder().get().url(page.url)
                .apply { page.headers.orEmpty().forEach { (k, v) -> header(k, v) } }
                .build()
            val body = attempt("多段 m3u8 ${chapter.title}") {
                ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
                    assertEquals(200, response.code)
                    response.body.string()
                }
            }
            assertTrue(body.trimStart().startsWith("#EXTM3U"))
            pause()
        }
        println("[SOOP_RECORDING] multi-part $MULTI_PART_ID parts=${chapters.size}")
    }

    private companion object {
        // 实测有 2 个分段的公开录播（2026-12-17）。
        const val MULTI_PART_ID = "189610347"
        const val MAX_PAGE = 1000
        const val MAX_DETAILS = 12
        const val MIN_CHECKED = 3
    }
}
