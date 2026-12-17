package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentPage
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * Stripchat 线上冒烟（默认关闭）。
 *
 * ```
 * STRIPCHAT_INTEGRATION_TEST=1 http_proxy=http://127.0.0.1:7890 https_proxy=http://127.0.0.1:7890 \
 *   ./gradlew test --tests "*StripchatIntegrationTest"
 * ```
 * 只验证真实公开列表、分组搜索、筛选选项、详情与 HLS/封面可访问，不锁定在线人数和条目数。
 */
@EnabledIfEnvironmentVariable(named = "STRIPCHAT_INTEGRATION_TEST", matches = "1")
class StripchatIntegrationTest {

    private val context = ContentLoaderContextMock
    private val parser = Stripchat(context)

    private fun fetchPlayback(url: String, headers: Map<String, String>?): String {
        val request = Request.Builder()
            .url(url)
            .apply {
                headers?.forEach { (name, value) -> header(name, value) }
            }
            .tag(ContentSource::class.java, parser.source)
            .build()
        return context.httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            assertEquals(200, response.code, "播放地址不可用: $url")
            body
        }
    }

    /**
     * 播放地址必须带 `pkey`，避免边缘 CDN 把清晰度清单 302 到 12 秒静态广告
     * （`#EXT-X-MOUFLON-ADVERT` + `#EXT-X-ENDLIST`）。
     */
    private fun assertLiveHlsPlayback(page: ContentPage) {
        assertTrue(page.url.contains("pkey="), "播放地址缺少 pkey: ${page.url}")
        val master = fetchPlayback(page.url, page.headers).removePrefix("\uFEFF").trimStart()
        assertTrue(master.startsWith("#EXTM3U"), "播放响应不是 HLS 清单: ${page.url}")
        val mediaLine = master.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
        assertNotNull(mediaLine, "HLS 清单缺少变体或分片地址: ${page.url}")
        val mediaUrl = page.url.toHttpUrl().resolve(mediaLine!!)?.toString()
            ?: error("无法解析 HLS 变体地址: $mediaLine")
        val media = fetchPlayback(mediaUrl, page.headers).removePrefix("\uFEFF").trimStart()
        assertTrue(media.startsWith("#EXTM3U"), "变体响应不是 HLS 清单: $mediaUrl")
        assertFalse(media.contains("#EXT-X-MOUFLON-ADVERT"), "命中 12 秒广告清单: $mediaUrl")
        assertFalse(media.contains("#EXT-X-ENDLIST"), "拿到静态结束清单而非持续直播: $mediaUrl")
        assertTrue(media.contains("#EXTINF"), "直播媒体清单缺少分片: $mediaUrl")
        val segment = media.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
        assertNotNull(segment, "直播媒体清单缺少分片地址: $mediaUrl")
    }

    @Test
    fun `list returns public live rooms and supports sort modes`() = runBlocking {
        val list = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        println("list: ${list.size} items, first=${list.firstOrNull()?.title}")
        assertTrue(list.isNotEmpty(), "Stripchat 当前没有公开在线房间")
        assertTrue(list.all { it.source == parser.source })
        assertTrue(list.all { it.publicUrl.startsWith("https://stripchat.com/") })
        assertTrue(list.all { it.url.startsWith("/") && it.url.length > 1 })
        assertTrue(list.all { it.state == ContentState.ONGOING })
        assertTrue(list.all { it.contentRating == ContentRating.ADULT })
        assertTrue(list.any { !it.coverUrl.isNullOrBlank() }, "公开列表应至少有条目带封面")

        val lower = parser.getList(0, SortOrder.POPULARITY_ASC, ContentListFilter.EMPTY)
        val rated = parser.getList(0, SortOrder.RATING, ContentListFilter.EMPTY)
        println("sorted: ascending=${lower.size}, rating=${rated.size}")
        assertTrue(lower.isNotEmpty(), "lessViewers 排序应返回结果")
        assertTrue(rated.isNotEmpty(), "viewersRating 排序应返回结果")
        assertTrue(lower.all { it.source == parser.source && it.state == ContentState.ONGOING })
        assertTrue(rated.all { it.source == parser.source && it.state == ContentState.ONGOING })
    }

    @Test
    fun `primary category and tag filters return parseable public rooms`() = runBlocking {
        val men = ContentTag("Men", "primaryTag:men", parser.source)
        val chinese = ContentTag("Chinese", "tagLanguageChinese", parser.source)
        val bigTits = ContentTag("Big Tits", "specificsBigTits", parser.source)

        val menRooms = parser.getList(0, parser.defaultSortOrder, ContentListFilter(tags = setOf(men)))
        val filtered = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(tags = setOf(men, chinese, bigTits)),
        )
        println("filtered: men=${menRooms.size}, men+tags=${filtered.size}")
        assertTrue(menRooms.all { it.source == parser.source && it.state == ContentState.ONGOING })
        assertTrue(filtered.all { it.source == parser.source && it.state == ContentState.ONGOING })
    }

    @Test
    fun `search works and garbage query returns empty`() = runBlocking {
        val found = parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "big"))
        println("search big: ${found.size} items")
        assertTrue(found.isNotEmpty(), "宽泛关键词 big 应能搜到公开在线房间")
        assertTrue(found.all { it.source == parser.source })
        assertTrue(found.all { it.publicUrl.startsWith("https://stripchat.com/") })
        assertTrue(found.all { it.state == ContentState.ONGOING })

        val filtered = parser.getList(
            0,
            SortOrder.RATING,
            ContentListFilter(
                query = "big",
                tags = setOf(ContentTag("Chinese", "tagLanguageChinese", parser.source)),
            ),
        )
        assertTrue(filtered.all { it.source == parser.source && it.state == ContentState.ONGOING })

        val garbage = parser.getList(
            0,
            parser.defaultSortOrder,
            ContentListFilter(query = "zqxjvbnmkqwerty"),
        )
        assertTrue(garbage.isEmpty(), "垃圾查询必须返回空列表: ${garbage.map { it.title }}")
    }

    @Test
    fun `filter options expose real groups and capabilities`() = runBlocking {
        val options = parser.getFilterOptions()
        println("filters: ${options.effectiveTagGroups.size} groups, ${options.availableTags.size} tags")
        assertTrue(options.availableTags.size > 50, "应返回站点真实标签")
        assertTrue(options.effectiveTagGroups.first().isExclusive, "首个分组应为单选主分类")
        assertEquals(
            listOf("primaryTag:girls", "primaryTag:couples", "primaryTag:men", "primaryTag:trans"),
            options.effectiveTagGroups.first().tags.map { it.key },
        )
        assertTrue(options.effectiveTagGroups.size > 5)
        assertTrue(options.availableContentTypes.contains(ContentType.HENTAI_VIDEO))
        assertTrue(options.availableContentRating.contains(ContentRating.ADULT))
        assertTrue(options.availableStates.contains(ContentState.ONGOING))
        assertTrue(options.availableTags.all { it.title.isNotBlank() })
    }

    @Test
    fun `details pages and cover are reachable`() = runBlocking {
        val browse = parser.getList(0, parser.defaultSortOrder, ContentListFilter.EMPTY)
        assertTrue(browse.isNotEmpty(), "Stripchat 当前没有公开在线房间")
        var item: Content? = null
        var details: Content? = null
        for (candidate in browse.take(5)) {
            val candidateDetails = parser.getDetails(candidate)
            if (candidateDetails.state == ContentState.ONGOING &&
                candidateDetails.chapters?.singleOrNull()?.title == "Live"
            ) {
                item = candidate
                details = candidateDetails
                break
            }
        }
        val testedItem = item ?: error("列表前 5 个房间在详情页均不可公开播放")
        val testedDetails = details ?: error("缺少详情")
        assertEquals(testedItem.id, testedDetails.id)
        assertEquals(testedItem.url, testedDetails.url)
        assertEquals("https://stripchat.com/${testedItem.url.removePrefix("/")}", testedDetails.publicUrl)
        assertEquals(parser.source, testedDetails.source)
        assertEquals(ContentState.ONGOING, testedDetails.state)
        assertTrue(
            !testedDetails.description.isNullOrBlank() || testedDetails.tags.isNotEmpty(),
            "详情应包含简介或标签: ${testedDetails.publicUrl}",
        )
        val chapter = testedDetails.chapters?.singleOrNull()
            ?: error("Expected exactly one chapter for ${testedItem.publicUrl}")
        assertEquals("Live", chapter.title)

        val page = parser.getPages(chapter).single()
        assertTrue(page.url.startsWith("https://"), "播放地址应为 HTTPS: ${page.url}")
        assertTrue(page.url.substringBefore('?').endsWith(".m3u8"), "播放地址应为 HLS 清单: ${page.url}")
        println("pages: ${testedDetails.title} -> ${page.url}")
        assertLiveHlsPlayback(page)

        val coverUrl = testedDetails.coverUrl ?: error("Expected cover for ${testedDetails.publicUrl}")
        val coverRequest = Request.Builder()
            .url(coverUrl)
            .tag(ContentSource::class.java, parser.source)
            .build()
        context.httpClient.newCall(coverRequest).execute().use { response ->
            val contentType = response.header("Content-Type").orEmpty()
            println("cover: $coverUrl (${response.code}, $contentType)")
            assertTrue(response.code in 200..399, "封面不可用: $coverUrl -> ${response.code}")
            assertTrue(contentType.startsWith("image/"), "封面响应类型异常: $contentType")
        }
    }

    @Test
    fun `search discovered model resolves playback through profile template`() = runBlocking {
        val found = parser.getList(0, parser.defaultSortOrder, ContentListFilter(query = "big"))
        assertTrue(found.isNotEmpty(), "宽泛关键词 big 应能搜到公开在线房间")
        var details: Content? = null
        var chapter: ContentChapter? = null
        for (candidate in found.take(5)) {
            val candidateDetails = parser.getDetails(candidate)
            val candidateChapter = candidateDetails.chapters?.singleOrNull()
            if (candidateDetails.state == ContentState.ONGOING && candidateChapter?.title == "Live") {
                details = candidateDetails
                chapter = candidateChapter
                break
            }
        }
        val testedDetails = details ?: error("搜索前 5 个房间在详情页均不可公开播放")
        val testedChapter = chapter ?: error("缺少章节")
        assertEquals(parser.source, testedDetails.source)
        assertEquals(ContentState.ONGOING, testedDetails.state)
        assertEquals("Live", testedChapter.title)
        val page = parser.getPages(testedChapter).single()
        println("search fallback pages: ${testedDetails.title} -> ${page.url}")
        assertTrue(page.url.startsWith("https://"))
        assertTrue(page.url.substringBefore('?').endsWith(".m3u8"))
        assertNotNull(page.headers?.get("User-Agent"))
        assertLiveHlsPlayback(page)
    }
}
