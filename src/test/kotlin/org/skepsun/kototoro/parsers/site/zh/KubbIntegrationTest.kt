package org.skepsun.kototoro.parsers.site.zh

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * 酷番在线验证（默认跳过）：KUBB_INTEGRATION_TEST=1。
 *
 * 站点被 Cloudflare 拦截直连，国内环境需要配置代理（HTTPS_PROXY）。
 */
@EnabledIfEnvironmentVariable(named = "KUBB_INTEGRATION_TEST", matches = "1")
class KubbIntegrationTest {

	private val parser = Kubb(ContentLoaderContextMock)

	@Test
	fun listDetailsAndPlayback() = runBlocking {
		val list = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter())
		check(list.isNotEmpty()) { "首页列表为空" }
		check(list.first().coverUrl != null) { "列表封面为空: ${list.first().url}" }

		val serial = list.firstOrNull { it.coverUrl != null } ?: list.first()
		val details = parser.getDetails(serial)
		val chapters = details.chapters.orEmpty()
		check(chapters.isNotEmpty()) { "剧集为空: ${details.url}" }
		println("[KUBB] ${details.title} chapters=${chapters.size}")

		val pages = parser.getPages(chapters.first())
		check(pages.isNotEmpty()) { "没有播放地址: ${chapters.first().url}" }
		val url = parser.getPageUrl(pages.first())
		check(url.contains(".m3u8") || url.contains(".mp4")) { "播放地址异常: $url" }
		println("[KUBB] stream=$url")
	}

	@Test
	fun searchReturnsParsedItems() = runBlocking {
		val results = parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(query = "三体"))
		check(results.isNotEmpty()) { "搜索「三体」没有结果" }
		check(results.any { it.title.contains("三体") }) { "搜索结果与关键词无关: ${results.map { it.title }}" }
		println("[KUBB] search='三体' first=${results.first().title}")
	}
}
