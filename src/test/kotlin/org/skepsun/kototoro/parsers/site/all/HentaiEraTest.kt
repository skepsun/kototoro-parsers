package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
import java.io.IOException

class HentaiEraTest {

    @Test
    fun `configuration, capabilities and filter options match the site`() = runBlocking {
        val parser = HentaiEra(OfflineContentLoaderContext())
        val options = parser.getFilterOptions()

        assertEquals("hentaiera.com", parser.domain)
        assertEquals(listOf("hentaiera.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        assertTrue(parser.getRequestHeaders()["Accept"].orEmpty().contains("text/html"))
        assertEquals("en-US,en;q=0.9", parser.getRequestHeaders()["Accept-Language"])
        assertEquals("https://hentaiera.com/", parser.getRequestHeaders()["Referer"])

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertEquals(setOf("domain", "user_agent"), configKeys.map { it.key }.toSet())

        assertEquals(setOf(SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RATING), parser.availableSortOrders)
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertTrue(parser.filterCapabilities.isSearchSupported)
        assertTrue(parser.filterCapabilities.isSearchWithFiltersSupported)
        assertFalse(parser.filterCapabilities.isMultipleTagsSupported)
        assertFalse(parser.filterCapabilities.isTagsExclusionSupported)
        assertFalse(parser.filterCapabilities.isYearSupported)
        assertFalse(parser.filterCapabilities.isYearRangeSupported)
        assertFalse(parser.filterCapabilities.isAuthorSearchSupported)
        assertFalse(parser.filterCapabilities.isOriginalLocaleSupported)

        assertEquals(listOf("Tags", "Categories", "Languages"), options.tagGroups.map { it.title })
        val tagsGroup = options.tagGroups.first { it.title == "Tags" }.tags
        val categoriesGroup = options.tagGroups.first { it.title == "Categories" }.tags
        val languagesGroup = options.tagGroups.first { it.title == "Languages" }.tags
        assertEquals(31, tagsGroup.size)
        assertTrue(tagsGroup.any { it.key == "futanari" && it.title == "futanari" })
        assertTrue(tagsGroup.any { it.key == "big-breasts" && it.title == "big breasts" })
        assertTrue(tagsGroup.any { it.key == "school-gym-uniform" && it.title == "school gym uniform" })
        assertFalse(tagsGroup.any { it.key.contains(':') })

        assertEquals(
            listOf(
                "category:artist-cg",
                "category:doujinshi",
                "category:game-cg",
                "category:image-set",
                "category:manga",
                "category:misc",
                "category:western",
            ),
            categoriesGroup.map { it.key },
        )
        assertTrue(categoriesGroup.any { it.key == "category:manga" && it.title == "Manga" })
        assertTrue(categoriesGroup.any { it.key == "category:artist-cg" && it.title == "Artist CG" })

        assertEquals(16, languagesGroup.size)
        assertTrue(languagesGroup.any { it.key == "language:english" && it.title == "english" })
        assertTrue(languagesGroup.any { it.key == "language:russian" && it.title == "russian" })
        assertTrue(languagesGroup.any { it.key == "language:translated" && it.title == "translated" })
        assertTrue(languagesGroup.any { it.key == "language:speechless" && it.title == "speechless" })
        assertFalse(languagesGroup.any { it.key == "language:polish" })

        assertEquals(31 + 7 + 16, options.availableTags.size)
        assertTrue(options.availableTags.containsAll(tagsGroup))
        assertTrue(options.availableTags.containsAll(categoriesGroup))
        assertTrue(options.availableTags.containsAll(languagesGroup))
        assertEquals(setOf(ContentRating.ADULT), options.availableContentRating)
        assertEquals(setOf(ContentType.HENTAI_MANGA), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
    }

    @Test
    fun `home list parses main cards and ignores related recommendations`() = runBlocking {
        val homeUrl = "https://hentaiera.com/"
        val context = OfflineContentLoaderContext(mapOf(homeUrl to "hentaiera/list.html"))
        val parser = HentaiEra(context)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())

        assertEquals(listOf("[Fixture] Blue Archive Sample", "Fixture Gallery Beta"), items.map { it.title })
        assertEquals(listOf(homeUrl), context.requests)
        assertFalse(items.any { it.url == "/gallery/999999/" || it.title.contains("Recommended") })

        val first = items.first()
        assertEquals(parser.generateUid("/gallery/1798002/"), first.id)
        assertEquals("/gallery/1798002/", first.url)
        assertEquals("https://hentaiera.com/gallery/1798002/", first.publicUrl)
        assertEquals("https://m11.hentaiera.com/034/6wz0ekq9lp/thumb.jpg", first.coverUrl)
        assertEquals(first.coverUrl, first.largeCoverUrl)
        assertEquals(RATING_UNKNOWN, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertTrue(first.altTitles.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertNull(first.state)
        assertNull(first.chapters)
        assertEquals(ContentParserSource.HENTAIERA, first.source)
        assertEquals(
            mapOf(
                "category:manga" to "Manga",
                "language:english" to "english",
                "language:translated" to "translated",
            ),
            first.tags.associate { it.key to it.title },
        )
        assertTrue(first.tags.all { it.source == ContentParserSource.HENTAIERA })

        val second = items[1]
        assertEquals("/gallery/1797816/", second.url)
        assertEquals("https://hentaiera.com/gallery/1797816/", second.publicUrl)
        assertEquals("https://m11.hentaiera.com/034/tka9s2ze08/thumb.jpg", second.coverUrl)
        assertEquals(
            mapOf("category:doujinshi" to "Doujinshi", "language:japanese" to "japanese"),
            second.tags.associate { it.key to it.title },
        )
    }

    @Test
    fun `pagination out of range pages and missing containers are handled`() = runBlocking {
        val homeUrl = "https://hentaiera.com/"
        val page2Url = "https://hentaiera.com/?page=2"
        val page3Url = "https://hentaiera.com/?page=3"
        val page4Url = "https://hentaiera.com/?page=4"
        val page5Url = "https://hentaiera.com/?page=5"
        val pageHugeUrl = "https://hentaiera.com/?page=100000"
        val brokenSearchUrl = "https://hentaiera.com/search/?key=broken&lt=1&page=1"
        val context = OfflineContentLoaderContext(
            mapOf(
                homeUrl to "hentaiera/list.html",
                page2Url to "hentaiera/page2.html",
                page3Url to "hentaiera/out_of_range.html",
                page4Url to "hentaiera/out_of_range_with_cards.html",
                page5Url to "hentaiera/list_missing_container.html",
                pageHugeUrl to "hentaiera/out_of_range.html",
                brokenSearchUrl to "hentaiera/search_missing_container.html",
            ),
        )
        val parser = HentaiEra(context)

        assertTrue(parser.getListPage(0, SortOrder.NEWEST, ContentListFilter()).isEmpty())
        assertTrue(parser.getListPage(-3, SortOrder.NEWEST, ContentListFilter()).isEmpty())
        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter()).size)
        assertEquals(
            listOf("Fixture Page Two Card"),
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter()).map { it.title },
        )
        assertTrue(parser.getListPage(3, SortOrder.NEWEST, ContentListFilter()).isEmpty())
        assertTrue(parser.getListPage(4, SortOrder.NEWEST, ContentListFilter()).isEmpty())
        assertTrue(parser.getListPage(100000, SortOrder.NEWEST, ContentListFilter()).isEmpty())

        val missingListError = assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(5, SortOrder.NEWEST, ContentListFilter())
            }
        }
        assertEquals(page5Url, missingListError.url)
        assertTrue(missingListError.shortMessage.orEmpty().contains("Gallery list container not found"))
        assertTrue(missingListError.message.orEmpty().contains(page5Url))

        val missingSearchError = assertThrows<ParseException> {
            runBlocking {
                parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "broken"))
            }
        }
        assertEquals(brokenSearchUrl, missingSearchError.url)
        assertTrue(missingSearchError.shortMessage.orEmpty().contains("Search results container not found"))
        assertTrue(missingSearchError.message.orEmpty().contains(brokenSearchUrl))

        assertEquals(
            listOf(homeUrl, page2Url, page3Url, page4Url, pageHugeUrl, page5Url, brokenSearchUrl),
            context.requests,
        )
    }

    @Test
    fun `global sort routes use verified home and search urls`() = runBlocking {
        val homeUrl = "https://hentaiera.com/"
        val page2Url = "https://hentaiera.com/?page=2"
        val popularPage1 = "https://hentaiera.com/search/?key=&pp=1&page=1"
        val popularPage2 = "https://hentaiera.com/search/?key=&pp=1&page=2"
        val ratingPage1 = "https://hentaiera.com/search/?key=&tr=1&page=1"
        val ratingPage2 = "https://hentaiera.com/search/?key=&tr=1&page=2"
        val context = OfflineContentLoaderContext(
            mapOf(
                homeUrl to "hentaiera/list.html",
                page2Url to "hentaiera/page2.html",
                popularPage1 to "hentaiera/search_hit.html",
                popularPage2 to "hentaiera/search_hit.html",
                ratingPage1 to "hentaiera/search_hit.html",
                ratingPage2 to "hentaiera/search_hit.html",
            ),
        )
        val parser = HentaiEra(context)

        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter()).size)
        assertEquals(1, parser.getListPage(2, SortOrder.NEWEST, ContentListFilter()).size)
        assertEquals(
            listOf("Fixture Search Alpha", "Fixture Search Beta"),
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter()).map { it.title },
        )
        assertEquals(2, parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter()).size)
        assertEquals(2, parser.getListPage(1, SortOrder.RATING, ContentListFilter()).size)
        assertEquals(2, parser.getListPage(2, SortOrder.RATING, ContentListFilter()).size)
        assertEquals(2, parser.getListPage(1, SortOrder.UPDATED, ContentListFilter()).size)

        assertEquals(
            listOf(
                homeUrl,
                page2Url,
                popularPage1,
                popularPage2,
                ratingPage1,
                ratingPage2,
                homeUrl,
            ),
            context.requests,
        )
    }

    @Test
    fun `search combines keywords sort orders and category language flags`() = runBlocking {
        val baseHitUrl = "https://hentaiera.com/search/?key=silent+saturn&lt=1&page=1"
        val popularHitUrl = "https://hentaiera.com/search/?key=silent+saturn&pp=1&page=1"
        val ratingHitUrl = "https://hentaiera.com/search/?key=silent+saturn&tr=1&page=1"
        val mangaCategoryUrl =
            "https://hentaiera.com/search/?key=silent+saturn&lt=1&mg=1&dj=0&ws=0&is=0&ac=0&gc=0&page=1"
        val miscCategoryUrl =
            "https://hentaiera.com/search/?key=silent+saturn&lt=1&mg=0&dj=0&ws=0&is=0&ac=0&gc=0&page=1"
        val englishLanguageUrl =
            "https://hentaiera.com/search/?key=silent+saturn&lt=1&en=1&jp=0&es=0&fr=0&kr=0&de=0&ru=0&page=1"
        val combinedFiltersUrl = "https://hentaiera.com/search/?key=silent+saturn&lt=1" +
            "&mg=1&dj=0&ws=0&is=0&ac=0&gc=0&en=1&jp=0&es=0&fr=0&kr=0&de=0&ru=0&page=1"
        val tagTitleUrl = "https://hentaiera.com/search/?key=silent+saturn+big+breasts&lt=1&page=1"
        val tagSlugFallbackUrl = "https://hentaiera.com/search/?key=silent+saturn+futanari&lt=1&page=1"
        val fixtures = listOf(
            baseHitUrl,
            popularHitUrl,
            ratingHitUrl,
            mangaCategoryUrl,
            miscCategoryUrl,
            englishLanguageUrl,
            combinedFiltersUrl,
            tagTitleUrl,
            tagSlugFallbackUrl,
        ).associateWith { "hentaiera/search_hit.html" }
        val context = OfflineContentLoaderContext(fixtures)
        val parser = HentaiEra(context)

        val search = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "  silent saturn  "),
        )
        assertEquals(listOf("Fixture Search Alpha", "Fixture Search Beta"), search.map { it.title })
        assertFalse(search.any { it.url == "/gallery/999998/" || it.title.contains("Recommended") })
        assertEquals("Fixture Search Alpha", search.first().title)

        assertEquals(
            2,
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(query = "silent saturn")).size,
        )
        assertEquals(
            2,
            parser.getListPage(1, SortOrder.RATING, ContentListFilter(query = "silent saturn")).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "silent saturn", tags = setOf(tag("Manga", "category:manga"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "silent saturn", tags = setOf(tag("Misc", "category:misc"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "silent saturn", tags = setOf(tag("english", "language:english"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(
                    query = "silent saturn",
                    tags = setOf(
                        tag("english", "language:english"),
                        tag("Manga", "category:manga"),
                    ),
                ),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "silent saturn", tags = setOf(tag("big breasts", "big-breasts"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "silent saturn", tags = setOf(tag("", "futanari"))),
            ).size,
        )
        // The search form has no flag for translated; the query is still sent without a bogus flag.
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "silent saturn", tags = setOf(tag("translated", "language:translated"))),
            ).size,
        )
        assertEquals(
            listOf(
                baseHitUrl,
                popularHitUrl,
                ratingHitUrl,
                mangaCategoryUrl,
                miscCategoryUrl,
                englishLanguageUrl,
                combinedFiltersUrl,
                tagTitleUrl,
                tagSlugFallbackUrl,
                baseHitUrl,
            ),
            context.requests,
        )
    }

    @Test
    fun `garbage search queries and out of range search pages return empty`() = runBlocking {
        val garbage1 = "https://hentaiera.com/search/?key=zzqxjvkwp&lt=1&page=1"
        val garbage2 = "https://hentaiera.com/search/?key=qwertyuiop987654&lt=1&page=1"
        val outOfRangePage3 = "https://hentaiera.com/search/?key=silent+saturn&lt=1&page=3"
        val outOfRangeHuge = "https://hentaiera.com/search/?key=silent+saturn&lt=1&page=100000"
        val context = OfflineContentLoaderContext(
            mapOf(
                garbage1 to "hentaiera/search_empty.html",
                garbage2 to "hentaiera/search_empty_container.html",
                outOfRangePage3 to "hentaiera/search_out_of_range.html",
                outOfRangeHuge to "hentaiera/search_out_of_range.html",
            ),
        )
        val parser = HentaiEra(context)

        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty())
        assertTrue(parser.getListPage(3, SortOrder.NEWEST, ContentListFilter(query = "silent saturn")).isEmpty())
        assertTrue(parser.getListPage(100000, SortOrder.NEWEST, ContentListFilter(query = "silent saturn")).isEmpty())
        assertEquals(listOf(garbage1, garbage2, outOfRangePage3, outOfRangeHuge), context.requests)
    }

    @Test
    fun `taxonomy routes cover every section and sort mapping`() = runBlocking {
        val routes = listOf(
            tag("futanari", "futanari") to "https://hentaiera.com/tag/futanari/",
            tag("big breasts", "tag:big-breasts") to "https://hentaiera.com/tag/big-breasts/",
            tag("blue archive", "parody:blue-archive") to "https://hentaiera.com/parody/blue-archive/",
            tag("haruna kurodate", "character:haruna-kurodate") to
                "https://hentaiera.com/character/haruna-kurodate/",
            tag("maluball", "artist:maluball") to "https://hentaiera.com/artist/maluball/",
            tag("sample group", "group:sample-group") to "https://hentaiera.com/group/sample-group/",
            tag("Doujinshi", "category:doujinshi") to "https://hentaiera.com/category/doujinshi/",
            tag("english", "language:english") to "https://hentaiera.com/language/english/",
            tag("Artist CG", "category:artist cg") to "https://hentaiera.com/category/artist+cg/",
        )
        val tagPage2 = "https://hentaiera.com/tag/futanari/?page=2"
        val tagPopular = "https://hentaiera.com/tag/futanari/popular/"
        val tagPopularPage2 = "https://hentaiera.com/tag/futanari/popular/?page=2"
        val tagRating = "https://hentaiera.com/search/?key=futanari&tr=1&page=1"
        val categoryRating =
            "https://hentaiera.com/search/?key=&tr=1&mg=0&dj=1&ws=0&is=0&ac=0&gc=0&page=1"
        val miscRating =
            "https://hentaiera.com/search/?key=&tr=1&mg=0&dj=0&ws=0&is=0&ac=0&gc=0&page=1"
        val englishRating =
            "https://hentaiera.com/search/?key=&tr=1&en=1&jp=0&es=0&fr=0&kr=0&de=0&ru=0&page=1"
        val multiTagUrl = "https://hentaiera.com/tag/alpha/"
        val fixtures = mutableMapOf<String, String>()
        routes.forEach { (_, url) -> fixtures[url] = "hentaiera/taxonomy.html" }
        fixtures[tagPage2] = "hentaiera/taxonomy_page2.html"
        fixtures[tagPopular] = "hentaiera/taxonomy.html"
        fixtures[tagPopularPage2] = "hentaiera/taxonomy_page2.html"
        fixtures[tagRating] = "hentaiera/search_hit.html"
        fixtures[categoryRating] = "hentaiera/search_hit.html"
        fixtures[miscRating] = "hentaiera/search_hit.html"
        fixtures[englishRating] = "hentaiera/search_hit.html"
        fixtures[multiTagUrl] = "hentaiera/taxonomy.html"
        val context = OfflineContentLoaderContext(fixtures)
        val parser = HentaiEra(context)

        for ((tag, _) in routes) {
            val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag)))
            assertEquals(listOf("Fixture Taxonomy Alpha", "Fixture Taxonomy Beta"), items.map { it.title })
            assertFalse(items.any { it.url == "/gallery/999994/" })
            assertTrue(items.all { it.publicUrl.startsWith("https://hentaiera.com/gallery/") })
        }

        val tag = tag("futanari", "futanari")
        assertEquals(
            listOf("Fixture Taxonomy Page Two"),
            parser.getListPage(2, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag))).map { it.title },
        )
        assertEquals(
            2,
            parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag))).size,
        )
        assertEquals(
            listOf("Fixture Taxonomy Page Two"),
            parser.getListPage(2, SortOrder.POPULARITY, ContentListFilter(tags = setOf(tag))).map { it.title },
        )
        assertEquals(
            2,
            parser.getListPage(1, SortOrder.RATING, ContentListFilter(tags = setOf(tag))).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("Doujinshi", "category:doujinshi"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("Misc", "category:misc"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("english", "language:english"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(
                    tags = setOf(
                        tag("Zeta", "tag:zeta"),
                        tag("Alpha", "tag:alpha"),
                    ),
                ),
            ).size,
        )
        assertEquals(
            routes.map { it.second } + listOf(
                tagPage2,
                tagPopular,
                tagPopularPage2,
                tagRating,
                categoryRating,
                miscRating,
                englishRating,
                multiTagUrl,
            ),
            context.requests,
        )
    }

    @Test
    fun `invalid tag keys throw while unsupported rating filters fall back to taxonomy`() = runBlocking {
        val translatedUrl = "https://hentaiera.com/language/translated/"
        val chinesePage2Url = "https://hentaiera.com/language/chinese/?page=2"
        val unknownCategoryUrl = "https://hentaiera.com/category/unknown-cat/"
        val punctuationGroupUrl = "https://hentaiera.com/group/---/"
        val context = OfflineContentLoaderContext(
            mapOf(
                translatedUrl to "hentaiera/taxonomy.html",
                chinesePage2Url to "hentaiera/taxonomy_page2.html",
                unknownCategoryUrl to "hentaiera/taxonomy.html",
                punctuationGroupUrl to "hentaiera/taxonomy.html",
            ),
        )
        val parser = HentaiEra(context)
        val invalidKeys = listOf("category:", "language: / ", "unknown:foo", "tag:   ", "   ")
        for (key in invalidKeys) {
            val error = assertThrows<ParseException> {
                runBlocking {
                    parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(tag("Bad", key))))
                }
            }
            assertEquals("https://hentaiera.com/", error.url)
            assertTrue(error.shortMessage.orEmpty().contains("Invalid tag key"))
            assertTrue(error.message.orEmpty().contains(key))
        }
        assertTrue(context.requests.isEmpty())

        assertEquals(
            listOf("Fixture Taxonomy Alpha", "Fixture Taxonomy Beta"),
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("translated", "language:translated"))),
            ).map { it.title },
        )
        assertEquals(
            listOf("Fixture Taxonomy Page Two"),
            parser.getListPage(
                2,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("chinese", "language:chinese"))),
            ).map { it.title },
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("Unknown", "category:unknown-cat"))),
            ).size,
        )
        assertEquals(
            2,
            parser.getListPage(
                1,
                SortOrder.RATING,
                ContentListFilter(tags = setOf(tag("---", "group:---"))),
            ).size,
        )
        assertEquals(
            listOf(translatedUrl, chinesePage2Url, unknownCategoryUrl, punctuationGroupUrl),
            context.requests,
        )
    }

    @Test
    fun `details parse metadata hidden fields and chapter`() = runBlocking {
        val detailUrl = "https://hentaiera.com/gallery/1798002/"
        val context = OfflineContentLoaderContext(mapOf(detailUrl to "hentaiera/detail.html"))
        val parser = HentaiEra(context)
        val detail = parser.getDetails(seed(DETAIL_PATH))

        assertEquals("[Fixture] Blue Archive Sample (English)", detail.title)
        assertEquals("https://m11.hentaiera.com/034/6wz0ekq9lp/cover.jpg", detail.coverUrl)
        assertEquals(detail.coverUrl, detail.largeCoverUrl)
        assertEquals("/gallery/1798002/", detail.url)
        assertEquals("https://hentaiera.com/gallery/1798002/", detail.publicUrl)
        assertEquals(ContentRating.ADULT, detail.contentRating)
        assertEquals(ContentParserSource.HENTAIERA, detail.source)
        assertTrue(detail.altTitles.isEmpty())
        assertEquals(setOf("maluball", "sample group"), detail.authors)

        val expectedTags = mapOf(
            "parody:blue-archive" to "blue archive",
            "character:haruna-kurodate" to "haruna kurodate",
            "character:sensei" to "sensei",
            "big-breasts" to "big breasts",
            "futanari" to "futanari",
            "school-gym-uniform" to "school gym uniform",
            "language:english" to "english",
            "language:translated" to "translated",
            "category:doujinshi" to "doujinshi",
        )
        assertEquals(expectedTags, detail.tags.associate { it.key to it.title })
        assertTrue(detail.tags.all { it.source == ContentParserSource.HENTAIERA })
        assertFalse(detail.tags.any { it.key.startsWith("artist:") || it.key.startsWith("group:") })

        val chapters = detail.chapters
        assertNotNull(chapters)
        assertEquals(1, chapters!!.size)
        val chapter = chapters.single()
        assertEquals(parser.generateUid("/gallery/1798002/#pages"), chapter.id)
        assertEquals("/gallery/1798002/", chapter.url)
        assertNull(chapter.title)
        assertEquals(0f, chapter.number)
        assertEquals(0, chapter.volume)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.HENTAIERA, chapter.source)
        assertEquals(listOf(detailUrl), context.requests)
    }

    @Test
    fun `details preserve seed tags and authors when metadata has no links`() = runBlocking {
        val detailUrl = "https://hentaiera.com/gallery/1798002/"
        val seedTags = setOf(tag("seed genre", "seed-genre"))
        val seedAuthors = setOf("Seed Author")
        val context = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaiera/detail_empty_metadata.html"),
        )
        val parser = HentaiEra(context)
        val detail = parser.getDetails(
            seed(DETAIL_PATH, tags = seedTags, authors = seedAuthors),
        )

        assertEquals("Fixture Detail Without Metadata Links", detail.title)
        assertEquals(seedTags, detail.tags)
        assertEquals(seedAuthors, detail.authors)
        assertEquals(1, detail.chapters?.size)
        assertEquals(listOf(detailUrl), context.requests)

        val missingMetadata = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaiera/detail_missing_metadata.html"),
        )
        val error = assertThrows<ParseException> {
            runBlocking { HentaiEra(missingMetadata).getDetails(seed(DETAIL_PATH)) }
        }
        assertEquals(detailUrl, error.url)
        assertTrue(error.shortMessage.orEmpty().contains("Gallery metadata block not found"))
    }

    @Test
    fun `pages expose mapped extensions ordering and hotlink headers`() = runBlocking {
        val detailUrl = "https://hentaiera.com/gallery/1798002/"
        val context = OfflineContentLoaderContext(mapOf(detailUrl to "hentaiera/detail.html"))
        val parser = HentaiEra(context)
        val detail = parser.getDetails(seed(DETAIL_PATH))
        val chapter = detail.chapters!!.single()
        val pages = parser.getPages(chapter)

        assertEquals(
            listOf(
                "https://m11.hentaiera.com/034/6wz0ekq9lp/1.jpg",
                "https://m11.hentaiera.com/034/6wz0ekq9lp/2.webp",
                "https://m11.hentaiera.com/034/6wz0ekq9lp/3.webp",
            ),
            pages.map { it.url },
        )
        for ((index, page) in pages.withIndex()) {
            val number = index + 1
            assertEquals(parser.generateUid("/gallery/1798002/#page:$number"), page.id)
            assertNull(page.preview)
            assertEquals(ContentParserSource.HENTAIERA, page.source)
            assertEquals(page.url, parser.getPageUrl(page))
            val headers = page.headers
            assertNotNull(headers)
            assertEquals(setOf("User-Agent", "Referer"), headers!!.keys)
            assertEquals(detailUrl, headers!!["Referer"])
            assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
            assertNull(headers["Accept"])
            assertNull(headers["Accept-Language"])
        }
        assertEquals(listOf(detailUrl, detailUrl), context.requests)
    }

    @Test
    fun `missing gallery_id hidden field falls back to gallery url id`() = runBlocking {
        val detailUrl = "https://hentaiera.com/gallery/1798002/"
        val context = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaiera/detail_missing_gallery_id.html"),
        )
        val parser = HentaiEra(context)
        val pages = parser.getPages(chapter(DETAIL_PATH))

        assertEquals(
            listOf(
                "https://m11.hentaiera.com/034/6wz0ekq9lp/1.jpg",
                "https://m11.hentaiera.com/034/6wz0ekq9lp/2.webp",
                "https://m11.hentaiera.com/034/6wz0ekq9lp/3.webp",
            ),
            pages.map { it.url },
        )
        assertEquals(parser.generateUid("/gallery/1798002/#page:1"), pages.first().id)
        assertEquals(detailUrl, pages.first().headers?.get("Referer"))
        assertEquals(listOf(detailUrl), context.requests)
    }

    @Test
    fun `invalid detail mappings and hidden fields throw parse exceptions`() {
        val failures = listOf(
            "hentaiera/detail_missing_mapping.html" to "g_th mapping not found",
            "hentaiera/detail_invalid_mapping.html" to "Invalid g_th mapping",
            "hentaiera/detail_bad_entry.html" to "Invalid g_th entry",
            "hentaiera/detail_bad_type.html" to "Unsupported image type: x",
            "hentaiera/detail_invalid_dimensions.html" to "Invalid g_th dimensions",
            "hentaiera/detail_pages_mismatch.html" to "does not match load_pages",
            "hentaiera/detail_missing_hidden.html" to "load_id not found",
            "hentaiera/detail_missing_load_pages.html" to "load_pages not found",
            "hentaiera/detail_missing_load_server.html" to "load_server not found",
            "hentaiera/detail_invalid_load_server.html" to "Invalid load_server value: x11",
        )
        for ((fixture, messagePart) in failures) {
            val error = assertParseFailure(fixture, messagePart)
            assertEquals(DETAIL_URL, error.url)
            assertTrue(error.message.orEmpty().contains(DETAIL_URL))
        }

        val nonContiguous = assertParseFailure(
            fixture = "hentaiera/detail.html",
            expectedFragment = "Non-contiguous g_th page mapping",
            transformBody = { _, body ->
                body.replace("\"2\":\"w,1280,1820\"", "\"4\":\"w,1280,1820\"")
            },
        )
        assertEquals(DETAIL_URL, nonContiguous.url)

        val emptyMapping = assertParseFailure(
            fixture = "hentaiera/detail.html",
            expectedFragment = "Empty g_th mapping",
            transformBody = { _, body ->
                body.replace(
                    "{\"2\":\"w,1280,1820\",\"1\":\"j,1280,1820\",\"3\":\"w,1280,1822\"}",
                    "{}",
                )
            },
        )
        assertEquals(DETAIL_URL, emptyMapping.url)
    }

    @Test
    fun `http errors and io exceptions propagate without being swallowed`() = runBlocking {
        val homeUrl = "https://hentaiera.com/"
        val listNotFoundContext = OfflineContentLoaderContext(
            mapOf(homeUrl to "hentaiera/list.html"),
            responseCodes = mapOf(homeUrl to 404),
        )
        assertThrows<NotFoundException> {
            runBlocking {
                HentaiEra(listNotFoundContext).getListPage(1, SortOrder.NEWEST, ContentListFilter())
            }
        }
        assertEquals(listOf(homeUrl), listNotFoundContext.requests)

        val detailUrl = "https://hentaiera.com/gallery/1798002/"
        val detailNotFoundContext = OfflineContentLoaderContext(
            mapOf(detailUrl to "hentaiera/detail.html"),
            responseCodes = mapOf(detailUrl to 404),
        )
        val parser = HentaiEra(detailNotFoundContext)
        assertThrows<NotFoundException> {
            runBlocking { parser.getDetails(seed(DETAIL_PATH)) }
        }
        assertThrows<NotFoundException> {
            runBlocking { parser.getPages(chapter(DETAIL_PATH)) }
        }
        assertEquals(listOf(detailUrl, detailUrl), detailNotFoundContext.requests)

        val ioContext = OfflineContentLoaderContext(
            mapOf(homeUrl to "hentaiera/list.html"),
            transformBody = { _, _ -> throw IOException("simulated network error") },
        )
        val ioError = assertThrows<IOException> {
            runBlocking {
                HentaiEra(ioContext).getListPage(1, SortOrder.NEWEST, ContentListFilter())
            }
        }
        assertTrue(ioError.message.orEmpty().contains("simulated network error"))
    }

    @Test
    fun `custom domain mirror is used for lists details and image headers`() = runBlocking {
        val mirror = "mirror.example"
        val mirrorHome = "https://$mirror/"
        val mirrorSearch = "https://$mirror/search/?key=silent+saturn&lt=1&page=1"
        val mirrorTaxonomy = "https://$mirror/tag/futanari/"
        val mirrorDetail = "https://$mirror/gallery/1798002/"
        val fixtures = mapOf(
            mirrorHome to "hentaiera/list.html",
            mirrorSearch to "hentaiera/search_hit.html",
            mirrorTaxonomy to "hentaiera/taxonomy.html",
            mirrorDetail to "hentaiera/detail.html",
        )
        val capturedHeaders = mutableListOf<okhttp3.Headers>()
        val context = OfflineContentLoaderContext(
            fixtures,
            transformBody = { request, body ->
                capturedHeaders += request.headers
                body.replace("hentaiera.com", mirror)
            },
        )
        val parser = HentaiEra(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)

        val home = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())
        assertEquals("https://$mirror/gallery/1798002/", home.first().publicUrl)
        assertEquals("https://m11.$mirror/034/6wz0ekq9lp/thumb.jpg", home.first().coverUrl)
        val search = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "silent saturn"))
        assertEquals("https://$mirror/gallery/1798002/", search.first().publicUrl)
        val taxonomy = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tag("futanari", "futanari"))),
        )
        assertEquals("https://$mirror/gallery/1797816/", taxonomy.first().publicUrl)

        val detail = parser.getDetails(seed(DETAIL_PATH, domain = mirror))
        assertEquals("https://m11.$mirror/034/6wz0ekq9lp/cover.jpg", detail.coverUrl)
        assertEquals("https://$mirror/gallery/1798002/", detail.publicUrl)
        val pages = parser.getPages(detail.chapters!!.single())
        assertEquals(
            listOf(
                "https://m11.$mirror/034/6wz0ekq9lp/1.jpg",
                "https://m11.$mirror/034/6wz0ekq9lp/2.webp",
                "https://m11.$mirror/034/6wz0ekq9lp/3.webp",
            ),
            pages.map { it.url },
        )
        assertTrue(pages.all { it.headers?.get("Referer") == "https://$mirror/gallery/1798002/" })
        assertTrue(pages.all { it.headers?.get("User-Agent") == UserAgents.CHROME_DESKTOP })
        assertEquals(
            listOf(mirrorHome, mirrorSearch, mirrorTaxonomy, mirrorDetail, mirrorDetail),
            context.requests,
        )
        assertTrue(context.requests.none { it.contains("hentaiera.com") })
        assertEquals(5, capturedHeaders.size)
        assertTrue(capturedHeaders.all { it["User-Agent"] == UserAgents.CHROME_DESKTOP })
        assertTrue(capturedHeaders.all { it["Referer"] == "https://$mirror/" })
        assertTrue(capturedHeaders.none { it.toString().contains("hentaiera.com") })
    }

    @Test
    fun `www domain prefix is stripped from constructed image hosts`() = runBlocking {
        val wwwDomain = "www.hentaiera.com"
        val homeUrl = "https://$wwwDomain/"
        val detailUrl = "https://$wwwDomain/gallery/1798002/"
        val context = OfflineContentLoaderContext(
            mapOf(
                homeUrl to "hentaiera/list.html",
                detailUrl to "hentaiera/detail.html",
            ),
            transformBody = { _, body -> body.replace("hentaiera.com", wwwDomain) },
        )
        val parser = HentaiEra(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, wwwDomain)

        val home = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter())
        assertEquals("https://$wwwDomain/gallery/1798002/", home.first().publicUrl)
        val detail = parser.getDetails(seed(DETAIL_PATH, domain = wwwDomain))
        val pages = parser.getPages(detail.chapters!!.single())
        assertEquals(
            listOf(
                "https://m11.hentaiera.com/034/6wz0ekq9lp/1.jpg",
                "https://m11.hentaiera.com/034/6wz0ekq9lp/2.webp",
                "https://m11.hentaiera.com/034/6wz0ekq9lp/3.webp",
            ),
            pages.map { it.url },
        )
        assertTrue(pages.all { it.headers?.get("Referer") == detailUrl })
        assertEquals(listOf(homeUrl, detailUrl, detailUrl), context.requests)
    }

    @Test
    fun `custom user agent is sent to html requests and image headers`() = runBlocking {
        val customUa = "CustomHentaiEra/9.9"
        val homeUrl = "https://hentaiera.com/"
        val detailUrl = "https://hentaiera.com/gallery/1798002/"
        val fixtures = mapOf(
            homeUrl to "hentaiera/list.html",
            detailUrl to "hentaiera/detail.html",
        )
        val capturedHeaders = mutableListOf<okhttp3.Headers>()
        val context = OfflineContentLoaderContext(
            fixtures,
            transformBody = { request, body ->
                capturedHeaders += request.headers
                body
            },
        )
        val parser = HentaiEra(context)
        (parser.config as SourceConfigMock).set(ConfigKey.UserAgent(customUa), customUa)

        assertEquals(customUa, parser.getRequestHeaders()["User-Agent"])
        assertEquals(2, parser.getListPage(1, SortOrder.NEWEST, ContentListFilter()).size)
        val detail = parser.getDetails(seed(DETAIL_PATH))
        val pages = parser.getPages(detail.chapters!!.single())

        assertEquals(3, capturedHeaders.size)
        assertTrue(capturedHeaders.all { it["User-Agent"] == customUa })
        assertTrue(pages.all { it.headers?.get("User-Agent") == customUa })
        assertTrue(pages.all { it.headers?.get("Referer") == detailUrl })
        assertEquals(listOf(homeUrl, detailUrl, detailUrl), context.requests)
    }

    private fun tag(title: String, key: String): ContentTag = ContentTag(
        title = title,
        key = key,
        source = ContentParserSource.HENTAIERA,
    )

    private fun seed(
        path: String,
        tags: Set<ContentTag> = emptySet(),
        authors: Set<String> = emptySet(),
        domain: String = "hentaiera.com",
    ): Content = Content(
        id = path.hashCode().toLong(),
        title = "Old title",
        altTitles = emptySet(),
        url = path,
        publicUrl = "https://$domain$path",
        rating = RATING_UNKNOWN,
        contentRating = ContentRating.ADULT,
        coverUrl = null,
        tags = tags,
        state = null,
        authors = authors,
        source = ContentParserSource.HENTAIERA,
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
        source = ContentParserSource.HENTAIERA,
    )

    private fun assertParseFailure(
        fixture: String,
        expectedFragment: String,
        transformBody: (Request, String) -> String = { _, body -> body },
    ): ParseException {
        val context = OfflineContentLoaderContext(
            mapOf(DETAIL_URL to fixture),
            transformBody = transformBody,
        )
        val parser = HentaiEra(context)
        val error = assertThrows<ParseException> {
            runBlocking { parser.getDetails(seed(DETAIL_PATH)) }
        }
        assertTrue(
            error.shortMessage.orEmpty().contains(expectedFragment),
            "Expected '${error.shortMessage}' to contain '$expectedFragment'",
        )
        assertEquals(DETAIL_URL, error.url)
        return error
    }

    companion object {
        private const val DETAIL_PATH = "/gallery/1798002/"
        private const val DETAIL_URL = "https://hentaiera.com$DETAIL_PATH"
    }
}
