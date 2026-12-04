package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.SortOrder

/**
 * TwiClip 线上冒烟（默认关闭）。
 *
 * ```
 * TWICLIP_INTEGRATION_TEST=1 ./gradlew test --tests "*TwiClipIntegrationTest"
 * ```
 * 只验证列表、搜索、详情与首尾播放地址可访问，不锁定易变的榜单条数。
 */
@EnabledIfEnvironmentVariable(named = "TWICLIP_INTEGRATION_TEST", matches = "1")
class TwiClipIntegrationTest {

	private val context = ContentLoaderContextMock
	private val parser = TwiClip(context)

	@Test
	fun listHeatByDuration() = runBlocking {
		val filter = ContentListFilter(tags = setOf(ContentTag("5–15 分钟", "duration:15", parser.source)))
		val list = parser.getList(0, SortOrder.POPULARITY, filter)
		println("heat/15: ${list.size} items, first=${list.firstOrNull()?.title}")
		assertTrue(list.isNotEmpty())
		assertTrue(list.all { it.publicUrl.startsWith("https://twiclip.app/tweet/") })
	}

	@Test
	fun garbageSearchReturnsNothing() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = "qzxvbnmkjhgfdsprt"))
		assertTrue(list.isEmpty(), "垃圾查询必须返回空列表: ${list.map { it.title }}")
	}

	@Test
	fun prefixSearchStillWorks() = runBlocking {
		val browse = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		val clipId = browse.first().url.substringAfterLast('/')
		val prefix = clipId.take(8)
		val found = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(query = prefix))
		assertTrue(found.any { it.url.endsWith(clipId) }, "编号前缀 $prefix 应能搜回 $clipId")
	}

	@Test
	fun detailsAndPagesAreReachable() = runBlocking {
		val browse = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		for (item in listOf(browse.first(), browse.last())) {
			val details = parser.getDetails(item)
			val chapter = details.chapters?.singleOrNull()
				?: error("Expected exactly one chapter for ${item.publicUrl}")
			val page = parser.getPages(chapter).single()
			val code = fetchCode(page.url)
			println("pages: ${details.title} -> ${page.url} ($code)")
			assertTrue(code == 200 || code == 206, "播放地址不可用: ${page.url} -> $code")
			val cover = parser.getPageUrl(
				org.skepsun.kototoro.parsers.model.ContentPage(
					id = 0L,
					url = details.coverUrl.orEmpty(),
					preview = null,
					source = parser.source,
				),
			)
			val coverCode = fetchCode(cover)
			assertTrue(coverCode in 200..399, "封面不可用: $cover -> $coverCode")
		}
	}

	private fun fetchCode(url: String): Int {
		val request = Request.Builder()
			.url(url)
			.header("Range", "bytes=0-1024")
			.tag(ContentSource::class.java, parser.source)
			.build()
		return context.httpClient.newCall(request).execute().use { it.code }
	}
}
