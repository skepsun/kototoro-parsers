package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * XloveCam 公开页面线上冒烟（默认关闭）。
 *
 * ```
 * XLOVECAM_INTEGRATION_TEST=1 ./gradlew test --tests "*XloveCamIntegrationTest" --no-daemon
 * ```
 *
 * 只访问匿名公开列表、筛选、搜索、详情与公开 HLS；不登录、不进入私有/付费房间。
 * 不锁定房间号与条数，避免内容轮换导致脆弱断言。
 */
@EnabledIfEnvironmentVariable(named = "XLOVECAM_INTEGRATION_TEST", matches = "1")
class XloveCamIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = XloveCam(context)

    private suspend fun verifyPublicRoom(item: org.skepsun.kototoro.parsers.model.Content): Boolean {
        val details = try {
            parser.getDetails(item)
        } catch (e: ParseException) {
            println("skip room ${item.url}: detail parse error: ${e.shortMessage}")
            return false
        }
        assertEquals(item.id, details.id)
        assertEquals(item.url, details.url)
        assertTrue(details.title.isNotBlank())
        assertFalse(details.tags.isEmpty() && details.description.isNullOrBlank(), "详情应有简介或标签")
        val chapter = details.chapters?.singleOrNull()
            ?: error("Expected exactly one chapter for ${item.publicUrl}")
        if (chapter.title != "Live") {
            // 列表与详情请求之间房间可能切换为私有/离线，跳过并尝试其它公开房间。
            println("skip room ${item.url}: room changed to ${chapter.title}")
            return false
        }
        assertEquals(item.url, chapter.url)

        val page = try {
            parser.getPages(chapter).single()
        } catch (e: ParseException) {
            println("skip room ${item.url}: playback unavailable: ${e.shortMessage}")
            return false
        }
        assertTrue(page.url.startsWith("https://"), "播放地址应为 HTTPS: ${page.url}")
        assertEquals(parser.source, page.source)
        assertNotNull(page.headers)
        assertEquals(
            parser.getRequestHeaders()["User-Agent"],
            page.headers?.get("User-Agent"),
        )
        assertEquals("https://www.xlovecam.com/", page.headers?.get("Referer"))
        assertEquals("https://www.xlovecam.com", page.headers?.get("Origin"))

        context.httpClient.newCall(
            Request.Builder()
                .url(page.url)
                .tag(ContentSource::class.java, parser.source)
                .apply {
                    page.headers?.forEach { (name, value) -> header(name, value) }
                }
                .build(),
        ).execute().use { response ->
            assertTrue(response.code in 200..299, "HLS 不可用: ${page.url} -> ${response.code}")
            val contentType = response.header("Content-Type").orEmpty()
            val body = response.body?.string().orEmpty()
            println("HLS ${item.url}: ${response.code} $contentType, ${body.length} chars")
            assertTrue(
                body.trimStart().startsWith("#EXTM3U"),
                "HLS 响应应以 #EXTM3U 开头: $contentType",
            )
        }
        return true
    }

    @Test
    fun `public list options sorts search and playback are reachable`() = runBlocking {
        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        println("XLOVECAM list: ${list.size} items, first=${list.firstOrNull()?.title}")
        assertTrue(list.isNotEmpty(), "公开在线列表不应为空")
        assertTrue(list.size <= 100, "列表单页不应超过 pageSize")
        assertTrue(list.all { it.source == parser.source })
        assertTrue(list.all { it.url.startsWith("/en/model/") })
        assertTrue(list.all { it.publicUrl.startsWith("https://www.xlovecam.com/en/model/") })
        assertTrue(list.all { it.title.isNotBlank() })

        val first = list.first()
        val last = list.last()
        assertNotNull(first.coverUrl, "首个房间应有封面")
        assertNotNull(last.coverUrl, "最后一个房间应有封面")
        for (item in listOf(first, last)) {
            val cover = item.coverUrl ?: error("Missing cover for ${item.url}")
            context.httpClient.newCall(
                Request.Builder()
                    .url(cover)
                    .header("User-Agent", parser.getRequestHeaders()["User-Agent"].orEmpty())
                    .header("Referer", "https://www.xlovecam.com/")
                    .tag(ContentSource::class.java, parser.source)
                    .build(),
            ).execute().use { response ->
                val contentType = response.header("Content-Type").orEmpty()
                println("cover ${item.url}: ${response.code} $contentType")
                assertTrue(response.code in 200..399, "封面不可用: $cover -> ${response.code}")
                assertTrue(contentType.startsWith("image/"), "封面响应类型应为图片: $cover -> $contentType")
            }
        }

        val options = parser.getFilterOptions()
        assertTrue(options.tagGroups.isNotEmpty(), "筛选分组不应为空")
        assertTrue(options.availableTags.isNotEmpty(), "筛选标签不应为空")
        assertTrue(options.availableTags.all { it.key.isNotBlank() && it.title.isNotBlank() })
        assertTrue(options.availableContentTypes.contains(org.skepsun.kototoro.parsers.model.ContentType.HENTAI_VIDEO))
        assertTrue(options.availableContentRating.contains(org.skepsun.kototoro.parsers.model.ContentRating.ADULT))

        val preferredKeys = listOf(
            "/en/models/girls/",
            "/en/models/speak-english/",
            "/en/models/blond/",
            "/en/models/average-body/",
            "/en/models/latin/",
        )
        val candidates = preferredKeys.mapNotNull { key -> options.availableTags.firstOrNull { it.key == key } } +
            options.availableTags.take(4)
        var chosen = candidates.first()
        var filtered = emptyList<org.skepsun.kototoro.parsers.model.Content>()
        for (tag in candidates.distinctBy { it.key }) {
            val result = parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(tag)))
            if (result.isNotEmpty()) {
                chosen = tag
                filtered = result
                break
            }
        }
        println("XLOVECAM tag ${chosen.key}/${chosen.title}: ${filtered.size} items")
        assertTrue(filtered.isNotEmpty(), "至少一个公开标签应有结果")
        assertTrue(filtered.all { it.url.startsWith("/en/model/") })
        assertTrue(filtered.all { it.source == parser.source })

        val newest = parser.getList(0, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val alphabetical = parser.getList(0, SortOrder.ALPHABETICAL, ContentListFilter.EMPTY)
        println("XLOVECAM sorts: newest=${newest.size}, alphabetical=${alphabetical.size}")
        assertTrue(newest.isNotEmpty(), "NEWEST 排序不应为空")
        assertTrue(alphabetical.isNotEmpty(), "ALPHABETICAL 排序不应为空")

        val keyword = list.first().title.take(4)
        val hits = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = keyword))
        println("XLOVECAM search '$keyword': ${hits.size} items, first=${hits.firstOrNull()?.title}")
        assertTrue(hits.isNotEmpty(), "真实标题前缀 '$keyword' 应命中公开房间")
        assertTrue(hits.all { it.url.startsWith("/en/model/") })

        val junk1 = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "zzqxjvkwp"))
        val junk2 = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "qwertyuiop987654"))
        assertTrue(junk1.isEmpty(), "垃圾查询 1 必须返回空列表: ${junk1.map { it.title }}")
        assertTrue(junk2.isEmpty(), "垃圾查询 2 必须返回空列表: ${junk2.map { it.title }}")

        var verified = 0
        for (item in listOf(first, last)) {
            if (verifyPublicRoom(item)) verified++
        }
        if (verified < 2) {
            val fresh = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
            for (item in fresh) {
                if (item.id == first.id || item.id == last.id) continue
                if (verifyPublicRoom(item)) {
                    verified++
                    if (verified >= 2) break
                }
            }
        }
        assertTrue(verified >= 2, "应至少验证两个当前公开房间的详情与 HLS 播放")
    }
}
