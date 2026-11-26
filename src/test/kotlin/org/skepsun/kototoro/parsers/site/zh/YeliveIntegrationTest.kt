package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.await

/**
 * Yelive 直播在线验证（默认跳过）：YELIVE_INTEGRATION_TEST=1。
 */
@EnabledIfEnvironmentVariable(named = "YELIVE_INTEGRATION_TEST", matches = "1")
class YeliveIntegrationTest {

	private val parser = Yelive(ContentLoaderContextMock)

	@Test
	fun listDetailsAndLiveStream() = runBlocking {
		val list = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter())
		check(list.isNotEmpty()) { "首页列表为空" }
		check(list.all { it.title.isNotBlank() && it.coverUrl != null }) { "列表条目缺少标题或封面" }

		// 新实例没有列表缓存，验证冷启动（例如从历史记录进入详情）也能取到模特与流名
		val details = Yelive(ContentLoaderContextMock).getDetails(list.first())
		val chapters = details.chapters.orEmpty()
		check(chapters.size == 1) { "直播应当只有一条播放源: ${chapters.size}" }

		val pages = parser.getPages(chapters.first())
		val url = parser.getPageUrl(pages.single())
		check(url.contains(".m3u8")) { "播放地址不是 HLS: $url" }
		println("[YELIVE] ${details.title} stream=$url")

		// 离线主播的流地址会 404，这里只校验在线主播
		if (chapters.first().title == "直播中") {
			val response = ContentLoaderContextMock.httpClient.newCall(
				Request.Builder().url(url).get()
					.header("Referer", "https://${parser.domain}/")
					.build(),
			).await()
			response.use {
				check(it.isSuccessful) { "直播地址不可访问: HTTP ${it.code} $url" }
				val head = it.body?.source()?.readUtf8(64).orEmpty()
				check(head.startsWith("#EXTM3U")) { "不是 HLS 清单: ${head.take(32)}" }
			}
		}
	}

	/** 旧版本只存了用户名，没有模型 id，也要能进入详情 */
	@Test
	fun legacyUsernameUrlStillResolves() = runBlocking {
		val content = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter()).first()
		val legacy = content.copy(url = content.url.substringAfter(':'))
		val details = Yelive(ContentLoaderContextMock).getDetails(legacy)
		check(details.chapters?.size == 1) { "旧格式链接解析失败: ${details.url}" }
		println("[YELIVE] legacy=${details.title} chapter=${details.chapters?.single()?.title}")
	}

	@Test
	fun searchReturnsModels() = runBlocking {
		val results = parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "chinese"))
		check(results.isNotEmpty()) { "搜索 chinese 没有结果" }
		println("[YELIVE] search='chinese' first=${results.first().title}")
	}
}
