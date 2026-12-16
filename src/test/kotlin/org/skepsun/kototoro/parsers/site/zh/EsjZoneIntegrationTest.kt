package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.*

/**
 * ESJ Zone 在线验证（默认跳过）：ESJZONE_INTEGRATION_TEST=1。
 * 站点对高频请求敏感，所有请求保持串行并间隔 2.5 秒。
 */
@EnabledIfEnvironmentVariable(named = "ESJZONE_INTEGRATION_TEST", matches = "1")
class EsjZoneIntegrationTest {

    private val parser = EsjZone(ContentLoaderContextMock)

    private suspend fun pause() = delay(2500)

    @Test
    fun exploreListSearchDetailsAndContent() = runBlocking {
        val first = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
        check(first.isNotEmpty()) { "ESJZone 更新列表为空" }
        check(first.size <= 40) { "单页不应超过 40 条: ${first.size}" }
        check(first.first().coverUrl != null) { "列表封面为空: ${first.first().url}" }
        check(first.first().title.isNotBlank()) { "列表标题为空: ${first.first().url}" }
        check(first.first().publicUrl.startsWith("https://")) { "publicUrl 不是绝对地址" }
        println("[ESJZONE] list ok: ${first.size} items, first=${first.first().title}")

        pause()
        val newest = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())
        check(newest.isNotEmpty()) { "ESJZone 新书列表为空" }
        println("[ESJZONE] newest ok: ${newest.size} items")

        pause()
        val tag = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(tags = setOf(ContentTag("百合", "百合", parser.source))),
        )
        check(tag.isNotEmpty()) { "标签 百合 列表为空" }
        println("[ESJZONE] tag ok: ${tag.size} items")

        pause()
        val garbage = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "zzqqxxnotexist12345"),
        )
        check(garbage.isEmpty()) { "垃圾词应返回 0 条，实际 ${garbage.size}: ${garbage.map { it.title }}" }
        pause()
        val garbage2 = parser.getListPage(
            1,
            SortOrder.UPDATED,
            ContentListFilter(query = "qwertyuiopnotanovel9988"),
        )
        check(garbage2.isEmpty()) { "垃圾词应返回 0 条，实际 ${garbage2.size}" }
        println("[ESJZONE] garbage search ok: both empty")

        pause()
        val details = parser.getDetails(first.first())
        val chapters = details.chapters.orEmpty()
        check(details.title.isNotBlank()) { "详情标题为空" }
        check(chapters.isNotEmpty()) { "目录为空: ${details.url}" }
        check(chapters.all { !it.title.isNullOrBlank() && it.url.isNotBlank() }) { "存在空标题/空链接章节" }
        println("[ESJZONE] details ok: ${details.title}, ${chapters.size} chapters, tags=${details.tags.size}")

        // 找一个站内章节验证正文可达；最多看 3 章，尽量覆盖带插图的章节
        val internal = chapters.filter { parser.isInternalChapterUrl(it.url) }.take(3)
        check(internal.isNotEmpty()) { "目录里没有站内章节: ${chapters.take(3).map { it.url }}" }
        var checkedImages = 0
        var picked: ContentChapter? = null
        var pickedContent: NovelChapterContent? = null
        for (chapter in internal) {
            if (picked != null) pause()
            val content = parser.getChapterContent(chapter)
            check(content != null) { "正文为空: ${chapter.url}" }
            check(content.html.contains("<h1>")) { "正文缺少标题: ${chapter.url}" }
            check(content.html.length > 200) { "正文过短: ${content.html.length}" }
            val pages = parser.getPages(chapter)
            check(pages.size == 1) { "小说章节应只有一页数据地址" }
            check(parser.getPageUrl(pages.single()).startsWith("data:text/html;charset=utf-8;base64,")) {
                "正文页不是 data URL"
            }
            println(
                "[ESJZONE] chapter ok: ${chapter.title}, html=${content.html.length}, images=${content.images.size}",
            )
            if (picked == null || (pickedContent?.images.isNullOrEmpty() && content.images.isNotEmpty())) {
                picked = chapter
                pickedContent = content
            }
            if (content.images.isNotEmpty()) break
        }
        // 若存在插图则校验首尾图片可访问
        val images = pickedContent?.images.orEmpty()
        if (images.isNotEmpty()) {
            pause()
            checkImage(images.first().url, images.first().headers)
            checkedImages++
            if (images.size > 1) {
                pause()
                checkImage(images.last().url, images.last().headers)
                checkedImages++
            }
            println("[ESJZONE] images ok: checked $checkedImages/${images.size} (chapter=${picked?.title})")
        } else {
            println("[ESJZONE] images: 抽查的章节均无插图，跳过图片可达性校验")
        }
    }

    private fun checkImage(url: String, headers: Map<String, String>) {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        ContentLoaderContextMock.httpClient.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "图片不可访问: $url -> HTTP ${response.code}" }
            val type = response.header("Content-Type").orEmpty()
            check(type.startsWith("image/")) { "响应类型不是图片: $url -> $type" }
        }
    }
}
