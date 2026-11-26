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
		// 单片视频不能把「预览」片段当正片
		check(chapters.none { it.title?.contains("预览") == true }) {
			"播放列表只有预览片段: ${chapters.map { it.title }}"
		}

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
		check(chapters.single().title == "播放") { "单片不应使用预览片段: ${chapters.single().title}" }
		val url = parser.getPageUrl(parser.getPages(chapters.single()).first())
		check(url.contains(".m3u8") || url.contains(".mp4")) { "播放地址异常: $url" }
		println("[WUYE] single=${details.title} stream=$url")
	}

	@Test
	fun searchReturnsParsedItems() = runBlocking {
		val results = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "夫妻"))
		check(results.isNotEmpty()) { "搜索「夫妻」没有结果" }
		println("[WUYE] search='夫妻' first=${results.first().title}")
	}
}
