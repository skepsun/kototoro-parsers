package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentSource
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.util.generateUid

/**
 * SOOP 直播线上冒烟（默认关闭）。
 *
 * ```
 * SOOPLIVE_INTEGRATION_TEST=1 ./gradlew test --tests "*SoopLiveIntegrationTest" --no-daemon
 * ```
 *
 * 不锁定房间号、标题或条数；只验证当前公开列表、搜索、分类、详情与 HLS 播放链路可用。
 */
@EnabledIfEnvironmentVariable(named = "SOOPLIVE_INTEGRATION_TEST", matches = "1")
class SoopLiveIntegrationTest {

	private val context = ContentLoaderContextMock
	private val parser = SoopLive(context)

	@Test
	fun `list exposes public rooms and first last covers are reachable`() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		println("SOOP list: ${list.size} items, first=${list.firstOrNull()?.title}")

		assertTrue(list.isNotEmpty(), "主列表应返回公开直播间")
		assertTrue(list.size <= 60, "主列表单页不应超过 pageSize")
		assertTrue(list.all { it.source == parser.source })
		assertTrue(list.all { it.publicUrl.startsWith("https://www.sooplive.co.kr/") })
		assertTrue(list.all { it.url.isNotBlank() && !it.url.contains(':') }, "内部 URL 应为稳定主播 ID")

		val first = list.first()
		val last = list.last()
		assertNotNull(first.coverUrl, "首个直播间应有封面")
		assertNotNull(last.coverUrl, "最后一个直播间应有封面")

		for (item in listOf(first, last)) {
			val cover = item.coverUrl ?: error("Missing cover for ${item.url}")
			context.httpClient.newCall(
				Request.Builder()
					.url(cover)
					.header("Range", "bytes=0-1024")
					.tag(ContentSource::class.java, parser.source)
					.apply {
						val headers = parser.getRequestHeaders()
						for (name in headers.names()) {
							header(name, headers[name].orEmpty())
						}
					}
					.build(),
			).execute().use { response ->
				val contentType = response.header("Content-Type").orEmpty()
				println("cover ${item.url}: ${response.code} $contentType")
				assertTrue(response.code in 200..399, "封面不可用: $cover -> ${response.code}")
				assertTrue(contentType.startsWith("image/"), "封面响应类型应为图片: $cover -> $contentType")
			}
		}
	}

	@Test
	fun `search finds real rooms and garbage queries return empty`() = runBlocking {
		val hits = parser.getList(0, SortOrder.RELEVANCE, ContentListFilter(query = "게임"))
		println("SOOP search '게임': ${hits.size} items, first=${hits.firstOrNull()?.title}")
		assertTrue(hits.isNotEmpty(), "真实关键字应命中直播间")
		assertTrue(hits.all { it.title.isNotBlank() && it.url.isNotBlank() })

		val junk1 = parser.getList(0, SortOrder.RELEVANCE, ContentListFilter(query = "zzqxjvkwp"))
		val junk2 = parser.getList(0, SortOrder.RELEVANCE, ContentListFilter(query = "qwertyuiop987654"))
		assertTrue(junk1.isEmpty(), "垃圾查询 1 必须返回空列表: ${junk1.map { it.title }}")
		assertTrue(junk2.isEmpty(), "垃圾查询 2 必须返回空列表: ${junk2.map { it.title }}")
	}

	@Test
	fun `category options and filtered list work`() = runBlocking {
		val options = parser.getFilterOptions()
		assertTrue(options.availableTags.isNotEmpty(), "分类列表应返回可用标签")
		assertTrue(options.tagGroups.any { it.isExclusive && it.tags.isNotEmpty() })
		assertTrue(options.availableTags.all { it.key.length == 8 && it.key.all(Char::isDigit) })
		assertTrue(options.availableTags.all { it.title.isNotBlank() && it.source == parser.source })

		val preferred = options.availableTags.firstOrNull { it.key == "00130000" }
			?: options.availableTags.first()
		var chosen = preferred
		var list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(preferred)))
		if (list.isEmpty()) {
			for (tag in options.availableTags.take(6)) {
				val candidate = parser.getList(0, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag)))
				if (candidate.isNotEmpty()) {
					chosen = tag
					list = candidate
					break
				}
			}
		}
		println("SOOP category ${chosen.key}/${chosen.title}: ${list.size} items")
		assertTrue(list.isNotEmpty(), "至少一个靠前分类应有公开直播间")
		assertTrue(list.all { it.tags.isNotEmpty() }, "分类内容应带分类标签")
		assertTrue(list.all { it.source == parser.source })
	}

	@Test
	fun `details chapters and HLS playback are reachable`() = runBlocking {
		val list = parser.getList(0, SortOrder.POPULARITY, ContentListFilter.EMPTY)
		assertTrue(list.isNotEmpty(), "主列表应返回公开直播间")

		var lastError: Throwable? = null
		var playedUrl: String? = null
		// 榜单头部偶尔可能在列表与播放请求之间切离线，允许从前几个房间依次尝试。
		for (item in list.take(5)) {
			try {
				val details = parser.getDetails(item)
				assertEquals(item.id, details.id)
				assertEquals(item.url, details.url)
				assertTrue(details.title.isNotBlank())
				val chapter = details.chapters?.singleOrNull()
					?: error("Expected exactly one chapter for ${item.publicUrl}")
				assertEquals("直播中", chapter.title)
				assertEquals(item.url, chapter.url)

				val page = parser.getPages(chapter).single()
				assertTrue(page.url.startsWith("https://") || page.url.startsWith("http://"))
				assertNotNull(page.headers)
				assertEquals("https://www.sooplive.co.kr/", page.headers?.get("Referer"))
				assertEquals(parser.generateUid(item.url), page.id)

				context.httpClient.newCall(
					Request.Builder()
						.url(page.url)
						.tag(ContentSource::class.java, parser.source)
						.apply {
							page.headers?.forEach { (name, value) -> header(name, value) }
						}
						.build(),
				).execute().use { response ->
					assertTrue(response.code in 200..299, "播放地址不可用: ${page.url} -> ${response.code}")
					val contentType = response.header("Content-Type").orEmpty()
					val body = response.body?.string().orEmpty()
					println("HLS ${item.url}: ${response.code} $contentType, ${body.length} chars")
					assertTrue(
						body.trimStart().startsWith("#EXTM3U"),
						"HLS 响应应以 #EXTM3U 开头: $contentType",
					)
				}
				playedUrl = page.url
				break
			} catch (e: Exception) {
				lastError = e
			}
		}
		assertTrue(
			playedUrl != null,
			"至少应有一个公开直播间能获取 HLS: ${lastError?.message}",
		)
	}
}
