package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.skepsun.kototoro.parsers.ContentLoaderContextMock
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.AuthRequiredException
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
import java.io.IOException
import java.time.Instant
import java.util.EnumSet

class CosplayTeleTest {

    private val urlParser = CosplayTele(ContentLoaderContextMock)
    private val source = ContentParserSource.COSPLAYTELE

    private fun readFixture(name: String): String {
        val stream = javaClass.getResourceAsStream("/fixtures/cosplaytele/$name")
            ?: error("Missing fixture: $name")
        return stream.bufferedReader(Charsets.UTF_8).readText()
    }

    private fun offline(
        fixtures: Map<String, String>,
        responseCodes: Map<String, Int> = emptyMap(),
    ): OfflineContentLoaderContext {
        val responseTypes = fixtures
            .filterValues { it.endsWith(".json") }
            .keys
            .associateWith { JSON_TYPE }
        return OfflineContentLoaderContext(
            fixtures = fixtures,
            responseCodes = responseCodes,
            responseTypes = responseTypes,
        )
    }

    private fun baseContent(
        url: String,
        title: String = "旧标题",
        coverUrl: String? = null,
        tags: Set<ContentTag> = emptySet(),
    ): Content = Content(
        id = urlParser.generateUid("post/536636"),
        title = title,
        altTitles = emptySet(),
        url = url,
        publicUrl = "https://cosplaytele.com$url",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = coverUrl,
        tags = tags,
        state = null,
        authors = emptySet(),
        largeCoverUrl = coverUrl,
        source = source,
    )

    private fun chapter(url: String): ContentChapter = ContentChapter(
        id = urlParser.generateUid(url),
        title = "Gallery",
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = source,
    )

    private fun ContentTag.keyOf(): String = key

    @Test
    fun `config exposes default domain user agent headers and capabilities`() {
        val parser = CosplayTele(ContentLoaderContextMock)

        assertEquals("cosplaytele.com", parser.domain)
        assertEquals("cosplaytele.com", parser.configKeyDomain.defaultValue)
        assertEquals(UserAgents.CHROME_DESKTOP, parser.config[ConfigKey.UserAgent(UserAgents.CHROME_DESKTOP)])
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(20, parser.pageSize)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertEquals(listOf("domain", "user_agent"), keys.map { it.key })
        assertTrue(keys.any { it === parser.configKeyDomain })
        val userAgentKey = keys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertEquals("https://cosplaytele.com/", headers["Referer"])
        assertTrue(headers["Accept"].orEmpty().contains("application/json"))
        assertTrue(headers["Accept-Language"].orEmpty().contains("en-US"))

        assertEquals(
            setOf(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.ADDED,
                SortOrder.ADDED_ASC,
                SortOrder.ALPHABETICAL,
                SortOrder.ALPHABETICAL_DESC,
                SortOrder.RELEVANCE,
            ),
            parser.availableSortOrders,
        )
        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isMultipleTagsSupported)
        assertTrue(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isYearSupported)
        assertTrue(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
    }

    @Test
    fun `list parses posts cover tags and relative urls`() = runBlocking {
        val page1Url = urlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val page2Url = urlParser.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = offline(
            mapOf(
                page1Url to "cosplaytele/list_page1.json",
                page2Url to "cosplaytele/list_page2.json",
            ),
        )
        val parser = CosplayTele(context)

        val firstPage = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, firstPage.size)
        assertEquals(listOf(page1Url), context.requests)

        val first = firstPage[0]
        assertEquals(
            "咬一口兔娘ovo (Yaokoututu) cosplay Shenhe – Genshin Impact “118 photos and 2 videos”",
            first.title,
        )
        assertEquals("/shenhe-10/", first.url)
        assertEquals("https://cosplaytele.com/shenhe-10/", first.publicUrl)
        assertEquals(
            "https://cosplaytele.com/wp-content/uploads/2026/12/" +
                "Yaokoututu-cosplay-Shenhe-Genshin-Impact-1_result.webp",
            first.coverUrl,
        )
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(parser.generateUid("post/536636"), first.id)
        assertEquals(source, first.source)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertNull(first.state)
        assertNull(first.chapters)
        assertNull(first.description)
        assertTrue(first.altTitles.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertEquals(
            listOf(
                "category:194",
                "category:398",
                "category:23",
                "category:433",
                "tag:25",
                "tag:48",
            ),
            first.tags.map { it.keyOf() },
        )
        assertTrue(first.tags.all { it.source == source })
        assertEquals("Cosplay Genshin Impact", first.tags.first { it.key == "category:23" }.title)
        assertEquals("Genshin Impact", first.tags.first { it.key == "tag:25" }.title)

        val second = firstPage[1]
        assertEquals("Byoru cosplay Eris Greyrat – Mushoku Tensei", second.title)
        assertEquals("/eris-greyrat/", second.url)
        assertEquals("https://cosplaytele.com/eris-greyrat/", second.publicUrl)
        assertEquals(parser.generateUid("post/536635"), second.id)
        assertEquals(
            "https://cosplaytele.com/wp-content/uploads/2026/12/Byoru-cosplay-Eris-Greyrat-1_result.webp",
            second.coverUrl,
        )
        assertEquals(listOf("category:194", "category:399", "category:104", "tag:25", "tag:132"), second.tags.map { it.key })

        val page2 = parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(1, page2.size)
        val third = page2.single()
        assertEquals("/shenhe-8/", third.url)
        assertEquals("https://cosplaytele.com/shenhe-8/", third.publicUrl)
        assertEquals(parser.generateUid("post/536630"), third.id)
        assertNull(third.coverUrl)
        assertNull(third.largeCoverUrl)
        assertEquals(listOf("category:194", "category:433", "tag:48"), third.tags.map { it.keyOf() })
        assertFalse(third.tags.any { it.key == "tag:25" })
        assertTrue(firstPage.map { it.id }.intersect(page2.map { it.id }.toSet()).isEmpty())
        assertEquals(listOf(page1Url, page2Url), context.requests)
    }

    @Test
    fun `all sort orders map to real wordpress parameters`() = runBlocking {
        val expected = mapOf(
            SortOrder.NEWEST to ("date" to "desc"),
            SortOrder.NEWEST_ASC to ("date" to "asc"),
            SortOrder.UPDATED to ("modified" to "desc"),
            SortOrder.UPDATED_ASC to ("modified" to "asc"),
            SortOrder.ADDED to ("id" to "desc"),
            SortOrder.ADDED_ASC to ("id" to "asc"),
            SortOrder.ALPHABETICAL to ("title" to "asc"),
            SortOrder.ALPHABETICAL_DESC to ("title" to "desc"),
        )
        for ((order, pair) in expected) {
            assertEquals(pair, urlParser.mapOrder(order, null))
        }
        assertEquals("relevance" to "desc", urlParser.mapOrder(SortOrder.RELEVANCE, "shenhe"))
        assertEquals("date" to "desc", urlParser.mapOrder(SortOrder.RELEVANCE, "   "))
        assertEquals("date" to "desc", urlParser.mapOrder(SortOrder.RELEVANCE, null))

        val url = urlParser.listUrl(1, SortOrder.ALPHABETICAL_DESC, ContentListFilter.EMPTY)
        val parsed = url.toHttpUrl()
        assertEquals("title", parsed.queryParameter("orderby"))
        assertEquals("desc", parsed.queryParameter("order"))
        assertEquals("20", parsed.queryParameter("per_page"))
        assertEquals("1", parsed.queryParameter("page"))
        assertEquals("wp:featuredmedia,wp:term", parsed.queryParameter("_embed"))
        val fields = parsed.queryParameter("_fields").orEmpty()
        assertTrue(fields.contains("_links"))
        assertTrue(fields.contains("_embedded"))

        val context = offline(mapOf(url to "cosplaytele/list_page1.json"))
        val parser = CosplayTele(context)
        assertEquals(2, parser.getListPage(1, SortOrder.ALPHABETICAL_DESC, ContentListFilter.EMPTY).size)
        assertEquals(listOf(url), context.requests)

        val relevanceWithoutQuery = urlParser.listUrl(1, SortOrder.RELEVANCE, ContentListFilter.EMPTY)
        val fallback = relevanceWithoutQuery.toHttpUrl()
        assertEquals("date", fallback.queryParameter("orderby"))
        assertEquals("desc", fallback.queryParameter("order"))
        assertNull(fallback.queryParameter("search"))
    }

    @Test
    fun `filters group taxonomy ids apply exclusion and encode year range`() = runBlocking {
        val cat194 = ContentTag("Cosplay Ero", "category:194", source)
        val cat23 = ContentTag("Cosplay Genshin Impact", "category:23", source)
        val cat398 = ContentTag("Cosplay Game", "category:398", source)
        val cat433 = ContentTag("咬一口兔娘ovo (Yaokoututu)", "category:433", source)
        val tag25 = ContentTag("Genshin Impact", "tag:25", source)
        val tag48 = ContentTag("Shenhe", "tag:48", source)

        val filter = ContentListFilter(
            query = " shenhe ",
            tags = linkedSetOf(cat433, cat194, cat23, tag25, tag48),
            tagsExclude = setOf(cat398, cat194),
            yearFrom = 2024,
            yearTo = 2025,
        )
        val url = urlParser.listUrl(2, SortOrder.UPDATED, filter)
        val parsed = url.toHttpUrl()
        assertEquals("cosplaytele.com", parsed.host)
        assertEquals("/wp-json/wp/v2/posts", parsed.encodedPath)
        assertEquals("20", parsed.queryParameter("per_page"))
        assertEquals("2", parsed.queryParameter("page"))
        assertEquals("modified", parsed.queryParameter("orderby"))
        assertEquals("desc", parsed.queryParameter("order"))
        assertEquals("shenhe", parsed.queryParameter("search"))
        assertEquals("23,194,433", parsed.queryParameter("categories"))
        assertEquals("25,48", parsed.queryParameter("tags"))
        assertEquals("194,398", parsed.queryParameter("categories_exclude"))
        assertEquals("2024-01-01T00:00:00", parsed.queryParameter("after"))
        assertEquals("2026-01-01T00:00:00", parsed.queryParameter("before"))
        val fields = parsed.queryParameter("_fields").orEmpty()
        assertTrue(fields.contains("_links"))
        assertTrue(fields.contains("_embedded"))

        val context = offline(mapOf(url to "cosplaytele/list_page1.json"))
        val parser = CosplayTele(context)
        assertEquals(2, parser.getListPage(2, SortOrder.UPDATED, filter).size)
        assertEquals(listOf(url), context.requests)

        val yearly = urlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter(year = 2025)).toHttpUrl()
        assertEquals("2025-01-01T00:00:00", yearly.queryParameter("after"))
        assertEquals("2026-01-01T00:00:00", yearly.queryParameter("before"))

        val fromOnly = urlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter(yearFrom = 2023)).toHttpUrl()
        assertEquals("2023-01-01T00:00:00", fromOnly.queryParameter("after"))
        assertNull(fromOnly.queryParameter("before"))

        val toOnly = urlParser.listUrl(1, SortOrder.NEWEST, ContentListFilter(yearTo = 2024)).toHttpUrl()
        assertNull(toOnly.queryParameter("after"))
        assertEquals("2025-01-01T00:00:00", toOnly.queryParameter("before"))

        val precedence = urlParser.listUrl(
            1,
            SortOrder.NEWEST,
            ContentListFilter(year = 2025, yearFrom = 2021, yearTo = 2026),
        ).toHttpUrl()
        assertEquals("2025-01-01T00:00:00", precedence.queryParameter("after"))
        assertEquals("2026-01-01T00:00:00", precedence.queryParameter("before"))
    }

    @Test
    fun `invalid years and page below one return empty without any request`() = runBlocking {
        val context = OfflineContentLoaderContext(emptyMap())
        val parser = CosplayTele(context)

        assertTrue(parser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(-5, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(yearFrom = 2025, yearTo = 2024)).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(year = 1899)).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(yearFrom = -1)).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(yearTo = 10000)).isEmpty())
        assertTrue(context.requests.isEmpty())
    }

    @Test
    fun `invalid tag keys fail before any request`() {
        val invalidTags = listOf(
            ContentTag("No prefix", "194", source),
            ContentTag("Unknown prefix", "cosplayer:194", source),
            ContentTag("Missing id", "category:", source),
            ContentTag("Bad id", "tag:abc", source),
            ContentTag("Zero id", "tag:0", source),
            ContentTag("Negative id", "category:-2", source),
        )
        for (tag in invalidTags) {
            for (filter in listOf(
                ContentListFilter(tags = setOf(tag)),
                ContentListFilter(tagsExclude = setOf(tag)),
            )) {
                val context = OfflineContentLoaderContext(emptyMap())
                val parser = CosplayTele(context)
                val error = assertThrows<ParseException> {
                    runBlocking {
                        parser.getListPage(1, SortOrder.NEWEST, filter)
                    }
                }
                assertTrue(error.shortMessage.orEmpty().contains("CosplayTele"))
                assertTrue(error.shortMessage.orEmpty().contains(tag.key))
                assertTrue(error.url.startsWith("https://cosplaytele.com/wp-json/wp/v2/posts"))
                assertTrue(context.requests.isEmpty())
            }
        }
    }

    @Test
    fun `search hits garbage queries return empty and filters combine`() = runBlocking {
        val hitFilter = ContentListFilter(query = "shenhe")
        val hitUrl = urlParser.listUrl(1, SortOrder.RELEVANCE, hitFilter)
        val junk1 = urlParser.listUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "zzqxjvkwp"))
        val junk2 = urlParser.listUrl(1, SortOrder.RELEVANCE, ContentListFilter(query = "qwertyuiop987654"))
        val combinedFilter = ContentListFilter(
            query = "shenhe",
            tags = setOf(ContentTag("Cosplay Ero", "category:194", source)),
            tagsExclude = setOf(ContentTag("Byoru", "category:104", source)),
            yearFrom = 2025,
            yearTo = 2026,
        )
        val combinedUrl = urlParser.listUrl(1, SortOrder.RELEVANCE, combinedFilter)
        val context = offline(
            mapOf(
                hitUrl to "cosplaytele/search_hit.json",
                junk1 to "cosplaytele/search_empty.json",
                junk2 to "cosplaytele/search_empty.json",
                combinedUrl to "cosplaytele/search_hit.json",
            ),
        )
        val parser = CosplayTele(context)

        val hits = parser.getListPage(1, SortOrder.RELEVANCE, hitFilter)
        assertEquals(1, hits.size)
        assertEquals("/shenhe-10/", hits.single().url)
        val hitParsed = hitUrl.toHttpUrl()
        assertEquals("relevance", hitParsed.queryParameter("orderby"))
        assertEquals("shenhe", hitParsed.queryParameter("search"))

        assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.RELEVANCE, ContentListFilter(query = "qwertyuiop987654")).isEmpty())

        val combined = parser.getListPage(1, SortOrder.RELEVANCE, combinedFilter)
        assertEquals(1, combined.size)
        val combinedParsed = combinedUrl.toHttpUrl()
        assertEquals("shenhe", combinedParsed.queryParameter("search"))
        assertEquals("relevance", combinedParsed.queryParameter("orderby"))
        assertEquals("194", combinedParsed.queryParameter("categories"))
        assertEquals("104", combinedParsed.queryParameter("categories_exclude"))
        assertEquals("2025-01-01T00:00:00", combinedParsed.queryParameter("after"))
        assertEquals("2027-01-01T00:00:00", combinedParsed.queryParameter("before"))
        assertEquals(listOf(hitUrl, junk1, junk2, combinedUrl), context.requests)
    }

    @Test
    fun `detail parses metadata tags chapter and gallery pages`() = runBlocking {
        val url = urlParser.detailUrl("shenhe-10")
        val context = offline(mapOf(url to "cosplaytele/detail_shenhe.json"))
        val parser = CosplayTele(context)
        val base = baseContent("/shenhe-10/")

        val details = parser.getDetails(base)
        assertEquals(base.id, details.id)
        assertEquals("咬一口兔娘ovo (Yaokoututu) cosplay Shenhe – Genshin Impact “118 photos and 2 videos”", details.title)
        assertEquals("/shenhe-10/", details.url)
        assertEquals("https://cosplaytele.com/shenhe-10/", details.publicUrl)
        assertEquals(source, details.source)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertNull(details.state)
        assertEquals(
            "https://cosplaytele.com/wp-content/uploads/2026/12/" +
                "Yaokoututu-cosplay-Shenhe-Genshin-Impact-1_result.webp",
            details.coverUrl,
        )
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(setOf("咬一口兔娘ovo (Yaokoututu)"), details.authors)
        assertEquals(
            "Cosplayer: 咬一口兔娘ovo (Yaokoututu)\n" +
                "Character: Shenhe\n" +
                "Appear In: Genshin Impact\n" +
                "Photos: 118 photos and 2 videos",
            details.description,
        )
        assertEquals(
            listOf(
                "category:194",
                "category:398",
                "category:23",
                "category:433",
                "tag:25",
                "tag:48",
            ),
            details.tags.map { it.keyOf() },
        )
        assertTrue(details.tags.all { it.source == source })

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(parser.generateUid("/shenhe-10/"), chapter.id)
        assertEquals("Gallery", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("/shenhe-10/", chapter.url)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(source, chapter.source)
        assertEquals(Instant.parse("2026-12-16T16:18:53Z").toEpochMilli(), chapter.uploadDate)
        assertEquals(listOf(url), context.requests)

        val pages = parser.getPages(chapter)
        assertEquals(4, pages.size)
        val expectedUrls = listOf(
            "https://cosplaytele.com/wp-content/uploads/2026/12/" +
                "Yaokoututu-cosplay-Shenhe-Genshin-Impact-1_result.webp",
            "https://cosplaytele.com/wp-content/uploads/2026/12/" +
                "Yaokoututu-cosplay-Shenhe-Genshin-Impact-2_result.webp",
            "https://cosplaytele.com/wp-content/uploads/2026/12/" +
                "Yaokoututu-cosplay-Shenhe-Genshin-Impact-3_result.webp",
            "https://cosplaytele.com/wp-content/uploads/2026/12/" +
                "Yaokoututu-cosplay-Shenhe-Genshin-Impact-4_result.webp",
        )
        assertEquals(expectedUrls, pages.map { it.url })
        assertEquals(expectedUrls, pages.map { it.preview })
        for ((index, page) in pages.withIndex()) {
            assertEquals(parser.generateUid("/shenhe-10/#p=${index + 1}"), page.id)
            assertNull(page.headers)
            assertEquals(source, page.source)
        }
        assertEquals(4, pages.map { it.id }.toSet().size)
        assertTrue(pages.none { it.url.contains("related-ad") || it.url.contains("shared-ad") })
        assertTrue(pages.none { it.url.contains("banner") || it.url.contains("placeholder.svg") })
        assertEquals(listOf(url, url), context.requests)
    }

    @Test
    fun `detail without embedded data falls back to base tags and first gallery image`() = runBlocking {
        val url = urlParser.detailUrl("fallback-cover")
        val context = offline(mapOf(url to "cosplaytele/detail_fallback.json"))
        val parser = CosplayTele(context)
        val baseTag = ContentTag("Cosplay Ero", "category:194", source)
        val base = baseContent("/fallback-cover/", coverUrl = null, tags = setOf(baseTag))

        val details = parser.getDetails(base)
        assertEquals("Fallback cover post", details.title)
        assertEquals(
            "https://cosplaytele.com/wp-content/uploads/2026/12/fallback-1.webp",
            details.coverUrl,
        )
        assertEquals(details.coverUrl, details.largeCoverUrl)
        assertEquals(setOf(baseTag), details.tags)
        assertEquals(setOf("Fallback Cosplayer"), details.authors)
        assertEquals("Cosplayer: Fallback Cosplayer\nPhotos: 2 photos", details.description)
        assertEquals(2, parser.getPages(details.chapters.orEmpty().single()).size)
    }

    @Test
    fun `missing post and empty gallery raise explicit errors`() = runBlocking {
        val missingUrl = urlParser.detailUrl("missing-post")
        val emptyUrl = urlParser.detailUrl("empty-post")
        val context = offline(
            mapOf(
                missingUrl to "cosplaytele/search_empty.json",
                emptyUrl to "cosplaytele/detail_empty.json",
            ),
        )
        val parser = CosplayTele(context)

        val missingError = assertThrows<NotFoundException> {
            runBlocking { parser.getDetails(baseContent("/missing-post/")) }
        }
        assertTrue(missingError.message.orEmpty().contains("missing-post"))
        val pageMissingError = assertThrows<NotFoundException> {
            runBlocking { parser.getPages(chapter("/missing-post/")) }
        }
        assertTrue(pageMissingError.message.orEmpty().contains("missing-post"))

        val emptyDetails = parser.getDetails(baseContent("/empty-post/"))
        assertEquals(setOf("Nobody"), emptyDetails.authors)
        assertNull(emptyDetails.coverUrl)
        val emptyError = assertThrows<ParseException> {
            runBlocking { parser.getPages(emptyDetails.chapters.orEmpty().single()) }
        }
        assertEquals("CosplayTele：图集页面没有图片", emptyError.shortMessage)
        assertEquals(emptyUrl, emptyError.url)
        assertTrue(emptyError.message.orEmpty().contains("CosplayTele"))
    }

    @Test
    fun `gallery extraction handles lazy srcset dedup and removes ads`() {
        val parser = CosplayTele(ContentLoaderContextMock)

        val lazyImages = parser.extractGalleryImages(readFixture("gallery_lazy.html"))
        assertEquals(
            listOf(
                "https://cosplaytele.com/wp-content/uploads/2026/12/lazy-data-src.webp",
                "https://cosplaytele.com/wp-content/uploads/2026/12/large.webp",
                "https://cosplaytele.com/wp-content/uploads/2026/12/lazy-original.jpg",
                "https://cosplaytele.com/wp-content/uploads/2026/12/lazy-lazy-src.png",
                "https://cosplaytele.com/wp-content/uploads/2026/12/direct.webp",
            ),
            lazyImages,
        )
        assertFalse(lazyImages.any { it.contains("related") || it.contains("banner") || it.contains("fallback") })

        val fallbackHtml = """
            <div class="entry-content">
              <p><img src="/wp-content/uploads/2026/12/one.jpg" /></p>
              <div class="related"><img src="https://cosplaytele.com/wp-content/uploads/2026/12/related.jpg" /></div>
              <div class="advertisement"><img src="https://cosplaytele.com/wp-content/uploads/2026/12/ad.jpg" /></div>
              <img data-src="https://cosplaytele.com/wp-content/uploads/2026/12/two.webp"
                   src="data:image/gif;base64,R0lGODlhAQABAAAAACw=" />
              <img src="https://cosplaytele.com/wp-content/uploads/2026/12/not-image" />
              <img src="https://ads.example.com/banner.jpg" />
              <img src="/wp-content/uploads/2026/12/one.jpg" />
            </div>
        """.trimIndent()
        assertEquals(
            listOf(
                "https://cosplaytele.com/wp-content/uploads/2026/12/one.jpg",
                "https://cosplaytele.com/wp-content/uploads/2026/12/two.webp",
                "https://ads.example.com/banner.jpg",
            ),
            parser.extractGalleryImages(fallbackHtml),
        )
        assertTrue(parser.extractGalleryImages("").isEmpty())
        assertTrue(
            parser.extractGalleryImages(
                "<div class=\"entry-content\"><div class=\"ads\"><img src=\"https://ads.example.com/a.jpg\" /></div>" +
                    "<iframe src=\"https://cossora.stream/embed/x\"></iframe></div>",
            ).isEmpty(),
        )
    }

    @Test
    fun `custom domain rewrites requests public urls and relative images`() = runBlocking {
        val customDomain = "mirror.example"
        val domainParser = CosplayTele(ContentLoaderContextMock)
        (domainParser.config as SourceConfigMock).set(domainParser.configKeyDomain, customDomain)
        val listUrl = domainParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertTrue(listUrl.startsWith("https://$customDomain/wp-json/wp/v2/posts?"))
        assertTrue(domainParser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY).toHttpUrl().host == customDomain)
        assertEquals("https://$customDomain/", domainParser.getRequestHeaders()["Referer"])

        val context = offline(mapOf(listUrl to "cosplaytele/list_page1.json"))
        val parser = CosplayTele(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, customDomain)

        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(2, items.size)
        assertEquals("https://$customDomain/shenhe-10/", items.first().publicUrl)
        assertEquals("/shenhe-10/", items.first().url)
        assertEquals(domainParser.generateUid("post/536636"), items.first().id)
        assertEquals("https://$customDomain/", parser.getRequestHeaders()["Referer"])

        val images = parser.extractGalleryImages(
            "<div class=\"entry-content\"><img src=\"/wp-content/uploads/2026/12/a.webp\" /></div>",
        )
        assertEquals(listOf("https://$customDomain/wp-content/uploads/2026/12/a.webp"), images)
    }

    @Test
    fun `out of range page returns empty and other errors propagate`() = runBlocking {
        val outOfRangeUrl = urlParser.listUrl(999999, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val badRequestUrl = urlParser.listUrl(3, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val serverErrorUrl = urlParser.listUrl(4, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val notFoundUrl = urlParser.listUrl(5, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val unauthorizedUrl = urlParser.listUrl(6, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val malformedUrl = urlParser.listUrl(7, SortOrder.NEWEST, ContentListFilter.EMPTY)
        val context = offline(
            fixtures = mapOf(
                outOfRangeUrl to "cosplaytele/invalid_page.json",
                badRequestUrl to "cosplaytele/server_error.json",
                serverErrorUrl to "cosplaytele/server_error.json",
                notFoundUrl to "cosplaytele/server_error.json",
                unauthorizedUrl to "cosplaytele/server_error.json",
                malformedUrl to "cosplaytele/gallery_lazy.html",
            ),
            responseCodes = mapOf(
                outOfRangeUrl to 400,
                badRequestUrl to 400,
                serverErrorUrl to 500,
                notFoundUrl to 404,
                unauthorizedUrl to 401,
            ),
        )
        val parser = CosplayTele(context)

        assertTrue(parser.getListPage(999999, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())

        val badRequest = assertThrows<HttpStatusException> {
            runBlocking { parser.getListPage(3, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(400, badRequest.statusCode)
        assertTrue(badRequest.message.orEmpty().contains("internal_server_error"))

        val serverError = assertThrows<HttpStatusException> {
            runBlocking { parser.getListPage(4, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(500, serverError.statusCode)

        val notFound = assertThrows<NotFoundException> {
            runBlocking { parser.getListPage(5, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(404, notFound.statusCode)

        val unauthorized = assertThrows<AuthRequiredException> {
            runBlocking { parser.getListPage(6, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertEquals(source, unauthorized.source)

        val malformed = assertThrows<ParseException> {
            runBlocking { parser.getListPage(7, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertTrue(malformed.shortMessage.orEmpty().contains("CosplayTele"))
        assertEquals(malformedUrl, malformed.url)
        assertEquals(
            listOf(
                outOfRangeUrl,
                badRequestUrl,
                serverErrorUrl,
                notFoundUrl,
                unauthorizedUrl,
                malformedUrl,
            ),
            context.requests,
        )
    }

    @Test
    fun `io errors propagate without being swallowed`() {
        val parser = CosplayTele(ContentLoaderContextMock)
        val error = assertThrows<IOException> {
            runBlocking { parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY) }
        }
        assertTrue(error.message.orEmpty().contains("离线测试禁止真实网络请求"))
    }

    @Test
    fun `filter options load both taxonomies filter empty counts and cache`() = runBlocking {
        val categoriesUrl = urlParser.termsUrl("categories", 1)
        val tagsUrl = urlParser.termsUrl("tags", 1)
        val context = offline(
            mapOf(
                categoriesUrl to "cosplaytele/categories_page1.json",
                tagsUrl to "cosplaytele/tags_page1.json",
            ),
        )
        val parser = CosplayTele(context)

        val options = parser.getFilterOptions()
        assertEquals(listOf("分类", "标签"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.all { !it.isExclusive })
        val categories = options.tagGroups[0].tags
        val tags = options.tagGroups[1].tags
        assertEquals(listOf("category:194", "category:23"), categories.map { it.keyOf() })
        assertEquals(listOf("Cosplay Ero", "Cosplay Genshin Impact"), categories.map { it.title })
        assertEquals(listOf("tag:25", "tag:48"), tags.map { it.keyOf() })
        assertEquals(listOf("Genshin Impact", "Shenhe"), tags.map { it.title })
        assertEquals(4, options.availableTags.size)
        assertEquals(categories + tags, options.availableTags)
        assertTrue(options.availableTags.all { it.source == source })
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertEquals(listOf(categoriesUrl, tagsUrl), context.requests)

        val categoryUrlParsed = categoriesUrl.toHttpUrl()
        assertEquals("100", categoryUrlParsed.queryParameter("per_page"))
        assertEquals("1", categoryUrlParsed.queryParameter("page"))
        assertEquals("count", categoryUrlParsed.queryParameter("orderby"))
        assertEquals("desc", categoryUrlParsed.queryParameter("order"))
        assertEquals("id,name,slug,count", categoryUrlParsed.queryParameter("_fields"))

        val second = parser.getFilterOptions()
        assertEquals(options, second)
        assertEquals(2, context.requests.size)
    }

    private companion object {
        const val JSON_TYPE = "application/json; charset=utf-8"
    }
}
