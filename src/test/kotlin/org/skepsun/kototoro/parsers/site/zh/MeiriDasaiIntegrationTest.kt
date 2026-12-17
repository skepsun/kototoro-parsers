package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await

@EnabledIfEnvironmentVariable(named = "MEIRIDASAI_INTEGRATION_TEST", matches = "1")
class MeiriDasaiIntegrationTest {

    private val parser = MeiriDasai(ContentLoaderContextMock)

    @Test
    fun `browses filters list and real search while junk queries stay empty`() = runBlocking {
        val options = parser.getFilterOptions()
        val categories = options.tagGroups.first { it.title == "分类" }.tags
        val tags = options.tagGroups.first { it.title == "标签" }.tags

        assertTrue(categories.any { it.key == "category:mrds" }, "缺少默认分类 category:mrds")
        assertTrue(categories.size in 1..40, "分类数量异常: ${categories.size}")
        assertTrue(tags.isNotEmpty(), "标签云为空")
        assertTrue(tags.size <= 100, "标签数超出上限: ${tags.size}")
        assertTrue(options.availableTags.size <= 120, "筛选项总数异常: ${options.availableTags.size}")
        assertTrue(
            options.availableTags.all {
                it.key.startsWith("category:") || it.key.startsWith("tag:")
            },
            "筛选项 key 前缀异常",
        )

        val home = parser.getList(0, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(home.size >= 15, "首页列表条数异常: ${home.size}")
        assertTrue(
            home.all { it.url.matches(Regex("""^/archives/\d+/$""")) },
            "首页存在非文章条目",
        )
        assertTrue(home.all { it.contentRating == org.skepsun.kototoro.parsers.model.ContentRating.ADULT })
        assertTrue(home.all { it.id != 0L })

        val defaultCategory = categories.first { it.key == "category:mrds" }
        val categoryList = parser.getList(
            0,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(defaultCategory)),
        )
        assertTrue(categoryList.isNotEmpty(), "分类列表为空")

        val tag = tags.first()
        val tagList = parser.getList(0, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
        assertTrue(tagList.isNotEmpty(), "标签列表为空: ${tag.title}")

        // 站点搜索是分词/短语匹配，完整长标题可能查不到；从真实标题里取一个词验证能命中自身
        var searchVerified = false
        searchTargets@ for (target in home.take(5)) {
            val keywords = target.title
                .split(KEYWORD_SPLIT_REGEX)
                .map { it.trim() }
                .filter { it.length in 2..24 }
                .distinct()
                .take(4)
            for (keyword in keywords) {
                val searched = parser.getList(
                    0,
                    SortOrder.NEWEST,
                    ContentListFilter(query = keyword),
                )
                if (searched.any { it.id == target.id || it.title == target.title }) {
                    searchVerified = true
                    break@searchTargets
                }
            }
        }
        assertTrue(searchVerified, "真实标题搜索未命中")

        for (junk in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            val empty = parser.getList(0, SortOrder.NEWEST, ContentListFilter(query = junk))
            assertTrue(empty.isEmpty(), "垃圾查询 '$junk' 返回了 ${empty.size} 条推荐内容")
        }

        assertTrue(
            parser.getListPage(999999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty(),
            "越界分页应为空",
        )
    }

    @Test
    fun `loads playable detail fetches stream and decrypts live cover`() = runBlocking {
        val home = parser.getList(0, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(home.isNotEmpty(), "首页列表为空")

        var details: Content? = null
        var chapter: ContentChapter? = null
        for (item in home.take(8)) {
            val candidate = parser.getDetails(item)
            val chapters = candidate.chapters.orEmpty()
            if (chapters.isNotEmpty() && candidate.coverUrl != null) {
                details = candidate
                chapter = chapters.first()
                break
            }
        }
        val chosen = requireNotNull(details) { "首页前 8 条中未找到带封面和视频的文章" }
        val chosenChapter = requireNotNull(chapter) { "详情缺少章节" }

        assertTrue(chosen.title.isNotBlank(), "详情标题为空")
        assertTrue(chosen.description != null, "详情简介为空")
        assertTrue(chosen.url.matches(Regex("""^/archives/\d+/$""")), "详情相对地址异常")
        assertTrue(chosen.chapters.orEmpty().isNotEmpty(), "章节列表为空")
        assertTrue(
            chosen.chapters.orEmpty().all { it.url == chosen.url },
            "章节地址应保存稳定的文章相对路径",
        )

        val pages = parser.getPages(chosenChapter)
        assertEquals(1, pages.size, "每章应只返回一个播放页")
        val page = pages.single()
        assertTrue(
            page.url.startsWith("https://") || page.url.startsWith("http://"),
            "播放地址协议异常",
        )
        assertNotNull(page.preview, "播放页缺少封面预览")
        assertEquals(UserAgents.CHROME_DESKTOP, page.headers?.get("User-Agent"))
        assertEquals(chosen.publicUrl, page.headers?.get("Referer"), "播放 Referer 应为详情页")

        val streamRequest = Request.Builder()
            .url(page.url)
            .tag(ContentSource::class.java, parser.source)
            .apply {
                page.headers.orEmpty().forEach { (name, value) ->
                    header(name, value)
                }
            }
            .build()
        ContentLoaderContextMock.httpClient.newCall(streamRequest).await().use { response ->
            assertTrue(
                response.code == 200 || response.code == 206,
                "播放流请求失败: HTTP ${response.code}",
            )
            val contentType = response.body.contentType()?.toString().orEmpty()
            val isPlaylist = page.url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)
            if (isPlaylist) {
                val text = response.body.string()
                assertTrue(text.contains("#EXTM3U"), "播放列表内容非法")
            } else {
                val bytes = response.body.bytes()
                assertTrue(bytes.isNotEmpty(), "视频响应为空")
                assertTrue(contentType.isNotBlank(), "视频响应缺少 Content-Type")
            }
        }

        val cover = requireNotNull(chosen.coverUrl)
        val coverRequest = Request.Builder()
            .url(cover)
            .tag(ContentSource::class.java, parser.source)
            .build()
        ContentLoaderContextMock.httpClient.newCall(coverRequest).await().use { response ->
            assertEquals(200, response.code, "封面请求失败: HTTP ${response.code}")
            val contentType = response.body.contentType()
            assertNotNull(contentType, "封面缺少 Content-Type")
            assertEquals("image", contentType?.type, "封面未被解密: $contentType")
            val bytes = response.body.bytes()
            assertTrue(bytes.isNotEmpty(), "封面响应为空")
            assertTrue(hasImageMagic(bytes), "封面字节不是有效图片")
        }
    }

    private fun hasImageMagic(bytes: ByteArray): Boolean {
        if (bytes.size >= 3 &&
            bytes[0] == 0xff.toByte() &&
            bytes[1] == 0xd8.toByte() &&
            bytes[2] == 0xff.toByte()
        ) {
            return true
        }
        if (bytes.size >= 8 && bytes.copyOfRange(0, 8).contentEquals(PNG_SIGNATURE)) {
            return true
        }
        if (bytes.size >= 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WEBP") {
            return true
        }
        return bytes.size >= 4 && String(bytes, 0, 4) == "GIF8"
    }

    private companion object {
        val KEYWORD_SPLIT_REGEX = Regex("""[\s,，.。!！?？:：;；、|/\\()（）\[\]【】]+""")

        val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
        )
    }
}
