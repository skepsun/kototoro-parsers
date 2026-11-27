package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 午夜TV（R18 分站）在线验证（默认跳过）：WUYE_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "WUYE_INTEGRATION_TEST", matches = "1")
class WuyeIntegrationTest {

	private val parser = Wuye(ContentLoaderContextMock)

	@Test
	fun listDetailsAndPlayback() = runBlocking {
		val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
		check(list.isNotEmpty()) { "首页列表为空" }
		check(list.all { it.contentRating == ContentRating.ADULT }) { "成人站内容分级必须为 ADULT" }

		val details = parser.getDetails(list.first())
		val chapters = details.chapters.orEmpty()
		check(chapters.isNotEmpty()) { "播放列表为空: ${details.url}" }

		val pages = parser.getPages(chapters.first())
		check(pages.isNotEmpty()) { "没有播放地址: ${chapters.first().url}" }
		val url = parser.getPageUrl(pages.first())
		check(url.contains(".m3u8") || url.contains(".mp4")) { "播放地址异常: $url" }
		println("[WUYE] ${details.title} chapters=${chapters.size} stream=$url")
	}

	/** 单片视频的剧集列表只有「预览」，必须回退到整片播放而不是放预告 */
	@Test
	fun singleVideoIgnoresPreviewPlaylist() = runBlocking {
		val results = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "豪门人妻"))
		check(results.isNotEmpty()) { "搜索「豪门人妻」没有结果" }
		val details = parser.getDetails(results.first())
		val chapters = details.chapters.orEmpty()
		check(chapters.size == 1) { "单片应当只有一条播放源: ${chapters.map { it.title }}" }
		// 站点对未解锁的付费内容只下发约两分钟的试看片段，标题需要如实标注
		val title = chapters.single().title.orEmpty()
		check(title == "播放" || title.startsWith("预览（")) { "单片章节命名异常: $title" }
		val url = parser.getPageUrl(parser.getPages(chapters.single()).first())
		check(url.contains(".m3u8") || url.contains(".mp4")) { "播放地址异常: $url" }
		// 该条目在站点上需要金币解锁，解析器只能拿到试看片段，必须如实标注而不是伪装成完整版
		if (title.startsWith("预览（")) {
			check(details.tags.any { it.key == "paid" }) { "付费内容缺少「需付费」标签: ${details.tags.map { it.title }}" }
		}
		println("[WUYE] single=${details.title} chapter=$title stream=$url")
	}

	@Test
	fun searchReturnsParsedItems() = runBlocking {
		val results = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "夫妻"))
		check(results.isNotEmpty()) { "搜索「夫妻」没有结果" }
		println("[WUYE] search='夫妻' first=${results.first().title}")
	}
}
