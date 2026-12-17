package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.parsers.OfflineContentLoaderContext
import org.skepsun.kototoro.parsers.SourceConfigMock
import org.skepsun.kototoro.parsers.config.ConfigKey
import org.skepsun.kototoro.parsers.exception.ParseException
import org.skepsun.kototoro.parsers.model.ContentChapter
import org.skepsun.kototoro.parsers.model.ContentListFilter
import org.skepsun.kototoro.parsers.model.ContentRating
import org.skepsun.kototoro.parsers.model.ContentTag
import org.skepsun.kototoro.parsers.model.ContentType
import org.skepsun.kototoro.parsers.model.RATING_UNKNOWN
import org.skepsun.kototoro.parsers.model.SortOrder
import org.skepsun.kototoro.parsers.network.UserAgents
import org.skepsun.kototoro.parsers.util.generateUid
import java.time.OffsetDateTime
import java.util.EnumSet
import java.util.concurrent.atomic.AtomicReference

class Rule34VideoTest {

    private val detailPath = "/video/4783232/a-catfight-for-christmas/"
    private val detailUrl = "https://rule34video.com$detailPath"

    private fun parser(extra: Map<String, String> = emptyMap()): Pair<Rule34Video, OfflineContentLoaderContext> {
        val fixtures = linkedMapOf(
            "https://rule34video.com/latest-updates/" to "rule34video/list_latest.html",
            "https://rule34video.com/latest-updates/2/" to "rule34video/list_latest.html",
            detailUrl to "rule34video/detail_4783232.html",
        )
        fixtures.putAll(extra)
        val context = OfflineContentLoaderContext(fixtures = fixtures)
        return Rule34Video(context) to context
    }

    @Test
    fun `metadata and capabilities match site`() {
        val (parser, _) = parser()

        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(
            setOf(SortOrder.NEWEST, SortOrder.POPULARITY, SortOrder.RATING),
            parser.availableSortOrders,
        )
        assertEquals(listOf("rule34video.com"), parser.configKeyDomain.presetValues.toList())
        assertEquals(23, parser.pageSize)

        val keys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(keys)
        assertTrue(keys.any { it === parser.configKeyDomain })
        assertTrue(keys.any { it is ConfigKey.UserAgent })

        (parser.config as SourceConfigMock).set(parser.configKeyDomain, "mirror.example")
        assertEquals(
            "https://mirror.example/latest-updates/",
            parser.buildListUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )

        val headers = parser.getRequestHeaders()
        assertEquals(UserAgents.CHROME_DESKTOP, headers["User-Agent"])
        assertNotNull(headers["Accept"])
        assertNotNull(headers["Accept-Language"])

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertTrue(capabilities.isMultipleTagsSupported)
        assertFalse(capabilities.isTagsExclusionSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
    }

    @Test
    fun `list page parses cards and normalizes duration`() = runBlocking {
        val (parser, context) = parser()
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(listOf("https://rule34video.com/latest-updates/"), context.requests)
        assertEquals(4, items.size)

        val first = items.first()
        assertEquals("A Catfight for Christmas", first.title)
        assertEquals(detailPath, first.url)
        assertEquals(detailUrl, first.publicUrl)
        assertEquals(parser.generateUid(detailPath), first.id)
        assertEquals(
            "https://rule34video.com/contents/videos_screenshots/4783000/4783232/336x189/3.jpg",
            first.coverUrl,
        )
        assertEquals("时长: 4:45", first.description)
        assertEquals(0.77f, first.rating)
        assertEquals(ContentRating.ADULT, first.contentRating)
        assertEquals(parser.source, first.source)
        assertTrue(first.tags.isEmpty())
        assertTrue(first.authors.isEmpty())
        assertTrue(first.altTitles.isEmpty())
        assertNull(first.state)
        assertTrue(items.any { it.title == "[HMV/PMV] CHOOM - ZENLESS ZONE ZERO" })

        val secondPage = parser.getListPage(
            2,
            SortOrder.NEWEST,
            ContentListFilter.EMPTY,
        )
        assertTrue(secondPage.isNotEmpty())
    }

    @Test
    fun `sort orders map to real site values`() = runBlocking {
        val urls = listOf(
            "https://rule34video.com/latest-updates/",
            "https://rule34video.com/latest-updates/?sort_by=rating",
            "https://rule34video.com/latest-updates/?sort_by=video_viewed",
        )
        val context = OfflineContentLoaderContext(
            fixtures = urls.associateWith { "rule34video/list_latest.html" },
        )
        val parser = Rule34Video(context)

        parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        parser.getListPage(1, SortOrder.RATING, ContentListFilter.EMPTY)
        parser.getListPage(1, SortOrder.POPULARITY, ContentListFilter.EMPTY)

        assertEquals(urls, context.requests)
    }

    @Test
    fun `buildListUrl covers browse search filters and pagination`() {
        val (parser, _) = parser()
        val tag = ContentTag("catfight", "tag:catfight:26219", parser.source)
        val wrestling = ContentTag("wrestling", "tag:wrestling:26220", parser.source)
        val category = ContentTag("3D", "category:3d:199", parser.source)
        val model = ContentTag("CGCF", "model:cgcf:32281", parser.source)
        val type = ContentTag("Straight", "flag1:2109", parser.source)
        val noIdCategory = ContentTag("basquash", "category:basquash", parser.source)

        fun url(
            page: Int = 1,
            order: SortOrder = SortOrder.NEWEST,
            query: String? = null,
            tags: Set<ContentTag> = emptySet(),
        ): String = parser.buildListUrl(page, order, ContentListFilter(query = query, tags = tags))

        assertEquals("https://rule34video.com/latest-updates/", url())
        assertEquals("https://rule34video.com/latest-updates/2/", url(page = 2))
        assertEquals(
            "https://rule34video.com/latest-updates/?sort_by=rating",
            url(order = SortOrder.RATING),
        )
        assertEquals(
            "https://rule34video.com/latest-updates/?sort_by=video_viewed",
            url(order = SortOrder.POPULARITY),
        )
        assertEquals("https://rule34video.com/tags/catfight/", url(tags = setOf(tag)))
        assertEquals("https://rule34video.com/categories/3d/", url(tags = setOf(category)))
        assertEquals("https://rule34video.com/models/cgcf/", url(tags = setOf(model)))
        assertEquals(
            "https://rule34video.com/tags/catfight/3/?sort_by=rating",
            url(page = 3, order = SortOrder.RATING, tags = setOf(tag)),
        )

        assertEquals(
            "https://rule34video.com/search/catfight/?sort_by=post_date",
            url(query = "catfight"),
        )
        assertEquals(
            "https://rule34video.com/search/catfight/2/?sort_by=post_date",
            url(page = 2, query = "catfight"),
        )
        assertEquals(
            "https://rule34video.com/search/catfight/?sort_by=rating",
            url(order = SortOrder.RATING, query = "catfight"),
        )
        assertEquals(
            "https://rule34video.com/search/cat+fight/?sort_by=post_date",
            url(query = "cat fight"),
        )
        assertEquals(
            "https://rule34video.com/search/catfight/?sort_by=post_date&tag_ids=all,26220",
            url(query = "catfight", tags = setOf(wrestling)),
        )
        assertEquals(
            "https://rule34video.com/search/catfight/?sort_by=post_date&category_ids=all,199",
            url(query = "catfight", tags = setOf(category)),
        )
        assertEquals(
            "https://rule34video.com/search/catfight/?sort_by=post_date&model_ids=all,32281",
            url(query = "catfight", tags = setOf(model)),
        )
        assertEquals(
            "https://rule34video.com/search/catfight/?sort_by=post_date&tag_ids=all,26220" +
                "&category_ids=all,199&flag1=2109",
            url(query = "catfight", tags = linkedSetOf(wrestling, category, type)),
        )

        assertEquals(
            "https://rule34video.com/latest-updates/?tag_ids=all,26219,26220",
            url(tags = linkedSetOf(tag, wrestling)),
        )
        assertEquals(
            "https://rule34video.com/latest-updates/?sort_by=rating&tag_ids=all,26219,26220",
            url(order = SortOrder.RATING, tags = linkedSetOf(tag, wrestling)),
        )
        assertEquals(
            "https://rule34video.com/categories/basquash/",
            url(tags = setOf(noIdCategory)),
        )
        assertEquals(
            "https://rule34video.com/categories/basquash/?tag_ids=all,26220",
            url(tags = linkedSetOf(noIdCategory, wrestling)),
        )
        assertEquals(
            "https://rule34video.com/latest-updates/?flag1=2109",
            url(tags = setOf(type)),
        )
        assertEquals(
            "https://rule34video.com/tags/catfight/?flag1=2109",
            url(tags = linkedSetOf(tag, type)),
        )
        assertEquals(
            "https://rule34video.com/categories/3d/",
            url(tags = setOf(ContentTag("3D", "cat:199:3d", parser.source))),
        )
    }

    @Test
    fun `buildListUrl rejects unresolved tag and model filters instead of dropping them`() {
        val (parser, _) = parser()

        val tagError = assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(
                    query = "catfight",
                    tags = setOf(ContentTag("catfight", "tag:catfight", parser.source)),
                ),
            )
        }
        assertTrue(tagError.message.orEmpty().contains("tag filter ID"))
        assertTrue(tagError.message.orEmpty().contains("catfight"))

        val modelError = assertThrows(ParseException::class.java) {
            parser.buildListUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(
                    tags = linkedSetOf(
                        ContentTag("CGCF", "model:cgcf", parser.source),
                        ContentTag("catfight", "tag:catfight:26219", parser.source),
                    ),
                ),
            )
        }
        assertTrue(modelError.message.orEmpty().contains("model filter ID"))
        assertTrue(modelError.message.orEmpty().contains("cgcf"))
    }

    @Test
    fun `resolveMissingTagIds resolves tag and model IDs for search and caches them`() = runBlocking {
        val tagUrl = "https://rule34video.com/tags/catfight/"
        val modelUrl = "https://rule34video.com/models/cgcf/"
        val searchUrl =
            "https://rule34video.com/search/catfight/?sort_by=post_date&tag_ids=all,26219&model_ids=all,32281"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                tagUrl to "rule34video/context_tag_catfight.html",
                modelUrl to "rule34video/context_model_cgcf.html",
                searchUrl to "rule34video/search_catfight.html",
            ),
        )
        val parser = Rule34Video(context)
        val filter = ContentListFilter(
            query = "catfight",
            tags = linkedSetOf(
                ContentTag("catfight", "tag:catfight", parser.source),
                ContentTag("CGCF", "model:cgcf", parser.source),
            ),
        )

        val first = parser.getListPage(1, SortOrder.NEWEST, filter)
        assertEquals(4, first.size)
        assertEquals(listOf(tagUrl, modelUrl, searchUrl), context.requests)

        val second = parser.getListPage(1, SortOrder.NEWEST, filter)
        assertEquals(4, second.size)
        assertEquals(listOf(tagUrl, modelUrl, searchUrl, searchUrl), context.requests)
    }

    @Test
    fun `resolveMissingTagIds resolves category tag and model IDs for multi filters`() = runBlocking {
        val categoryUrl = "https://rule34video.com/categories/basquash/"
        val tagUrl = "https://rule34video.com/tags/catfight/"
        val modelUrl = "https://rule34video.com/models/cgcf/"
        val listUrl = "https://rule34video.com/latest-updates/?" +
            "tag_ids=all,26219&category_ids=all,1299&model_ids=all,32281"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                categoryUrl to "rule34video/context_category_basquash.html",
                tagUrl to "rule34video/context_tag_catfight.html",
                modelUrl to "rule34video/context_model_cgcf.html",
                listUrl to "rule34video/list_latest.html",
            ),
        )
        val parser = Rule34Video(context)
        val filter = ContentListFilter(
            tags = linkedSetOf(
                ContentTag("basquash", "category:basquash", parser.source),
                ContentTag("catfight", "tag:catfight", parser.source),
                ContentTag("CGCF", "model:cgcf", parser.source),
            ),
        )

        val items = parser.getListPage(1, SortOrder.NEWEST, filter)
        assertEquals(4, items.size)
        assertEquals(listOf(categoryUrl, tagUrl, modelUrl, listUrl), context.requests)
    }

    @Test
    fun `resolveMissingTagIds fails with field context when ID cannot be resolved`() {
        val tagUrl = "https://rule34video.com/tags/unknown-tag/"
        val modelUrl = "https://rule34video.com/models/unknown-model/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                tagUrl to "rule34video/context_missing_id.html",
                modelUrl to "rule34video/context_missing_id.html",
            ),
        )
        val parser = Rule34Video(context)

        val tagError = assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(
                        query = "x",
                        tags = setOf(ContentTag("Unknown tag", "tag:unknown-tag", parser.source)),
                    ),
                )
            }
        }
        assertTrue(tagError.message.orEmpty().contains("tag filter ID"))
        assertTrue(tagError.message.orEmpty().contains("tag:unknown-tag"))
        assertTrue(tagError.message.orEmpty().contains(tagUrl))

        val modelError = assertThrows(ParseException::class.java) {
            runBlocking {
                parser.getListPage(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(
                        tags = linkedSetOf(
                            ContentTag("Unknown model", "model:unknown-model", parser.source),
                            ContentTag("catfight", "tag:catfight:26219", parser.source),
                        ),
                    ),
                )
            }
        }
        assertTrue(modelError.message.orEmpty().contains("model filter ID"))
        assertTrue(modelError.message.orEmpty().contains("model:unknown-model"))
        assertTrue(modelError.message.orEmpty().contains(modelUrl))
        assertEquals(listOf(tagUrl, modelUrl), context.requests)
    }

    @Test
    fun `search returns real hits and drops empty-state recommendations`() = runBlocking {
        val searchUrl = "https://rule34video.com/search/catfight/?sort_by=post_date"
        val emptyA = "https://rule34video.com/search/zzqxjvkwp/?sort_by=post_date"
        val emptyB = "https://rule34video.com/search/qwertyuiop987654/?sort_by=post_date"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                searchUrl to "rule34video/search_catfight.html",
                emptyA to "rule34video/search_empty_zzqxjvkwp.html",
                emptyB to "rule34video/search_empty_qwertyuiop987654.html",
            ),
        )
        val parser = Rule34Video(context)

        val hits = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(query = "catfight"),
        )
        assertEquals(4, hits.size)
        assertTrue(hits.none { it.title.contains("Recommended", ignoreCase = true) })
        assertTrue(hits.none { it.id == parser.generateUid("/video/9999999/zenless-zone-zero/") })
        assertTrue(hits.any { it.title == "A Catfight for Christmas" })
        assertTrue(hits.all { it.title.isNotBlank() && it.coverUrl != null })

        assertTrue(
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty(),
        )
        assertTrue(
            parser.getListPage(
                1,
                SortOrder.NEWEST,
                ContentListFilter(query = "qwertyuiop987654"),
            ).isEmpty(),
        )
        assertEquals(listOf(searchUrl, emptyA, emptyB), context.requests)
    }

    @Test
    fun `out of range page returns empty even when fixture keeps cards`() = runBlocking {
        val outOfRangeUrl = "https://rule34video.com/tags/catfight/3/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(outOfRangeUrl to "rule34video/list_out_of_range.html"),
        )
        val parser = Rule34Video(context)
        val filter = ContentListFilter(
            tags = setOf(ContentTag("catfight", "tag:catfight:26219", parser.source)),
        )

        assertTrue(parser.getListPage(3, SortOrder.NEWEST, filter).isEmpty())
        assertEquals(listOf(outOfRangeUrl), context.requests)
    }

    @Test
    fun `detail parses metadata tags chapters and rating`() = runBlocking {
        val (parser, context) = parser()
        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()

        val details = parser.getDetails(item)
        assertEquals(detailUrl, context.requests.last())
        assertEquals(item.id, details.id)
        assertEquals(detailPath, details.url)
        assertEquals(detailUrl, details.publicUrl)
        assertEquals("A Catfight for Christmas", details.title)
        assertEquals(
            "https://rule34video.com/contents/videos_screenshots/4783000/4783232/preview.jpg",
            details.coverUrl,
        )
        assertEquals(
            "https://rule34video.com/contents/videos_screenshots/4783000/4783232/preview_720p.mp4.jpg",
            details.largeCoverUrl,
        )
        assertEquals(
            "A Catfight for Christmas! Full free 5 minute catfight.\n时长: 4:45",
            details.description,
        )
        assertEquals(setOf("cgcf"), details.authors)
        assertEquals(0.77f, details.rating)
        assertEquals(ContentRating.ADULT, details.contentRating)
        assertEquals(parser.source, details.source)

        val tags = details.tags.associateBy { it.key }
        assertEquals(8, tags.size)
        assertEquals("3D", tags.getValue("category:3d:199").title)
        assertEquals("CGCF", tags.getValue("model:cgcf:32281").title)
        assertEquals("catfight", tags.getValue("tag:catfight:26219").title)
        assertEquals("wrestling", tags.getValue("tag:wrestling:26220").title)
        assertEquals("sound", tags.getValue("tag:sound:23").title)

        val chapter = requireNotNull(details.chapters).single()
        assertEquals(parser.generateUid("$detailPath|video"), chapter.id)
        assertEquals("Watch", chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals(detailPath, chapter.url)
        assertNull(chapter.scanlator)
        assertNull(chapter.branch)
        assertEquals(parser.source, chapter.source)
        val expectedDate = OffsetDateTime.parse("2026-12-16T13:17:56+01:00").toInstant().toEpochMilli()
        assertEquals(expectedDate, chapter.uploadDate)
    }

    @Test
    fun `detail tag clicks request browse pages`() = runBlocking {
        val tagUrl = "https://rule34video.com/tags/catfight/"
        val categoryUrl = "https://rule34video.com/categories/3d/"
        val modelUrl = "https://rule34video.com/models/cgcf/"
        val (parser, context) = parser(
            mapOf(
                tagUrl to "rule34video/list_latest.html",
                categoryUrl to "rule34video/list_latest.html",
                modelUrl to "rule34video/list_latest.html",
            ),
        )
        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(item)
        val tagsByKey = details.tags.associateBy { it.key }

        val tagResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tagsByKey.getValue("tag:catfight:26219"))),
        )
        val categoryResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tagsByKey.getValue("category:3d:199"))),
        )
        val modelResult = parser.getListPage(
            1,
            SortOrder.NEWEST,
            ContentListFilter(tags = setOf(tagsByKey.getValue("model:cgcf:32281"))),
        )

        assertTrue(tagResult.isNotEmpty())
        assertTrue(categoryResult.isNotEmpty())
        assertTrue(modelResult.isNotEmpty())
        assertEquals(
            listOf(
                "https://rule34video.com/latest-updates/",
                detailUrl,
                tagUrl,
                categoryUrl,
                modelUrl,
            ),
            context.requests,
        )
    }

    @Test
    fun `long flashvars values parse in a small stack thread`() {
        val longTags = "a".repeat(60_000)
        val expectedTitle = "A 'Catfight' for \"Christmas\"\nnext\t\\ C:\\videos"
        val jsTitle = """A \'Catfight\' for \"Christmas\"\nnext\t\\ C:\\videos"""
        val longDetailHtml = """
            <!doctype html>
            <html>
            <head><title>fallback</title></head>
            <body>
            <script>
              var flashvars = {
                video_title: '$jsTitle',
                video_tags: '$longTags',
                video_url: 'https://rule34video.com/get_file/1/hash/4783232/4783232_360.mp4/',
                video_url_text: '360p',
                video_alt_url: 'https://rule34video.com/get_file/1/hash/4783232/4783232_720p.mp4/',
                video_alt_url_text: '720p',
                video_alt_url_hd: '1',
                preview_url: 'https://rule34video.com/contents/videos_screenshots/4783000/4783232/preview.jpg',
                nested: { key: 'ignored } ;', items: [1, 2, { deep: "x" }] },
                numeric: 12345,
                enabled: true,
                escaped_nested: 'value with } and ; and \'quote\''
              };
            </script>
            </body>
            </html>
        """.trimIndent()
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://rule34video.com/latest-updates/" to "rule34video/list_latest.html",
                detailUrl to "rule34video/detail_4783232.html",
            ),
            transformBody = { request, body ->
                if (request.url.toString() == detailUrl) longDetailHtml else body
            },
        )
        val parser = Rule34Video(context)
        val item = runBlocking {
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        }
        val failure = AtomicReference<Throwable?>()

        val thread = Thread(null, {
            try {
                runBlocking {
                    val details = parser.getDetails(item)
                    assertEquals(expectedTitle, details.title)
                    assertEquals(details.title.trim(), details.title)
                    assertEquals(longTags, details.tags.single().title)

                    val pages = parser.getPages(details.chapters!!.single())
                    assertEquals(2, pages.size)
                    assertTrue(pages[0].url.contains("_720p.mp4"))
                    assertTrue(pages[1].url.contains("_360.mp4"))
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }, "small-stack", 256 * 1024)
        thread.start()
        thread.join()
        failure.get()?.let { throw it }
    }

    @Test
    fun `getPages returns mp4 streams sorted by quality with referer`() = runBlocking {
        val (parser, _) = parser()
        val chapter = ContentChapter(
            id = 1L,
            url = detailPath,
            title = "Watch",
            number = 1f,
            volume = 0,
            uploadDate = 0L,
            branch = null,
            scanlator = null,
            source = parser.source,
        )

        val pages = parser.getPages(chapter)
        assertEquals(3, pages.size)
        assertTrue(pages[0].url.contains("_720p.mp4"))
        assertTrue(pages[1].url.contains("_480p.mp4"))
        assertTrue(pages[2].url.contains("_360p.mp4") || pages[2].url.contains("_360.mp4"))
        assertTrue(pages.none { it.url.contains("event_reporting") || it.url.contains("download") })
        assertEquals(
            "https://rule34video.com/contents/videos_screenshots/4783000/4783232/preview.jpg",
            pages.first().preview,
        )
        for (page in pages) {
            assertEquals(mapOf("Referer" to detailUrl), page.headers)
            assertEquals(page.url, parser.getPageUrl(page))
        }
        assertEquals(3, pages.map { it.id }.toSet().size)
        assertEquals(
            listOf(
                parser.generateUid("4783232|720|4783232_720p.mp4"),
                parser.generateUid("4783232|480|4783232_480p.mp4"),
                parser.generateUid("4783232|360|4783232_360.mp4"),
            ),
            pages.map { it.id },
        )

        val again = parser.getPages(chapter)
        assertEquals(pages.map { it.id }, again.map { it.id })
        assertEquals(pages.map { it.url }, again.map { it.url })
    }

    @Test
    fun `getPages failures include detail url`() {
        val missingFlashvarsUrl = "https://rule34video.com/video/9000001/missing-flashvars/"
        val noMp4Url = "https://rule34video.com/video/9000002/no-mp4/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                missingFlashvarsUrl to "rule34video/detail_missing_flashvars.html",
                noMp4Url to "rule34video/detail_no_mp4.html",
            ),
        )
        val parser = Rule34Video(context)

        fun chapter(url: String) = ContentChapter(
            id = 1L,
            url = url.removePrefix("https://rule34video.com"),
            title = "Watch",
            number = 1f,
            volume = 0,
            uploadDate = 0L,
            branch = null,
            scanlator = null,
            source = parser.source,
        )

        val missing = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter(missingFlashvarsUrl)) }
        }
        assertTrue(missing.message.orEmpty().contains("flashvars"))
        assertTrue(missing.message.orEmpty().contains(missingFlashvarsUrl))

        val noMp4 = assertThrows(ParseException::class.java) {
            runBlocking { parser.getPages(chapter(noMp4Url)) }
        }
        assertTrue(noMp4.message.orEmpty().contains("MP4"))
        assertTrue(noMp4.message.orEmpty().contains(noMp4Url))
    }

    @Test
    fun `filter options expose real type categories and tags`() = runBlocking {
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(
                "https://rule34video.com/latest-updates/" to "rule34video/list_latest.html",
                "https://rule34video.com/tags/" to "rule34video/tags_wiki.html",
                "https://rule34video.com/categories/" to "rule34video/categories_page.html",
            ),
        )
        val parser = Rule34Video(context)
        val options = parser.getFilterOptions()

        assertEquals(
            listOf(
                "https://rule34video.com/latest-updates/",
                "https://rule34video.com/tags/",
                "https://rule34video.com/categories/",
            ),
            context.requests,
        )
        assertEquals(EnumSet.of(ContentRating.ADULT), options.availableContentRating)
        assertEquals(EnumSet.of(ContentType.HENTAI_VIDEO), options.availableContentTypes)
        assertEquals(listOf("Type", "Categories", "Tags"), options.tagGroups.map { it.title })
        assertTrue(options.tagGroups.first { it.title == "Type" }.isExclusive)
        assertFalse(options.tagGroups.first { it.title == "Categories" }.isExclusive)
        assertFalse(options.tagGroups.first { it.title == "Tags" }.isExclusive)

        val tagsByKey = options.availableTags.associateBy { it.key }
        assertEquals(
            setOf("flag1:2109", "flag1:192", "flag1:15", "flag1:4747", "flag1:1821"),
            options.tagGroups.first { it.title == "Type" }.tags.map { it.key }.toSet(),
        )
        assertEquals("Straight", tagsByKey.getValue("flag1:2109").title)
        assertEquals("3D", tagsByKey.getValue("category:3d:199").title)
        assertEquals("Straight", tagsByKey.getValue("category:straight:2109").title)
        assertEquals("basquash", tagsByKey.getValue("category:basquash").title)
        assertEquals("Beavis and Butt-head", tagsByKey.getValue("category:beavis-and-butt-head:123").title)
        assertEquals("Gankutsuou", tagsByKey.getValue("category:gankutsuou:1826").title)
        assertEquals("sound", tagsByKey.getValue("tag:sound:23").title)
        assertEquals("big breasts", tagsByKey.getValue("tag:big-breasts:1091").title)
        assertEquals("catfight", tagsByKey.getValue("tag:catfight:26219").title)
        assertEquals(
            2 + 4,
            options.tagGroups.first { it.title == "Categories" }.tags.size,
        )
        assertEquals(3, options.tagGroups.first { it.title == "Tags" }.tags.size)
        assertTrue(
            options.availableTags.any { it.key == "category:basquash" },
        )
    }

    @Test
    fun `zero rating maps to unknown`() = runBlocking {
        val url = "https://rule34video.com/latest-updates/"
        val context = OfflineContentLoaderContext(
            fixtures = mapOf(url to "rule34video/list_latest.html"),
            transformBody = { _, body ->
                body.replace("77% (9)", "0% (0)")
            },
        )
        val parser = Rule34Video(context)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        assertEquals(RATING_UNKNOWN, items.first().rating)
    }
}
