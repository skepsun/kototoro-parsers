package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.NotFoundException
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentState
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.util.EnumSet
import java.util.Locale

class EroAsmrTest {

    private val base = "https://eroasmr.com"

    private fun parser(
        extra: Map<String, String> = emptyMap(),
        codes: Map<String, Int> = emptyMap(),
    ): Pair<EroAsmr, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            "$base/?post_type=viem_video" to "eroasmr/list.html",
            "$base/page/2/?post_type=viem_video" to "eroasmr/list_page2.html",
            "$base/page/9999/?post_type=viem_video" to "eroasmr/list_page2.html",
            "$base/?post_type=viem_video&orderby=date&order=ASC" to "eroasmr/list.html",
            "$base/?post_type=viem_video&orderby=modified&order=DESC" to "eroasmr/list.html",
            "$base/?post_type=viem_video&orderby=modified&order=ASC" to "eroasmr/list.html",
            "$base/?post_type=viem_video&orderby=title&order=ASC" to "eroasmr/list.html",
            "$base/?post_type=viem_video&orderby=title&order=DESC" to "eroasmr/list.html",
            "$base/" to "eroasmr/home.html",
            "$base/video-category/sex-roleplays/" to "eroasmr/list.html",
            "$base/video-category/sex-roleplays/page/2/" to "eroasmr/list_page2.html",
            "$base/video-category/sex-roleplays/page/9999/" to "eroasmr/list_page2.html",
            "$base/video-category/sex-roleplays/?orderby=modified&order=DESC" to "eroasmr/list.html",
            "$base/video-category/zzqxjvkwp-not-a-category/" to "eroasmr/list.html",
            "$base/video-tag/blonde/" to "eroasmr/list.html",
            "$base/video-tag/blonde/page/2/" to "eroasmr/list_page2.html",
            "$base/video-tag/tag-one/" to "eroasmr/list.html",
            "$base/video-tag/zzqxjvkwp-not-a-tag/" to "eroasmr/list.html",
            "$base/video/sample-video-one/" to "eroasmr/detail.html",
            "$base/video/sample-missing/" to "eroasmr/detail.html",
            "$base/?s=blonde" to "eroasmr/search_hits.html",
            "$base/?s=blonde&paged=2" to "eroasmr/list_page2.html",
            "$base/?s=blonde&paged=9999" to "eroasmr/list_page2.html",
            "$base/?s=blonde&video_cat=sex-roleplays&orderby=title&order=ASC" to "eroasmr/search_hits.html",
            "$base/?s=blonde&video_tag=moans" to "eroasmr/search_hits.html",
            "$base/?s=teen+sex" to "eroasmr/search_hits.html",
            "$base/?s=zzqxjvkwp" to "eroasmr/search_empty.html",
            "$base/?s=qwertyuiop987654" to "eroasmr/search_empty.html",
        )
        fixtures.putAll(extra)
        val context = OfflineContentLoaderContext(fixtures = fixtures, responseCodes = codes)
        return EroAsmr(context) to context
    }

    private fun tag(parser: EroAsmr, key: String) = ContentTag(key, key, parser.source)

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            EnumSet.of(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.ALPHABETICAL,
                SortOrder.ALPHABETICAL_DESC,
            ),
            parser.availableSortOrders,
        )
        assertEquals(listOf("eroasmr.com"), parser.configKeyDomain.presetValues.toList())
        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent && it.defaultValue == UserAgents.CHROME_DESKTOP })
        val caps = parser.filterCapabilities
        assertTrue(caps.isSearchSupported)
        assertTrue(caps.isSearchWithFiltersSupported)
        assertFalse(caps.isMultipleTagsSupported)
        assertFalse(caps.isTagsExclusionSupported)
        assertFalse(caps.isYearSupported)
        assertFalse(caps.isYearRangeSupported)
        assertFalse(caps.isAuthorSearchSupported)
        assertFalse(caps.isOriginalLocaleSupported)
        assertEquals(ContentType.HENTAI_VIDEO, parser.source.contentType)
    }

    @Test
    fun `list parses main cards with domain independent ids`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, items.size)
        val first = items.first()
        assertEquals("Sample video one", first.title)
        assertEquals("/video/sample-video-one/", first.url)
        assertEquals("$base/video/sample-video-one/", first.publicUrl)
        assertEquals(with(parser) { generateUid("sample-video-one") }, first.id)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals("时长: 01:23", first.description)
        assertEquals("$base/media/2026/01/sample-one.jpg", first.coverUrl)
        assertEquals("时长: 04:56", items.last().description)
        assertEquals("$base/media/2026/01/sample-two.jpg", items.last().coverUrl)
        assertTrue(items.none { it.url.contains("sidebar-decoy") })
        assertEquals(listOf("$base/?post_type=viem_video"), context.requests)
    }

    @Test
    fun `sort orders map to wordpress query parameters`() = runBlocking {
        val expected = linkedMapOf(
            SortOrder.NEWEST to "$base/?post_type=viem_video",
            SortOrder.NEWEST_ASC to "$base/?post_type=viem_video&orderby=date&order=ASC",
            SortOrder.UPDATED to "$base/?post_type=viem_video&orderby=modified&order=DESC",
            SortOrder.UPDATED_ASC to "$base/?post_type=viem_video&orderby=modified&order=ASC",
            SortOrder.ALPHABETICAL to "$base/?post_type=viem_video&orderby=title&order=ASC",
            SortOrder.ALPHABETICAL_DESC to "$base/?post_type=viem_video&orderby=title&order=DESC",
        )
        for ((order, url) in expected) {
            val (parser, context) = parser()
            assertTrue(parser.getListPage(1, order, ContentListFilter.EMPTY).isNotEmpty(), order.name)
            assertEquals(listOf(url), context.requests, order.name)
        }
    }

    @Test
    fun `pagination and out of range pages do not fall back to recommendations`() = runBlocking {
        val (parser, _) = parser(
            codes = mapOf(
                "$base/page/9999/?post_type=viem_video" to 404,
                "$base/video-category/sex-roleplays/page/9999/" to 404,
                "$base/video-category/zzqxjvkwp-not-a-category/" to 404,
                "$base/video-tag/zzqxjvkwp-not-a-tag/" to 404,
                "$base/?s=blonde&paged=9999" to 404,
            ),
        )
        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals("/video/sample-video-three/", page2.single().url)
        assertTrue(parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        val category = tag(parser, "cat:sex-roleplays")
        assertTrue(parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))).isEmpty())
        assertTrue(
            parser.getListPage(9999, SortOrder.NEWEST, ContentListFilter(query = "blonde")).isEmpty(),
        )
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, "cat:zzqxjvkwp-not-a-category"))),
                )
            }
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tags = setOf(tag(parser, "tag:zzqxjvkwp-not-a-tag"))),
                )
            }
        }
        // 首页 404 不能当成空列表吞掉。
        val (broken, _) = parser(codes = mapOf("$base/?post_type=viem_video" to 404))
        assertThrows(NotFoundException::class.java) {
            runBlocking { broken.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
    }

    @Test
    fun `filter options list categories once and cache by domain`() = runBlocking {
        val (parser, context) = parser()
        val options = parser.getFilterOptions()
        assertEquals(9, options.availableTags.size)
        assertTrue(options.availableTags.size <= 120)
        val first = options.availableTags.first()
        assertEquals("cat:sex-roleplays", first.key)
        assertEquals("Roleplays", first.title)
        assertTrue(options.availableTags.none { it.key == "cat:hero-decoy" })
        assertTrue(options.availableTags.any { it.key == "cat:audio-stories" && it.title == "Audio Stories" })
        assertEquals(options.availableTags, options.tagGroups.single().tags)
        assertEquals(setOf(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertTrue(options.availableStates.isEmpty())
        parser.getFilterOptions()
        assertEquals(1, context.requests.count { it == "$base/" })
    }

    @Test
    fun `category and tag lists route to archive fixtures`() = runBlocking {
        val (parser, context) = parser()
        val category = tag(parser, "cat:sex-roleplays")
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        assertEquals(2, items.size)
        parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(category)))
        parser.getListPage(1, SortOrder.UPDATED, ContentListFilter(tags = setOf(category)))
        parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag(parser, "tag:blonde"))))
        parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag(parser, "tag:blonde"))))
        assertEquals(
            listOf(
                "$base/video-category/sex-roleplays/",
                "$base/video-category/sex-roleplays/page/2/",
                "$base/video-category/sex-roleplays/?orderby=modified&order=DESC",
                "$base/video-tag/blonde/",
                "$base/video-tag/blonde/page/2/",
            ),
            context.requests,
        )
    }

    @Test
    fun `invalid tag keys and unsupported filters throw parse exception without fallback`() {
        val (parser, context) = parser()
        for (key in listOf(
            "bogus",
            "cat:",
            "cat:../x",
            "cat:a b",
            "tag:a/b",
            "genre:anal",
            "CAT:sex-roleplays",
            "cat:Sex-Roleplays",
        )) {
            assertThrows(ParseException::class.java, {
                runBlocking {
                    parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag(parser, key))))
                }
            }, key)
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(
                        tags = setOf(tag(parser, "cat:sex-roleplays"), tag(parser, "cat:audio-stories")),
                    ),
                )
            }
        }
        assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(tagsExclude = setOf(tag(parser, "cat:sex-roleplays"))),
                )
            }
        }
        for (filter in listOf(
            ContentListFilter(year = 2024),
            ContentListFilter(author = "someone"),
            ContentListFilter(states = setOf(ContentState.ONGOING)),
            ContentListFilter(locale = Locale.ENGLISH),
        )) {
            assertThrows(ParseException::class.java) {
                runBlocking { parser.getListPage(1, SortOrder.NEWEST, filter) }
            }
        }
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `search combines single filter and garbage keywords return empty`() = runBlocking {
        val (parser, context) = parser()
        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "blonde"))
        assertEquals(1, hits.size)
        assertTrue(hits.none { it.url.contains("sidebar-decoy") })
        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(query = "blonde"))
        assertEquals("/video/sample-video-three/", page2.single().url)
        val withCategory = parser.getListPage(
            1,
            SortOrder.ALPHABETICAL,
            ContentListFilter(query = "blonde", tags = setOf(tag(parser, "cat:sex-roleplays"))),
        )
        assertEquals(1, withCategory.size)
        val withTag = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "blonde", tags = setOf(tag(parser, "tag:moans"))),
        )
        assertEquals(1, withTag.size)
        assertEquals(
            1,
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "teen sex")).size,
        )
        assertEquals(
            listOf(
                "$base/?s=blonde",
                "$base/?s=blonde&paged=2",
                "$base/?s=blonde&video_cat=sex-roleplays&orderby=title&order=ASC",
                "$base/?s=blonde&video_tag=moans",
                "$base/?s=teen+sex",
            ),
            context.requests,
        )
        for (garbage in listOf("zzqxjvkwp", "qwertyuiop987654")) {
            assertTrue(
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = garbage)).isEmpty(),
                garbage,
            )
        }
    }

    @Test
    fun `details clean og title and parse tags and chapters`() = runBlocking {
        val (parser, context) = parser()
        val stub = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(title = "Stale list title")
        val details = parser.getDetails(stub)
        assertEquals("Sample video one", details.title)
        assertFalse(details.title.contains("eroasmr.com", ignoreCase = true))
        assertEquals("Sample description.", details.description)
        assertEquals("$base/media/2026/01/sample-one.jpg", details.coverUrl)
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(setOf("tag:tag-one", "tag:tag-two"), details.tags.map { it.key }.toSet())
        assertEquals("tag one", details.tags.first { it.key == "tag:tag-one" }.title)
        assertTrue(details.tags.none { it.key.contains("sidebar-tag") })
        val chapter = details.chapters?.singleOrNull() ?: throw AssertionError("chapter missing")
        assertEquals("/video/sample-video-one/", chapter.url)
        assertEquals("Watch", chapter.title)

        // 详情页标签点击可路由回列表。
        val clicked = details.tags.first { it.key == "tag:tag-one" }
        val byTag = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clicked)))
        assertTrue(byTag.isNotEmpty())
        assertEquals(
            listOf(
                "$base/?post_type=viem_video",
                "$base/video/sample-video-one/",
                "$base/video-tag/tag-one/",
            ),
            context.requests,
        )
    }

    @Test
    fun `unknown video throws not found`() {
        val (parser, _) = parser(codes = mapOf("$base/video/sample-missing/" to 404))
        val stub = runBlocking {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        }.copy(url = "/video/sample-missing/")
        assertThrows(NotFoundException::class.java) { runBlocking { parser.getDetails(stub) } }
    }

    @Test
    fun `pages resolve mp4 with referer and user agent headers`() = runBlocking {
        val (parser, context) = parser()
        val stub = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
            .copy(url = "/video/sample-video-one/")
        val details = parser.getDetails(stub)
        val chapter = details.chapters?.singleOrNull() ?: throw AssertionError("chapter missing")
        val pages = parser.getPages(chapter)
        val page = pages.single()
        assertEquals("https://video3.eroasmr.com/4/sample-one.mp4", page.url)
        assertEquals("$base/media/2026/01/sample-one.jpg", page.preview)
        assertEquals(with(parser) { generateUid("sample-video-one|video") }, page.id)
        assertNotNull(page.headers)
        val headers = page.headers ?: emptyMap()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("$base/video/sample-video-one/", headers["Referer"])
        assertEquals(2, context.requests.count { it == "$base/video/sample-video-one/" })
    }

    @Test
    fun `missing video source fails with context instead of empty pages`() {
        val (parser, _) = parser(
            extra = mapOf("$base/video/sample-video-one/" to "eroasmr/search_empty.html"),
        )
        val chapter = ContentChapter(
            id = 1L,
            title = "Watch",
            number = 1f,
            volume = 0,
            url = "/video/sample-video-one/",
            scanlator = null,
            uploadDate = 0L,
            branch = null,
            source = parser.source,
        )
        val error = assertThrows(ParseException::class.java) { runBlocking { parser.getPages(chapter) } }
        assertTrue(error.message.orEmpty().contains("EroAsmr"))
    }

    @Test
    fun `custom domain is used in requests and ids stay domain independent`() = runBlocking {
        val (baseParser, _) = parser()
        val baseItem = baseParser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val mirror = "mirror.example"
        val (parser, context) = parser(
            extra = mapOf(
                "https://$mirror/?post_type=viem_video" to "eroasmr/list.html",
                "https://$mirror/" to "eroasmr/home.html",
                "https://$mirror/video/sample-video-one/" to "eroasmr/detail.html",
            ),
        )
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        assertEquals(baseItem.id, item.id)
        assertEquals("https://$mirror/video/sample-video-one/", item.publicUrl)
        val details = parser.getDetails(item)
        assertEquals("https://$mirror/video/sample-video-one/", details.publicUrl)
        val chapter = details.chapters?.singleOrNull() ?: throw AssertionError("chapter missing")
        val pages = parser.getPages(chapter)
        assertEquals("https://$mirror/video/sample-video-one/", pages.single().headers?.get("Referer"))
        parser.getFilterOptions()
        assertTrue(context.requests.isNotEmpty())
        assertTrue(context.requests.all { it.startsWith("https://$mirror/") }, context.requests.toString())
    }
}
