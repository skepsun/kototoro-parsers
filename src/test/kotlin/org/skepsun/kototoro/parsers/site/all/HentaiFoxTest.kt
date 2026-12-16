package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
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

class HentaiFoxTest {

    @Test
    fun `filter options and capabilities match the old engine`() = runBlocking {
        val parser = HentaiFox(OfflineContentLoaderContext())
        val options = parser.getFilterOptions()

        assertEquals("hentaifox.com", parser.domain)
        assertEquals(listOf("hentaifox.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        assertEquals(setOf(SortOrder.NEWEST), parser.availableSortOrders)
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertFalse(parser.filterCapabilities.isTagsExclusionSupported)
        assertFalse(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertFalse(parser.filterCapabilities.isYearSupported)
        assertFalse(parser.filterCapabilities.isYearRangeSupported)
        assertFalse(parser.filterCapabilities.isAuthorSearchSupported)
        assertFalse(parser.filterCapabilities.isOriginalLocaleSupported)

        assertTrue(options.availableTags.any { it.key == "futanari" && it.title == "futanari" })
        assertTrue(options.availableTags.any { it.key == "category:doujinshi" && it.title == "Doujinshi" })
        assertTrue(options.availableTags.any { it.key == "language:english" && it.title == "english" })
        assertEquals(listOf("Tags", "Categories", "Languages"), options.tagGroups.map { it.title })
        assertEquals(7, options.tagGroups.first { it.title == "Categories" }.tags.size)
        assertEquals(26, options.tagGroups.first { it.title == "Languages" }.tags.size)
        assertEquals(ContentRating.ADULT, options.availableContentRating.single())
        assertEquals(ContentType.HENTAI_MANGA, options.availableContentTypes.single())
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `home list parses main cards and ignores sidebar recommendations`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf("https://hentaifox.com/" to "hentaifox/list.html"),
        )
        val parser = HentaiFox(context)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())

        assertEquals(listOf("https://hentaifox.com/"), context.requests)
        assertEquals(2, items.size)
        assertFalse(items.any { it.url == "/gallery/900001/" })
        val first = items.first()
        assertEquals(parser.generateUid("/gallery/179984/"), first.id)
        assertEquals("Fixture Gallery Alpha", first.title)
        assertEquals("/gallery/179984/", first.url)
        assertEquals("https://hentaifox.com/gallery/179984/", first.publicUrl)
        assertEquals("https://i3.hentaifoxcd.com/005/4409038/thumb.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(ContentParserSource.HENTAIFOX, first.source)
        assertTrue(first.tags.any { it.key == "category:doujinshi" })
        assertTrue(first.authors.isEmpty())
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.state)
        assertEquals("Fixture Gallery Beta", items[1].title)
        assertEquals("/gallery/12345/", items[1].url)
    }

    @Test
    fun `list pagination uses page and pag paths and guards out of range pages`() = runBlocking {
        val page2Url = "https://hentaifox.com/page/2/"
        val page3Url = "https://hentaifox.com/pag/3/"
        val outOfRangeUrl = "https://hentaifox.com/pag/100000/"
        val context = OfflineContentLoaderContext(
            mapOf(
                page2Url to "hentaifox/page2.html",
                page3Url to "hentaifox/page3.html",
                outOfRangeUrl to "hentaifox/out_of_range.html",
            ),
        )
        val parser = HentaiFox(context)

        assertEquals(1, parser.getListPage(2, SortOrder.NEWEST, ContentListFilter()).size)
        assertEquals(1, parser.getListPage(3, SortOrder.NEWEST, ContentListFilter()).size)
        assertTrue(parser.getListPage(100000, SortOrder.NEWEST, ContentListFilter()).isEmpty())
        assertEquals(listOf(page2Url, page3Url, outOfRangeUrl), context.requests)
    }

    @Test
    fun `search uses q parameter and drops sidebar cards for empty queries`() = runBlocking {
        val hitUrl = "https://hentaifox.com/search/?q=silent+saturn&page=1"
        val garbageUrl = "https://hentaifox.com/search/?q=zzqxjvkwp&page=1"
        val anotherGarbageUrl = "https://hentaifox.com/search/?q=qwertyuiop987654&page=1"
        val context = OfflineContentLoaderContext(
            mapOf(
                hitUrl to "hentaifox/search_hit.html",
                garbageUrl to "hentaifox/search_empty.html",
                anotherGarbageUrl to "hentaifox/search_empty.html",
            ),
        )
        val parser = HentaiFox(context)

        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "silent saturn"))
        assertEquals(listOf("Fixture Gallery Alpha", "Fixture Gallery Beta"), hits.map { it.title })
        assertFalse(hits.any { it.url == "/gallery/999999/" })

        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty(),
        )
        assertEquals(listOf(hitUrl, garbageUrl, anotherGarbageUrl), context.requests)
    }

    @Test
    fun `tag category and language filters encode slugs and paginate`() = runBlocking {
        val siteUrls = listOf(
            "https://hentaifox.com/tag/futanari/" to "hentaifox/list.html",
            "https://hentaifox.com/tag/futanari/pag/2/" to "hentaifox/page2.html",
            "https://hentaifox.com/category/doujinshi/" to "hentaifox/list.html",
            "https://hentaifox.com/language/english/" to "hentaifox/list.html",
            "https://hentaifox.com/category/artist+cg/" to "hentaifox/list.html",
        )
        val context = OfflineContentLoaderContext(siteUrls.toMap())
        val parser = HentaiFox(context)
        val tag = ContentTag("futanari", "futanari", ContentParserSource.HENTAIFOX)
        val category = ContentTag("Doujinshi", "category:doujinshi", ContentParserSource.HENTAIFOX)
        val language = ContentTag("english", "language:english", ContentParserSource.HENTAIFOX)
        val encodedCategory = ContentTag("Artist CG", "category:artist cg", ContentParserSource.HENTAIFOX)

        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag))).size)
        assertEquals(1, parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag))).size)
        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(category))).size)
        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(language))).size)
        assertEquals(
            2,
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(encodedCategory))).size,
        )
        assertEquals(siteUrls.map { it.first }, context.requests)
    }

    @Test
    fun `detail and pages parse metadata and direct image urls`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf("https://hentaifox.com/gallery/179984/" to "hentaifox/detail.html"),
        )
        val parser = HentaiFox(context)
        val detail = parser.getDetails(seed("/gallery/179984/"))

        assertEquals("Fixture Gallery Alpha", detail.title)
        assertEquals("https://i3.hentaifoxcd.com/005/4409038/cover.jpg", detail.coverUrl)
        assertEquals(detail.coverUrl, detail.largeCoverUrl)
        assertEquals(setOf("fixture artist"), detail.authors)
        assertTrue(detail.altTitles.isEmpty())
        val tags = detail.tags.associateBy { it.key }
        assertEquals("futanari", tags["futanari"]?.title)
        assertEquals("bunny girl", tags["bunny-girl"]?.title)
        assertEquals("english", tags["language:english"]?.title)
        assertEquals("translated", tags["language:translated"]?.title)
        assertEquals("doujinshi", tags["category:doujinshi"]?.title)
        assertFalse(tags.containsKey("tag:futanari"))
        assertEquals(ContentRating.ADULT, detail.contentRating)

        val chapters = detail.chapters
        assertNotNull(chapters)
        assertEquals(1, chapters!!.size)
        val chapter = chapters.single()
        assertEquals(parser.generateUid("/gallery/179984/#pages"), chapter.id)
        assertEquals("/gallery/179984/", chapter.url)
        assertNull(chapter.title)
        assertEquals(0f, chapter.number)
        assertEquals(0, chapter.volume)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.HENTAIFOX, chapter.source)

        val pages = parser.getPages(chapter)
        assertEquals(
            listOf(
                "https://i3.hentaifoxcd.com/005/4409038/1.webp",
                "https://i3.hentaifoxcd.com/005/4409038/2.jpg",
            ),
            pages.map { it.url },
        )
        assertEquals(parser.generateUid("/gallery/179984/#page:1"), pages[0].id)
        assertEquals(parser.generateUid("/gallery/179984/#page:2"), pages[1].id)
        assertNull(pages[0].preview)
        assertNull(pages[0].headers)
        assertEquals(ContentParserSource.HENTAIFOX, pages[0].source)
        assertEquals(pages[0].url, parser.getPageUrl(pages[0]))
        assertEquals(
            listOf("https://hentaifox.com/gallery/179984/", "https://hentaifox.com/gallery/179984/"),
            context.requests,
        )
    }

    @Test
    fun `older fox gallery uses legacy image host`() = runBlocking {
        val context = OfflineContentLoaderContext(
            mapOf("https://hentaifox.com/gallery/12345/" to "hentaifox/detail_old.html"),
        )
        val parser = HentaiFox(context)
        val detail = parser.getDetails(seed("/gallery/12345/"))

        assertEquals("Fixture Gallery Beta", detail.title)
        assertEquals("https://i.hentaifoxcd.com/001/407222/cover.jpg", detail.coverUrl)
        assertEquals(setOf("other artist"), detail.authors)
        assertTrue(detail.tags.any { it.key == "anal" })
        assertTrue(detail.tags.any { it.key == "language:japanese" })
        assertTrue(detail.tags.any { it.key == "category:manga" })
        val pages = parser.getPages(detail.chapters!!.single())
        assertEquals(
            listOf(
                "https://i.hentaifoxcd.com/001/407222/1.jpg",
                "https://i.hentaifoxcd.com/001/407222/2.jpg",
            ),
            pages.map { it.url },
        )
    }

    @Test
    fun `missing list container and invalid page mappings throw parse exceptions with url`() {
        val listUrl = "https://hentaifox.com/"
        val missingContainer = OfflineContentLoaderContext(
            mapOf(listUrl to "hentaifox/list_missing_container.html"),
        )
        val listError = assertThrows<ParseException> {
            runBlocking {
                HentaiFox(missingContainer).getListPage(1, SortOrder.NEWEST, ContentListFilter())
            }
        }
        assertEquals(listUrl, listError.url)
        assertTrue(listError.message!!.contains(listUrl))
        assertTrue(listError.shortMessage!!.contains("container", ignoreCase = true))

        val detailUrl = "https://hentaifox.com/gallery/12345/"
        val missingMapping = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaifox/detail_missing_mapping.html"),
        )
        val missingMappingError = assertThrows<ParseException> {
            runBlocking { HentaiFox(missingMapping).getDetails(seed("/gallery/12345/")) }
        }
        assertEquals(detailUrl, missingMappingError.url)
        assertTrue(missingMappingError.shortMessage!!.contains("g_th"))
        assertTrue(missingMappingError.message!!.contains(detailUrl))

        val invalidMapping = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaifox/detail_invalid_mapping.html"),
        )
        val invalidMappingError = assertThrows<ParseException> {
            runBlocking { HentaiFox(invalidMapping).getDetails(seed("/gallery/12345/")) }
        }
        assertEquals(detailUrl, invalidMappingError.url)
        assertTrue(invalidMappingError.shortMessage!!.contains("g_th"))

        val badType = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaifox/detail_bad_type.html"),
        )
        val badTypeError = assertThrows<ParseException> {
            runBlocking {
                HentaiFox(badType).getPages(chapter("/gallery/12345/"))
            }
        }
        assertEquals(detailUrl, badTypeError.url)
        assertTrue(badTypeError.shortMessage!!.contains("Unsupported image type"))
    }

    private fun seed(path: String): Content = Content(
        id = path.hashCode().toLong(),
        title = "Old title",
        altTitles = emptySet(),
        url = path,
        publicUrl = "https://hentaifox.com$path",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        source = ContentParserSource.HENTAIFOX,
    )

    private fun chapter(path: String): ContentChapter = ContentChapter(
        id = 1L,
        title = null,
        number = 0f,
        volume = 0,
        url = path,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = ContentParserSource.HENTAIFOX,
    )
}
