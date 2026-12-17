package org.skepsun.kototoro.parsers.site.all

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.HttpStatusException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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
import org.skepsun.kototoro.parsers.util.await
import org.skepsun.kototoro.parsers.util.generateUid

internal class GelbooruTest {

    private val domain = "gelbooru.com"
    private val defaultListUrl = listUrl("all")
    private val detailUrl = detailUrl(9100001)
    private val tagsUrl = "https://$domain/index.php?page=tags&s=list&sort=desc&order_by=index_count"
    private val thumbnailUrl =
        "https://img4.gelbooru.com/thumbnails/aa/aa/thumbnail_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg"
    private val sampleUrl =
        "https://img4.gelbooru.com//samples/aa/aa/sample_aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.jpg"
    private val originalUrl =
        "https://img4.gelbooru.com/images/aa/aa/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa.png"

    @Test
    fun `configuration capabilities and default headers match site`() {
        val parser = Gelbooru(OfflineContentLoaderContext())

        assertEquals(ContentParserSource.GELBOORU, parser.source)
        assertEquals("GELBOORU", parser.source.name)
        assertEquals(ContentType.IMAGE_SET, parser.source.contentType)
        assertEquals(domain, parser.domain)
        assertEquals(listOf(domain), parser.configKeyDomain.presetValues.toList())
        assertEquals(
            setOf(
                SortOrder.NEWEST,
                SortOrder.NEWEST_ASC,
                SortOrder.UPDATED,
                SortOrder.UPDATED_ASC,
                SortOrder.RATING,
                SortOrder.RATING_ASC,
            ),
            parser.availableSortOrders,
        )
        assertEquals(SortOrder.NEWEST, parser.defaultSortOrder)
        assertEquals(42, parser.pageSize)

        val capabilities = parser.filterCapabilities
        assertTrue(capabilities.isMultipleTagsSupported)
        assertTrue(capabilities.isTagsExclusionSupported)
        assertTrue(capabilities.isSearchSupported)
        assertTrue(capabilities.isSearchWithFiltersSupported)
        assertFalse(capabilities.isYearSupported)
        assertFalse(capabilities.isYearRangeSupported)
        assertFalse(capabilities.isAuthorSearchSupported)
        assertFalse(capabilities.isOriginalLocaleSupported)

        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        assertTrue(configKeys.contains(parser.configKeyDomain))
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        assertEquals(UserAgents.CHROME_DESKTOP, userAgentKey.defaultValue)
        assertEquals(UserAgents.CHROME_DESKTOP, parser.getRequestHeaders()["User-Agent"])
        assertNull(parser.getRequestHeaders()["Accept"])
    }

    @Test
    fun `filter options parse popular tags with slug keys display titles and cache`() = runBlocking {
        val context = offlineContext(mapOf(tagsUrl to "gelbooru/tags.html"))
        val parser = Gelbooru(context)
        val options = parser.getFilterOptions()

        assertEquals(
            listOf("1girl", "special_week_(umamusume)", "highres", "solo"),
            options.availableTags.map { it.key },
        )
        assertEquals(
            listOf("1girl", "special week (umamusume)", "highres", "solo"),
            options.availableTags.map { it.title },
        )
        assertTrue(options.availableTags.all { it.source == ContentParserSource.GELBOORU })
        assertEquals(
            setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT),
            options.availableContentRating,
        )
        assertEquals(setOf(ContentType.IMAGE_SET), options.availableContentTypes)
        assertTrue(options.availableStates.isEmpty())
        assertTrue(options.availableDemographics.isEmpty())
        assertTrue(options.availableLocales.isEmpty())
        assertTrue(options.tagGroups.isEmpty())
        assertEquals(listOf(tagsUrl), context.requests)

        val cached = parser.getFilterOptions()
        assertEquals(options.availableTags, cached.availableTags)
        assertEquals(listOf(tagsUrl), context.requests)
    }

    @Test
    fun `list url builds search tags exclusions ratings and sort combinations`() {
        val parser = Gelbooru(OfflineContentLoaderContext())
        val tag = { key: String -> ContentTag(key, key, parser.source) }

        assertEquals(defaultListUrl, parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        assertEquals(
            listUrl("all", pid = 42),
            parser.listUrl(2, SortOrder.NEWEST, ContentListFilter.EMPTY),
        )
        assertEquals(
            listUrl("1girl+solo", pid = 42),
            parser.listUrl(2, SortOrder.NEWEST, ContentListFilter(query = "  1girl   solo  ")),
        )
        assertEquals(
            listUrl("1girl+solo+smile+-video+-rating%3Aquestionable+-rating%3Aexplicit+sort%3Ascore"),
            parser.listUrl(
                1,
                SortOrder.RATING,
                ContentListFilter(
                    query = "1girl solo",
                    tags = setOf(tag("smile")),
                    tagsExclude = setOf(tag("video")),
                    contentRating = setOf(ContentRating.SAFE),
                ),
            ),
        )
        assertEquals(
            listUrl("1girl+-smile"),
            parser.listUrl(
                1,
                SortOrder.NEWEST,
                ContentListFilter(
                    query = "1girl",
                    tagsExclude = setOf(tag("-smile")),
                ),
            ),
        )

        val ratingCases = listOf(
            emptySet<ContentRating>() to "all",
            setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE, ContentRating.ADULT) to "all",
            setOf(ContentRating.SAFE) to "-rating%3Aquestionable+-rating%3Aexplicit",
            setOf(ContentRating.SUGGESTIVE) to "rating%3Aquestionable",
            setOf(ContentRating.ADULT) to "rating%3Aexplicit",
            setOf(ContentRating.SAFE, ContentRating.SUGGESTIVE) to "-rating%3Aexplicit",
            setOf(ContentRating.SAFE, ContentRating.ADULT) to "-rating%3Aquestionable",
            setOf(ContentRating.SUGGESTIVE, ContentRating.ADULT) to
                "-rating%3Ageneral+-rating%3Asensitive",
        )
        for ((ratings, expectedTags) in ratingCases) {
            assertEquals(
                listUrl(expectedTags),
                parser.listUrl(
                    1,
                    SortOrder.NEWEST,
                    ContentListFilter(contentRating = ratings),
                ),
                "ratings: $ratings",
            )
        }

        val sortCases = listOf(
            SortOrder.NEWEST to "all",
            SortOrder.NEWEST_ASC to "sort%3Aid%3Aasc",
            SortOrder.UPDATED to "sort%3Aupdated",
            SortOrder.UPDATED_ASC to "sort%3Aupdated%3Aasc",
            SortOrder.RATING to "sort%3Ascore",
            SortOrder.RATING_ASC to "sort%3Ascore%3Aasc",
            SortOrder.ALPHABETICAL to "all",
            SortOrder.POPULARITY to "all",
        )
        for ((order, expectedTags) in sortCases) {
            assertEquals(
                listUrl(expectedTags),
                parser.listUrl(1, order, ContentListFilter.EMPTY),
                "order: $order",
            )
        }
        assertEquals(
            listUrl("1girl+sort%3Ascore"),
            parser.listUrl(1, SortOrder.RATING, ContentListFilter(query = "1girl")),
        )
    }

    @Test
    fun `list parses image articles filters videos and builds domain safe fields`() = runBlocking {
        val context = offlineContext(mapOf(defaultListUrl to "gelbooru/list.html"))
        val parser = Gelbooru(context)
        val items = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)

        assertEquals(4, items.size)
        assertEquals(
            listOf(9100001L, 9100002L, 9100003L, 9100004L).map { parser.generateUid("post/$it") },
            items.map { it.id },
        )
        assertEquals(listOf("Post #9100001", "Post #9100002", "Post #9100003", "Post #9100004"), items.map { it.title })
        assertEquals(
            listOf("post/9100001", "post/9100002", "post/9100003", "post/9100004"),
            items.map { it.url },
        )
        assertEquals(
            listOf(
                detailUrl(9100001),
                detailUrl(9100002),
                detailUrl(9100003),
                detailUrl(9100004),
            ),
            items.map { it.publicUrl },
        )
        assertEquals(
            listOf(
                ContentRating.SAFE,
                ContentRating.SAFE,
                ContentRating.SUGGESTIVE,
                ContentRating.ADULT,
            ),
            items.map { it.contentRating },
        )
        assertTrue(items.all { it.rating == RATING_UNKNOWN })
        assertTrue(items.all { it.altTitles.isEmpty() })
        assertTrue(items.all { it.authors.isEmpty() })
        assertTrue(items.all { it.state == null })
        assertTrue(items.all { it.source == ContentParserSource.GELBOORU })

        val first = items.first()
        assertEquals(thumbnailUrl, first.coverUrl)
        assertEquals(thumbnailUrl, first.largeCoverUrl)
        assertEquals(
            listOf("1girl", "solo", "special_week_(umamusume)"),
            first.tags.map { it.key },
        )
        assertTrue(first.tags.all { it.title == it.key && it.source == ContentParserSource.GELBOORU })
        assertTrue(items.none { it.title == "Post #9100005" })
        assertEquals(listOf(defaultListUrl), context.requests)
    }

    @Test
    fun `pagination search empty results and deep pages behave as site`() = runBlocking {
        val page2Url = listUrl("all", pid = 42)
        val searchUrl = listUrl("1girl+solo")
        val garbage1Url = listUrl("zzqxjvkwp")
        val garbage2Url = listUrl("qwertyuiop987654")
        val page1000Url = listUrl("all", pid = 41958)
        val context = offlineContext(
            mapOf(
                page2Url to "gelbooru/list.html",
                searchUrl to "gelbooru/list.html",
                garbage1Url to "gelbooru/empty.html",
                garbage2Url to "gelbooru/empty.html",
                page1000Url to "gelbooru/out_of_range.html",
            ),
        )
        val parser = Gelbooru(context)

        assertEquals(4, parser.getListPage(2, SortOrder.NEWEST, ContentListFilter.EMPTY).size)
        assertEquals(
            4,
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "1girl solo")).size,
        )
        assertTrue(parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "zzqxjvkwp")).isEmpty())
        assertTrue(
            parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(query = "qwertyuiop987654")).isEmpty(),
        )
        assertTrue(parser.getListPage(1000, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertEquals(
            listOf(page2Url, searchUrl, garbage1Url, garbage2Url, page1000Url),
            context.requests,
        )

        val noRequestContext = OfflineContentLoaderContext()
        val noRequestParser = Gelbooru(noRequestContext)
        assertTrue(noRequestParser.getListPage(0, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(noRequestParser.getListPage(-1, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(noRequestParser.getListPage(1001, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(noRequestParser.getListPage(5000, SortOrder.NEWEST, ContentListFilter.EMPTY).isEmpty())
        assertTrue(noRequestContext.requests.isEmpty())
    }

    @Test
    fun `details and pages parse tags authors original image and referer`() = runBlocking {
        val tagSearchUrl = listUrl("special_week_%28umamusume%29")
        val context = offlineContext(
            mapOf(
                defaultListUrl to "gelbooru/list.html",
                detailUrl to "gelbooru/detail.html",
                tagSearchUrl to "gelbooru/list.html",
            ),
        )
        val parser = Gelbooru(context)
        val base = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        val details = parser.getDetails(base)

        assertEquals("Post #9100001", details.title)
        assertEquals(sampleUrl, details.coverUrl)
        assertEquals(originalUrl, details.largeCoverUrl)
        assertEquals(setOf("tonpuu"), details.authors)
        assertEquals(ContentRating.SAFE, details.contentRating)
        assertEquals(
            listOf("tonpuu", "special_week_(umamusume)", "1girl", "solo"),
            details.tags.map { it.key },
        )
        assertEquals(
            listOf("tonpuu", "special week (umamusume)", "1girl", "solo"),
            details.tags.map { it.title },
        )
        assertTrue(details.tags.all { it.source == ContentParserSource.GELBOORU })

        val chapters = details.chapters.orEmpty()
        assertEquals(1, chapters.size)
        val chapter = chapters.single()
        assertEquals(base.id, chapter.id)
        assertNull(chapter.title)
        assertEquals(1f, chapter.number)
        assertEquals(0, chapter.volume)
        assertEquals("post/9100001", chapter.url)
        assertNull(chapter.scanlator)
        assertEquals(0L, chapter.uploadDate)
        assertNull(chapter.branch)
        assertEquals(ContentParserSource.GELBOORU, chapter.source)

        val pages = parser.getPages(chapter)
        assertEquals(1, pages.size)
        val page = pages.single()
        assertEquals(parser.generateUid("post/9100001#page:1"), page.id)
        assertEquals(originalUrl, page.url)
        assertEquals(sampleUrl, page.preview)
        assertEquals(mapOf("Referer" to "https://gelbooru.com/"), page.headers)
        assertEquals(ContentParserSource.GELBOORU, page.source)
        assertEquals(originalUrl, parser.getPageUrl(page))

        val clickedTag = details.tags.first { it.key == "special_week_(umamusume)" }
        val hits = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter(tags = setOf(clickedTag)))
        assertEquals(4, hits.size)
        assertEquals(tagSearchUrl, context.requests[3])

        val absoluteDetails = parser.getDetails(seed(url = detailUrl))
        assertEquals("Post #9100001", absoluteDetails.title)
        assertEquals(originalUrl, absoluteDetails.largeCoverUrl)
        assertEquals(setOf("tonpuu"), absoluteDetails.authors)
        assertEquals(
            listOf(defaultListUrl, detailUrl, detailUrl, tagSearchUrl, detailUrl),
            context.requests,
        )
    }

    @Test
    fun `detail extraction prefers data file url original link and requested preview order`() = runBlocking {
        val directUrl = "https://img4.gelbooru.com/images/aa/aa/direct.jpg"
        val previewUrl = "https://img4.gelbooru.com/previews/aa/aa/preview.jpg"
        val largeUrl = "https://img4.gelbooru.com/images/aa/aa/large.jpg"
        val fallbackUrl = "https://img4.gelbooru.com/images/aa/aa/fallback.jpg"

        val cases = listOf(
            detailHtml(
                    dataFileUrl = directUrl,
                    dataPreviewFileUrl = previewUrl,
                    originalLink = originalUrl,
                    imageSrc = sampleUrl,
                ) to (directUrl to previewUrl),
            detailHtml(
                    dataLargeFileUrl = largeUrl,
                    originalLink = null,
                    imageSrc = sampleUrl,
                ) to (largeUrl to sampleUrl),
            detailHtml(
                    fileExt = ".jpg",
                    originalLink = null,
                    imageSrc = fallbackUrl,
                ) to (fallbackUrl to fallbackUrl),
        )
        for ((body, expected) in cases) {
            val context = offlineContext(
                fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
                transformBody = { _, _ -> body },
            )
            val parser = Gelbooru(context)
            val pages = parser.getPages(chapter())
            assertEquals(expected.first, pages.single().url)
            assertEquals(expected.second, pages.single().preview)
        }
    }

    @Test
    fun `detail falls back to data tags and maps all ratings`() = runBlocking {
        val body = detailHtml(
            dataTags = " 1girl solo special_week_(umamusume) ",
            dataRating = "questionable",
            tagList = null,
        )
        val context = offlineContext(
            fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
            transformBody = { _, _ -> body },
        )
        val parser = Gelbooru(context)
        val details = parser.getDetails(seed())

        assertEquals(
            listOf("1girl", "solo", "special_week_(umamusume)"),
            details.tags.map { it.key },
        )
        assertEquals(
            listOf("1girl", "solo", "special_week_(umamusume)"),
            details.tags.map { it.title },
        )
        assertTrue(details.authors.isEmpty())
        assertEquals(ContentRating.SUGGESTIVE, details.contentRating)

        val ratingCases = listOf(
            "general" to ContentRating.SAFE,
            "questionable" to ContentRating.SUGGESTIVE,
            "explicit" to ContentRating.ADULT,
        )
        for ((rawRating, expected) in ratingCases) {
            val ratingContext = offlineContext(
                fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
                transformBody = { _, _ -> detailHtml(dataRating = rawRating) },
            )
            val parsed = Gelbooru(ratingContext).getDetails(seed())
            assertEquals(expected, parsed.contentRating, "rating: $rawRating")
        }
    }

    @Test
    fun `video missing and non-image details throw contextual exceptions`() = runBlocking {
        val videoContext = offlineContext(mapOf(detailUrl to "gelbooru/detail_video.html"))
        val videoParser = Gelbooru(videoContext)
        val videoError = assertThrows<ParseException> { videoParser.getDetails(seed()) }
        assertEquals(detailUrl, videoError.url)
        assertTrue(videoError.shortMessage.orEmpty().contains("Gelbooru"))
        assertTrue(videoError.shortMessage.orEmpty().contains("not an image"))
        val videoPageError = assertThrows<ParseException> { videoParser.getPages(chapter()) }
        assertEquals(detailUrl, videoPageError.url)

        val missingContext = offlineContext(mapOf(detailUrl to "gelbooru/detail_missing.html"))
        val missingParser = Gelbooru(missingContext)
        val missingError = assertThrows<NotFoundException> { missingParser.getDetails(seed()) }
        assertEquals(detailUrl, missingError.url)
        assertEquals(404, missingError.statusCode)
        assertTrue(missingError.message.orEmpty().contains("Gelbooru"))
        assertThrows<NotFoundException> { missingParser.getPages(chapter()) }

        val webmBody = detailHtml(
            fileExt = ".webm",
            originalLink = "https://img4.gelbooru.com/images/aa/aa/video.webm",
        )
        val webmContext = offlineContext(
            fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
            transformBody = { _, _ -> webmBody },
        )
        val webmError = assertThrows<ParseException> {
            Gelbooru(webmContext).getPages(chapter())
        }
        assertEquals(detailUrl, webmError.url)
        assertTrue(webmError.shortMessage.orEmpty().contains("not a supported image"))

        val nonImagePrimaryCases = listOf(
            "missing data-file-ext + data-file-url webm" to detailHtml(
                fileExt = null,
                dataFileUrl = "https://img4.gelbooru.com/images/aa/aa/video.webm",
                originalLink = "https://img4.gelbooru.com/images/aa/aa/video.webm",
                imageSrc = sampleUrl,
            ),
            "empty data-file-ext + original link webm" to detailHtml(
                fileExt = "",
                dataFileUrl = "",
                originalLink = "https://img4.gelbooru.com/images/aa/aa/video.webm",
                imageSrc = sampleUrl,
            ),
            "missing data-file-ext + original link mp4" to detailHtml(
                fileExt = null,
                dataFileUrl = "",
                originalLink = "https://img4.gelbooru.com/images/aa/aa/video.mp4",
                imageSrc = sampleUrl,
            ),
            "missing data-file-ext + data-file-url gifv" to detailHtml(
                fileExt = null,
                dataFileUrl = "https://img4.gelbooru.com/images/aa/aa/video.gifv",
                originalLink = null,
                imageSrc = sampleUrl,
            ),
        )
        for ((label, body) in nonImagePrimaryCases) {
            val context = offlineContext(
                fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
                transformBody = { _, _ -> body },
            )
            val parser = Gelbooru(context)
            val error = assertThrows<ParseException>(label) { parser.getDetails(seed()) }
            assertEquals(detailUrl, error.url, label)
            assertTrue(error.shortMessage.orEmpty().contains("Gelbooru"), label)
            assertTrue(error.shortMessage.orEmpty().contains("not a supported image"), label)
            val pagesError = assertThrows<ParseException>(label) { parser.getPages(chapter()) }
            assertEquals(detailUrl, pagesError.url, label)
        }
    }

    @Test
    fun `malformed list detail and tag pages throw parse exception with url`() = runBlocking {
        val missingContainerContext = offlineContext(
            fixtures = mapOf(defaultListUrl to "gelbooru/list.html"),
            transformBody = { _, _ -> "<html><body><main><div>no container</div></main></body></html>" },
        )
        val containerError = assertThrows<ParseException> {
            Gelbooru(missingContainerContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(defaultListUrl, containerError.url)
        assertTrue(containerError.shortMessage.orEmpty().contains("Gelbooru"))
        assertTrue(containerError.shortMessage.orEmpty().contains("container"))
        assertTrue(containerError.message.orEmpty().contains(defaultListUrl))

        val missingIdBody = """
            <html><body><div class="thumbnail-container">
              <article class="thumbnail-preview">
                <a href="https://gelbooru.com/index.php?page=post&amp;s=view">
                  <img src="$thumbnailUrl" title=" 1girl  score:0 rating:general" class=""/>
                </a>
              </article>
            </div></body></html>
        """.trimIndent()
        val missingIdContext = offlineContext(
            fixtures = mapOf(defaultListUrl to "gelbooru/list.html"),
            transformBody = { _, _ -> missingIdBody },
        )
        val idError = assertThrows<ParseException> {
            Gelbooru(missingIdContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(defaultListUrl, idError.url)
        assertTrue(idError.shortMessage.orEmpty().contains("Gelbooru"))
        assertTrue(idError.shortMessage.orEmpty().contains("post id"))

        val brokenDetailContext = offlineContext(
            fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
            transformBody = { _, _ -> "<html><body><main>broken</main></body></html>" },
        )
        val detailError = assertThrows<ParseException> {
            Gelbooru(brokenDetailContext).getDetails(seed())
        }
        assertEquals(detailUrl, detailError.url)
        assertTrue(detailError.shortMessage.orEmpty().contains("Gelbooru"))
        assertTrue(detailError.shortMessage.orEmpty().contains("container"))

        val brokenTagsContext = offlineContext(
            fixtures = mapOf(tagsUrl to "gelbooru/tags.html"),
            transformBody = { _, _ -> "<html><body><main>no table</main></body></html>" },
        )
        val tagsError = assertThrows<ParseException> {
            Gelbooru(brokenTagsContext).getFilterOptions()
        }
        assertEquals(tagsUrl, tagsError.url)
        assertTrue(tagsError.shortMessage.orEmpty().contains("Gelbooru"))
        assertTrue(tagsError.shortMessage.orEmpty().contains("table"))

        val invalidUrlError = assertThrows<ParseException> {
            Gelbooru(OfflineContentLoaderContext()).getPages(chapter(url = "post/notanid"))
        }
        assertEquals("https://$domain/post/notanid", invalidUrlError.url)
        assertTrue(invalidUrlError.shortMessage.orEmpty().contains("Gelbooru"))
    }

    @Test
    fun `custom domain and user agent drive requests while image referer uses cdn domain`() = runBlocking {
        val mirror = "mirror.example"
        val mirrorListUrl = listUrl("all", host = mirror)
        val mirrorDetailUrl = detailUrl(9100001, host = mirror)
        val captured = mutableListOf<Request>()
        val context = offlineContext(
            fixtures = mapOf(
                mirrorListUrl to "gelbooru/list.html",
                mirrorDetailUrl to "gelbooru/detail.html",
            ),
            transformBody = { request, body ->
                captured += request
                body
            },
        )
        val parser = Gelbooru(context)
        (parser.config as SourceConfigMock).set(parser.configKeyDomain, mirror)
        val configKeys = mutableListOf<ConfigKey<*>>()
        parser.onCreateConfig(configKeys)
        val userAgentKey = configKeys.filterIsInstance<ConfigKey.UserAgent>().single()
        (parser.config as SourceConfigMock).set(userAgentKey, "Custom-UA/1.0")

        assertEquals(mirror, parser.domain)
        assertEquals(mirrorListUrl, parser.listUrl(1, SortOrder.NEWEST, ContentListFilter.EMPTY))
        val item = parser.getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY).first()
        assertEquals(mirrorDetailUrl, item.publicUrl)
        val details = parser.getDetails(item)
        val pages = parser.getPages(details.chapters.orEmpty().single())

        assertEquals(3, captured.size)
        assertTrue(captured.all { it.url.toString().startsWith("https://$mirror/") })
        assertTrue(captured.all { it.header("User-Agent") == "Custom-UA/1.0" })
        assertTrue(captured.all { it.header("Accept")?.contains("text/html") == true })
        assertEquals("https://gelbooru.com/", pages.single().headers?.get("Referer"))
    }

    @Test
    fun `interceptor adds referer only for gelbooru hosts and preserves existing header`() = runBlocking {
        val parser = Gelbooru(OfflineContentLoaderContext())
        val captured = mutableListOf<Request>()
        val terminal = Interceptor { chain ->
            captured += chain.request()
            okResponse(chain.request())
        }
        val client = OkHttpClient.Builder()
            .addInterceptor(parser)
            .addInterceptor(terminal)
            .build()

        suspend fun fetch(url: String, referer: String? = null) {
            val builder = Request.Builder().url(url)
            if (referer != null) {
                builder.header("Referer", referer)
            }
            client.newCall(builder.build()).await().use { response ->
                assertEquals(200, response.code)
            }
        }

        fetch("https://img4.gelbooru.com/images/aa/aa/x.png")
        fetch("https://gelbooru.com/index.php?page=post&s=list&tags=all&pid=0")
        fetch("https://example.com/image.png")
        fetch("https://img4.gelbooru.com/images/aa/aa/y.png", "https://custom.referer/")

        assertEquals(
            listOf(
                "https://gelbooru.com/",
                "https://gelbooru.com/",
                null,
                "https://custom.referer/",
            ),
            captured.map { it.header("Referer") },
        )

        val mirror = "mirror.example"
        val mirrorParser = Gelbooru(OfflineContentLoaderContext())
        (mirrorParser.config as SourceConfigMock).set(mirrorParser.configKeyDomain, mirror)
        val mirrorCaptured = mutableListOf<Request>()
        val mirrorClient = OkHttpClient.Builder()
            .addInterceptor(mirrorParser)
            .addInterceptor(Interceptor { chain ->
                mirrorCaptured += chain.request()
                okResponse(chain.request())
            })
            .build()
        mirrorClient.newCall(Request.Builder().url("https://$mirror/index.php?page=post").build())
            .await()
            .use { }
        mirrorClient.newCall(
            Request.Builder().url("https://img4.gelbooru.com/images/aa/aa/z.png").build(),
        ).await().use { }
        assertEquals(
            listOf("https://$mirror/", "https://gelbooru.com/"),
            mirrorCaptured.map { it.header("Referer") },
        )
    }

    @Test
    fun `http errors propagate without being converted to parse exceptions`() = runBlocking {
        val notFoundContext = offlineContext(
            fixtures = mapOf(detailUrl to "gelbooru/detail.html"),
            responseCodes = mapOf(detailUrl to 404),
        )
        val notFound = assertThrows<NotFoundException> {
            Gelbooru(notFoundContext).getDetails(seed())
        }
        assertEquals(detailUrl, notFound.url)
        assertEquals(404, notFound.statusCode)

        val authContext = offlineContext(
            fixtures = mapOf(defaultListUrl to "gelbooru/list.html"),
            responseCodes = mapOf(defaultListUrl to 401),
        )
        val authError = assertThrows<AuthRequiredException> {
            Gelbooru(authContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(ContentParserSource.GELBOORU, authError.source)

        val forbiddenContext = offlineContext(
            fixtures = mapOf(defaultListUrl to "gelbooru/list.html"),
            responseCodes = mapOf(defaultListUrl to 403),
        )
        val forbidden = assertThrows<HttpStatusException> {
            Gelbooru(forbiddenContext).getListPage(1, SortOrder.NEWEST, ContentListFilter.EMPTY)
        }
        assertEquals(defaultListUrl, forbidden.url)
        assertEquals(403, forbidden.statusCode)
    }

    private fun offlineContext(
        fixtures: Map<String, String> = emptyMap(),
        responseCodes: Map<String, Int> = emptyMap(),
        transformBody: (Request, String) -> String = { _, body -> body },
    ): OfflineContentLoaderContext = OfflineContentLoaderContext(
        fixtures = fixtures,
        responseCodes = responseCodes,
        transformBody = transformBody,
    )

    private fun listUrl(
        encodedTags: String,
        pid: Int = 0,
        host: String = domain,
    ): String = "https://$host/index.php?page=post&s=list&tags=$encodedTags&pid=$pid"

    private fun detailUrl(postId: Long, host: String = domain): String =
        "https://$host/index.php?page=post&s=view&id=$postId"

    private fun seed(
        url: String = "post/9100001",
        id: Long = Gelbooru(OfflineContentLoaderContext()).generateUid("post/9100001"),
    ): Content = Content(
        id = id,
        title = "Post #9100001",
        altTitles = emptySet(),
        url = url,
        publicUrl = detailUrl(9100001),
        rating = RATING_UNKNOWN,
        contentRating = null,
        coverUrl = null,
        tags = emptySet(),
        state = null,
        authors = emptySet(),
        largeCoverUrl = null,
        description = null,
        chapters = null,
        source = ContentParserSource.GELBOORU,
    )

    private fun chapter(url: String = "post/9100001"): ContentChapter = ContentChapter(
        id = Gelbooru(OfflineContentLoaderContext()).generateUid("post/9100001"),
        title = null,
        number = 1f,
        volume = 0,
        url = url,
        scanlator = null,
        uploadDate = 0L,
        branch = null,
        source = ContentParserSource.GELBOORU,
    )

    private fun detailHtml(
        dataFileUrl: String = "",
        dataLargeFileUrl: String = "",
        dataPreviewFileUrl: String = "",
        imageSrc: String? = sampleUrl,
        originalLink: String? = originalUrl,
        tagList: String? = null,
        dataTags: String = " 1girl solo ",
        dataRating: String = "general",
        fileExt: String? = ".png",
    ): String = buildString {
        append("<!DOCTYPE html><html><body><main>")
        append("<section class=\"image-container note-container\" data-id=\"9100001\"")
        append(" data-tags=\"$dataTags\" data-rating=\"$dataRating\"")
        if (fileExt != null) {
            append(" data-file-ext=\"$fileExt\"")
        }
        append(" data-file-url=\"$dataFileUrl\" data-large-file-url=\"$dataLargeFileUrl\"")
        append(" data-preview-file-url=\"$dataPreviewFileUrl\">")
        if (imageSrc != null) {
            append("<img id=\"image\" src=\"$imageSrc\"/>")
        }
        append("</section>")
        if (originalLink != null) {
            append("<div class=\"sidebar\"><a href=\"$originalLink\">Original image</a></div>")
        }
        if (tagList != null) {
            append(tagList)
        }
        append("</main></body></html>")
    }

    private fun okResponse(request: Request): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body("ok".toResponseBody("text/plain".toMediaType()))
        .build()
}
