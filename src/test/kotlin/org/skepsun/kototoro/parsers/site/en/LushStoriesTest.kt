package org.skepsun.kototoro.parsers.site.en

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.Content
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentParserSource
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lush Stories 离线测试。夹具位于 `src/test/resources/fixtures/lushstories/`，
 * 全部为脱敏占位页面，不包含线上成人作品原文。
 */
class LushStoriesTest {

	private val host = "www.lushstories.com"
	private val base = "https://$host"
	private val listUrl = "$base/stories?sort=added&per_page=15&page=1"
	private val listPage2Url = "$base/stories?sort=added&per_page=15&page=2"
	private val listPage3Url = "$base/stories?sort=added&per_page=15&page=3"
	private val detailUrl = "$base/stories/anal/sample-story-one"
	private val filterOptionsUrl = "$base/stories"

	private fun parser(
		fixtures: Map<String, String> = emptyMap(),
		responseCodes: Map<String, Int> = emptyMap(),
		transformBody: (okhttp3.Request, String) -> String = { _, body -> body },
	): Pair<LushStories, OfflineContentLoaderContext> {
		val context = OfflineContentLoaderContext(
			fixtures = fixtures,
			responseCodes = responseCodes,
			transformBody = transformBody,
		)
		return LushStories(context) to context
	}

	private fun fixture(name: String): String = "lushstories/$name"

	private fun seed(
		p: LushStories,
		path: String,
		title: String = "Fallback Title",
		description: String = "Fallback description",
		authors: Set<String> = setOf("Fallback Author"),
		coverUrl: String? = "https://example.com/fallback-cover.jpg",
	): Content = Content(
		id = p.generateUid(path),
		title = title,
		altTitles = emptySet(),
		url = path,
		publicUrl = "$base$path",
		rating = RATING_UNKNOWN,
		contentRating = ContentRating.ADULT,
		coverUrl = coverUrl,
		tags = emptySet(),
		state = null,
		authors = authors,
		largeCoverUrl = coverUrl,
		description = description,
		source = p.source,
	)

	private fun chapter(
		p: LushStories,
		path: String,
		title: String? = "Chapter Title",
	): ContentChapter = ContentChapter(
		id = p.generateUid(path),
		title = title,
		number = 1f,
		volume = 0,
		url = path,
		scanlator = null,
		uploadDate = 0L,
		branch = null,
		source = p.source,
	)

	private fun tag(p: LushStories, key: String, title: String = "Tag"): ContentTag =
		ContentTag(title = title, key = key, source = p.source)

	private suspend fun assertParseException(block: suspend () -> Unit) {
		val error = runCatching { block() }.exceptionOrNull()
		assertTrue(error is ParseException, "Expected ParseException but got $error")
	}

	@Test
	fun `registers source config and defaults`() {
		assertEquals("Lush Stories", ContentParserSource.LUSHSTORIES.title)
		assertEquals("en", ContentParserSource.LUSHSTORIES.locale)
		assertEquals(ContentType.HENTAI_NOVEL, ContentParserSource.LUSHSTORIES.contentType)

		val p = LushStories(OfflineContentLoaderContext())
		assertEquals(listOf("www.lushstories.com"), p.configKeyDomain.presetValues.toList())
		assertEquals("www.lushstories.com", p.configKeyDomain.defaultValue)
		assertEquals("www.lushstories.com", p.domain)
		assertEquals(15, p.pageSize)

		val keys = mutableListOf<ConfigKey<*>>()
		p.onCreateConfig(keys)
		val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
		assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
		assertEquals(setOf(p.configKeyDomain, userAgentKey), keys.toSet())

		val headers = p.getRequestHeaders()
		assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
		assertTrue(headers["Accept"].orEmpty().contains("text/html"))
		assertTrue(headers["Accept-Language"].orEmpty().startsWith("en-US"))
		assertEquals("1", headers["Upgrade-Insecure-Requests"])
		assertTrue(headers["Sec-CH-UA"].orEmpty().isNotEmpty())
		assertEquals("?0", headers["Sec-CH-UA-Mobile"])
		assertTrue(headers["Sec-CH-UA-Platform"].orEmpty().isNotEmpty())

		(p.config as SourceConfigMock).set(userAgentKey, "CustomTestUserAgent")
		assertEquals("CustomTestUserAgent", p.getRequestHeaders()["User-Agent"])
	}

	@Test
	fun `exposes capabilities sort orders and default sort`() {
		val p = LushStories(OfflineContentLoaderContext())
		assertEquals(
			setOf(
				SortOrder.NEWEST,
				SortOrder.RELEVANCE,
				SortOrder.POPULARITY,
				SortOrder.POPULARITY_WEEK,
				SortOrder.RATING,
				SortOrder.ALPHABETICAL,
			),
			p.availableSortOrders,
		)
		assertEquals(SortOrder.NEWEST, p.defaultSortOrder)
		val capabilities = p.filterCapabilities
		assertFalse(capabilities.isMultipleTagsSupported)
		assertFalse(capabilities.isTagsExclusionSupported)
		assertTrue(capabilities.isSearchSupported)
		assertTrue(capabilities.isSearchWithFiltersSupported)
		assertFalse(capabilities.isYearSupported)
		assertFalse(capabilities.isYearRangeSupported)
		assertFalse(capabilities.isOriginalLocaleSupported)
		assertFalse(capabilities.isAuthorSearchSupported)
	}

	@Test
	fun `parses list cards and filters carousel non-fiction audio and duplicates`() = runBlocking {
		val (p, ctx) = parser(fixtures = mapOf(listUrl to fixture("list_page1.html")))
		val list = p.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

		assertEquals(listOf(listUrl), ctx.requests)
		assertEquals(
			listOf(
				"/stories/anal/sample-story-one",
				"/stories/novels/sample-story-two",
				"/stories/novels/placeholder-card",
			),
			list.map { it.url },
		)
		assertTrue(list.none { it.url.contains("carousel") })
		assertTrue(list.none { it.url.contains("poem") })
		assertTrue(list.none { it.url.contains("audio") })

		val first = list[0]
		assertEquals("Sample Story One", first.title)
		assertEquals("$base/stories/anal/sample-story-one", first.publicUrl)
		assertEquals(p.generateUid("/stories/anal/sample-story-one"), first.id)
		assertEquals(RATING_UNKNOWN, first.rating)
		assertEquals(ContentRating.ADULT, first.contentRating)
		assertNull(first.coverUrl)
		assertNull(first.largeCoverUrl)
		assertNull(first.state)
		assertEquals(setOf("sample_author"), first.authors)
		assertEquals("A harmless sample excerpt about a quiet evening.", first.description)
		assertEquals(
			setOf("category:anal", "tag:first-time", "tag:dominant / submissive"),
			first.tags.map { it.key }.toSet(),
		)
		val categoryTag = first.tags.first { it.key == "category:anal" }
		assertEquals("Anal", categoryTag.title)
		val slashTag = first.tags.first { it.key == "tag:dominant / submissive" }
		assertEquals("dominant / submissive", slashTag.title)
		assertEquals(ContentParserSource.LUSHSTORIES, first.source)

		val second = list[1]
		assertEquals("Sample Story Two", second.title)
		assertEquals(setOf("avian_author"), second.authors)
		assertEquals("Second harmless excerpt about a train journey.", second.description)
		assertEquals(
			setOf("category:novels", "tag:fantasy"),
			second.tags.map { it.key }.toSet(),
		)

		val placeholder = list[2]
		assertNull(placeholder.description)
		assertTrue(placeholder.authors.isEmpty())
	}

	@Test
	fun `maps declared sort orders and falls back to added`() = runBlocking {
		val cases = listOf(
			SortOrder.NEWEST to "added",
			SortOrder.RELEVANCE to "relevance",
			SortOrder.POPULARITY to "views",
			SortOrder.POPULARITY_WEEK to "trending",
			SortOrder.RATING to "score",
			SortOrder.ALPHABETICAL to "title",
			SortOrder.UPDATED to "added",
		)
		for ((order, slug) in cases) {
			val expectedUrl = "$base/stories?sort=$slug&per_page=15&page=1"
			val (p, ctx) = parser(fixtures = mapOf(expectedUrl to fixture("list_page1.html")))
			val list = p.getListPage(1, order, ContentListFilter.EMPTY)
			assertTrue(list.isNotEmpty(), "sort $order returned empty")
			assertEquals(listOf(expectedUrl), ctx.requests)
		}
	}

	@Test
	fun `parses page two and returns empty for non-positive pages without request`() = runBlocking {
		val (p, ctx) = parser(fixtures = mapOf(listPage2Url to fixture("list_page2.html")))
		val list = p.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
		assertEquals(listOf(listPage2Url), ctx.requests)
		assertEquals(listOf("/stories/bdsm/sample-story-page-two"), list.map { it.url })
		assertEquals("Sample Story Page Two", list.single().title)
		assertEquals(setOf("second_author"), list.single().authors)
		assertEquals("A harmless second-page excerpt.", list.single().description)

		val (emptyParser, emptyContext) = parser()
		assertTrue(emptyParser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
		assertTrue(emptyParser.getListPage(-3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
		assertTrue(emptyContext.requests.isEmpty())
	}

	@Test
	fun `out of range pages return empty while first page 404 throws`() = runBlocking {
		val (oobParser, oobContext) = parser(fixtures = mapOf(listPage3Url to fixture("list_oob.html")))
		assertTrue(oobParser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
		assertEquals(listOf(listPage3Url), oobContext.requests)

		val (maxParser, _) = parser(
			fixtures = mapOf(listPage3Url to fixture("list_oob.html")),
			transformBody = { _, body -> body.replace("value=\"2\"", "value=\"3\"") },
		)
		assertTrue(maxParser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())

		val (notFoundP2, _) = parser(
			fixtures = mapOf(listPage2Url to fixture("notfound.html")),
			responseCodes = mapOf(listPage2Url to 404),
		)
		assertTrue(notFoundP2.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())

		val (notFoundP1, _) = parser(
			fixtures = mapOf(listUrl to fixture("notfound.html")),
			responseCodes = mapOf(listUrl to 404),
		)
		assertThrows<NotFoundException> {
			runBlocking { notFoundP1.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
		}

		val (invalidList, _) = parser(fixtures = mapOf(listUrl to fixture("invalid_list.html")))
		assertParseException {
			invalidList.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
		}
	}

	@Test
	fun `searches server side and returns empty for garbage queries without recommendations`() = runBlocking {
		val nurseUrl = "$base/stories?keywords=nurse&sort=relevance&per_page=15&page=1"
		val garbage1 = "$base/stories?keywords=zzqxjvkwp&sort=relevance&per_page=15&page=1"
		val garbage2 = "$base/stories?keywords=qwertyuiop987654&sort=added&per_page=15&page=1"
		val (p, ctx) = parser(
			fixtures = mapOf(
				nurseUrl to fixture("search_nurse.html"),
				garbage1 to fixture("search_empty.html"),
				garbage2 to fixture("search_empty.html"),
			),
		)

		val hits = p.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "nurse"))
		assertEquals(1, hits.size)
		assertEquals("/stories/medical/nurse-sample-story", hits.single().url)
		assertEquals("Nurse Sample Story", hits.single().title)
		assertEquals(
			setOf("category:medical", "tag:uniform"),
			hits.single().tags.map { it.key }.toSet(),
		)

		assertTrue(
			p.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "zzqxjvkwp")).isEmpty(),
		)
		assertTrue(
			p.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty(),
		)
		assertEquals(listOf(nurseUrl, garbage1, garbage2), ctx.requests)
	}

	@Test
	fun `blank search query is omitted and search combines with category tag and sort`() = runBlocking {
		val blankUrl = listUrl
		val categorySearchUrl = "$base/stories/anal?keywords=nurse&sort=relevance&per_page=15&page=1"
		val tagSearchUrl = "$base/stories?keywords=nurse&tag=uniform&sort=relevance&per_page=15&page=1"
		val (p, ctx) = parser(
			fixtures = mapOf(
				blankUrl to fixture("list_page1.html"),
				categorySearchUrl to fixture("category_anal.html"),
				tagSearchUrl to fixture("search_nurse.html"),
			),
		)
		assertTrue(p.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "   ")).isNotEmpty())

		val categoryResult = p.getListPage(
			1,
			SortOrder.RELEVANCE,
			ContentListFilter(
				query = "nurse",
				tags = setOf(tag(p, "category:anal", "Anal")),
			),
		)
		assertEquals(listOf("/stories/anal/anal-category-story"), categoryResult.map { it.url })

		val tagResult = p.getListPage(
			1,
			SortOrder.RELEVANCE,
			ContentListFilter(
				query = "nurse",
				tags = setOf(tag(p, "tag:uniform", "uniform")),
			),
		)
		assertEquals(listOf("/stories/medical/nurse-sample-story"), tagResult.map { it.url })
		assertEquals(listOf(blankUrl, categorySearchUrl, tagSearchUrl), ctx.requests)
	}

	@Test
	fun `routes category and single tag filters including encoded values`() = runBlocking {
		val categoryUrl = "$base/stories/anal?sort=added&per_page=15&page=1"
		val tagUrl = "$base/stories?tag=submission&sort=added&per_page=15&page=1"
		val encodedTagUrl = "$base/stories?tag=dominant%20%2F%20submissive&sort=added&per_page=15&page=1"
		val (p, ctx) = parser(
			fixtures = mapOf(
				categoryUrl to fixture("category_anal.html"),
				tagUrl to fixture("list_page1.html"),
				encodedTagUrl to fixture("list_page1.html"),
			),
		)

		val categoryResult = p.getListPage(
			1,
			SortOrder.NEWEST,
			ContentListFilter(tags = setOf(tag(p, "category:anal", "Anal"))),
		)
		assertEquals(listOf("/stories/anal/anal-category-story"), categoryResult.map { it.url })

		assertTrue(
			p.getListPage(
				1,
				SortOrder.NEWEST,
				ContentListFilter(tags = setOf(tag(p, "tag:submission", "submission"))),
			).isNotEmpty(),
		)
		assertTrue(
			p.getListPage(
				1,
				SortOrder.NEWEST,
				ContentListFilter(tags = setOf(tag(p, "tag:dominant / submissive", "dominant / submissive"))),
			).isNotEmpty(),
		)
		assertEquals(listOf(categoryUrl, tagUrl, encodedTagUrl), ctx.requests)
	}

	@Test
	fun `rejects invalid filters before sending a request`() = runBlocking {
		val (probe, _) = parser(fixtures = mapOf(listUrl to fixture("list_page1.html")))
		val invalidFilters = listOf(
			ContentListFilter(tags = emptySet(), tagsExclude = setOf(tag(probe, "tag:first-time"))),
			ContentListFilter(tags = setOf(tag(probe, "tag:first-time")), tagsExclude = setOf(tag(probe, "tag:fantasy"))),
			ContentListFilter(tags = setOf(tag(probe, ""))),
			ContentListFilter(tags = setOf(tag(probe, "borderless-key"))),
			ContentListFilter(tags = setOf(tag(probe, "unknown:value"))),
			ContentListFilter(tags = setOf(tag(probe, "Category:anal"))),
			ContentListFilter(tags = setOf(tag(probe, "category:"))),
			ContentListFilter(tags = setOf(tag(probe, "category:Anal"))),
			ContentListFilter(tags = setOf(tag(probe, "category:unknown"))),
			ContentListFilter(tags = setOf(tag(probe, "category:audio"))),
			ContentListFilter(tags = setOf(tag(probe, "category:erotic-poems"))),
			ContentListFilter(tags = setOf(tag(probe, "category:love-poems"))),
			ContentListFilter(tags = setOf(tag(probe, "category:create"))),
			ContentListFilter(tags = setOf(tag(probe, "category:recommended"))),
			ContentListFilter(tags = setOf(tag(probe, "category:editors-picks"))),
			ContentListFilter(tags = setOf(tag(probe, "category:famous"))),
			ContentListFilter(tags = setOf(tag(probe, "category:legendary"))),
			ContentListFilter(tags = setOf(tag(probe, "category:competition-winners"))),
			ContentListFilter(tags = setOf(tag(probe, "tag:"))),
			ContentListFilter(tags = setOf(tag(probe, "tag:   "))),
			ContentListFilter(tags = setOf(tag(probe, "tag:line\nbreak"))),
			ContentListFilter(
				tags = setOf(
					tag(probe, "category:anal", "Anal"),
					tag(probe, "tag:first-time", "first-time"),
				),
			),
		)
		for ((index, filter) in invalidFilters.withIndex()) {
			val (p, ctx) = parser(fixtures = mapOf(listUrl to fixture("list_page1.html")))
			assertParseException {
				p.getListPage(1, SortOrder.NEWEST, filter)
			}
			assertTrue(ctx.requests.isEmpty(), "Invalid filter #$index sent a request: ${ctx.requests}")
		}
	}

	@Test
	fun `parses details chapters authors tags and clears covers`() = runBlocking {
		val (p, ctx) = parser(fixtures = mapOf(detailUrl to fixture("detail_p.html")))
		val input = seed(p, "/stories/anal/sample-story-one")
		val details = p.getDetails(input)

		assertEquals(listOf(detailUrl), ctx.requests)
		assertEquals("Sample Story One", details.title)
		assertEquals("A harmless sample description.", details.description)
		assertEquals(setOf("sample_author"), details.authors)
		assertNull(details.coverUrl)
		assertNull(details.largeCoverUrl)
		assertEquals(ContentRating.ADULT, details.contentRating)
		assertEquals(input.id, details.id)
		assertEquals(input.url, details.url)
		assertEquals(input.publicUrl, details.publicUrl)
		assertEquals(ContentParserSource.LUSHSTORIES, details.source)
		assertEquals(
			setOf("category:anal", "tag:first-time", "tag:dominant / submissive"),
			details.tags.map { it.key }.toSet(),
		)
		assertEquals(3, details.tags.size)
		assertEquals("Anal", details.tags.first { it.key == "category:anal" }.title)
		assertEquals(
			"first-time",
			details.tags.first { it.key == "tag:first-time" }.title,
		)
		assertEquals(
			"dominant / submissive",
			details.tags.first { it.key == "tag:dominant / submissive" }.title,
		)

		val chapters = details.chapters.orEmpty()
		assertEquals(1, chapters.size)
		val chapter = chapters.single()
		assertEquals(p.generateUid("/stories/anal/sample-story-one"), chapter.id)
		assertEquals("Sample Story One", chapter.title)
		assertEquals(1f, chapter.number)
		assertEquals(0, chapter.volume)
		assertEquals("/stories/anal/sample-story-one", chapter.url)
		assertNull(chapter.scanlator)
		assertEquals(0L, chapter.uploadDate)
		assertNull(chapter.branch)
		assertEquals(ContentParserSource.LUSHSTORIES, chapter.source)

		val fromPublicUrl = input.copy(url = "")
		val detailsFromPublic = p.getDetails(fromPublicUrl)
		assertEquals("Sample Story One", detailsFromPublic.title)
	}

	@Test
	fun `detail tags route back to list filters`() = runBlocking {
		val categoryUrl = "$base/stories/anal?sort=added&per_page=15&page=1"
		val firstTagUrl = "$base/stories?tag=first-time&sort=added&per_page=15&page=1"
		val slashTagUrl = "$base/stories?tag=dominant%20%2F%20submissive&sort=added&per_page=15&page=1"
		val (p, ctx) = parser(
			fixtures = mapOf(
				detailUrl to fixture("detail_p.html"),
				categoryUrl to fixture("category_anal.html"),
				firstTagUrl to fixture("list_page1.html"),
				slashTagUrl to fixture("list_page1.html"),
			),
		)
		val details = p.getDetails(seed(p, "/stories/anal/sample-story-one"))
		for (contentTag in details.tags) {
			val list = p.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(contentTag)))
			assertTrue(list.isNotEmpty(), "Tag ${contentTag.key} did not open a list")
		}
		assertEquals(listOf(detailUrl, categoryUrl, firstTagUrl, slashTagUrl), ctx.requests)
	}

	@Test
	fun `rejects invalid detail paths before requesting and propagates detail 404`() = runBlocking {
		val invalidPaths = listOf(
			"/stories/only-one",
			"/stories/anal/too/many",
			"/profile/sample_author",
			"/stories/audio/audio-one",
			"/stories/erotic-poems/poem-one",
			"/stories/love-poems/love-one",
			"/stories/create/novel-one",
			"/stories/recommended/pick-one",
			"/stories/editors-picks/pick-one",
			"/stories/famous/pick-one",
			"/stories/legendary/pick-one",
			"/stories/competition-winners/pick-one",
			"/stories/unknown-category/story",
		)
		for (path in invalidPaths) {
			val (p, ctx) = parser()
			assertParseException {
				p.getDetails(seed(p, path))
			}
			assertTrue(ctx.requests.isEmpty(), "Invalid detail path sent request: $path")
		}

		val missingPath = "/stories/anal/missing-story"
		val missingUrl = "$base$missingPath"
		val (p, ctx) = parser(
			fixtures = mapOf(missingUrl to fixture("notfound.html")),
			responseCodes = mapOf(missingUrl to 404),
		)
		assertThrows<NotFoundException> {
			runBlocking { p.getDetails(seed(p, missingPath)) }
		}
		assertEquals(listOf(missingUrl), ctx.requests)
	}

	@Test
	fun `cleans story body paragraphs into html and data pages`() = runBlocking {
		val (p, ctx) = parser(fixtures = mapOf(detailUrl to fixture("detail_p.html")))
		val chapter = chapter(p, "/stories/anal/sample-story-one", "Sample Story One")
		val content = p.getChapterContent(chapter)
		assertNotNull(content)
		val html = content?.html.orEmpty()

		assertTrue(html.startsWith("<!DOCTYPE html>"))
		assertTrue(html.contains("<meta charset=\"utf-8\"/>"))
		assertTrue(html.contains("<title>Sample Story One</title>"))
		assertTrue(html.contains("<h1>Sample Story One</h1>"))
		assertTrue(html.contains("<p>First paragraph stays readable.</p>"))
		assertTrue(html.contains("<p>Second paragraph has emphasis and keeps its text.</p>"))
		assertTrue(html.contains("<p>Third paragraph &amp; final sentence.</p>"))
		assertEquals(3, Regex("<p>").findAll(html).count())
		assertFalse(html.contains("Bad script text"))
		assertFalse(html.contains("Sponsored text"))
		assertFalse(html.contains("Hidden text"))
		assertFalse(html.contains("Outer advert text"))
		assertFalse(html.contains("onclick"))
		assertFalse(html.contains("<script", ignoreCase = true))
		assertTrue(content?.images.orEmpty().isEmpty())

		val pages = p.getPages(chapter)
		assertEquals(1, pages.size)
		val page = pages.single()
		assertEquals(p.generateUid(chapter.url), page.id)
		assertNull(page.preview)
		assertEquals(ContentParserSource.LUSHSTORIES, page.source)
		assertTrue(page.url.startsWith("data:text/html;charset=utf-8;base64,"))
		assertEquals(page.url, p.getPageUrl(page))
		val decoded = String(
			Base64.getDecoder().decode(page.url.substringAfter(',')),
			StandardCharsets.UTF_8,
		)
		assertTrue(decoded.startsWith("<!DOCTYPE html>"))
		assertEquals(html, decoded)
		assertEquals(listOf(detailUrl, detailUrl), ctx.requests)
	}

	@Test
	fun `supports line break story bodies and escapes chapter title`() = runBlocking {
		val brPath = "/stories/microfiction/sample-br-story"
		val brUrl = "$base$brPath"
		val (p, ctx) = parser(fixtures = mapOf(brUrl to fixture("detail_br.html")))
		val brChapter = chapter(p, brPath, "Sample BR Story")
		val brContent = p.getChapterContent(brChapter)
		assertNotNull(brContent)
		val brHtml = brContent?.html.orEmpty()
		assertEquals(3, Regex("<p>").findAll(brHtml).count())
		assertTrue(
			brHtml.contains(
				"<p>First line.</p><p>Second paragraph.</p><p>Third paragraph.</p>",
			),
		)

		val (detailParser, _) = parser(fixtures = mapOf(detailUrl to fixture("detail_p.html")))
		val escaped = detailParser.getChapterContent(
			chapter(detailParser, "/stories/anal/sample-story-one", "A & B <C>"),
		)
		val escapedHtml = escaped?.html.orEmpty()
		assertTrue(escapedHtml.contains("<title>A &amp; B &lt;C&gt;</title>"))
		assertTrue(escapedHtml.contains("<h1>A &amp; B &lt;C&gt;</h1>"))

		val fallbackTitle = detailParser.getChapterContent(
			chapter(detailParser, "/stories/anal/sample-story-one", "   "),
		)
		assertTrue(fallbackTitle?.html.orEmpty().contains("<h1>Sample Story One</h1>"))
		assertEquals(listOf(brUrl), ctx.requests)
	}

	@Test
	fun `throws parse exception when story body is missing or empty`() = runBlocking {
		val missingPath = "/stories/anal/sample-missing-body"
		val missingUrl = "$base$missingPath"
		val (missingParser, _) = parser(
			fixtures = mapOf(missingUrl to fixture("detail_missing_body.html")),
		)
		assertParseException {
			missingParser.getChapterContent(chapter(missingParser, missingPath))
		}

		val emptyPath = "/stories/anal/sample-empty-body"
		val emptyUrl = "$base$emptyPath"
		val (emptyParser, _) = parser(
			fixtures = mapOf(emptyUrl to fixture("detail_empty_body.html")),
		)
		assertParseException {
			emptyParser.getChapterContent(chapter(emptyParser, emptyPath))
		}
	}

	@Test
	fun `provides grouped filter options and routes their keys`() = runBlocking {
		val categoryUrl = "$base/stories/anal?sort=added&per_page=15&page=1"
		val tagUrl = "$base/stories?tag=first-time&sort=added&per_page=15&page=1"
		val (p, ctx) = parser(
			fixtures = mapOf(
				filterOptionsUrl to fixture("list_page1.html"),
				categoryUrl to fixture("category_anal.html"),
				tagUrl to fixture("list_page1.html"),
			),
		)
		val options = p.getFilterOptions()
		assertEquals(
			listOf(
				"category:anal",
				"category:novels",
				"category:bdsm",
				"category:lesbian",
				"category:microfiction",
			),
			options.tagGroups.first().tags.map { it.key },
		)
		assertEquals(
			listOf("tag:first-time", "tag:dominant / submissive", "tag:fantasy"),
			options.tagGroups.last().tags.map { it.key },
		)
		val allKeys = options.availableTags.map { it.key }.toSet()
		for (excluded in listOf(
			"audio",
			"erotic-poems",
			"love-poems",
			"create",
			"recommended",
			"editors-picks",
			"famous",
			"legendary",
			"competition-winners",
		)) {
			assertFalse("category:$excluded" in allKeys, "Excluded category leaked: $excluded")
		}
		assertFalse("tag:carousel-only" in allKeys)
		assertFalse("tag:audio-tag" in allKeys)
		assertEquals(8, options.availableTags.size)
		assertEquals(2, options.tagGroups.size)
		assertEquals("Categories", options.tagGroups[0].title)
		assertEquals("Tags", options.tagGroups[1].title)
		assertTrue(options.tagGroups.all { it.isExclusive })
		assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
		assertEquals(setOf(ContentType.HENTAI_NOVEL), options.availableContentTypes)
		assertTrue(options.availableStates.isEmpty())
		assertTrue(options.availableDemographics.isEmpty())
		assertTrue(options.availableLocales.isEmpty())

		val category = options.availableTags.first { it.key == "category:anal" }
		val firstTag = options.availableTags.first { it.key == "tag:first-time" }
		assertTrue(
			p.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))).isNotEmpty(),
		)
		assertTrue(
			p.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(firstTag))).isNotEmpty(),
		)
		assertEquals(listOf(filterOptionsUrl, categoryUrl, tagUrl), ctx.requests)
	}

	@Test
	fun `caps filter options and throws when categories are missing`() = runBlocking {
		val (p, ctx) = parser(
			fixtures = mapOf(filterOptionsUrl to fixture("filter_options_cap.html")),
		)
		val options = p.getFilterOptions()
		assertEquals(120, options.availableTags.size)
		assertEquals(56, options.tagGroups[0].tags.size)
		assertEquals(64, options.tagGroups[1].tags.size)
		assertTrue(options.availableTags.any { it.key == "tag:tag-063" })
		assertFalse(options.availableTags.any { it.key == "tag:tag-064" })
		val flattened = LinkedHashSet<ContentTag>()
		flattened += options.tagGroups[0].tags
		flattened += options.tagGroups[1].tags
		assertEquals(flattened, options.availableTags)
		assertEquals(listOf(filterOptionsUrl), ctx.requests)

		val (missing, missingContext) = parser(
			fixtures = mapOf(filterOptionsUrl to fixture("invalid_list.html")),
		)
		assertParseException {
			missing.getFilterOptions()
		}
		assertEquals(listOf(filterOptionsUrl), missingContext.requests)
	}

	@Test
	fun `caches filter options per domain and expires after ten minutes`() = runBlocking {
		var now = 1_000_000L
		val mirror = "mirror.lushstories.test"
		val mirrorUrl = "https://$mirror/stories"
		val (p, ctx) = parser(
			fixtures = mapOf(
				filterOptionsUrl to fixture("list_page1.html"),
				mirrorUrl to fixture("list_page1.html"),
			),
		)
		p.cacheClock = { now }
		val first = p.getFilterOptions()
		assertSame(first, p.getFilterOptions())
		assertEquals(listOf(filterOptionsUrl), ctx.requests)

		now += 10 * 60 * 1000L
		assertSame(first, p.getFilterOptions())
		assertEquals(1, ctx.requests.size)

		now += 1L
		val expired = p.getFilterOptions()
		assertEquals(first, expired)
		assertEquals(listOf(filterOptionsUrl, filterOptionsUrl), ctx.requests)

		(p.config as SourceConfigMock).set(p.configKeyDomain, mirror)
		val mirrorOptions = p.getFilterOptions()
		assertEquals(first, mirrorOptions)
		assertEquals(listOf(filterOptionsUrl, filterOptionsUrl, mirrorUrl), ctx.requests)
	}

	@Test
	fun `uses custom domain consistently while keeping uid domain independent`() = runBlocking {
		val mirror = "mirror.lushstories.test"
		val mirrorListUrl = "https://$mirror/stories?sort=added&per_page=15&page=1"
		val mirrorDetailUrl = "https://$mirror/stories/anal/sample-story-one"
		val (p, ctx) = parser(
			fixtures = mapOf(
				mirrorListUrl to fixture("list_page1.html"),
				mirrorDetailUrl to fixture("detail_p.html"),
			),
		)
		(p.config as SourceConfigMock).set(p.configKeyDomain, mirror)
		val list = p.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
		assertEquals(listOf(mirrorListUrl), ctx.requests)
		val item = list.first { it.url == "/stories/anal/sample-story-one" }
		assertEquals("https://$mirror/stories/anal/sample-story-one", item.publicUrl)
		assertEquals(p.generateUid("/stories/anal/sample-story-one"), item.id)

		val details = p.getDetails(item)
		assertEquals(mirrorDetailUrl, ctx.requests.last())
		assertEquals("Sample Story One", details.title)
	}

	@Test
	fun `cancellation from request path is not swallowed`() = runBlocking {
		val started = CountDownLatch(1)
		val release = CountDownLatch(1)
		val context = OfflineContentLoaderContext(
			fixtures = mapOf(detailUrl to fixture("detail_p.html")),
			transformBody = { _, body ->
				started.countDown()
				release.await(5, TimeUnit.SECONDS)
				body
			},
		)
		val p = LushStories(context)
		val deferred = async(start = CoroutineStart.UNDISPATCHED) {
			p.getChapterContent(chapter(p, "/stories/anal/sample-story-one"))
		}
		try {
			assertTrue(started.await(5, TimeUnit.SECONDS))
			deferred.cancel()
			val error = runCatching { deferred.await() }.exceptionOrNull()
			assertTrue(error is CancellationException, "Expected cancellation, got $error")
		} finally {
			release.countDown()
		}
	}
}
