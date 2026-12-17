package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid
import java.util.EnumSet

/**
 * 黑料网在线验证（默认跳过）：HEILIAO_INTEGRATION_TEST=1。
 *
 * 站点对高频访问敏感，线上请求之间统一间隔 600ms；流地址带时效签名，失败信息里去掉 query。
 */
@EnabledIfEnvironmentVariable(named = "HEILIAO_INTEGRATION_TEST", matches = "1")
class HeiliaoIntegrationTest {

    private val parser = Heiliao(ContentLoaderContextMock)

    private suspend fun pause() {
        delay(600)
    }

    private fun redact(url: String): String {
        val queryIndex = url.indexOf('?')
        return if (queryIndex >= 0) url.substring(0, queryIndex) + "?<redacted>" else url
    }

    @Test
    fun browseListPaginationFiltersAndCovers() = runBlocking {
        check(parser.domain == "heiliao.com") { "默认域名应为 heiliao.com: ${parser.domain}" }
        check(parser.availableSortOrders == EnumSet.of(SortOrder.UPDATED))
        check(parser.defaultSortOrder == SortOrder.UPDATED)
        check(parser.filterCapabilities.isSearchSupported)
        check(!parser.filterCapabilities.isSearchWithFiltersSupported)
        check(parser.getRequestHeaders()["User-Agent"] == UserAgents.CHROME_DESKTOP)

        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        check(list.isNotEmpty()) { "黑料网首页列表为空" }
        check(list.all { it.url.matches(Regex("""/archives/\d+/""")) }) {
            "列表包含非归档地址: ${list.map { it.url }}"
        }
        val first = list.first()
        val last = list.last()
        check(first.publicUrl.startsWith("https://heiliao.com/archives/")) {
            "publicUrl 未使用站点域名: ${first.publicUrl}"
        }
        check(first.id == parser.generateUid(first.url)) { "列表 ID 应与域名无关" }
        println("[HEILIAO] list size=${list.size} first=${first.url}")

        pause()
        val firstCover = first.coverUrl
        check(!firstCover.isNullOrBlank()) { "首项封面为空: ${first.url}" }
        checkCover(firstCover)

        pause()
        val lastCover = last.coverUrl
        check(!lastCover.isNullOrBlank()) { "末项封面为空: ${last.url}" }
        checkCover(lastCover)

        pause()
        val page2 = parser.getListPage(2, SortOrder.UPDATED, ContentListFilter())
        check(page2.isNotEmpty()) { "列表第 2 页为空" }
        check(page2.all { it.url.matches(Regex("""/archives/\d+/""")) })

        pause()
        val outOfBounds = parser.getListPage(9999, SortOrder.UPDATED, ContentListFilter())
        check(outOfBounds.isEmpty()) { "越界页码应返回空，实际 ${outOfBounds.size}" }

        pause()
        val options = parser.getFilterOptions()
        val categoryGroup = options.tagGroups.firstOrNull { it.title == "分类" }
            ?: error("筛选项缺少分类分组")
        check(categoryGroup.tags.any { it.key == "category:hlcg" }) {
            "分类缺少 category:hlcg: ${categoryGroup.tags.map { it.key }}"
        }
        check(categoryGroup.tags.none { it.key == "category:youliao" }) {
            "不可翻页的 /youliao/ 不应作为分类暴露"
        }
        val tagGroup = options.tagGroups.firstOrNull { it.title == "标签" }
            ?: error("筛选项缺少标签分组")
        check(tagGroup.tags.isNotEmpty()) { "标签云为空" }
        check(options.availableContentRating == EnumSet.of(ContentRating.ADULT))
        check(options.availableContentTypes == EnumSet.of(ContentType.HENTAI_VIDEO))
        println(
            "[HEILIAO] options categories=${categoryGroup.tags.size} tags=${tagGroup.tags.size}",
        )

        pause()
        val category = categoryGroup.tags.first { it.key == "category:hlcg" }
        val categoryList = parser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(category)),
        )
        check(categoryList.isNotEmpty()) { "分类 ${category.title} 列表为空" }
        check(categoryList.all { it.url.matches(Regex("""/archives/\d+/""")) })

        pause()
        val cloudTag = tagGroup.tags.first()
        val tagList = parser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(tags = setOf(cloudTag)),
        )
        check(tagList.isNotEmpty()) { "标签 ${cloudTag.title} 列表为空" }
        check(tagList.all { it.url.matches(Regex("""/archives/\d+/""")) })
    }

    @Test
    fun searchReturnsRealHitsAndRejectsGarbageQueries() = runBlocking {
        val hits = parser.getListPage(
            page = 1,
            order = SortOrder.UPDATED,
            filter = ContentListFilter(query = "黑料"),
        )
        check(hits.isNotEmpty()) { "搜索「黑料」没有结果" }
        check(hits.size <= 10) { "搜索每页应不超过 10 条，实际 ${hits.size}" }
        check(hits.all { it.url.matches(Regex("""/archives/\d+/""")) }) {
            "搜索结果包含非归档地址: ${hits.map { it.url }}"
        }
        check(hits.all { it.title.isNotBlank() })
        println("[HEILIAO] search='黑料' hits=${hits.size} first=${hits.first().url}")

        for (garbage in listOf("zzxqwkjhg998877", "qwertyuiop99887766")) {
            pause()
            val empty = parser.getListPage(
                page = 1,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(query = garbage),
            )
            check(empty.isEmpty()) { "垃圾词 $garbage 应返回 0 条，实际 ${empty.size}" }
        }
    }

    @Test
    fun detailChaptersAndStreamsAreReachable() = runBlocking {
        val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        check(list.isNotEmpty()) { "黑料网首页列表为空" }
        val seed = list.first()

        pause()
        val details = parser.getDetails(seed)
        check(details.title.isNotBlank()) { "详情标题为空: ${details.url}" }
        check(details.tags.isNotEmpty()) { "详情标签为空: ${details.url}" }
        val chapters = details.chapters.orEmpty()
        check(chapters.isNotEmpty()) { "详情播放器为空: ${details.url}" }
        val detailUrl = details.publicUrl
        println(
            "[HEILIAO] detail title=${details.title} chapters=${chapters.size} tags=${details.tags.size}",
        )

        val chaptersToCheck = if (chapters.size > 1) {
            listOf(chapters.first(), chapters.last())
        } else {
            listOf(chapters.first())
        }
        for (chapter in chaptersToCheck) {
            pause()
            val pages = parser.getPages(chapter)
            check(pages.size == 1) { "单个视频章节应只返回一个播放页: ${chapter.url}" }
            val page = pages.single()
            check(page.headers?.get("Referer") == detailUrl) {
                "播放页 Referer 错误: ${page.headers?.get("Referer")} != $detailUrl"
            }
            val ua = page.headers?.get("User-Agent").orEmpty()
            check(ua.isNotBlank()) { "播放页缺少 User-Agent" }
            check(ua == parser.getRequestHeaders()["User-Agent"]) { "播放页 UA 未使用配置的 UA" }
            check(page.url.startsWith("http://") || page.url.startsWith("https://")) {
                "播放地址不是直链: ${redact(page.url)}"
            }
            checkStream(page.url, page.headers.orEmpty())
        }

        val tag = details.tags.firstOrNull()
        if (tag != null) {
            pause()
            val tagList = parser.getListPage(
                page = 1,
                order = SortOrder.UPDATED,
                filter = ContentListFilter(tags = setOf(tag)),
            )
            check(tagList.isNotEmpty()) { "详情标签 ${tag.title} 列表为空" }
            check(tagList.all { it.url.matches(Regex("""/archives/\d+/""")) })
        }
    }

    private suspend fun checkCover(url: String) {
        val response = try {
            ContentLoaderContextMock.httpClient.newCall(
                Request.Builder()
                    .url(url)
                    .headers(parser.getRequestHeaders())
                    .get()
                    .build(),
            ).await()
        } catch (e: Exception) {
            throw IllegalStateException(
                "封面不可访问 ${redact(url)}: ${e::class.simpleName}: ${e.message}",
                e,
            )
        }
        response.use {
            check(it.isSuccessful) { "封面不可访问 ${redact(url)}: HTTP ${it.code}" }
            val body = it.body ?: error("封面响应没有 body: ${redact(url)}")
            val bytes = body.bytes()
            val mediaType = HuangguoImageDecoder.detectMediaType(bytes)
                ?: HuangguoImageDecoder.decrypt(bytes)?.let(HuangguoImageDecoder::detectMediaType)
            check(mediaType != null && mediaType.startsWith("image/")) {
                "封面不是图片 ${redact(url)}: magicType=$mediaType header=${it.header("Content-Type")}"
            }
        }
    }

    private suspend fun checkStream(url: String, headers: Map<String, String>) {
        val requestBuilder = Request.Builder().url(url).get()
        headers.forEach { (name, value) -> requestBuilder.header(name, value) }
        val response = try {
            ContentLoaderContextMock.httpClient.newCall(requestBuilder.build()).await()
        } catch (e: Exception) {
            error("播放地址不可访问 ${redact(url)}: ${e::class.simpleName}: ${e.message}")
        }
        response.use {
            check(it.code == 200 || it.code == 206) {
                "播放地址返回 HTTP ${it.code}: ${redact(url)}"
            }
            val contentType = it.header("Content-Type").orEmpty()
            val body = it.body ?: error("播放地址响应没有 body: ${redact(url)}")
            val source = body.source()
            val readable = source.request(64)
            val count = minOf(64L, source.buffer.size).toInt()
            val headBytes = if (count > 0) {
                source.buffer.clone().readByteArray(count.toLong())
            } else {
                ByteArray(0)
            }
            val headText = headBytes.toString(Charsets.UTF_8).trimStart()
            val isHls = url.contains(".m3u8", ignoreCase = true) ||
                contentType.contains("mpegurl", ignoreCase = true) ||
                headText.startsWith("#EXTM3U")
            if (isHls) {
                check(headText.startsWith("#EXTM3U")) {
                    "HLS 播放地址响应头异常 ${redact(url)}: Content-Type=$contentType head=${headText.take(32)}"
                }
            } else {
                val hasVideoHeader = contentType.startsWith("video/", ignoreCase = true)
                val hasFtyp = headBytes.size >= 12 &&
                    String(headBytes, 4, 4, Charsets.US_ASCII) == "ftyp"
                check(hasVideoHeader || hasFtyp) {
                    "视频响应类型异常 ${redact(url)}: Content-Type=$contentType head=${headText.take(32)}"
                }
            }
            check(readable || count > 0)
            println("[HEILIAO] stream ok ${redact(url)} type=$contentType")
        }
    }
}
