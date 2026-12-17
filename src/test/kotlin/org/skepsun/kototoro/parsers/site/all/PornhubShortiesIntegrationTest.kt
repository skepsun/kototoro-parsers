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
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid

/**
 * Pornhub Shorties 在线验证（默认跳过）：`PORNHUB_SHORTIES_INTEGRATION_TEST=1`，
 * 站点需要通过环境代理访问。异常信息中不输出带签名的播放地址。
 */
@EnabledIfEnvironmentVariable(named = "PORNHUB_SHORTIES_INTEGRATION_TEST", matches = "1")
class PornhubShortiesIntegrationTest {

    private val parser = PornhubShorties(ContentLoaderContextMock)

    private suspend fun pause() = delay(800)

    private suspend fun <T> attempt(label: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val detail = e.message?.substringBefore('?')
        throw AssertionError("[PORNHUB_SHORTIES] $label 失败: ${e.javaClass.simpleName}: $detail")
    }

    @Test
    fun `feed paging orientation and disabled search`() = runBlocking {
        val page1 = attempt("首页") { parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        assertTrue(page1.isNotEmpty(), "首页为空")
        assertTrue(page1.all { it.url.startsWith("/shorties/") })
        assertTrue(page1.all { it.coverUrl?.startsWith("https://") == true }, "封面不是 https")
        assertTrue(page1.all { it.id == parser.generateUid(it.url.substringAfterLast('/')) })
        pause()

        val page2 = attempt("第 2 页") { parser.getListPage(2, SortOrder.RELEVANCE, ContentListFilter.EMPTY) }
        assertTrue(page2.isNotEmpty(), "第 2 页为空")
        val overlap = page1.map { it.url }.toSet().intersect(page2.map { it.url }.toSet())
        assertTrue(overlap.isEmpty(), "第 2 页与首页重叠 ${overlap.size} 条")
        pause()

        val options = attempt("筛选项") { parser.getFilterOptions() }
        assertEquals(setOf("straight", "gay"), options.availableTags.map { it.key }.toSet())
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        pause()

        val gayTag = options.availableTags.first { it.key == "gay" }
        val gayPage = attempt("Gay 首页") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(tags = setOf(gayTag)))
        }
        assertTrue(gayPage.isNotEmpty(), "Gay 首页为空")

        assertTrue(
            attempt("禁用搜索") {
                parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "zzqxjvkwp"))
            }.isEmpty(),
            "禁用搜索应返回空列表",
        )
        assertTrue(
            attempt("越界页") {
                parser.getListPage(99_999, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
            }.isEmpty(),
            "越界页应为空",
        )
        println("[PORNHUB_SHORTIES] page1=${page1.size} page2=${page2.size} tags=${options.availableTags.size}")
    }

    @Test
    fun `details pages and HLS master are available`() = runBlocking {
        val item = attempt("取样本") {
            parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        }.first()
        pause()

        val details = attempt("详情") { parser.getDetails(item) }
        assertEquals(item.id, details.id)
        assertTrue(details.title.isNotBlank())
        val chapter = requireNotNull(details.chapters).single()
        assertEquals(item.url, chapter.url)
        assertTrue(details.description?.isNotBlank() == true || details.authors.isNotEmpty())
        pause()

        val pages = attempt("播放页") { parser.getPages(chapter) }
        assertTrue(pages.isNotEmpty(), "未解析出 HLS 播放页")
        val page = pages.first()
        val headers = requireNotNull(page.headers)
        assertTrue(page.url.startsWith("https://"))
        assertEquals("https://www.pornhub.com/shorties/${item.url.substringAfterLast('/')}", headers["Referer"])
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])

        val request = Request.Builder()
            .get()
            .url(page.url)
            .apply { headers.forEach { (key, value) -> header(key, value) } }
            .build()
        val (code, body) = attempt("HLS master") {
            ContentLoaderContextMock.httpClient.newCall(request).execute().use { it.code to it.body.string() }
        }
        assertEquals(200, code, "HLS master 应为 200")
        assertTrue(body.startsWith("#EXTM3U"), "HLS master 缺少 #EXTM3U")
        println("[PORNHUB_SHORTIES] pages=${pages.size} m3u8=$code")
    }
}
